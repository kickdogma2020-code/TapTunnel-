package com.example.servers.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.model.LogLevel
import com.example.servers.data.ServerHealthChecker
import com.example.servers.data.ServerRepository
import com.example.servers.data.SpeedTestManager
import com.example.servers.data.SubscriptionPreferencesRepository
import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ProtocolFilter
import com.example.servers.model.ServerListUiState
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
  private val healthChecker = ServerHealthChecker(
    singleProbe = { server, timeout, logErrors ->
      speedTestManager.probeHttp204Single(server, timeout, logErrors)
    },
  )
  private val prefsRepository = SubscriptionPreferencesRepository(application)

  private val _uiState = MutableStateFlow(ServerListUiState())
  val uiState: StateFlow<ServerListUiState> = _uiState.asStateFlow()

  private var refreshJob: Job? = null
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

    val customUrls = _uiState.value.customSubscriptionUrls
    val includeOpenVpn = _uiState.value.openVpnEnabled

    refreshJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isFetching = true,
          errorMessage = null,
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
            fetchStatusMessage = "Этап 1/2: TCP-префильтр ${result.servers.size} узлов$ruNote • источники ${result.succeededSources}/${result.totalSources}",
            healthProgress = HealthCheckProgress(0, result.servers.size, 0, isRunning = true),
          )
        }

        TunnelStateHolder.addLog(
          "Подписки: ${result.succeededSources}/${result.totalSources} источников, спарсено ${result.totalParsedBeforeFilter} (отсеяно РФ: ${result.filteredRuCount}), отобрано ${result.servers.size} приоритетных (Reality/Hy2/Trojan)",
          LogLevel.INFO,
        )

        val liveServers = healthChecker.checkServers(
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
                "Готово: проверено ${progress.checked}/${progress.total} живых, рабочих (HTTP 204): ${progress.alive}"
              } else {
                state.fetchStatusMessage
              },
            )
          }
        }

        _uiState.update { state ->
          val currentSelectedId = state.selectedServer?.id
          val matchingSelected = liveServers.firstOrNull { it.id == currentSelectedId }
          val fallbackForeign = liveServers.firstOrNull {
            !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) &&
              SingBoxConfigBuilder.isConfigSupported(it)
          }
          val updatedSelected = when {
            matchingSelected != null && !matchingSelected.isRuRelay -> matchingSelected
            state.selectedServer != null && !state.selectedServer.isRuRelay -> state.selectedServer
            else -> fallbackForeign ?: state.selectedServer
          }
          state.copy(
            allCheckedServers = liveServers,
            selectedServer = updatedSelected,
            lastUpdatedMillis = System.currentTimeMillis(),
            errorMessage = if (liveServers.isEmpty()) {
              "Ни один живой по TCP сервер не вернул HTTP 204 за 6 сек. Подробности — в «Журнале»."
            } else null,
          )
        }

        val foreignCount = liveServers.count { !it.isRuRelay && !it.countryCode.equals("RU", true) }
        TunnelStateHolder.addLog(
          "Двухэтапная проверка завершена: рабочих ${liveServers.size} (зарубежных: $foreignCount)",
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

  fun runTop10SpeedTest() {
    if (speedTestJob?.isActive == true) {
      cancelSpeedTest()
      return
    }

    val candidates = _uiState.value.visibleServers
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }
      .sortedBy { it.pingMs ?: Long.MAX_VALUE }
      .take(SpeedTestManager.TOP_SERVERS_COUNT)

    if (candidates.isEmpty()) {
      _uiState.update {
        it.copy(speedTestStatusMessage = "Сначала обновите список (нужны рабочие зарубежные узлы sing-box)")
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
    _uiState.update { it.copy(selectedServer = server) }
    viewModelScope.launch {
      prefsRepository.saveSelectedServer(server)
    }
    TunnelStateHolder.addLog(
      "Выбран сервер: ${server.countryFlag} ${server.name} (${server.protocolBadge}, ${server.host}:${server.port})",
      LogLevel.INFO,
    )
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
    speedTestJob?.cancel()
    super.onCleared()
  }
}
