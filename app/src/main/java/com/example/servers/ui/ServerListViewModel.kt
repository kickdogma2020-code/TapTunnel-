package com.example.servers.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.model.LogLevel
import com.example.servers.data.ConfigParser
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

  private var activeHopGeneration: Long = 0L
  private var activeHopCountryCode: String? = null
  private val triedHopServerIds = mutableSetOf<String>()

  init {
    viewModelScope.launch {
      prefsRepository.prefsFlow.collect { prefs ->
        val manualParsed = parseManualLinks(prefs.manualLinks)
        _uiState.update { current ->
          val mergedServers = mergeManualServers(current.allCheckedServers, manualParsed)
          current.copy(
            customSubscriptionUrls = prefs.customUrls,
            manualLinks = prefs.manualLinks,
            openVpnEnabled = prefs.openVpnEnabled,
            allCheckedServers = mergedServers,
            selectedServer = current.selectedServer ?: prefs.selectedServer ?: manualParsed.firstOrNull(),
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

        val resolvedForeign = GeoIpResolver.resolveUnknownCountries(tcpAliveServers)
        val manualParsed = parseManualLinks(_uiState.value.manualLinks)
        val liveServers = mergeManualServers(resolvedForeign, manualParsed)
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
              "Найдено ${liveServers.size} серверов в $regionCount странах. Нажмите на страну для мгновенного подключения."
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
   * Stage 2: fast parallel batch HTTP `204` verification (10 nodes simultaneously per batch,
   * 3.5 s hard timeout per batch, up to 100 TCP-alive candidates). Stops immediately once
   * [stopAtVerifiedCount] (default `3`) working servers return HTTP `204`.
   *
   * When [countryCode] is non-null, verifies **only nodes from that country** first so selecting
   * Germany searches German servers immediately.
   */
  fun verifyTop15Servers(
    stopAtVerifiedCount: Int = TARGET_VERIFIED_COUNT,
    countryCode: String? = null,
    onFirstVerified: ((VpnServer) -> Unit)? = null,
    onNotFound: ((String) -> Unit)? = null,
  ) {
    if (verifyJob?.isActive == true) {
      if (countryCode == null && onFirstVerified == null) {
        cancelVerifyTop15()
        return
      } else {
        cancelVerifyTop15()
      }
    }
    if (speedTestJob?.isActive == true) {
      cancelSpeedTest()
    }

    val normalizedCountry = countryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }
    val allForeign = _uiState.value.visibleServers
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }

    val pool = (if (normalizedCountry != null) {
      allForeign.filter { it.countryCode.equals(normalizedCountry, ignoreCase = true) }
    } else {
      allForeign
    })
      .sortedWith(
        compareBy<VpnServer> { it.verifyState == ServerVerifyState.TIMEOUT }
          .thenBy { it.pingMs ?: Long.MAX_VALUE },
      )
      .take(SpeedTestManager.MAX_PARALLEL_CANDIDATES)

    if (pool.isEmpty()) {
      val msg = if (normalizedCountry != null) {
        "В регионе ${GeoIpResolver.countryNameRu(normalizedCountry)} нет доступных узлов"
      } else {
        "Сначала обновите список, чтобы найти живые по TCP серверы"
      }
      _uiState.update { it.copy(verifyStatusMessage = msg) }
      onNotFound?.invoke(msg)
      return
    }

    val targetCount = stopAtVerifiedCount.coerceAtLeast(1)
    val inPhrase = normalizedCountry?.let { GeoIpResolver.countryInPhraseRu(it) }

    verifyJob = viewModelScope.launch {
      speedTestManager.resetErrorLogBudget()
      val initialStatus = if (inPhrase != null) {
        "Подбор рабочего узла $inPhrase (0/${pool.size})…"
      } else {
        "Параллельный поиск рабочих узлов (0/${pool.size}, цель: $targetCount)…"
      }
      _uiState.update {
        it.copy(
          isVerifyingTop15 = true,
          verifyChecked = 0,
          verifyTotal = pool.size,
          verifyStatusMessage = initialStatus,
        )
      }

      TunnelStateHolder.addLog(
        "Параллельная проверка ${pool.size} узлов пачками по ${SpeedTestManager.PARALLEL_BATCH_SIZE} " +
          "(таймаут ${SpeedTestManager.BATCH_PROBE_TIMEOUT_MS} мс, цель: $targetCount" +
          (normalizedCountry?.let { ", страна: $it" }.orEmpty()) + ")",
        LogLevel.INFO,
      )

      var batchIndex = 0
      var verifiedCount = 0
      var checkedCount = 0

      try {
        val verifiedServers = healthChecker.findWorkingServersInBatches(
          servers = pool,
          batchSize = SpeedTestManager.PARALLEL_BATCH_SIZE,
          maxCandidates = SpeedTestManager.MAX_PARALLEL_CANDIDATES,
          targetWorkingCount = targetCount,
          batchTimeoutMs = SpeedTestManager.BATCH_PROBE_TIMEOUT_MS,
          countryCode = normalizedCountry,
          batchProbe = { batch, remainingTarget, timeoutMs, onFound ->
            batchIndex++
            speedTestManager.probeBatchHttp204(
              batch = batch,
              targetWorkingCount = remainingTarget,
              timeoutMs = timeoutMs,
              logErrors = batchIndex == 1,
              onServerVerified = onFound,
            )
          },
          onBatchStart = { checkedSoFar, batch, totalCandidates, foundSoFar ->
            checkedCount = (checkedSoFar + batch.size).coerceAtMost(totalCandidates)
            val batchIds = batch.map { it.id }.toSet()
            val statusText = if (inPhrase != null) {
              "Подбор рабочего узла $inPhrase ($checkedSoFar/$totalCandidates, найдено: $foundSoFar)…"
            } else {
              "Параллельная проверка пачкой (${checkedSoFar + 1}–$checkedCount из $totalCandidates, найдено: $foundSoFar/$targetCount)…"
            }
            viewModelScope.launch {
              _uiState.update { state ->
                state.copy(
                  verifyStatusMessage = statusText,
                  allCheckedServers = state.allCheckedServers.map { s ->
                    if (s.id in batchIds && s.verifyState != ServerVerifyState.VERIFIED) {
                      s.copy(verifyState = ServerVerifyState.CHECKING)
                    } else {
                      s
                    }
                  },
                )
              }
            }
          },
          onServerResult = { updatedServer, latencyMs ->
            val passed = latencyMs != null
            if (passed) verifiedCount++
            viewModelScope.launch {
              _uiState.update { state ->
                val updatedList = state.allCheckedServers.map { s ->
                  if (s.id == updatedServer.id) {
                    if (s.verifyState == ServerVerifyState.VERIFIED && !passed) s else updatedServer
                  } else {
                    s
                  }
                }
                val newChecked = (state.verifyChecked + 1).coerceAtMost(state.verifyTotal)
                val statusText = if (passed) {
                  if (inPhrase != null) {
                    "Найден рабочий узел $inPhrase: ${updatedServer.verifiedPingMs} мс!"
                  } else {
                    "Найдено рабочих: $verifiedCount/$targetCount (проверено $newChecked/${state.verifyTotal})"
                  }
                } else {
                  state.verifyStatusMessage
                }
                val currentSel = state.selectedServer
                val matchedSel = currentSel?.let { sel -> updatedList.firstOrNull { it.id == sel.id } ?: sel }
                val shouldPromote = passed && (
                  (normalizedCountry != null && updatedServer.countryCode.equals(normalizedCountry, true)) ||
                    state.isAutoFastestSelected ||
                    matchedSel == null ||
                    matchedSel.verifyState != ServerVerifyState.VERIFIED ||
                    matchedSel.isRuRelay
                  )
                state.copy(
                  allCheckedServers = updatedList,
                  selectedServer = if (shouldPromote) updatedServer else matchedSel,
                  verifyChecked = newChecked,
                  verifyStatusMessage = statusText,
                )
              }
            }
            if (passed) {
              TunnelStateHolder.addLog(
                "✓ Рабочий узел ${GeoIpResolver.countryNameRu(updatedServer.countryCode)} (${updatedServer.name}): $latencyMs мс",
                LogLevel.INFO,
              )
            }
          },
          onFirstWorking = { firstServer ->
            viewModelScope.launch {
              prefsRepository.saveSelectedServer(firstServer)
              onFirstVerified?.invoke(firstServer)
            }
          },
        )

        val finalFound = verifiedServers.size
        val summary = when {
          finalFound > 0 && inPhrase != null ->
            "Готово! Найдено $finalFound рабочих узлов $inPhrase (лучший: ${verifiedServers.first().verifiedPingMs} мс)."
          finalFound > 0 ->
            "Готово! Найдено $finalFound рабочих серверов (подняты наверх списка)."
          inPhrase != null ->
            "Не найдено рабочих узлов $inPhrase. Выберите другую страну или обновите списки."
          else ->
            "Не найдено рабочих серверов среди $checkedCount проверенных узлов. Обновите списки."
        }

        _uiState.update { state ->
          state.copy(
            isVerifyingTop15 = false,
            verifyChecked = state.verifyTotal,
            verifyStatusMessage = summary,
          )
        }
        TunnelStateHolder.addLog(summary, if (finalFound > 0) LogLevel.INFO else LogLevel.WARN)
        if (finalFound == 0) {
          onNotFound?.invoke(summary)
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
            verifyStatusMessage = "Поиск остановлен (найдено рабочих: $verifiedCount)",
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
    val best = group.servers.firstOrNull {
      it.verifyState != ServerVerifyState.TIMEOUT && SingBoxConfigBuilder.isConfigSupported(it)
    } ?: group.bestServer
    selectServer(best)
    return best
  }

  fun selectAutoFastestRegion(): VpnServer? {
    val best = _uiState.value.visibleServers
      .firstOrNull { it.verifyState != ServerVerifyState.TIMEOUT && SingBoxConfigBuilder.isConfigSupported(it) }
      ?: _uiState.value.bestForeignServer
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

  /**
   * Picks the next node in the current country (or next fastest node overall in
   * «Самый быстрый регион» mode), excluding `TIMEOUT` nodes when alternatives exist.
   */
  fun selectNextServer(): VpnServer? {
    val state = _uiState.value
    val visible = state.visibleServers.filter {
      SingBoxConfigBuilder.isConfigSupported(it) &&
        !it.isRuRelay &&
        !it.countryCode.equals("RU", ignoreCase = true)
    }
    if (visible.isEmpty()) return null

    val current = state.selectedServer
    val pool: List<VpnServer> = if (!state.isAutoFastestSelected && current != null) {
      val country = current.countryCode.trim().uppercase()
      val sameCountry = visible.filter { it.countryCode.equals(country, ignoreCase = true) }
      val nonTimeoutCountry = sameCountry.filter { it.verifyState != ServerVerifyState.TIMEOUT }
      val candidatePool = if (nonTimeoutCountry.size > 1) nonTimeoutCountry else sameCountry
      if (candidatePool.size > 1) {
        candidatePool
      } else {
        visible.filter { it.verifyState != ServerVerifyState.TIMEOUT }.ifEmpty { visible }
      }
    } else {
      visible.filter { it.verifyState != ServerVerifyState.TIMEOUT }.ifEmpty { visible }
    }

    val currentIdx = pool.indexOfFirst { it.id == current?.id }
    val nextServer = if (currentIdx >= 0) pool[(currentIdx + 1) % pool.size] else pool.first()

    _uiState.update { it.copy(selectedServer = nextServer) }
    viewModelScope.launch {
      prefsRepository.saveSelectedServer(nextServer)
    }
    TunnelStateHolder.addLog(
      "Быстрая смена узла → ${nextServer.countryFlag} ${GeoIpResolver.countryNameRu(nextServer.countryCode)}: ${nextServer.name} (${nextServer.verifiedPingMs ?: nextServer.pingMs ?: "—"} мс)",
      LogLevel.INFO,
    )
    return nextServer
  }

  fun beginAutoHopSession(server: VpnServer, preferredCountryCode: String? = null): Long {
    val gen = TunnelStateHolder.nextGeneration()
    activeHopGeneration = gen
    activeHopCountryCode = preferredCountryCode
      ?.trim()
      ?.uppercase()
      ?.takeIf { it.isNotBlank() && it != "UN" }
    triedHopServerIds.clear()
    triedHopServerIds.add(server.id)
    return gen
  }

  fun cancelAutoHop() {
    activeHopGeneration = 0L
    activeHopCountryCode = null
    triedHopServerIds.clear()
  }

  fun markServerVerified(serverId: String, pingMs: Long) {
    if (serverId.isBlank()) return
    var promoted: VpnServer? = null
    _uiState.update { state ->
      val updatedList = state.allCheckedServers.map { s ->
        if (s.id == serverId) {
          val verified = s.copy(
            isAvailable = true,
            verifyState = ServerVerifyState.VERIFIED,
            verifiedPingMs = pingMs,
          )
          promoted = verified
          verified
        } else {
          s
        }
      }
      val updatedSelected = when {
        promoted != null -> promoted
        state.selectedServer?.id == serverId -> state.selectedServer.copy(
          isAvailable = true,
          verifyState = ServerVerifyState.VERIFIED,
          verifiedPingMs = pingMs,
        )
        else -> state.selectedServer
      }
      state.copy(
        allCheckedServers = updatedList,
        selectedServer = updatedSelected,
      )
    }
    promoted?.let { srv ->
      viewModelScope.launch {
        prefsRepository.saveSelectedServer(srv)
      }
    }
  }

  fun handleAutoHopTimeout(failedServerId: String, generation: Long): VpnServer? {
    if (generation == 0L || generation != activeHopGeneration) return null
    triedHopServerIds.add(failedServerId)

    var nextCandidate: VpnServer? = null
    _uiState.update { state ->
      val markedList = state.allCheckedServers.map { s ->
        if (s.id == failedServerId && s.verifyState != ServerVerifyState.VERIFIED) {
          s.copy(verifyState = ServerVerifyState.TIMEOUT)
        } else {
          s
        }
      }
      val picked = pickNextAutoHopCandidate(
        servers = markedList,
        preferredCountryCode = activeHopCountryCode,
        excludedIds = triedHopServerIds,
      )
      nextCandidate = picked
      val updatedSelected = when {
        picked != null -> picked
        state.selectedServer?.id == failedServerId ->
          markedList.firstOrNull { it.id == failedServerId } ?: state.selectedServer
        else -> state.selectedServer
      }
      state.copy(
        allCheckedServers = markedList,
        selectedServer = updatedSelected,
      )
    }

    val chosen = nextCandidate
    if (chosen != null) {
      triedHopServerIds.add(chosen.id)
      viewModelScope.launch {
        prefsRepository.saveSelectedServer(chosen)
      }
    } else {
      cancelAutoHop()
    }
    return chosen
  }

  companion object {
    const val TARGET_VERIFIED_COUNT = SpeedTestManager.TARGET_WORKING_SERVERS
    const val MANUAL_SOURCE_LABEL = "Вручную"
    const val MAX_AUTO_HOP_ATTEMPTS = 8

    fun pickNextAutoHopCandidate(
      servers: List<VpnServer>,
      preferredCountryCode: String?,
      excludedIds: Set<String>,
    ): VpnServer? {
      val cleanPool = servers.filter { server ->
        server.id !in excludedIds &&
          !server.isRuRelay &&
          !server.countryCode.equals("RU", ignoreCase = true) &&
          server.verifyState != ServerVerifyState.TIMEOUT &&
          SingBoxConfigBuilder.isConfigSupported(server)
      }
      if (cleanPool.isEmpty()) return null

      val comparator = compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
        .thenByDescending { it.isReality }
        .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE }

      val country = preferredCountryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }
      if (country != null) {
        val sameCountry = cleanPool
          .filter { it.countryCode.equals(country, ignoreCase = true) }
          .sortedWith(comparator)
          .firstOrNull()
        if (sameCountry != null) return sameCountry
      }

      return cleanPool.sortedWith(comparator).firstOrNull()
    }
  }

  fun addCustomSubscriptionUrl(rawUrl: String): String? {
    val cleaned = rawUrl.trim()
    if (looksLikeServerLink(cleaned)) {
      return addManualServerLink(cleaned)
    }
    if (!cleaned.startsWith("https://") && !cleaned.startsWith("http://")) {
      return "URL должен начинаться с https:// или http:// (или вставьте vless:// / hy2://)"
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

  fun addManualServerLink(rawInput: String): String? {
    val cleanedLines = rawInput
      .lineSequence()
      .map { it.trim() }
      .filter { it.isNotBlank() }
      .toList()
    if (cleanedLines.isEmpty()) {
      return "Вставьте ссылку vless://, hy2://, trojan://, vmess://, ss:// или wg://"
    }
    val parsed = ConfigParser.parseSubscription(
      rawContent = cleanedLines.joinToString("\n"),
      sourceLabel = MANUAL_SOURCE_LABEL,
    ).map { it.copy(isAvailable = true) }

    if (parsed.isEmpty()) {
      return "Не удалось распознать ключ (проверьте формат ссылки и параметры)"
    }

    val updatedLinks = (_uiState.value.manualLinks + parsed.map { it.rawConfig }).distinct()
    val merged = mergeManualServers(_uiState.value.allCheckedServers, parseManualLinks(updatedLinks))
    val chosen = merged.firstOrNull { srv -> parsed.any { it.id == srv.id } } ?: parsed.first()

    _uiState.update {
      it.copy(
        manualLinks = updatedLinks,
        allCheckedServers = merged,
        selectedServer = chosen,
        isAutoFastestSelected = false,
      )
    }
    viewModelScope.launch {
      prefsRepository.saveManualLinks(updatedLinks)
      prefsRepository.saveSelectedServer(chosen)
    }
    TunnelStateHolder.addLog(
      "Добавлен ключ вручную (${parsed.size}): ${chosen.countryFlag} ${chosen.name} (${chosen.protocolBadge})",
      LogLevel.INFO,
    )
    return null
  }

  fun removeManualServerLink(rawLink: String) {
    val updatedLinks = _uiState.value.manualLinks.filterNot { it == rawLink }
    val manualParsed = parseManualLinks(updatedLinks)
    _uiState.update { state ->
      val withoutRemoved = state.allCheckedServers.filterNot {
        it.sourceLabel == MANUAL_SOURCE_LABEL && it.rawConfig == rawLink
      }
      val merged = mergeManualServers(withoutRemoved, manualParsed)
      val updatedSelected = if (state.selectedServer?.rawConfig == rawLink) {
        merged.firstOrNull()
      } else {
        state.selectedServer
      }
      state.copy(
        manualLinks = updatedLinks,
        allCheckedServers = merged,
        selectedServer = updatedSelected,
      )
    }
    viewModelScope.launch {
      prefsRepository.saveManualLinks(updatedLinks)
    }
  }

  private fun parseManualLinks(links: List<String>): List<VpnServer> {
    if (links.isEmpty()) return emptyList()
    return ConfigParser.parseSubscription(
      rawContent = links.joinToString("\n"),
      sourceLabel = MANUAL_SOURCE_LABEL,
    ).map { it.copy(isAvailable = true) }
  }

  private fun mergeManualServers(
    base: List<VpnServer>,
    manualServers: List<VpnServer>,
  ): List<VpnServer> {
    if (manualServers.isEmpty()) return base
    val existingByEndpoint = base.associateBy { it.endpointKey }
    val combined = base.toMutableList()
    for (manual in manualServers) {
      val existing = existingByEndpoint[manual.endpointKey]
      if (existing == null) {
        combined.add(0, manual)
      }
    }
    return combined
  }

  private fun looksLikeServerLink(text: String): Boolean {
    val lower = text.trim().lowercase()
    return lower.startsWith("vless://") ||
      lower.startsWith("vmess://") ||
      lower.startsWith("trojan://") ||
      lower.startsWith("ss://") ||
      lower.startsWith("hy2://") ||
      lower.startsWith("hysteria2://") ||
      lower.startsWith("wg://") ||
      lower.startsWith("wireguard://")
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
