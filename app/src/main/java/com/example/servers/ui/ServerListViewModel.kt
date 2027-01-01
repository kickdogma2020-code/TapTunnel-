package com.example.servers.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.TunnelSettingsRepository
import com.example.model.LogLevel
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.CachedFeedEntry
import com.example.servers.data.ConfigParser
import com.example.servers.data.FastNodeProber
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.NodeCooldownStore
import com.example.servers.data.ServerHealthChecker
import com.example.servers.data.ServerRepository
import com.example.servers.data.SpeedTestManager
import com.example.servers.data.SubscriptionPreferencesRepository
import com.example.servers.model.CountryCheckStatus
import com.example.servers.model.CountryWinnerCacheEntry
import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ProtocolFilter
import com.example.servers.model.RefreshIntervalOption
import com.example.servers.model.RegionGroup
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.SourceAnalyticsEntry
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.vpn.ConnectionController
import com.example.vpn.TunnelStateHolder
import com.example.widget.TapTunnelTileService
import com.example.widget.TapTunnelWidgetProvider
import com.example.widget.WidgetStateStore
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
  private val tunnelSettingsRepository = TunnelSettingsRepository(application)
  private val fastNodeProber = FastNodeProber(application)

  private val _uiState = MutableStateFlow(ServerListUiState())
  val uiState: StateFlow<ServerListUiState> = _uiState.asStateFlow()

  private var refreshJob: Job? = null
  private var verifyJob: Job? = null
  private var speedTestJob: Job? = null
  private var countryCheckJob: Job? = null

  private var hasHydratedFromPrefs = false
  private var activeHopGeneration: Long = 0L
  private var activeHopCountryCode: String? = null
  private val triedHopServerIds = mutableSetOf<String>()
  private var manualExcludedHopIds: Set<String> = emptySet()
  private var cachedDiscoveredUrls: List<String> = emptyList()
  private var lastDiscoveryUpdatedMillis: Long? = null
  private var feedCacheMap: Map<String, CachedFeedEntry> = emptyMap()
  private var sourceAnalyticsMap: Map<String, SourceAnalyticsEntry> = emptyMap()

  val sessionFailedServerIds: MutableSet<String>
    get() = TunnelStateHolder.sessionFailedServerIds

  init {
    NodeCooldownStore.init(application)
    viewModelScope.launch {
      prefsRepository.prefsFlow.collect { prefs ->
        cachedDiscoveredUrls = prefs.discoveredUrls
        lastDiscoveryUpdatedMillis = prefs.discoveryLastUpdatedMillis
        feedCacheMap = prefs.feedCacheMap
        sourceAnalyticsMap = mergeDefaultSourceAnalytics(
          stored = prefs.sourceAnalyticsMap,
          enabledOptionalIds = prefs.enabledOptionalFeedIds,
        )
        val refreshOption = RefreshIntervalOption.fromHours(prefs.refreshIntervalHours)
        val manualParsed = parseManualLinks(prefs.manualLinks)
        if (!hasHydratedFromPrefs) {
          hasHydratedFromPrefs = true
          val hydratedList = buildHydratedCache(
            verifiedServers = prefs.verifiedServers,
            cachedServers = prefs.cachedServers,
            lastWorkingServer = prefs.lastWorkingServer,
            selectedServer = prefs.selectedServer,
            manualParsed = manualParsed,
          )
          val preferredCountry = AutoHopSelector.normalizeCountryCode(prefs.selectedCountryCode)
            ?: AutoHopSelector.normalizeCountryCode(prefs.selectedServer?.countryCode)
          val restoredSelected = when {
            prefs.isAutoFastestSelected -> {
              prefs.lastWorkingServer?.takeIf { !it.isRuRelay }
                ?: prefs.verifiedServers.firstOrNull { !it.isRuRelay }
                ?: prefs.selectedServer
                ?: hydratedList.firstOrNull()
            }
            preferredCountry != null -> {
              listOfNotNull(prefs.lastWorkingServer, prefs.selectedServer)
                .firstOrNull { it.countryCode.equals(preferredCountry, ignoreCase = true) && !it.isRuRelay }
                ?: hydratedList.firstOrNull { it.countryCode.equals(preferredCountry, ignoreCase = true) }
                ?: prefs.selectedServer
            }
            else -> prefs.selectedServer ?: prefs.lastWorkingServer ?: hydratedList.firstOrNull()
          }
          val statusHint = if (hydratedList.isNotEmpty()) {
            val verifiedCount = hydratedList.count { it.verifyState == ServerVerifyState.VERIFIED }
            if (verifiedCount > 0) {
              "Восстановлено $verifiedCount проверенных и ${hydratedList.size} кэшированных узлов."
            } else {
              "Восстановлено ${hydratedList.size} кэшированных узлов. Готово к подключению."
            }
          } else {
            _uiState.value.fetchStatusMessage
          }

          _uiState.update { current ->
            current.copy(
              customSubscriptionUrls = prefs.customUrls,
              manualLinks = prefs.manualLinks,
              openVpnEnabled = prefs.openVpnEnabled,
              isAutoFastestSelected = prefs.isAutoFastestSelected,
              selectedCountryCode = if (prefs.isAutoFastestSelected) null else preferredCountry,
              allCheckedServers = if (current.allCheckedServers.isEmpty()) hydratedList else mergeManualServers(current.allCheckedServers, manualParsed),
              selectedServer = current.selectedServer ?: restoredSelected,
              lastUpdatedMillis = current.lastUpdatedMillis ?: prefs.lastUpdatedMillis,
              fetchStatusMessage = if (current.allCheckedServers.isEmpty()) statusHint else current.fetchStatusMessage,
              refreshInterval = refreshOption,
              sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap),
              cachedCountryWinners = prefs.countryWinnersMap,
              enabledOptionalFeedIds = prefs.enabledOptionalFeedIds,
            )
          }
          val currentState = _uiState.value
          syncTunnelCandidatePool(currentState)
          syncWidgetWithCurrentSelection(currentState)
          if (shouldAutoRefresh(hydratedList.size, prefs.lastUpdatedMillis, intervalHours = refreshOption.hours) && refreshJob?.isActive != true) {
            refreshAndCheckServers()
          }
        } else {
          _uiState.update { current ->
            val mergedServers = mergeManualServers(current.allCheckedServers, manualParsed)
            current.copy(
              customSubscriptionUrls = prefs.customUrls,
              manualLinks = prefs.manualLinks,
              openVpnEnabled = prefs.openVpnEnabled,
              allCheckedServers = mergedServers,
              selectedServer = current.selectedServer ?: prefs.selectedServer ?: manualParsed.firstOrNull(),
              refreshInterval = refreshOption,
              sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap),
              cachedCountryWinners = if (current.cachedCountryWinners.isEmpty()) prefs.countryWinnersMap else current.cachedCountryWinners,
              enabledOptionalFeedIds = prefs.enabledOptionalFeedIds,
            )
          }
          syncTunnelCandidatePool(_uiState.value)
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
    TunnelStateHolder.clearSessionFailedServers()
    triedHopServerIds.clear()
    manualExcludedHopIds = emptySet()

    val customUrls = _uiState.value.customSubscriptionUrls
    val includeOpenVpn = _uiState.value.openVpnEnabled
    val enabledOptionalIds = _uiState.value.enabledOptionalFeedIds

    refreshJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isFetching = true,
          errorMessage = null,
          verifyStatusMessage = "",
          speedTestStatusMessage = "",
          fetchStatusMessage = "Загрузка источников raw.githubusercontent.com (резерв: jsDelivr)…",
          healthProgress = HealthCheckProgress(0, 0, 0, isRunning = false),
        )
      }

      try {
        speedTestManager.resetErrorLogBudget()
        val discoveredUrls = if (ServerRepository.shouldRunGitHubDiscovery(lastDiscoveryUpdatedMillis)) {
          val found = runCatching { repository.discoverFreshFeedUrls() }.getOrDefault(emptyList())
          val effective = if (found.isNotEmpty()) found else cachedDiscoveredUrls
          cachedDiscoveredUrls = effective
          val now = System.currentTimeMillis()
          lastDiscoveryUpdatedMillis = now
          viewModelScope.launch {
            prefsRepository.saveDiscoveredUrls(effective, now)
          }
          if (found.isNotEmpty()) {
            TunnelStateHolder.addLog(
              "GitHub API автопоиск: найдено ${found.size} свежих подписок из топика vpn-keys",
              LogLevel.INFO,
            )
          }
          effective
        } else {
          cachedDiscoveredUrls
        }

        val result = repository.fetchAllServers(
          customUrls = customUrls,
          discoveredUrls = discoveredUrls,
          includeOpenVpn = includeOpenVpn,
          enabledOptionalFeedIds = enabledOptionalIds,
        )

        result.errors.forEach { err ->
          TunnelStateHolder.addLog("Источник не загружен: $err", LogLevel.WARN)
        }

        val nowMillis = System.currentTimeMillis()
        val nextAnalytics = ServerRepository.updateSourceAnalytics(
          previous = sourceAnalyticsMap,
          outcomes = result.feedOutcomes,
          nowMillis = nowMillis,
        )
        sourceAnalyticsMap = mergeDefaultSourceAnalytics(nextAnalytics, enabledOptionalIds)
        _uiState.update { it.copy(sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap)) }
        viewModelScope.launch {
          prefsRepository.saveSourceAnalytics(sourceAnalyticsMap)
        }

        val mergedCacheMap = ServerRepository.mergePerSourceCache(
          previous = feedCacheMap,
          outcomes = result.feedOutcomes,
          nowMillis = nowMillis,
        )
        feedCacheMap = mergedCacheMap
        viewModelScope.launch {
          prefsRepository.saveFeedCacheMap(mergedCacheMap)
        }

        val retainedFromFailedFeeds = result.feedOutcomes
          .filter { it.servers.isEmpty() }
          .flatMap { outcome -> mergedCacheMap[outcome.feedId]?.servers.orEmpty() }
        val retainedCount = retainedFromFailedFeeds.size
        val candidatesToCheck = if (retainedFromFailedFeeds.isNotEmpty()) {
          ConfigParser.deduplicateServers(result.servers + retainedFromFailedFeeds)
        } else {
          result.servers
        }

        if (candidatesToCheck.isEmpty()) {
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
        val cacheNote = if (retainedCount > 0) " • кэш сбойных источников: +$retainedCount" else ""
        val xhttpNote = if (result.deferredXhttpCount > 0) {
          " • отложено XHTTP до sing-box-lx: ${result.deferredXhttpCount}"
        } else {
          ""
        }
        _uiState.update {
          it.copy(
            isFetching = false,
            totalParsedCount = result.totalParsedBeforeFilter,
            succeededSources = result.succeededSources,
            totalSources = result.totalSources,
            fetchStatusMessage = "TCP-фильтр: проверка ${candidatesToCheck.size} узлов$ruNote$cacheNote$xhttpNote • источники ${result.succeededSources}/${result.totalSources}",
            healthProgress = HealthCheckProgress(0, candidatesToCheck.size, 0, isRunning = true),
          )
        }

        TunnelStateHolder.addLog(
          "Подписки: ${result.succeededSources}/${result.totalSources} источников, спарсено ${result.totalParsedBeforeFilter} (отсеяно РФ: ${result.filteredRuCount}), отобрано ${candidatesToCheck.size}$cacheNote$xhttpNote",
          LogLevel.INFO,
        )

        val tcpAliveServers = healthChecker.checkServers(
          servers = candidatesToCheck,
          onStageMessage = { stageText ->
            _uiState.update { state -> state.copy(fetchStatusMessage = stageText) }
          },
        ) { progress, _ ->
          _uiState.update { state ->
            state.copy(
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
        val previousVerifiedById = _uiState.value.allCheckedServers
          .filter { it.verifyState == ServerVerifyState.VERIFIED }
          .associateBy { it.id }
        val mergedWithVerified = mergeManualServers(resolvedForeign, manualParsed).map { srv ->
          val prevVerified = previousVerifiedById[srv.id]
          if (prevVerified != null) {
            srv.copy(
              verifyState = ServerVerifyState.VERIFIED,
              verifiedPingMs = prevVerified.verifiedPingMs,
              downloadMbps = prevVerified.downloadMbps ?: srv.downloadMbps,
              resolvedExitIp = prevVerified.resolvedExitIp ?: srv.resolvedExitIp,
              resolvedCountryCode = prevVerified.resolvedCountryCode ?: srv.resolvedCountryCode,
            )
          } else {
            srv
          }
        }
        val extraPersistedVerified = previousVerifiedById.values.filter { pv ->
          mergedWithVerified.none { it.id == pv.id }
        }
        val liveServers = extraPersistedVerified + mergedWithVerified
        val regionCount = liveServers.map { GeoIpResolver.sanitizeCountryCode(it.effectiveCountryCode) }.distinct().size

        _uiState.update { state ->
          val currentSelectedId = state.selectedServer?.id
          val chosenCountry = AutoHopSelector.normalizeCountryCode(state.selectedServer?.countryCode)
          val matchingSelected = liveServers.firstOrNull { it.id == currentSelectedId }
          val sameCountryFallback = if (!state.isAutoFastestSelected && chosenCountry != null) {
            liveServers.firstOrNull {
              it.countryCode.equals(chosenCountry, ignoreCase = true) &&
                !it.isRuRelay &&
                SingBoxConfigBuilder.isConfigSupported(it)
            }
          } else {
            null
          }
          val fallbackForeign = liveServers.firstOrNull {
            !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) &&
              SingBoxConfigBuilder.isConfigSupported(it)
          }
          val updatedSelected = when {
            state.isAutoFastestSelected -> fallbackForeign ?: matchingSelected ?: state.selectedServer
            matchingSelected != null && !matchingSelected.isRuRelay -> matchingSelected
            sameCountryFallback != null -> sameCountryFallback
            chosenCountry != null -> state.selectedServer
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

        val currentSnapshot = _uiState.value
        syncTunnelCandidatePool(currentSnapshot)
        syncWidgetWithCurrentSelection(currentSnapshot)
        persistServerCache(currentSnapshot.allCheckedServers)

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
   * 4 s hard timeout per batch, up to 40 TCP-alive candidates). Stops immediately once
   * [stopAtVerifiedCount] (default `5` distinct countries in global mode) working servers return HTTP `204`.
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
        val latest = _uiState.value
        syncTunnelCandidatePool(latest)
        persistServerCache(latest.allCheckedServers)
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

  /**
   * Probes up to 8 best candidate nodes per country using headless sing-box batches (no `tun0`),
   * running a short mini speed test after `HTTP 204`. Stops a country as soon as its first fast
   * (`>= 80 КБ/с`) node is found and saves winners with timestamp + network type for instant reuse
   * by «Самый быстрый регион».
   */
  fun checkCountries(cancelIfRunning: Boolean = true) {
    if (countryCheckJob?.isActive == true) {
      if (cancelIfRunning) {
        cancelCountryCheck()
      }
      return
    }
    val snapshotGroups = _uiState.value.primaryRegionGroups
    if (snapshotGroups.isEmpty()) return

    countryCheckJob = viewModelScope.launch {
      // Cancel any active connection search/probe before launching country checks so they never fight over attemptId/CommandServer
      ConnectionController.cancelActiveSearchIfNotConnected(getApplication())

      val settings = tunnelSettingsRepository.getCurrentSettings()
      val networkType = FastNodeProber.currentNetworkType(getApplication())
      val initialMap = snapshotGroups.associate {
        GeoIpResolver.sanitizeCountryCode(it.countryCode) to CountryCheckStatus.CHECKING
      }
      _uiState.update {
        it.copy(
          isCheckingCountries = true,
          countryCheckChecked = 0,
          countryCheckTotal = snapshotGroups.size,
          countryCheckStates = initialMap,
        )
      }
      TunnelStateHolder.addLog(
        "Проверка доступности стран: ${snapshotGroups.size} регионов (до ${FastNodeProber.DEFAULT_PER_COUNTRY_LIMIT} узлов на страну, мини-тест скорости, сеть $networkType, без tun0)…",
        LogLevel.INFO,
      )

      var aliveCount = 0
      var deadCount = 0
      val nextWinnersMap = LinkedHashMap<String, CountryWinnerCacheEntry>()
      val outcomeBuffer = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()

      try {
        fastNodeProber.probeCountryRepresentatives(
          countryGroups = snapshotGroups,
          dnsServer = settings.dnsServer,
          debugLogging = settings.debugLoggingEnabled,
          keepLegacyRealityFingerprint = settings.keepLegacyRealityFingerprint,
          realityRecordFragment = settings.realityRecordFragment,
          perCountryLimit = FastNodeProber.DEFAULT_PER_COUNTRY_LIMIT,
          batchSize = 18,
          probeTimeoutMs = 3_200L,
          geoTimeoutMs = 2_400L,
          isCancelled = { countryCheckJob?.isCancelled == true },
          onNodeOutcome = { srv, succeeded ->
            val label = srv.sourceLabel.trim()
            if (label.isNotEmpty()) {
              outcomeBuffer.compute(label) { _, prev ->
                val (ok, fail) = prev ?: (0 to 0)
                if (succeeded) (ok + 1) to fail else ok to (fail + 1)
              }
            }
          },
        ) { countryCode, winner, latencyMs, geo, speedKbps ->
          val sanitizedRequested = GeoIpResolver.sanitizeCountryCode(countryCode)
          val sanitizedGeo = geo.countryCode?.let { GeoIpResolver.sanitizeCountryCode(it) }
            ?.takeIf { it != "UN" }

          if (winner != null && latencyMs != null) {
            val realCountry = sanitizedGeo ?: sanitizedRequested
            val reassigned = sanitizedGeo != null && sanitizedGeo != sanitizedRequested
            if (reassigned) {
              TunnelStateHolder.addLog(
                "GeoIP: узел ${winner.name} перенесён из $sanitizedRequested → $realCountry (${latencyMs} мс • ${FastNodeProber.formatSpeedSuffix(speedKbps)})",
                LogLevel.INFO,
              )
            }
            aliveCount++
            val updatedWinner = winner.copy(
              isAvailable = true,
              verifyState = ServerVerifyState.VERIFIED,
              verifiedPingMs = latencyMs,
              downloadKbps = speedKbps ?: winner.downloadKbps,
              downloadMbps = speedKbps?.let { it * 8.0 / 1000.0 } ?: winner.downloadMbps,
              resolvedExitIp = geo.exitIp ?: winner.resolvedExitIp,
              resolvedCountryCode = sanitizedGeo ?: winner.resolvedCountryCode,
            )
            val cacheEntry = CountryWinnerCacheEntry(
              countryCode = realCountry,
              server = updatedWinner,
              latencyMs = latencyMs,
              speedKbps = speedKbps,
              exitIp = geo.exitIp ?: winner.resolvedExitIp,
              resolvedCountryCode = sanitizedGeo ?: winner.resolvedCountryCode,
              checkedAtMillis = System.currentTimeMillis(),
              networkType = networkType,
            )
            nextWinnersMap[realCountry] = cacheEntry
            _uiState.update { state ->
              val updatedServers = state.allCheckedServers.map { srv ->
                if (srv.id == winner.id) updatedWinner else srv
              }
              val nextStates = state.countryCheckStates.toMutableMap()
              nextStates[realCountry] = CountryCheckStatus.ALIVE
              if (reassigned && nextStates[sanitizedRequested] != CountryCheckStatus.ALIVE) {
                nextStates[sanitizedRequested] = CountryCheckStatus.DEAD
              }
              val mergedWinners = state.cachedCountryWinners.toMutableMap().apply {
                put(realCountry, cacheEntry)
              }
              state.copy(
                allCheckedServers = updatedServers,
                countryCheckStates = nextStates,
                cachedCountryWinners = mergedWinners,
                countryCheckChecked = (state.countryCheckChecked + 1).coerceAtMost(state.countryCheckTotal),
              )
            }
          } else {
            deadCount++
            _uiState.update { state ->
              val nextStates = state.countryCheckStates.toMutableMap()
              if (nextStates[sanitizedRequested] != CountryCheckStatus.ALIVE) {
                nextStates[sanitizedRequested] = CountryCheckStatus.DEAD
              }
              state.copy(
                countryCheckStates = nextStates,
                countryCheckChecked = (state.countryCheckChecked + 1).coerceAtMost(state.countryCheckTotal),
              )
            }
          }
        }

        val latest = _uiState.value
        syncTunnelCandidatePool(latest)
        persistServerCache(latest.allCheckedServers)
        if (nextWinnersMap.isNotEmpty()) {
          val persistedWinners = LinkedHashMap<String, CountryWinnerCacheEntry>(nextWinnersMap)
          prefsRepository.saveCountryWinners(persistedWinners)
          _uiState.update { it.copy(cachedCountryWinners = persistedWinners) }
        }
        TunnelStateHolder.addLog(
          "Проверка стран завершена: $aliveCount живых, $deadCount недоступных (сохранено победителей: ${nextWinnersMap.size}, сеть $networkType)",
          if (aliveCount > 0) LogLevel.INFO else LogLevel.WARN,
        )
      } catch (_: CancellationException) {
        TunnelStateHolder.addLog("Проверка стран остановлена", LogLevel.INFO)
      } finally {
        if (outcomeBuffer.isNotEmpty()) {
          val updatedAnalytics = sourceAnalyticsMap.toMutableMap()
          for ((label, counts) in outcomeBuffer) {
            val (okDelta, failDelta) = counts
            val matchedKey = updatedAnalytics.entries.firstOrNull { (_, entry) ->
              entry.label.equals(label, ignoreCase = true)
            }?.key ?: (ServerRepository.defaultFeeds + ServerRepository.optionalFeeds).firstOrNull { feed ->
              feed.label.equals(label, ignoreCase = true)
            }?.id ?: continue
            val existing = updatedAnalytics[matchedKey] ?: SourceAnalyticsEntry(feedId = matchedKey, label = label)
            updatedAnalytics[matchedKey] = existing.copy(
              verifySuccessCount = existing.verifySuccessCount + okDelta,
              verifyFailureCount = existing.verifyFailureCount + failDelta,
            )
          }
          sourceAnalyticsMap = mergeDefaultSourceAnalytics(updatedAnalytics, _uiState.value.enabledOptionalFeedIds)
          _uiState.update { it.copy(sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap)) }
          prefsRepository.saveSourceAnalytics(sourceAnalyticsMap)
        }
        if (nextWinnersMap.isNotEmpty()) {
          prefsRepository.saveCountryWinners(nextWinnersMap.toMap())
        }
        _uiState.update { state ->
          val cleaned = state.countryCheckStates.mapValues { (_, st) ->
            if (st == CountryCheckStatus.CHECKING) CountryCheckStatus.UNCHECKED else st
          }
          state.copy(
            isCheckingCountries = false,
            countryCheckStates = cleaned,
          )
        }
      }
    }
  }

  fun cancelCountryCheck() {
    countryCheckJob?.cancel()
    countryCheckJob = null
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
    manualExcludedHopIds = emptySet()
    val lockedCountry = AutoHopSelector.normalizeCountryCode(server.countryCode)
      ?: server.countryCode.trim().uppercase().takeIf { it.isNotBlank() }
    _uiState.update {
      it.copy(
        selectedServer = server,
        isAutoFastestSelected = false,
        selectedCountryCode = lockedCountry,
      )
    }
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    viewModelScope.launch {
      prefsRepository.saveRegionSelection(
        isAutoFastest = false,
        countryCode = lockedCountry.orEmpty(),
        selectedServer = server,
      )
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

  fun selectManualKeysRegion(): VpnServer? {
    manualExcludedHopIds = emptySet()
    val manualServers = _uiState.value.allCheckedServers.filter { it.sourceLabel == MANUAL_SOURCE_LABEL && SingBoxConfigBuilder.isConfigSupported(it) }
    val best = manualServers.firstOrNull { it.verifyState == ServerVerifyState.VERIFIED }
      ?: manualServers.firstOrNull()
      ?: return null
    selectServer(best)
    return best
  }

  fun selectAutoFastestRegion(): VpnServer? {
    manualExcludedHopIds = emptySet()
    val failedKeys = TunnelStateHolder.getSessionFailedKeys()
    val best = AutoHopSelector.pickNextCandidate(
      servers = _uiState.value.visibleServers,
      strictCountryCode = null,
      excludedIds = failedKeys,
      isAutoFastest = true,
    ) ?: _uiState.value.visibleServers
      .firstOrNull {
        AutoHopSelector.isAutoFastestPreferredProtocol(it) &&
          SingBoxConfigBuilder.isConfigSupported(it)
      }
      ?: _uiState.value.bestForeignServer
    _uiState.update {
      it.copy(
        selectedServer = best,
        isAutoFastestSelected = true,
        selectedCountryCode = null,
      )
    }
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    viewModelScope.launch {
      prefsRepository.saveRegionSelection(
        isAutoFastest = true,
        countryCode = "",
        selectedServer = best,
      )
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
   * Cancels any active Auto-Hop cycle and advances strictly to `currentIndex + 1` inside the
   * selected country (up to 15 nodes; in «Самый быстрый регион» — up to 25 Reality/Hysteria2 nodes),
   * strictly skipping any node whose `id` or `host:port` is in [sessionFailedServerIds].
   */
  fun selectNextServer(): VpnServer? {
    // Immediately invalidate any in-flight Auto-Hop generation before choosing next index
    activeHopGeneration = 0L
    TunnelStateHolder.nextGeneration()

    val state = _uiState.value
    val step = AutoHopSelector.pickNextStepInSelectedRegion(
      visibleServers = state.visibleServers,
      currentServer = state.selectedServer,
      selectedCountryCode = state.selectedCountryCode,
      isAutoFastest = state.isAutoFastestSelected,
      maxCountryNodes = MAX_AUTO_HOP_ATTEMPTS,
      sessionFailedIds = TunnelStateHolder.getSessionFailedKeys(),
      maxAutoFastestNodes = AUTO_FASTEST_MAX_HOP_ATTEMPTS,
    ) ?: return null

    val nextServer = step.server
    manualExcludedHopIds = if (step.nextIndex == 0) {
      emptySet()
    } else {
      manualExcludedHopIds + step.skippedIds
    }

    val preservedCountry = if (state.isAutoFastestSelected) {
      null
    } else {
      AutoHopSelector.normalizeCountryCode(state.selectedCountryCode)
        ?: AutoHopSelector.normalizeCountryCode(nextServer.countryCode)
        ?: nextServer.countryCode.trim().uppercase().takeIf { it.isNotBlank() }
    }

    _uiState.update {
      it.copy(
        selectedServer = nextServer,
        selectedCountryCode = preservedCountry,
      )
    }
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    viewModelScope.launch {
      prefsRepository.saveRegionSelection(
        isAutoFastest = snapshot.isAutoFastestSelected,
        countryCode = preservedCountry.orEmpty(),
        selectedServer = nextServer,
      )
    }
    TunnelStateHolder.addLog(
      "Быстрая смена узла → ${nextServer.countryFlag} ${GeoIpResolver.countryNameRu(nextServer.countryCode)} #${step.nextIndex + 1}: ${nextServer.name} (${nextServer.verifiedPingMs ?: nextServer.pingMs ?: "—"} мс)",
      LogLevel.INFO,
    )
    return nextServer
  }

  fun getManualExcludedHopIds(): List<String> = manualExcludedHopIds.toList()

  fun beginAutoHopSession(
    server: VpnServer,
    preferredCountryCode: String? = null,
    preserveManualExclusions: Boolean = false,
  ): Long {
    val gen = TunnelStateHolder.nextGeneration()
    activeHopGeneration = gen
    activeHopCountryCode = AutoHopSelector.normalizeCountryCode(preferredCountryCode)
    if (!preserveManualExclusions) {
      manualExcludedHopIds = emptySet()
    }
    triedHopServerIds.clear()
    triedHopServerIds.addAll(TunnelStateHolder.getSessionFailedKeys())
    triedHopServerIds.addAll(manualExcludedHopIds)
    triedHopServerIds.add(server.id)
    if (server.endpointKey.isNotBlank()) {
      triedHopServerIds.add(server.endpointKey)
    }
    val state = _uiState.value
    syncTunnelCandidatePool(state, preferredCountryOverride = activeHopCountryCode)
    TunnelStateHolder.setActiveServerDisplay(server)
    return gen
  }

  fun cancelAutoHop() {
    activeHopGeneration = 0L
    activeHopCountryCode = null
    triedHopServerIds.clear()
    manualExcludedHopIds = emptySet()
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
      val lockedCountry = if (state.isAutoFastestSelected) null else {
        AutoHopSelector.normalizeCountryCode(state.selectedCountryCode)
          ?: AutoHopSelector.normalizeCountryCode(state.selectedServer?.countryCode)
      }
      val canPromoteSelection = promoted != null && (
        state.isAutoFastestSelected ||
          lockedCountry == null ||
          promoted.countryCode.equals(lockedCountry, ignoreCase = true) ||
          state.selectedServer?.id == promoted.id
        )
      val updatedSelected = when {
        canPromoteSelection -> promoted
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
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    promoted?.let { srv ->
      viewModelScope.launch {
        prefsRepository.saveLastWorkingServer(srv)
        persistServerCache(snapshot.allCheckedServers)
        val nextAnalytics = prefsRepository.incrementSourceOutcome(srv.sourceLabel, success = true)
        sourceAnalyticsMap = mergeDefaultSourceAnalytics(nextAnalytics, _uiState.value.enabledOptionalFeedIds)
        _uiState.update { it.copy(sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap)) }
      }
    }
  }

  fun markServerTimeout(serverId: String) {
    if (serverId.isBlank()) return
    TunnelStateHolder.recordSessionFailedServerId(serverId)
    var failedSourceLabel = ""
    _uiState.update { state ->
      val matchedServer = state.allCheckedServers.firstOrNull { it.id == serverId }
      failedSourceLabel = matchedServer?.sourceLabel.orEmpty()
      val matchedEndpoint = matchedServer?.endpointKey
      if (!matchedEndpoint.isNullOrBlank()) {
        sessionFailedServerIds.add(matchedEndpoint)
      }
      val markedList = state.allCheckedServers.map { s ->
        if (s.id == serverId && s.verifyState != ServerVerifyState.VERIFIED) {
          s.copy(verifyState = ServerVerifyState.TIMEOUT)
        } else {
          s
        }
      }
      val updatedSelected = if (state.selectedServer?.id == serverId &&
        state.selectedServer.verifyState != ServerVerifyState.VERIFIED
      ) {
        state.selectedServer.copy(verifyState = ServerVerifyState.TIMEOUT)
      } else {
        state.selectedServer
      }
      state.copy(
        allCheckedServers = markedList,
        selectedServer = updatedSelected,
      )
    }
    syncTunnelCandidatePool(_uiState.value)
    if (failedSourceLabel.isNotBlank()) {
      viewModelScope.launch {
        val nextAnalytics = prefsRepository.incrementSourceOutcome(failedSourceLabel, success = false)
        sourceAnalyticsMap = mergeDefaultSourceAnalytics(nextAnalytics, _uiState.value.enabledOptionalFeedIds)
        _uiState.update { it.copy(sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap)) }
      }
    }
  }

  fun getFreshCachedWinners(strictCountryCode: String? = null): List<VpnServer> {
    val currentNetwork = FastNodeProber.currentNetworkType(getApplication())
    val now = System.currentTimeMillis()
    val normalizedStrict = AutoHopSelector.normalizeCountryCode(strictCountryCode)
    return _uiState.value.cachedCountryWinners.values
      .filter { entry ->
        SubscriptionPreferencesRepository.isCountryWinnerFresh(entry, currentNetwork, now)
      }
      .filter { entry ->
        normalizedStrict == null ||
          entry.countryCode.equals(normalizedStrict, ignoreCase = true) ||
          entry.resolvedCountryCode.equals(normalizedStrict, ignoreCase = true)
      }
      .sortedWith(
        compareBy<CountryWinnerCacheEntry> { entry ->
          val kbps = entry.speedKbps ?: entry.server.effectiveSpeedKbps
          kbps != null && kbps < VpnServer.MIN_FAST_SPEED_KBPS
        }
          .thenBy { it.latencyMs }
          .thenByDescending { it.speedKbps ?: -1L },
      )
      .map { entry ->
        entry.server.copy(
          isAvailable = true,
          verifyState = ServerVerifyState.VERIFIED,
          verifiedPingMs = entry.latencyMs,
          downloadKbps = entry.speedKbps ?: entry.server.downloadKbps,
          downloadMbps = entry.speedKbps?.let { it * 8.0 / 1000.0 } ?: entry.server.downloadMbps,
          resolvedExitIp = entry.exitIp ?: entry.server.resolvedExitIp,
          resolvedCountryCode = entry.resolvedCountryCode ?: entry.server.resolvedCountryCode,
        )
      }
  }

  fun setRefreshInterval(option: RefreshIntervalOption) {
    _uiState.update { it.copy(refreshInterval = option) }
    viewModelScope.launch {
      prefsRepository.saveRefreshIntervalHours(option.hours)
    }
    TunnelStateHolder.addLog(
      "Интервал автообновления списков: ${option.label}",
      LogLevel.INFO,
    )
  }

  fun setOptionalFeedEnabled(feedId: String, enabled: Boolean) {
    val currentIds = _uiState.value.enabledOptionalFeedIds
    val nextIds = if (enabled) currentIds + feedId else currentIds - feedId
    sourceAnalyticsMap = mergeDefaultSourceAnalytics(sourceAnalyticsMap, nextIds)
    _uiState.update {
      it.copy(
        enabledOptionalFeedIds = nextIds,
        sourceAnalytics = orderedSourceAnalytics(sourceAnalyticsMap),
      )
    }
    viewModelScope.launch {
      prefsRepository.saveEnabledOptionalFeedIds(nextIds)
    }
    val feedLabel = ServerRepository.optionalFeeds.firstOrNull { it.id == feedId }?.label ?: feedId
    TunnelStateHolder.addLog(
      "Доп. источник «$feedLabel»: ${if (enabled) "включён (будет загружен при обновлении)" else "выключен"}",
      LogLevel.INFO,
    )
  }

  private fun mergeDefaultSourceAnalytics(
    stored: Map<String, SourceAnalyticsEntry>,
    enabledOptionalIds: Set<String> = emptySet(),
  ): Map<String, SourceAnalyticsEntry> {
    val merged = LinkedHashMap<String, SourceAnalyticsEntry>()
    val activeFeeds = ServerRepository.defaultFeeds +
      ServerRepository.optionalFeeds.filter { it.id in enabledOptionalIds }
    for (feed in activeFeeds) {
      val existing = stored[feed.id]
      merged[feed.id] = if (existing != null) {
        existing.copy(
          categoryTag = existing.categoryTag.ifBlank { feed.category.tag },
        )
      } else {
        SourceAnalyticsEntry(
          feedId = feed.id,
          label = feed.label,
          categoryTag = feed.category.tag,
        )
      }
    }
    for ((key, value) in stored) {
      if (key !in merged) {
        merged[key] = value
      }
    }
    return merged
  }

  private fun orderedSourceAnalytics(
    map: Map<String, SourceAnalyticsEntry>,
  ): List<SourceAnalyticsEntry> = map.values.toList()

  fun handleAutoHopSwitched(server: VpnServer) {
    _uiState.update { state ->
      val existing = state.allCheckedServers.any { it.id == server.id }
      val nextList = if (existing) state.allCheckedServers else listOf(server) + state.allCheckedServers
      state.copy(
        allCheckedServers = nextList,
        selectedServer = server,
      )
    }
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
  }

  fun handleAutoHopTimeout(failedServerId: String, generation: Long): VpnServer? {
    if (generation == 0L || generation != activeHopGeneration) return null
    triedHopServerIds.add(failedServerId)
    TunnelStateHolder.recordSessionFailedServerId(failedServerId)

    var nextCandidate: VpnServer? = null
    _uiState.update { state ->
      val failedSrv = state.allCheckedServers.firstOrNull { it.id == failedServerId }
      TunnelStateHolder.recordSessionFailedServer(failedSrv)
      val markedList = state.allCheckedServers.map { s ->
        if (s.id == failedServerId && s.verifyState != ServerVerifyState.VERIFIED) {
          s.copy(verifyState = ServerVerifyState.TIMEOUT)
        } else {
          s
        }
      }
      val strictCountry = if (state.isAutoFastestSelected) {
        null
      } else {
        activeHopCountryCode
          ?: AutoHopSelector.normalizeCountryCode(state.selectedCountryCode)
          ?: AutoHopSelector.normalizeCountryCode(state.selectedServer?.countryCode)
      }
      val picked = AutoHopSelector.pickNextCandidate(
        servers = markedList,
        strictCountryCode = strictCountry,
        excludedIds = triedHopServerIds + TunnelStateHolder.getSessionFailedKeys(),
        isAutoFastest = state.isAutoFastestSelected,
      )
      nextCandidate = picked
      // Never overwrite the user's chosen country with another country if no nodes work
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
    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    if (chosen != null) {
      triedHopServerIds.add(chosen.id)
      if (chosen.endpointKey.isNotBlank()) {
        triedHopServerIds.add(chosen.endpointKey)
      }
      viewModelScope.launch {
        prefsRepository.saveSelectedServer(chosen)
      }
    } else {
      cancelAutoHop()
    }
    return chosen
  }

  private fun syncTunnelCandidatePool(
    state: ServerListUiState,
    preferredCountryOverride: String? = null,
  ) {
    val strictCountry = if (state.isAutoFastestSelected) {
      null
    } else {
      preferredCountryOverride
        ?: AutoHopSelector.normalizeCountryCode(state.selectedCountryCode)
        ?: AutoHopSelector.normalizeCountryCode(state.selectedServer?.countryCode)
    }
    TunnelStateHolder.setCandidatePool(
      servers = state.allCheckedServers,
      strictCountryCode = strictCountry,
      isAutoFastest = state.isAutoFastestSelected,
    )
  }

  private fun syncWidgetWithCurrentSelection(state: ServerListUiState) {
    val sel = state.selectedServer
    val flag = when {
      sel != null -> sel.effectiveCountryFlag
      state.isAutoFastestSelected -> "⚡"
      else -> "🌐"
    }
    val label = when {
      sel != null -> GeoIpResolver.countryNameRu(sel.effectiveCountryCode)
      state.isAutoFastestSelected -> "Самый быстрый"
      else -> "TapTunnel"
    }
    TunnelStateHolder.setActiveRegionDisplay(flag, label)
    val tunnel = TunnelStateHolder.state.value
    val snapshot = WidgetStateStore.fromTunnelState(
      connectionState = tunnel.connectionState,
      isVerified = tunnel.isChannelVerified,
      autoHopAttempt = tunnel.autoHopAttempt,
      autoHopMaxAttempts = tunnel.autoHopMaxAttempts,
      flag = tunnel.resolvedCountryFlag ?: flag,
      countryLabel = tunnel.resolvedCountryCode?.let { GeoIpResolver.countryNameRu(it) } ?: label,
      exitIp = tunnel.exitIp,
      phaseLabel = tunnel.phaseLabel,
      resolvedCountryCode = tunnel.resolvedCountryCode,
    )
    val app = getApplication<Application>()
    WidgetStateStore.save(app, snapshot)
    TapTunnelWidgetProvider.updateAllWidgets(app)
    TapTunnelTileService.requestTileRefresh(app)
  }

  fun clearFeedCache() {
    feedCacheMap = emptyMap()
    TunnelStateHolder.clearSessionFailedServers()
    viewModelScope.launch {
      prefsRepository.clearFeedCache()
      val manualParsed = parseManualLinks(_uiState.value.manualLinks)
      _uiState.update { state ->
        state.copy(
          allCheckedServers = manualParsed,
          selectedServer = manualParsed.firstOrNull(),
          lastUpdatedMillis = null,
          fetchStatusMessage = "Кэш подписок очищен (ручные/импортированные ключи сохранены: ${manualParsed.size})",
        )
      }
      val snapshot = _uiState.value
      syncTunnelCandidatePool(snapshot)
      syncWidgetWithCurrentSelection(snapshot)
      TunnelStateHolder.addLog("Кэш подписок сброшен вручную", LogLevel.INFO)
    }
  }

  private fun persistServerCache(servers: List<VpnServer>) {
    val verified = servers.filter { it.verifyState == ServerVerifyState.VERIFIED }
    viewModelScope.launch {
      prefsRepository.saveServerCache(verifiedServers = verified, cachedServers = servers)
    }
  }

  private fun buildHydratedCache(
    verifiedServers: List<VpnServer>,
    cachedServers: List<VpnServer>,
    lastWorkingServer: VpnServer?,
    selectedServer: VpnServer?,
    manualParsed: List<VpnServer>,
  ): List<VpnServer> {
    val combined = LinkedHashMap<String, VpnServer>()
    manualParsed.forEach { combined[it.id] = it }
    lastWorkingServer?.let { combined.putIfAbsent(it.id, it) }
    verifiedServers.forEach { combined.putIfAbsent(it.id, it) }
    selectedServer?.let { combined.putIfAbsent(it.id, it) }
    cachedServers.forEach { combined.putIfAbsent(it.id, it) }
    return combined.values.toList()
  }

  companion object {
    const val TARGET_VERIFIED_COUNT = SpeedTestManager.TARGET_WORKING_SERVERS
    const val MANUAL_SOURCE_LABEL = "Вручную"
    const val MAX_AUTO_HOP_ATTEMPTS = AutoHopSelector.MAX_COUNTRY_HOP_NODES
    const val AUTO_FASTEST_MAX_HOP_ATTEMPTS = AutoHopSelector.MAX_AUTO_FASTEST_HOP_ATTEMPTS
    const val AUTO_REFRESH_MAX_AGE_MS = 6L * 60L * 60L * 1000L
    const val MAX_IMPORTED_MANUAL_LINKS = 300

    fun shouldAutoRefresh(
      serverCount: Int,
      lastUpdatedMillis: Long?,
      nowMillis: Long = System.currentTimeMillis(),
      intervalHours: Int = 6,
    ): Boolean {
      if (serverCount <= 0) return true
      if (intervalHours <= 0) return false
      if (lastUpdatedMillis == null || lastUpdatedMillis <= 0L) return true
      val maxAgeMs = intervalHours.toLong() * 60L * 60L * 1000L
      return (nowMillis - lastUpdatedMillis) >= maxAgeMs
    }

    fun pickNextAutoHopCandidate(
      servers: List<VpnServer>,
      preferredCountryCode: String?,
      excludedIds: Set<String>,
      isAutoFastest: Boolean = AutoHopSelector.normalizeCountryCode(preferredCountryCode) == null,
    ): VpnServer? = AutoHopSelector.pickNextCandidate(
      servers = servers,
      strictCountryCode = preferredCountryCode,
      excludedIds = excludedIds,
      isAutoFastest = isAutoFastest,
    )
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

  fun importServersFromFile(rawContent: String): String {
    val parsed = ConfigParser.parseSubscription(
      rawContent = rawContent,
      sourceLabel = MANUAL_SOURCE_LABEL,
    ).map { it.copy(isAvailable = true) }

    if (parsed.isEmpty()) {
      return "В файле не найдено поддерживаемых ссылок (vless://, hy2://, trojan://, ss://)"
    }

    parsed.forEach { srv ->
      sessionFailedServerIds.remove(srv.id)
      if (srv.endpointKey.isNotBlank()) {
        sessionFailedServerIds.remove(srv.endpointKey)
      }
    }

    val importedLinks = parsed.map { it.rawConfig }
    val updatedLinks = (importedLinks + _uiState.value.manualLinks)
      .distinct()
      .take(MAX_IMPORTED_MANUAL_LINKS)

    val merged = ConfigParser.prioritizeAndFilterByCountry(
      mergeManualServers(_uiState.value.allCheckedServers, parsed),
      hideWsTlsWhenCountryHasReality = true,
    )

    val currentSelected = _uiState.value.selectedServer
    val preferred = currentSelected
      ?: parsed.firstOrNull { AutoHopSelector.isAutoFastestPreferredProtocol(it) }
      ?: parsed.first()

    _uiState.update { state ->
      state.copy(
        manualLinks = updatedLinks,
        allCheckedServers = merged,
        selectedServer = state.selectedServer ?: preferred,
        lastUpdatedMillis = System.currentTimeMillis(),
        fetchStatusMessage = "Импортировано ${parsed.size} серверов из файла (.txt)",
      )
    }

    val snapshot = _uiState.value
    syncTunnelCandidatePool(snapshot)
    syncWidgetWithCurrentSelection(snapshot)
    persistServerCache(snapshot.allCheckedServers)
    viewModelScope.launch {
      prefsRepository.saveManualLinks(updatedLinks)
    }
    TunnelStateHolder.addLog(
      "Импортировано из .txt файла: ${parsed.size} узлов",
      LogLevel.INFO,
    )
    return "Импортировано ${parsed.size} серверов из файла"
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
    val existingByKey = base.associateBy { it.uniqueConnectionKey }
    val combined = base.toMutableList()
    for (manual in manualServers) {
      val existing = existingByKey[manual.uniqueConnectionKey]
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
    countryCheckJob?.cancel()
    super.onCleared()
  }
}
