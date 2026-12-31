package com.example.servers.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.model.LogLevel
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.ServerHealthChecker
import com.example.servers.data.ServerRepository
import com.example.servers.data.SpeedTestManager
import com.example.servers.data.SubscriptionPreferencesRepository
import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ProtocolFilter
import com.example.servers.model.RegionGroup
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.vpn.TunnelStateHolder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ServerListViewModel(application: Application) : AndroidViewModel(application) {

  private val repository = ServerRepository()
  private val speedTestManager = SpeedTestManager(application)
  private val healthChecker = ServerHealthChecker()
  private val prefsRepository = SubscriptionPreferencesRepository(application)

  private val _uiState = MutableStateFlow(ServerListUiState())
  val uiState: StateFlow<ServerListUiState> = _uiState.asStateFlow()

  private var refreshJob: Job? = null
  private var verifyJob: Job? = null
  private var speedTestJob: Job? = null

  init {
    viewModelScope.launch {
      prefsRepository.prefsFlow.collect { prefs ->
        _uiState.update { current ->
          current.copy(
            customSubscriptionUrls = prefs.customUrls,
            openVpnEnabled = prefs.openVpnEnabled,
            selectedServer = current.selectedServer ?: prefs.selectedServer,
          )
        }
      }
    }
  }

  fun refreshAndCheckServers() {
    if (refreshJob?.isActive == true) {
      cancelRefresh()
      return
    }

    cancelVerifyTop15()
    cancelSpeedTest()

    val customUrls = _uiState.value.customSubscriptionUrls
    val includeOpenVpn = _uiState.value.openVpnEnabled

    refreshJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isFetching = true,
          errorMessage = null,
          verifyStatusMessage = "",
          speedTestStatusMessage = "",
          fetchStatusMessage = "Загрузка подписок и зеркал jsDelivr…",
          healthProgress = HealthCheckProgress(0, 0, 0, isRunning = false),
        )
      }

      try {
        speedTestManager.resetErrorLogBudget()
        val result = repository.fetchAllServers(
          customUrls = customUrls,
          includeOpenVpn = includeOpenVpn,
        )

        result.errors.forEach { err ->
          TunnelStateHolder.addLog("Источник не загружен: $err", LogLevel.WARN)
        }

        if (result.servers.isEmpty()) {
          val reason = result.errors.firstOrNull() ?: "Не удалось загрузить ни одного списка"
          _uiState.update {
            it.copy(
              isFetching = false,
              errorMessage = reason,
              fetchStatusMessage = "Серверы не найдены. Проверьте сеть или добавьте зеркало подписки.",
              succeededSources = result.succeededSources,
              totalSources = result.totalSources,
              healthProgress = HealthCheckProgress(),
            )
          }
          TunnelStateHolder.addLog("Автообновление: $reason", LogLevel.ERROR)
          return@launch
        }

        val ruNote = if (result.filteredRuCount > 0) " (отсеяно РФ: ${result.filteredRuCount})" else ""
        _uiState.update {
          it.copy(
            isFetching = false,
            totalParsedCount = result.totalParsedBeforeFilter,
            succeededSources = result.succeededSources,
            totalSources = result.totalSources,
            fetchStatusMessage = "TCP-фильтр: проверка ${result.servers.size} узлов$ruNote • источники ${result.succeededSources}/${result.totalSources}",
            healthProgress = HealthCheckProgress(0, result.servers.size, 0, isRunning = true),
          )
        }

        TunnelStateHolder.addLog(
          "Подписки: ${result.succeededSources}/${result.totalSources} источников, спарсено ${result.totalParsedBeforeFilter} (отсеяно РФ: ${result.filteredRuCount}), отобрано ${result.servers.size} приоритетных (Reality/Hy2/Trojan)",
          LogLevel.INFO,
        )

        val tcpAliveServers = healthChecker.checkServers(
          servers = result.servers,
          onStageMessage = { stageText ->
            _uiState.update { state -> state.copy(fetchStatusMessage = stageText) }
          },
        ) { progress, snapshot ->
          _uiState.update { state ->
            state.copy(
              allCheckedServers = snapshot,
              healthProgress = progress,
              fetchStatusMessage = if (!progress.isRunning) {
                "Определение стран для ${progress.alive} живых серверов…"
              } else {
                state.fetchStatusMessage
              },
            )
          }
        }

        val liveServers = GeoIpResolver.resolveUnknownCountries(tcpAliveServers)
        val regionCount = liveServers.map { it.countryCode.uppercase() }.distinct().size

        _uiState.update { state ->
          val currentSelectedId = state.selectedServer?.id
          val matchingSelected = liveServers.firstOrNull { it.id == currentSelectedId }
          val fallbackForeign = liveServers.firstOrNull {
            !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) &&
              SingBoxConfigBuilder.isConfigSupported(it)
          }
          val updatedSelected = when {
            state.isAutoFastestSelected -> fallbackForeign ?: matchingSelected ?: state.selectedServer
            matchingSelected != null && !matchingSelected.isRuRelay -> matchingSelected
            else -> fallbackForeign ?: state.selectedServer
          }
          state.copy(
            allCheckedServers = liveServers,
            selectedServer = updatedSelected,
            lastUpdatedMillis = System.currentTimeMillis(),
            fetchStatusMessage = if (liveServers.isNotEmpty()) {
              "Найдено ${liveServers.size} серверов в $regionCount странах. Нажмите «Найти рабочие (Топ-15)»."
            } else {
              "Ни один сервер не ответил по TCP за 1.2 сек."
            },
            errorMessage = if (liveServers.isEmpty()) {
              "Ни один сервер не ответил по TCP за 1.2 сек. Проверьте сеть или источники."
            } else null,
          )
        }

        TunnelStateHolder.addLog(
          "Быстрый TCP-фильтр + GeoIP завершены: ${liveServers.size} серверов в $regionCount странах",
          if (liveServers.isNotEmpty()) LogLevel.INFO else LogLevel.WARN,
        )
      } catch (_: CancellationException) {
        _uiState.update {
          it.copy(
            isFetching = false,
            healthProgress = it.healthProgress.copy(isRunning = false),
            fetchStatusMessage = "Проверка остановлена",
          )
        }
      } catch (e: Exception) {
        val msg = e.message ?: "Ошибка загрузки серверов"
        _uiState.update {
          it.copy(
            isFetching = false,
            healthProgress = HealthCheckProgress(),
            errorMessage = msg,
            fetchStatusMessage = msg,
          )
        }
        TunnelStateHolder.addLog("Ошибка обновления серверов: $msg", LogLevel.ERROR)
      }
    }
  }

  fun cancelRefresh() {
    refreshJob?.cancel()
    refreshJob = null
  }

  /**
   * Stage 2 (on-demand): strictly sequential HTTP 204 / `api.ipify.org` check for the Top-15
   * foreign sing-box nodes (1 server at a time, 5s timeout per node, 300 ms cooldown after
   * closing each `libbox` instance). Stops early as soon as [stopAtVerifiedCount] (default `5`)
   * working servers are found. Never removes timed-out servers from the visible list.
   */
  fun verifyTop15Servers(
    stopAtVerifiedCount: Int = TARGET_VERIFIED_COUNT,
    onFirstVerified: ((VpnServer) -> Unit)? = null,
  ) {
    if (verifyJob?.isActive == true) {
      cancelVerifyTop15()
      return
    }
    if (speedTestJob?.isActive == true) {
      cancelSpeedTest()
    }

    val candidates = _uiState.value.visibleServers
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }
      .sortedWith(
        compareBy<VpnServer> {
          when {
            it.isReality -> 0
            it.protocol == VpnProtocol.HYSTERIA2 -> 1
            it.protocol == VpnProtocol.TROJAN -> 2
            else -> 3
          }
        }.thenBy { it.pingMs ?: Long.MAX_VALUE },
      )
      .take(SpeedTestManager.TOP_VERIFY_COUNT)

    if (candidates.isEmpty()) {
      _uiState.update {
        it.copy(verifyStatusMessage = "Сначала обновите список, чтобы найти живые по TCP серверы")
      }
      return
    }

    val targetCount = stopAtVerifiedCount.coerceAtLeast(1)

    verifyJob = viewModelScope.launch {
      speedTestManager.resetErrorLogBudget()
      _uiState.update {
        it.copy(
          isVerifyingTop15 = true,
          verifyChecked = 0,
          verifyTotal = candidates.size,
          verifyStatusMessage = "Проверка канала (цель: $targetCount рабочих): 0/${candidates.size}…",
        )
      }

      TunnelStateHolder.addLog(
        "Последовательная проверка Топ-${candidates.size} (цель: $targetCount, generate_204 / api.ipify.org, 5 сек/узел)",
        LogLevel.INFO,
      )

      var checkedCount = 0
      var verifiedCount = 0
      var notifiedFirst = false
      try {
        for ((index, candidate) in candidates.withIndex()) {
          _uiState.update { state ->
            state.copy(
              verifyStatusMessage = "Проверка ${index + 1}/${candidates.size} (найдено $verifiedCount/$targetCount): ${candidate.countryFlag} ${GeoIpResolver.countryNameRu(candidate.countryCode)}",
              allCheckedServers = state.allCheckedServers.map { s ->
                if (s.id == candidate.id) s.copy(verifyState = ServerVerifyState.CHECKING) else s
              },
            )
          }

          val latency = speedTestManager.probeSequentialHttp204(
            server = candidate,
            timeoutMs = SpeedTestManager.PROBE_TIMEOUT_MS.toInt(),
            logErrors = index == 0,
          )
          checkedCount++
          val passed = latency != null
          if (passed) verifiedCount++

          var verifiedServerSnapshot: VpnServer? = null
          _uiState.update { state ->
            val updatedList = state.allCheckedServers.map { s ->
              if (s.id == candidate.id) {
                val updated = s.copy(
                  verifyState = if (passed) ServerVerifyState.VERIFIED else ServerVerifyState.TIMEOUT,
                  verifiedPingMs = latency,
                )
                if (passed) verifiedServerSnapshot = updated
                updated
              } else {
                s
              }
            }
            val currentSel = state.selectedServer
            val matchedSel = currentSel?.let { sel -> updatedList.firstOrNull { it.id == sel.id } ?: sel }
            val promotedSel = if (passed && (state.isAutoFastestSelected || matchedSel == null || matchedSel.verifyState != ServerVerifyState.VERIFIED || matchedSel.isRuRelay)) {
              verifiedServerSnapshot ?: matchedSel
            } else {
              matchedSel
            }
            state.copy(
              allCheckedServers = updatedList,
              selectedServer = promotedSel,
              verifyChecked = checkedCount,
              verifyStatusMessage = "Проверено $checkedCount/${candidates.size}, рабочих: $verifiedCount/$targetCount",
            )
          }

          TunnelStateHolder.addLog(
            "Канал [${checkedCount}/${candidates.size}] ${GeoIpResolver.countryNameRu(candidate.countryCode)} (${candidate.name}): " +
              if (passed) "✓ Проверен ($latency мс)" else "Таймаут (оставлен в списке)",
            if (passed) LogLevel.INFO else LogLevel.WARN,
          )

          if (passed && !notifiedFirst && verifiedServerSnapshot != null) {
            notifiedFirst = true
            val srv = verifiedServerSnapshot
            viewModelScope.launch { prefsRepository.saveSelectedServer(srv) }
            onFirstVerified?.invoke(srv)
          }

          if (verifiedCount >= targetCount) {
            _uiState.update { state ->
              state.copy(
                isVerifyingTop15 = false,
                verifyStatusMessage = "Готово! Найдено $verifiedCount рабочих серверов (подняты наверх списка).",
              )
            }
            TunnelStateHolder.addLog(
              "Остановка проверки: достигнута цель — $verifiedCount рабочих серверов из $checkedCount проверенных",
              LogLevel.INFO,
            )
            return@launch
          }
        }

        _uiState.update { state ->
          state.copy(
            isVerifyingTop15 = false,
            verifyStatusMessage = if (verifiedCount > 0) {
              "Готово: подтверждено $verifiedCount из $checkedCount (подняты наверх списка)"
            } else {
              "Проверено $checkedCount узлов — канал не подтверждён (все серверы оставлены в списке)"
            },
          )
        }
      } catch (_: CancellationException) {
        _uiState.update { state ->
          state.copy(
            isVerifyingTop15 = false,
            allCheckedServers = state.allCheckedServers.map { s ->
              if (s.verifyState == ServerVerifyState.CHECKING) {
                s.copy(verifyState = ServerVerifyState.UNCHECKED)
              } else {
                s
              }
            },
            verifyStatusMessage = "Проверка остановлена (рабочих: $verifiedCount)",
          )
        }
      }
    }
  }

  fun cancelVerifyTop15() {
    verifyJob?.cancel()
    verifyJob = null
  }

  fun runTop10SpeedTest() {
    if (speedTestJob?.isActive == true) {
      cancelSpeedTest()
      return
    }
    if (verifyJob?.isActive == true) {
      cancelVerifyTop15()
    }

    val candidates = _uiState.value.visibleServers
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }
      .sortedWith(
        compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
          .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE },
      )
      .take(SpeedTestManager.TOP_SERVERS_COUNT)

    if (candidates.isEmpty()) {
      _uiState.update {
        it.copy(speedTestStatusMessage = "Сначала обновите список (нужны зарубежные узлы sing-box)")
      }
      return
    }

    speedTestJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isSpeedTesting = true,
          speedTestChecked = 0,
          speedTestTotal = candidates.size,
          speedTestStatusMessage = "Тест скорости: подготовка Топ-${candidates.size}…",
        )
      }

      TunnelStateHolder.addLog(
        "Запуск реального теста скорости для Топ-${candidates.size} серверов (лимит 4 сек/узел)",
        LogLevel.INFO,
      )

      try {
        var testedCount = 0
        for (candidate in candidates) {
          _uiState.update { state ->
            state.copy(
              speedTestStatusMessage = "Тест ${testedCount + 1}/${candidates.size}: ${candidate.countryFlag} ${candidate.name}…",
              allCheckedServers = state.allCheckedServers.map { s ->
                s.copy(isSpeedTesting = s.id == candidate.id)
              },
            )
          }

          val result = speedTestManager.measureRealSpeed(candidate)
          testedCount++
          val speedFormatted = result.downloadMbps?.let {
            String.format(Locale.US, "%.1f Мбит/с", it)
          } ?: "недоступен"

          _uiState.update { state ->
            val updatedList = state.allCheckedServers.map { s ->
              if (s.id == candidate.id) {
                s.copy(
                  isSpeedTesting = false,
                  downloadMbps = result.downloadMbps,
                  pingMs = result.pingMs ?: s.pingMs,
                )
              } else {
                s.copy(isSpeedTesting = false)
              }
            }
            val updatedSelected = state.selectedServer?.let { sel ->
              updatedList.firstOrNull { it.id == sel.id } ?: sel
            }
            state.copy(
              allCheckedServers = updatedList,
              selectedServer = updatedSelected,
              speedTestChecked = testedCount,
              speedTestStatusMessage = "Тест $testedCount/${candidates.size}: ${candidate.name} — $speedFormatted",
            )
          }

          TunnelStateHolder.addLog(
            "Тест скорости [${testedCount}/${candidates.size}] ${candidate.name}: $speedFormatted${result.error?.let { " ($it)" }.orEmpty()}",
            if ((result.downloadMbps ?: 0.0) > 0.0) LogLevel.INFO else LogLevel.WARN,
          )
        }

        val best = _uiState.value.allCheckedServers
          .filter { (it.downloadMbps ?: 0.0) > 0.0 }
          .maxByOrNull { it.downloadMbps ?: 0.0 }

        _uiState.update { state ->
          state.copy(
            isSpeedTesting = false,
            speedTestStatusMessage = if (best != null) {
              "Готово! Лидер: ${best.countryFlag} ${best.name} (${String.format(Locale.US, "%.1f Мбит/с", best.downloadMbps)})"
            } else {
              "Тест завершён: ни один узел не передал данные за 4 сек"
            },
          )
        }
      } catch (_: CancellationException) {
        _uiState.update { state ->
          state.copy(
            isSpeedTesting = false,
            allCheckedServers = state.allCheckedServers.map { it.copy(isSpeedTesting = false) },
            speedTestStatusMessage = "Тест скорости остановлен",
          )
        }
      }
    }
  }

  fun cancelSpeedTest() {
    speedTestJob?.cancel()
    speedTestJob = null
  }

  fun selectFilter(filter: ProtocolFilter) {
    _uiState.update { it.copy(selectedFilter = filter) }
  }

  fun updateSearchQuery(query: String) {
    _uiState.update { it.copy(searchQuery = query) }
  }

  fun selectServer(server: VpnServer) {
    _uiState.update { it.copy(selectedServer = server, isAutoFastestSelected = false) }
    viewModelScope.launch {
      prefsRepository.saveSelectedServer(server)
    }
    TunnelStateHolder.addLog(
      "Выбран сервер: ${server.countryFlag} ${GeoIpResolver.countryNameRu(server.countryCode)} — ${server.name} (${server.protocolBadge})",
      LogLevel.INFO,
    )
  }

  fun selectRegionGroup(group: RegionGroup): VpnServer {
    val best = group.bestServer
    selectServer(best)
    return best
  }

  fun selectAutoFastestRegion(): VpnServer? {
    val best = _uiState.value.bestForeignServer
    _uiState.update { it.copy(selectedServer = best, isAutoFastestSelected = true) }
    viewModelScope.launch {
      prefsRepository.saveSelectedServer(best)
    }
    if (best != null) {
      TunnelStateHolder.addLog(
        "Выбран «Самый быстрый регион»: ${best.countryFlag} ${GeoIpResolver.countryNameRu(best.countryCode)} (${best.verifiedPingMs ?: best.pingMs ?: "—"} мс)",
        LogLevel.INFO,
      )
    }
    return best
  }

  companion object {
    const val TARGET_VERIFIED_COUNT = 5
  }

  fun addCustomSubscriptionUrl(rawUrl: String): String? {
    val cleaned = rawUrl.trim()
    if (!cleaned.startsWith("https://") && !cleaned.startsWith("http://")) {
      return "URL должен начинаться с https:// или http://"
    }
    val existing = _uiState.value.customSubscriptionUrls
    if (existing.any { it.equals(cleaned, ignoreCase = true) }) {
      return "Этот источник уже добавлен"
    }
    val updated = existing + cleaned
    _uiState.update { it.copy(customSubscriptionUrls = updated) }
    viewModelScope.launch {
      prefsRepository.saveCustomUrls(updated)
    }
    return null
  }

  fun removeCustomSubscriptionUrl(url: String) {
    val updated = _uiState.value.customSubscriptionUrls.filterNot { it == url }
    _uiState.update { it.copy(customSubscriptionUrls = updated) }
    viewModelScope.launch {
      prefsRepository.saveCustomUrls(updated)
    }
  }

  fun setOpenVpnEnabled(enabled: Boolean) {
    _uiState.update { it.copy(openVpnEnabled = enabled) }
    viewModelScope.launch {
      prefsRepository.setOpenVpnEnabled(enabled)
    }
  }

  fun buildConfigPreview(server: VpnServer): String {
    return SingBoxConfigBuilder.buildConfigJson(server)
      ?: SingBoxConfigBuilder.extractOpenVpnProfile(server)
      ?: server.rawConfig
  }

  override fun onCleared() {
    refreshJob?.cancel()
    verifyJob?.cancel()
    speedTestJob?.cancel()
    super.onCleared()
  }
}
