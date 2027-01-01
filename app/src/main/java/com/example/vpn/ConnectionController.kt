package com.example.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.model.TunnelSettings
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.FastNodeProber
import com.example.servers.data.FastProbeOutcome
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.NodeCooldownStore
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.widget.TapTunnelTileService
import com.example.widget.TapTunnelWidgetProvider
import com.example.widget.WidgetStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single serialized connection controller for TapTunnel.
 *
 * Guarantees:
 * - Only one active `start` / `stop` / `reconnect` / `nextNode` / `selectRegion` transition runs at a time via [transitionMutex].
 * - Prior search/connect jobs are cancelled and `attemptId` is monotonically incremented before each new attempt.
 * - Any stale callback, timeout, or HTTP 204 result with an outdated `attemptId` is ignored.
 * - `FastNodeProber` always runs BEFORE opening `VpnService` / `tun0`, avoiding slow sequential TUN restarts.
 */
object ConnectionController {
  private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val transitionMutex = Mutex()
  @Volatile private var activeJob: Job? = null

  /**
   * Cancels any active probe/connect attempt, marks a new `attemptId`, waits for old TUN resources
   * to close if needed, runs [FastNodeProber] in parallel batches of 25 BEFORE opening `tun0`,
   * then launches [TapTunnelVpnService] directly on the winning node.
   */
  fun connectWithFastProbe(
    context: Context,
    candidates: List<VpnServer>,
    settings: TunnelSettings,
    bypassRuTraffic: Boolean,
    strictCountryCode: String?,
    isAutoFastest: Boolean,
    excludedServerIds: List<String> = emptyList(),
    onVpnConsentRequired: (server: VpnServer, attemptId: Long, strictCountry: String?, isAutoFastest: Boolean, excludedIds: List<String>, consentIntent: Intent) -> Unit,
    onWinnerSelected: (VpnServer, Long) -> Unit = { _, _ -> },
    onNodeFailed: (VpnServer) -> Unit = {},
    onNoAliveNodes: (String) -> Unit = {},
  ) {
    val appCtx = context.applicationContext
    NodeCooldownStore.init(appCtx)

    val previousJob = activeJob
    val attemptId = TunnelStateHolder.nextAttemptId()
    if (previousJob?.isActive == true) {
      TunnelStateHolder.addLog(
        "Предыдущий подбор/подключение отменён по новому attemptId #$attemptId",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = attemptId,
        category = TunnelStateHolder.CATEGORY_CANCELLED,
      )
      previousJob.cancel()
    }

    val normalizedStrict = if (isAutoFastest) {
      null
    } else {
      AutoHopSelector.normalizeCountryCode(strictCountryCode)
    }
    val regionLabel = when {
      isAutoFastest -> "⚡ Самый быстрый регион"
      normalizedStrict != null -> GeoIpResolver.countryNameRu(normalizedStrict)
      else -> "Выбранный узел"
    }

    val orderedCandidates = prepareCandidates(
      rawCandidates = candidates,
      strictCountryCode = normalizedStrict,
      isAutoFastest = isAutoFastest,
      excludedIds = excludedServerIds.toSet() + TunnelStateHolder.getSessionFailedKeys(),
    )

    activeJob = controllerScope.launch {
      transitionMutex.withLock {
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@withLock

        // Ensure previous CommandServer + TUN fd are completely released before probing/restarting
        TapTunnelVpnService.awaitCleanupIfActive(appCtx)
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@withLock

        if (orderedCandidates.isEmpty()) {
          val msg = if (normalizedStrict != null) {
            AutoHopSelector.noWorkingNodesInCountryMessage(normalizedStrict)
          } else {
            "Не найдено поддерживаемых узлов для подключения"
          }
          TunnelStateHolder.setError(msg, attemptId = attemptId)
          syncWidgetAndTile(appCtx)
          onNoAliveNodes(msg)
          return@withLock
        }

        val targetRegionLabel = if (isAutoFastest) "Все страны" else regionLabel
        TunnelStateHolder.setSearching(
          regionCode = regionLabel,
          checked = 0,
          total = orderedCandidates.size,
          attemptId = attemptId,
          targetCountryCode = normalizedStrict,
          targetRegionName = targetRegionLabel,
        )
        syncWidgetAndTile(appCtx)

        val prober = FastNodeProber(appCtx)
        val outcome = try {
          prober.findFirstAliveNode(
            candidates = orderedCandidates,
            attemptId = attemptId,
            dnsServer = settings.dnsServer,
            debugLogging = settings.debugLoggingEnabled,
            batchSize = FastNodeProber.DEFAULT_BATCH_SIZE,
            probeTimeoutMs = FastNodeProber.DEFAULT_PROBE_TIMEOUT_MS,
            geoTimeoutMs = FastNodeProber.DEFAULT_GEO_TIMEOUT_MS,
            onProgress = { checked, total ->
              TunnelStateHolder.setSearching(
                regionCode = regionLabel,
                checked = checked,
                total = total,
                attemptId = attemptId,
                targetCountryCode = normalizedStrict,
                targetRegionName = targetRegionLabel,
              )
              syncWidgetAndTile(appCtx)
            },
            onNodeFailed = { failedServer, _ ->
              TunnelStateHolder.recordSessionFailedServer(failedServer)
              onNodeFailed(failedServer)
            },
          )
        } catch (_: CancellationException) {
          return@withLock
        }

        if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@withLock

        when (outcome) {
          is FastProbeOutcome.Cancelled -> return@withLock
          is FastProbeOutcome.Found -> {
            val winner = outcome.winner.server
            val exitGeo = outcome.winner.exitGeo
            TunnelStateHolder.setActiveServerDisplay(winner)
            if (!exitGeo.exitIp.isNullOrBlank() || !exitGeo.countryCode.isNullOrBlank()) {
              TunnelStateHolder.updateExitGeo(
                exitIp = exitGeo.exitIp,
                countryCode = exitGeo.countryCode,
                attemptId = attemptId,
              )
            }
            onWinnerSelected(winner, outcome.winner.latencyMs)

            launchWinnerServiceLocked(
              appCtx = appCtx,
              server = winner,
              settings = settings,
              bypassRuTraffic = bypassRuTraffic,
              attemptId = attemptId,
              attemptIndex = outcome.winner.checkedCount,
              totalCandidates = outcome.winner.totalCount,
              strictCountryCode = normalizedStrict,
              isAutoFastest = isAutoFastest,
              excludedIds = excludedServerIds,
              exitIp = exitGeo.exitIp,
              exitCountryCode = exitGeo.countryCode,
              onVpnConsentRequired = onVpnConsentRequired,
            )
          }
          is FastProbeOutcome.NoAliveNodes -> {
            val baseMsg = if (normalizedStrict != null) {
              AutoHopSelector.noWorkingNodesInCountryMessage(normalizedStrict)
            } else {
              "Живой узел не найден (проверено ${outcome.checkedCount}/${outcome.totalCount})"
            }
            val fullMsg = if (!outcome.lastError.isNullOrBlank()) {
              "$baseMsg • ${outcome.lastError.take(120)}"
            } else {
              baseMsg
            }
            TunnelStateHolder.addLog(
              fullMsg,
              LogLevel.ERROR,
              source = LogSource.APP,
              attemptId = attemptId,
              category = outcome.lastError?.let { TunnelStateHolder.categorizeCoreError(it) },
            )
            TunnelStateHolder.setError(fullMsg, attemptId = attemptId)
            syncWidgetAndTile(appCtx)
            onNoAliveNodes(fullMsg)
          }
        }
      }
    }
  }

  /**
   * Connects directly to a specific user-chosen server (e.g. after VPN consent approval or manual switch)
   * without restarting the batch prober, still serialized under [transitionMutex] and `attemptId`.
   */
  fun connectServerDirect(
    context: Context,
    server: VpnServer,
    settings: TunnelSettings,
    bypassRuTraffic: Boolean,
    strictCountryCode: String?,
    isAutoFastest: Boolean,
    excludedServerIds: List<String> = emptyList(),
    attemptIdOverride: Long = 0L,
    attemptIndex: Int = 1,
    totalCandidates: Int = TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
    exitIp: String? = null,
    exitCountryCode: String? = null,
    onVpnConsentRequired: (server: VpnServer, attemptId: Long, strictCountry: String?, isAutoFastest: Boolean, excludedIds: List<String>, consentIntent: Intent) -> Unit,
  ) {
    val appCtx = context.applicationContext
    NodeCooldownStore.init(appCtx)

    val previousJob = activeJob
    val attemptId = if (attemptIdOverride > 0L) attemptIdOverride else TunnelStateHolder.nextAttemptId()
    if (previousJob?.isActive == true && attemptIdOverride <= 0L) {
      TunnelStateHolder.addLog(
        "Отмена предыдущей операции по новому attemptId #$attemptId",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = attemptId,
        category = TunnelStateHolder.CATEGORY_CANCELLED,
      )
      previousJob.cancel()
    }

    activeJob = controllerScope.launch {
      transitionMutex.withLock {
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@withLock
        TapTunnelVpnService.awaitCleanupIfActive(appCtx)
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@withLock

        TunnelStateHolder.setActiveServerDisplay(server)
        launchWinnerServiceLocked(
          appCtx = appCtx,
          server = server,
          settings = settings,
          bypassRuTraffic = bypassRuTraffic,
          attemptId = attemptId,
          attemptIndex = attemptIndex,
          totalCandidates = totalCandidates,
          strictCountryCode = strictCountryCode,
          isAutoFastest = isAutoFastest,
          excludedIds = excludedServerIds,
          exitIp = exitIp ?: server.resolvedExitIp,
          exitCountryCode = exitCountryCode ?: server.resolvedCountryCode,
          onVpnConsentRequired = onVpnConsentRequired,
        )
      }
    }
  }

  /**
   * Serialized disconnect that cancels any in-flight search/connect job and bumps `attemptId`
   * so late callbacks can never revive a stopped session.
   */
  fun disconnect(context: Context, errorMessage: String? = null) {
    val appCtx = context.applicationContext
    val prev = activeJob
    val cancelAttemptId = TunnelStateHolder.nextAttemptId()
    if (prev?.isActive == true) {
      TunnelStateHolder.addLog(
        "Остановка активного подбора (attemptId #$cancelAttemptId)",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = cancelAttemptId,
        category = TunnelStateHolder.CATEGORY_CANCELLED,
      )
      prev.cancel()
    }
    activeJob = controllerScope.launch {
      transitionMutex.withLock {
        TapTunnelVpnService.awaitCleanupIfActive(appCtx, errorMessage = errorMessage)
        if (!errorMessage.isNullOrBlank()) {
          TunnelStateHolder.setError(errorMessage)
        } else {
          TunnelStateHolder.setDisconnected()
        }
        syncWidgetAndTile(appCtx)
      }
    }
  }

  private fun launchWinnerServiceLocked(
    appCtx: Context,
    server: VpnServer,
    settings: TunnelSettings,
    bypassRuTraffic: Boolean,
    attemptId: Long,
    attemptIndex: Int,
    totalCandidates: Int,
    strictCountryCode: String?,
    isAutoFastest: Boolean,
    excludedIds: List<String>,
    exitIp: String?,
    exitCountryCode: String?,
    onVpnConsentRequired: (server: VpnServer, attemptId: Long, strictCountry: String?, isAutoFastest: Boolean, excludedIds: List<String>, consentIntent: Intent) -> Unit,
  ) {
    val mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT
    val configJson = SingBoxConfigBuilder.buildConfigJson(
      server = server,
      tunMtu = settings.mtu,
      mixedProxyPort = mixedPort,
      dnsServer = settings.dnsServer,
      bypassRuTraffic = bypassRuTraffic,
      tunStack = settings.tunStack,
      debugLogging = settings.debugLoggingEnabled,
    )
    if (configJson.isNullOrBlank()) {
      val msg = "Сервер ${server.name} (${server.protocol.displayName}) не поддерживается sing-box."
      TunnelStateHolder.setError(msg, attemptId = attemptId)
      syncWidgetAndTile(appCtx)
      return
    }

    val prepareIntent = VpnService.prepare(appCtx)
    if (prepareIntent != null) {
      TunnelStateHolder.addLog(
        "Запрос системного разрешения VPN для ${server.name}",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = attemptId,
      )
      onVpnConsentRequired(server, attemptId, strictCountryCode, isAutoFastest, excludedIds, prepareIntent)
      return
    }

    val resolvedCountryCode = GeoIpResolver.sanitizeCountryCode(
      exitCountryCode ?: strictCountryCode ?: server.effectiveCountryCode,
    ).takeIf { it != "UN" }
    val resolvedCountryName = resolvedCountryCode?.let { GeoIpResolver.countryNameRu(it) } ?: server.name
    val shownAttempt = attemptIndex.coerceAtLeast(1)
    val shownTotal = totalCandidates.coerceAtLeast(shownAttempt)

    TunnelStateHolder.setConnecting(
      regionCode = "${server.effectiveCountryFlag} ${server.name}".trim(),
      autoHopAttempt = shownAttempt,
      autoHopMaxAttempts = shownTotal,
      attemptId = attemptId,
      targetCountryCode = resolvedCountryCode,
      targetRegionName = resolvedCountryName,
    )
    syncWidgetAndTile(appCtx)

    val label = "${server.effectiveCountryFlag} ${server.name}".trim()
    val intent = TapTunnelVpnService.connectSingBoxIntent(
      context = appCtx,
      configJson = configJson,
      serverLabel = label,
      mixedProxyPort = mixedPort,
      serverId = server.id,
      hopAttempt = attemptIndex.coerceAtLeast(1),
      hopMaxAttempts = totalCandidates.coerceAtLeast(1),
      hopGeneration = attemptId,
      strictCountryCode = strictCountryCode,
      isAutoFastest = isAutoFastest,
      excludedServerIds = excludedIds,
      exitIp = exitIp,
      exitCountryCode = exitCountryCode,
    )
    ContextCompat.startForegroundService(appCtx, intent)
  }

  private fun prepareCandidates(
    rawCandidates: List<VpnServer>,
    strictCountryCode: String?,
    isAutoFastest: Boolean,
    excludedIds: Set<String>,
  ): List<VpnServer> {
    val cooldown = NodeCooldownStore.instance()
    val supported = rawCandidates
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { srv ->
        if (strictCountryCode != null) {
          srv.countryCode.equals(strictCountryCode, ignoreCase = true)
        } else {
          !srv.isRuRelay && !srv.countryCode.equals("RU", ignoreCase = true)
        }
      }
      .distinctBy { it.uniqueConnectionKey }

    val notExcluded = supported.filter { srv ->
      srv.id !in excludedIds &&
        srv.uniqueConnectionKey !in excludedIds &&
        srv.endpointKey !in excludedIds
    }

    // If all nodes in the strict region were excluded during session retries, allow retrying non-cooled nodes
    val pool = notExcluded.ifEmpty { supported }

    return pool.sortedWith(
      compareBy<VpnServer> { cooldown.sortPenalty(it.uniqueConnectionKey) }
        .thenBy { if (isAutoFastest && it.isConfirmedRuExit) 1 else 0 }
        .thenByDescending { it.verifyState == com.example.servers.model.ServerVerifyState.VERIFIED }
        .thenBy { if (isAutoFastest && !AutoHopSelector.isAutoFastestPreferredProtocol(it)) 1 else 0 }
        .thenBy { if (it.isSuspiciousLowPing) 1 else 0 }
        .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE },
    )
  }

  private fun syncWidgetAndTile(context: Context) {
    val state = TunnelStateHolder.state.value
    val snapshot = WidgetStateStore.fromTunnelState(
      connectionState = state.connectionState,
      isVerified = state.isChannelVerified,
      autoHopAttempt = state.autoHopAttempt,
      autoHopMaxAttempts = state.autoHopMaxAttempts,
      flag = state.resolvedCountryFlag ?: TunnelStateHolder.activeFlag,
      countryLabel = state.resolvedCountryCode?.let { GeoIpResolver.countryNameRu(it) }
        ?: TunnelStateHolder.activeCountryNameRu,
      exitIp = state.exitIp,
      phaseLabel = state.phaseLabel,
      resolvedCountryCode = state.resolvedCountryCode,
    )
    WidgetStateStore.save(context, snapshot)
    TapTunnelWidgetProvider.updateAllWidgets(context)
    TapTunnelTileService.requestTileRefresh(context)
  }
}
