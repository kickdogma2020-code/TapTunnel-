package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.data.TunnelSettingsRepository
import com.example.model.LogLevel
import com.example.model.TunnelSettings
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.SubscriptionPreferencesRepository
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.splittunnel.SplitTunnelRepository
import com.example.splittunnel.SplitTunnelSettings
import com.example.widget.TapTunnelTileService
import com.example.widget.TapTunnelWidgetProvider
import com.example.widget.WidgetStateStore
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OverrideOptions
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Android [VpnService] powered directly by `sing-box` 1.14 (`libbox`).
 * Owns Auto-Hop with strict country isolation (5 s `generate_204` timeout),
 * 60-second background Watchdog auto-healing (triggers Auto-Hop after 2 consecutive failures),
 * and immediate Home Widget + Quick Settings Tile synchronization.
 */
class TapTunnelVpnService : VpnService() {

  companion object {
    const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
    const val ACTION_CONNECT_SINGBOX = "com.example.vpn.ACTION_CONNECT_SINGBOX"
    const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
    const val ACTION_SWITCH_REGION = "com.example.vpn.ACTION_SWITCH_REGION"
    const val ACTION_TOGGLE_FROM_SYSTEM = "com.example.vpn.ACTION_TOGGLE_FROM_SYSTEM"

    const val EXTRA_REGION_CODE = "extra_region_code"
    const val EXTRA_SINGBOX_CONFIG = "extra_singbox_config"
    const val EXTRA_SERVER_LABEL = "extra_server_label"
    const val EXTRA_MIXED_PORT = "extra_mixed_port"
    const val EXTRA_SERVER_ID = "extra_server_id"
    const val EXTRA_HOP_ATTEMPT = "extra_hop_attempt"
    const val EXTRA_HOP_MAX = "extra_hop_max"
    const val EXTRA_HOP_GENERATION = "extra_hop_generation"
    const val EXTRA_STRICT_COUNTRY = "extra_strict_country"
    const val EXTRA_IS_AUTO_FASTEST = "extra_is_auto_fastest"
    const val EXTRA_EXCLUDED_SERVER_IDS = "extra_excluded_server_ids"
    const val EXTRA_ERROR_MESSAGE = "extra_error_message"

    const val AUTO_HOP_PROBE_TIMEOUT_MS = 5_000L
    const val WATCHDOG_INTERVAL_MS = 60_000L
    const val WATCHDOG_FAILURE_THRESHOLD = 2
    const val DEFAULT_MAX_AUTO_HOP_ATTEMPTS = AutoHopSelector.MAX_COUNTRY_HOP_NODES
    const val AUTO_FASTEST_MAX_HOP_ATTEMPTS = AutoHopSelector.MAX_AUTO_FASTEST_HOP_ATTEMPTS

    private const val NOTIFICATION_CHANNEL_ID = "taptunnel_vpn_channel"
    private const val NOTIFICATION_ID = 1042

    fun connectIntent(context: Context): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply { action = ACTION_CONNECT }

    fun toggleFromSystemIntent(context: Context): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply { action = ACTION_TOGGLE_FROM_SYSTEM }

    fun connectSingBoxIntent(
      context: Context,
      configJson: String,
      serverLabel: String,
      mixedProxyPort: Int = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
      serverId: String = "",
      hopAttempt: Int = 1,
      hopMaxAttempts: Int = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
      hopGeneration: Long = 0L,
      strictCountryCode: String? = null,
      isAutoFastest: Boolean = strictCountryCode.isNullOrBlank(),
      excludedServerIds: List<String> = emptyList(),
    ): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply {
        action = ACTION_CONNECT_SINGBOX
        putExtra(EXTRA_SINGBOX_CONFIG, configJson)
        putExtra(EXTRA_SERVER_LABEL, serverLabel)
        putExtra(EXTRA_MIXED_PORT, mixedProxyPort)
        putExtra(EXTRA_SERVER_ID, serverId)
        putExtra(EXTRA_HOP_ATTEMPT, hopAttempt)
        putExtra(EXTRA_HOP_MAX, hopMaxAttempts)
        putExtra(EXTRA_HOP_GENERATION, hopGeneration)
        putExtra(EXTRA_IS_AUTO_FASTEST, isAutoFastest)
        if (!strictCountryCode.isNullOrBlank()) {
          putExtra(EXTRA_STRICT_COUNTRY, strictCountryCode)
        }
        if (excludedServerIds.isNotEmpty()) {
          putStringArrayListExtra(EXTRA_EXCLUDED_SERVER_IDS, ArrayList(excludedServerIds))
        }
      }

    fun disconnectIntent(context: Context, errorMessage: String? = null): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply {
        action = ACTION_DISCONNECT
        if (!errorMessage.isNullOrBlank()) {
          putExtra(EXTRA_ERROR_MESSAGE, errorMessage)
        }
      }

    fun switchRegionIntent(context: Context, regionCode: String): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply {
        action = ACTION_SWITCH_REGION
        putExtra(EXTRA_REGION_CODE, regionCode)
      }

    internal fun shouldWatchdogTriggerAutoHop(consecutiveFailures: Int): Boolean =
      consecutiveFailures >= WATCHDOG_FAILURE_THRESHOLD
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private lateinit var settingsRepository: TunnelSettingsRepository
  private lateinit var splitTunnelRepository: SplitTunnelRepository
  private lateinit var subscriptionPrefsRepository: SubscriptionPreferencesRepository

  @Volatile private var commandServer: CommandServer? = null
  @Volatile private var singBoxAdapter: SingBoxPlatformAdapter? = null
  @Volatile private var tunInterface: ParcelFileDescriptor? = null
  @Volatile private var currentSettings: TunnelSettings = TunnelSettings()
  @Volatile private var currentSplitSettings: SplitTunnelSettings = SplitTunnelSettings()
  @Volatile private var singBoxActive: Boolean = false
  @Volatile private var lastSingBoxConfig: String? = null
  @Volatile private var lastSingBoxLabel: String = "sing-box"
  @Volatile private var lastMixedPort: Int = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT
  @Volatile private var lastServerId: String = ""
  @Volatile private var currentStrictCountryCode: String? = null
  @Volatile private var currentIsAutoFastest: Boolean = true
  private val triedHopServerIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
  private val isStopping = AtomicBoolean(false)

  private var connectJob: Job? = null
  private var probeJob: Job? = null
  private var statsPollingJob: Job? = null
  private var watchdogJob: Job? = null
  private var lastBytesSent: Long = 0L
  private var lastBytesReceived: Long = 0L
  private var baselineTxBytes: Long = 0L
  private var baselineRxBytes: Long = 0L

  override fun onCreate() {
    super.onCreate()
    settingsRepository = TunnelSettingsRepository(applicationContext)
    splitTunnelRepository = SplitTunnelRepository(applicationContext)
    subscriptionPrefsRepository = SubscriptionPreferencesRepository(applicationContext)
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_DISCONNECT -> {
        val errorMessage = intent.getStringExtra(EXTRA_ERROR_MESSAGE)
        TunnelStateHolder.nextGeneration()
        if (errorMessage.isNullOrBlank()) {
          TunnelStateHolder.addLog("Пользователь запросил отключение", LogLevel.INFO)
        }
        disconnectAndStop(errorMessage = errorMessage)
      }

      ACTION_TOGGLE_FROM_SYSTEM -> {
        val currentlyRunning = singBoxActive || connectJob?.isActive == true
        if (currentlyRunning) {
          TunnelStateHolder.nextGeneration()
          TunnelStateHolder.addLog("Отключение с виджета / быстрой плитки", LogLevel.INFO)
          disconnectAndStop()
        } else {
          val generation = TunnelStateHolder.nextGeneration()
          startForegroundWithNotification("Подключение TapTunnel…")
          connectJob?.cancel()
          probeJob?.cancel()
          connectJob = serviceScope.launch {
            startFromSavedCache(generation)
          }
        }
      }

      ACTION_CONNECT_SINGBOX -> {
        val configJson = intent.getStringExtra(EXTRA_SINGBOX_CONFIG).orEmpty()
        val serverLabel = intent.getStringExtra(EXTRA_SERVER_LABEL).orEmpty().ifBlank { "sing-box" }
        val mixedPort = intent.getIntExtra(EXTRA_MIXED_PORT, SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT)
        val serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()
        val hopAttempt = intent.getIntExtra(EXTRA_HOP_ATTEMPT, 1).coerceAtLeast(1)
        val hopMax = intent.getIntExtra(EXTRA_HOP_MAX, DEFAULT_MAX_AUTO_HOP_ATTEMPTS).coerceAtLeast(1)
        val rawGen = intent.getLongExtra(EXTRA_HOP_GENERATION, 0L)
        val generation = if (rawGen > 0L) rawGen else TunnelStateHolder.nextGeneration()
        val explicitStrict = AutoHopSelector.normalizeCountryCode(intent.getStringExtra(EXTRA_STRICT_COUNTRY))
        val isAutoFastest = intent.getBooleanExtra(
          EXTRA_IS_AUTO_FASTEST,
          explicitStrict == null && TunnelStateHolder.isAutoFastestMode(),
        )
        val strictCountry = if (isAutoFastest) {
          null
        } else {
          explicitStrict ?: TunnelStateHolder.getStrictCountryCode()
        }

        currentIsAutoFastest = isAutoFastest
        currentStrictCountryCode = strictCountry
        val preExcludedIds = intent.getStringArrayListExtra(EXTRA_EXCLUDED_SERVER_IDS).orEmpty()
        if (hopAttempt == 1) {
          triedHopServerIds.clear()
          triedHopServerIds.addAll(TunnelStateHolder.getSessionFailedKeys())
        }
        if (preExcludedIds.isNotEmpty()) {
          triedHopServerIds.addAll(preExcludedIds)
        }
        if (serverId.isNotBlank()) {
          triedHopServerIds.add(serverId)
          TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }?.let { srv ->
            if (srv.endpointKey.isNotBlank()) {
              triedHopServerIds.add(srv.endpointKey)
            }
          }
        }

        val notifText = if (serverId.isNotBlank()) {
          "Подключение... подбор канала ($hopAttempt/$hopMax)"
        } else {
          "Подключение к $serverLabel…"
        }
        startForegroundWithNotification(notifText)

        connectJob?.cancel()
        probeJob?.cancel()
        connectJob = serviceScope.launch {
          startSingBoxTunnelInternal(
            configJson = configJson,
            serverLabel = serverLabel,
            mixedPort = mixedPort,
            serverId = serverId,
            hopAttempt = hopAttempt,
            hopMax = hopMax,
            generation = generation,
          )
        }
      }

      ACTION_SWITCH_REGION -> {
        val regionCode = intent.getStringExtra(EXTRA_REGION_CODE) ?: ""
        val generation = TunnelStateHolder.nextGeneration()
        connectJob?.cancel()
        probeJob?.cancel()
        connectJob = serviceScope.launch {
          settingsRepository.updateRegion(regionCode)
          val normalizedRegion = AutoHopSelector.normalizeCountryCode(regionCode)
          currentStrictCountryCode = normalizedRegion
          currentIsAutoFastest = (normalizedRegion == null)
          val cfg = lastSingBoxConfig
          if (!cfg.isNullOrBlank()) {
            startForegroundWithNotification("Переключение туннеля…")
            triedHopServerIds.clear()
            if (lastServerId.isNotBlank()) triedHopServerIds.add(lastServerId)
            startSingBoxTunnelInternal(
              configJson = cfg,
              serverLabel = lastSingBoxLabel,
              mixedPort = lastMixedPort,
              serverId = lastServerId,
              hopAttempt = 1,
              hopMax = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
              generation = generation,
            )
          } else {
            notifyMissingServerAndStop()
          }
        }
      }

      ACTION_CONNECT, null -> {
        val generation = TunnelStateHolder.nextGeneration()
        startForegroundWithNotification("Подготовка sing-box…")
        connectJob?.cancel()
        probeJob?.cancel()
        connectJob = serviceScope.launch {
          val settings = settingsRepository.getCurrentSettings()
          val customConfig = settings.customConfigJson.trim()
          val fallbackConfig = lastSingBoxConfig.orEmpty().trim()
          when {
            customConfig.startsWith("{") -> {
              currentIsAutoFastest = true
              currentStrictCountryCode = null
              startSingBoxTunnelInternal(
                configJson = customConfig,
                serverLabel = "Custom sing-box",
                mixedPort = lastMixedPort,
                serverId = "",
                hopAttempt = 1,
                hopMax = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
                generation = generation,
              )
            }
            fallbackConfig.isNotEmpty() -> {
              val prefs = subscriptionPrefsRepository.getCurrentPrefs()
              currentIsAutoFastest = prefs.isAutoFastestSelected
              currentStrictCountryCode = if (prefs.isAutoFastestSelected) {
                null
              } else {
                AutoHopSelector.normalizeCountryCode(prefs.selectedCountryCode)
                  ?: AutoHopSelector.normalizeCountryCode(prefs.selectedServer?.countryCode)
                  ?: TunnelStateHolder.getStrictCountryCode()
              }
              val hopLimit = if (currentIsAutoFastest) AUTO_FASTEST_MAX_HOP_ATTEMPTS else DEFAULT_MAX_AUTO_HOP_ATTEMPTS
              startSingBoxTunnelInternal(
                configJson = fallbackConfig,
                serverLabel = lastSingBoxLabel,
                mixedPort = lastMixedPort,
                serverId = lastServerId,
                hopAttempt = 1,
                hopMax = hopLimit,
                generation = generation,
              )
            }
            else -> startFromSavedCache(generation)
          }
        }
      }
    }
    return START_STICKY
  }

  private suspend fun startFromSavedCache(generation: Long) {
    if (!TunnelStateHolder.isActiveGeneration(generation)) return
    val settings = settingsRepository.getCurrentSettings()
    val splitSettings = splitTunnelRepository.getCurrentSettings()
    val prefs = subscriptionPrefsRepository.getCurrentPrefs()

    val mergedPool = buildMergedCandidatePool(prefs)
    val strictCountry = if (prefs.isAutoFastestSelected) {
      null
    } else {
      AutoHopSelector.normalizeCountryCode(prefs.selectedCountryCode)
        ?: AutoHopSelector.normalizeCountryCode(prefs.selectedServer?.countryCode)
    }

    currentIsAutoFastest = prefs.isAutoFastestSelected
    currentStrictCountryCode = strictCountry
    TunnelStateHolder.setCandidatePool(
      servers = mergedPool,
      strictCountryCode = strictCountry,
      isAutoFastest = prefs.isAutoFastestSelected,
    )

    val candidate = selectInitialServerFromCache(prefs, mergedPool, strictCountry)
    if (candidate != null) {
      val configJson = SingBoxConfigBuilder.buildConfigJson(
        server = candidate,
        tunMtu = settings.mtu,
        mixedProxyPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
        dnsServer = settings.dnsServer,
        bypassRuTraffic = splitSettings.bypassRuTraffic,
        tunStack = settings.tunStack,
      )
      if (!configJson.isNullOrBlank()) {
        triedHopServerIds.clear()
        triedHopServerIds.addAll(TunnelStateHolder.getSessionFailedKeys())
        triedHopServerIds.add(candidate.id)
        if (candidate.endpointKey.isNotBlank()) {
          triedHopServerIds.add(candidate.endpointKey)
        }
        TunnelStateHolder.setActiveServerDisplay(candidate)
        TunnelStateHolder.addLog(
          "Запуск из кэша (виджет/плитка): ${candidate.countryFlag} ${GeoIpResolver.countryNameRu(candidate.countryCode)}",
          LogLevel.INFO,
        )
        val hopLimit = if (prefs.isAutoFastestSelected) AUTO_FASTEST_MAX_HOP_ATTEMPTS else DEFAULT_MAX_AUTO_HOP_ATTEMPTS
        startSingBoxTunnelInternal(
          configJson = configJson,
          serverLabel = "${candidate.countryFlag} ${candidate.name}".trim(),
          mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
          serverId = candidate.id,
          hopAttempt = 1,
          hopMax = hopLimit,
          generation = generation,
        )
        return
      }
    }

    val customConfig = settings.customConfigJson.trim()
    if (customConfig.startsWith("{")) {
      TunnelStateHolder.setActiveRegionDisplay("⚡", "Custom JSON")
      startSingBoxTunnelInternal(
        configJson = customConfig,
        serverLabel = "Custom sing-box",
        mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
        serverId = "",
        hopAttempt = 1,
        hopMax = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
        generation = generation,
      )
      return
    }

    val err = if (strictCountry != null) {
      AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
    } else {
      "Выберите рабочий сервер во вкладке «Серверы» или вставьте JSON-конфиг sing-box в «Параметрах»."
    }
    TunnelStateHolder.addLog(err, LogLevel.WARN)
    TunnelStateHolder.setError(err)
    syncWidgetAndTile()
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun selectInitialServerFromCache(
    prefs: com.example.servers.data.SubscriptionPrefs,
    mergedPool: List<VpnServer>,
    strictCountry: String?,
  ): VpnServer? {
    val failedKeys = TunnelStateHolder.getSessionFailedKeys()
    val isAutoFastest = strictCountry == null
    val preferred = listOfNotNull(prefs.lastWorkingServer, prefs.selectedServer)
      .firstOrNull { srv ->
        srv.id !in failedKeys &&
          srv.endpointKey !in failedKeys &&
          !srv.isRuRelay &&
          !srv.countryCode.equals("RU", ignoreCase = true) &&
          srv.verifyState != ServerVerifyState.TIMEOUT &&
          SingBoxConfigBuilder.isConfigSupported(srv) &&
          (!isAutoFastest || AutoHopSelector.isAutoFastestPreferredProtocol(srv)) &&
          (strictCountry == null || srv.countryCode.equals(strictCountry, ignoreCase = true))
      }
    if (preferred != null) return preferred
    return AutoHopSelector.pickNextCandidate(
      servers = mergedPool,
      strictCountryCode = strictCountry,
      excludedIds = failedKeys,
      isAutoFastest = isAutoFastest,
    )
  }

  private suspend fun buildMergedCandidatePool(
    prefs: com.example.servers.data.SubscriptionPrefs? = null,
  ): List<VpnServer> {
    val resolvedPrefs = prefs ?: runCatching { subscriptionPrefsRepository.getCurrentPrefs() }.getOrNull()
    val inMemory = TunnelStateHolder.getCandidatePool()
    val combined = LinkedHashMap<String, VpnServer>()
    for (srv in inMemory) {
      combined[srv.id] = srv
    }
    if (resolvedPrefs != null) {
      val persisted = buildList {
        resolvedPrefs.lastWorkingServer?.let { add(it) }
        addAll(resolvedPrefs.verifiedServers)
        resolvedPrefs.selectedServer?.let { add(it) }
        addAll(resolvedPrefs.cachedServers)
      }
      for (srv in persisted) {
        combined.putIfAbsent(srv.id, srv)
      }
    }
    val all = combined.values.toList()
    if (currentIsAutoFastest) return all
    val locked = currentStrictCountryCode ?: return emptyList()
    return all.filter { it.countryCode.equals(locked, ignoreCase = true) }
  }

  private fun notifyMissingServerAndStop() {
    val msg = "Выберите рабочий сервер во вкладке «Серверы» или вставьте JSON-конфиг sing-box в «Параметрах»."
    TunnelStateHolder.addLog(msg, LogLevel.WARN)
    TunnelStateHolder.setError(msg)
    syncWidgetAndTile()
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  override fun onRevoke() {
    TunnelStateHolder.addLog("Системное разрешение VPN отозвано", LogLevel.WARN)
    disconnectAndStop()
    super.onRevoke()
  }

  override fun onDestroy() {
    cleanupResourcesSync()
    serviceScope.cancel()
    super.onDestroy()
  }

  private suspend fun startSingBoxTunnelInternal(
    configJson: String,
    serverLabel: String,
    mixedPort: Int,
    serverId: String,
    hopAttempt: Int,
    hopMax: Int,
    generation: Long,
  ) {
    if (!TunnelStateHolder.isActiveGeneration(generation)) return
    isStopping.set(false)
    cleanupResourcesSync()

    if (configJson.isBlank()) {
      notifyMissingServerAndStop()
      return
    }

    val settings = settingsRepository.getCurrentSettings()
    val splitSettings = splitTunnelRepository.getCurrentSettings()
    currentSettings = settings
    currentSplitSettings = splitSettings
    lastSingBoxConfig = configJson
    lastSingBoxLabel = serverLabel
    lastMixedPort = mixedPort
    lastServerId = serverId
    lastBytesSent = 0L
    lastBytesReceived = 0L
    baselineTxBytes = TrafficStats.getTotalTxBytes().takeIf { it >= 0L } ?: 0L
    baselineRxBytes = TrafficStats.getTotalRxBytes().takeIf { it >= 0L } ?: 0L

    val shownHopAttempt = if (serverId.isNotBlank()) hopAttempt else 0
    TunnelStateHolder.setConnecting(
      regionCode = serverLabel,
      autoHopAttempt = shownHopAttempt,
      autoHopMaxAttempts = hopMax,
    )
    syncWidgetAndTile()

    TunnelStateHolder.addLog(
      "Инициализация sing-box (libbox ${Libbox.version()})${if (shownHopAttempt > 0) " [попытка $hopAttempt/$hopMax]" else ""}…",
      LogLevel.INFO,
    )

    try {
      LibboxRuntime.ensureInitialized(applicationContext)
      try {
        Libbox.checkConfig(configJson)
      } catch (cfgErr: Exception) {
        val msg = "libbox.checkConfig: ${cfgErr.javaClass.simpleName}: ${cfgErr.message}"
        TunnelStateHolder.addLog(
          "$msg\nJSON: ${configJson.replace("\n", " ").take(280)}",
          LogLevel.ERROR,
        )
        throw cfgErr
      }

      if (!TunnelStateHolder.isActiveGeneration(generation) || isStopping.get()) return

      val adapter = SingBoxPlatformAdapter(
        vpnService = this,
        onTunOpened = { pfd -> tunInterface = pfd },
        onServiceStopRequested = {
          TunnelStateHolder.nextGeneration()
          disconnectAndStop()
        },
        onServiceReloadRequested = {
          val cfg = lastSingBoxConfig
          val currentGen = TunnelStateHolder.currentGeneration
          if (!cfg.isNullOrBlank() && !isStopping.get()) {
            connectJob?.cancel()
            connectJob = serviceScope.launch {
              startSingBoxTunnelInternal(
                configJson = cfg,
                serverLabel = lastSingBoxLabel,
                mixedPort = lastMixedPort,
                serverId = lastServerId,
                hopAttempt = 1,
                hopMax = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
                generation = currentGen,
              )
            }
          }
        },
        onSelfBypassProvider = { currentSettings.splitTunnelBypassSelf },
        onSplitTunnelSettingsProvider = { currentSplitSettings },
        configuredDnsProvider = { currentSettings.dnsServer },
        configuredMtuProvider = { currentSettings.mtu },
      )
      singBoxAdapter = adapter

      val server = Libbox.newCommandServer(adapter, adapter)
      commandServer = server
      server.start()
      server.startOrReloadService(configJson, OverrideOptions())

      if (!TunnelStateHolder.isActiveGeneration(generation) || isStopping.get()) {
        cleanupResourcesSync()
        return
      }

      singBoxActive = true
      TunnelStateHolder.updatePorts(socksPort = mixedPort, httpPort = mixedPort)
      TunnelStateHolder.setConnected(
        regionCode = serverLabel,
        autoHopAttempt = shownHopAttempt,
        autoHopMaxAttempts = hopMax,
      )
      syncWidgetAndTile()
      TunnelStateHolder.addLog(
        "VPN sing-box запущен: $serverLabel (лимит проверки ${AUTO_HOP_PROBE_TIMEOUT_MS / 1000} сек)…",
        LogLevel.INFO,
      )
      updateNotification(
        if (shownHopAttempt > 0) "Подключение... подбор канала ($hopAttempt/$hopMax)" else "Проверка канала • $serverLabel",
      )

      startSingBoxStatsLoop()
      probeJob?.cancel()
      probeJob = serviceScope.launch {
        runLiveChannelProbeOrAutoHop(
          mixedPort = mixedPort,
          serverLabel = serverLabel,
          serverId = serverId,
          hopAttempt = hopAttempt,
          hopMax = hopMax,
          generation = generation,
        )
      }
    } catch (e: Exception) {
      val errorMsg = "${e.javaClass.simpleName}: ${e.message?.takeIf { it.isNotBlank() } ?: "Не удалось запустить ядро sing-box"}"
      TunnelStateHolder.addLog("Ошибка запуска sing-box: $errorMsg", LogLevel.ERROR)
      cleanupResourcesSync()
      if (TunnelStateHolder.isActiveGeneration(generation) &&
        !isStopping.get() &&
        serverId.isNotBlank() &&
        hopAttempt < hopMax
      ) {
        TunnelStateHolder.emitAutoHopTimeout(
          serverId = serverId,
          attempt = hopAttempt,
          maxAttempts = hopMax,
          generation = generation,
          strictCountryCode = currentStrictCountryCode,
        )
        runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
        performServiceAutoHop(
          failedServerId = serverId,
          attempt = hopAttempt,
          maxAttempts = hopMax,
          generation = generation,
          fromWatchdog = false,
        )
      } else if (TunnelStateHolder.isActiveGeneration(generation)) {
        val strictCountry = currentStrictCountryCode
        val finalMsg = if (strictCountry != null) {
          AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
        } else {
          errorMsg
        }
        TunnelStateHolder.setError(finalMsg)
        syncWidgetAndTile()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  private suspend fun runLiveChannelProbeOrAutoHop(
    mixedPort: Int,
    serverLabel: String,
    serverId: String,
    hopAttempt: Int,
    hopMax: Int,
    generation: Long,
  ) {
    val latencyMs = withTimeoutOrNull(AUTO_HOP_PROBE_TIMEOUT_MS) {
      probeGenerate204Once(mixedPort, AUTO_HOP_PROBE_TIMEOUT_MS)
    }

    if (isStopping.get() || !singBoxActive || !TunnelStateHolder.isActiveGeneration(generation)) {
      return
    }

    if (latencyMs != null) {
      TunnelStateHolder.addLog(
        "✓ Канал проверен ($serverLabel): HTTP 204 за $latencyMs мс",
        LogLevel.INFO,
      )
      TunnelStateHolder.setChannelVerified(
        serverId = serverId,
        pingMs = latencyMs,
        exitIp = null,
        generation = generation,
      )
      persistLastWorkingServerById(serverId, latencyMs)
      syncWidgetAndTile()
      updateNotification("Канал проверен • $serverLabel")
      verifyTunnelExitIp(mixedPort, generation)
      startWatchdogLoop(mixedPort, serverId, generation)
    } else if (serverId.isBlank()) {
      TunnelStateHolder.addLog(
        "Проверка 204 не ответила за ${AUTO_HOP_PROBE_TIMEOUT_MS / 1000} сек ($serverLabel), продолжаем для пользовательского конфига",
        LogLevel.WARN,
      )
      syncWidgetAndTile()
      verifyTunnelExitIp(mixedPort, generation)
      startWatchdogLoop(mixedPort, serverId, generation)
    } else if (hopAttempt < hopMax) {
      TunnelStateHolder.addLog(
        "Таймаут 204 (${AUTO_HOP_PROBE_TIMEOUT_MS / 1000} сек) на узле $serverLabel [попытка $hopAttempt/$hopMax] — автопереключение…",
        LogLevel.WARN,
      )
      TunnelStateHolder.emitAutoHopTimeout(
        serverId = serverId,
        attempt = hopAttempt,
        maxAttempts = hopMax,
        generation = generation,
        strictCountryCode = currentStrictCountryCode,
      )
      runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
      performServiceAutoHop(
        failedServerId = serverId,
        attempt = hopAttempt,
        maxAttempts = hopMax,
        generation = generation,
        fromWatchdog = false,
      )
    } else {
      val strictCountry = currentStrictCountryCode
      val finalError = if (strictCountry != null) {
        AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
      } else {
        "Не удалось подобрать живой канал за $hopMax попыток — обновите список серверов"
      }
      TunnelStateHolder.addLog(finalError, LogLevel.ERROR)
      disconnectAndStop(errorMessage = finalError)
    }
  }

  private suspend fun performServiceAutoHop(
    failedServerId: String,
    attempt: Int,
    maxAttempts: Int,
    generation: Long,
    fromWatchdog: Boolean,
  ) {
    if (isStopping.get() || !TunnelStateHolder.isActiveGeneration(generation)) return

    if (failedServerId.isNotBlank()) {
      triedHopServerIds.add(failedServerId)
      TunnelStateHolder.recordSessionFailedServerId(failedServerId)
      TunnelStateHolder.markPoolServerTimeout(failedServerId)
    }

    val strictCountry = currentStrictCountryCode
    val isAutoFastest = currentIsAutoFastest
    val pool = buildMergedCandidatePool()

    var currentAttempt = attempt
    while (currentAttempt < maxAttempts) {
      if (isStopping.get() || !TunnelStateHolder.isActiveGeneration(generation)) return
      val candidate = AutoHopSelector.pickNextCandidate(
        servers = pool,
        strictCountryCode = strictCountry,
        excludedIds = triedHopServerIds + TunnelStateHolder.getSessionFailedKeys(),
        isAutoFastest = isAutoFastest,
      )
      if (candidate == null) {
        val noNodesMsg = if (strictCountry != null) {
          AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
        } else {
          "Не удалось подобрать живой канал ($currentAttempt/$maxAttempts) — обновите список серверов"
        }
        TunnelStateHolder.addLog(noNodesMsg, LogLevel.ERROR)
        disconnectAndStop(errorMessage = noNodesMsg)
        return
      }

      triedHopServerIds.add(candidate.id)
      if (candidate.endpointKey.isNotBlank()) {
        triedHopServerIds.add(candidate.endpointKey)
      }
      val configJson = SingBoxConfigBuilder.buildConfigJson(
        server = candidate,
        tunMtu = currentSettings.mtu,
        mixedProxyPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
        dnsServer = currentSettings.dnsServer,
        bypassRuTraffic = currentSplitSettings.bypassRuTraffic,
        tunStack = currentSettings.tunStack,
      )
      if (configJson.isNullOrBlank()) {
        TunnelStateHolder.recordSessionFailedServer(candidate)
        TunnelStateHolder.markPoolServerTimeout(candidate.id)
        currentAttempt++
        continue
      }

      val nextAttempt = currentAttempt + 1
      val reasonPrefix = if (fromWatchdog) "Watchdog Auto-Hop" else "Автоперебор ($nextAttempt/$maxAttempts)"
      TunnelStateHolder.addLog(
        "$reasonPrefix: переключение на ${candidate.countryFlag} ${GeoIpResolver.countryNameRu(candidate.countryCode)} (${candidate.protocolBadge})",
        LogLevel.INFO,
      )
      TunnelStateHolder.emitAutoHopSwitched(
        server = candidate,
        attempt = nextAttempt,
        maxAttempts = maxAttempts,
        generation = generation,
        fromWatchdog = fromWatchdog,
      )

      startSingBoxTunnelInternal(
        configJson = configJson,
        serverLabel = "${candidate.countryFlag} ${candidate.name}".trim(),
        mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
        serverId = candidate.id,
        hopAttempt = nextAttempt,
        hopMax = maxAttempts,
        generation = generation,
      )
      return
    }

    val exhaustedMsg = if (strictCountry != null) {
      AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
    } else {
      "Не удалось подобрать живой канал ($attempt/$maxAttempts) — обновите список серверов"
    }
    TunnelStateHolder.addLog(exhaustedMsg, LogLevel.ERROR)
    disconnectAndStop(errorMessage = exhaustedMsg)
  }

  private suspend fun persistLastWorkingServerById(serverId: String, latencyMs: Long) {
    if (serverId.isBlank()) return
    val server = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
      ?: buildMergedCandidatePool().firstOrNull { it.id == serverId }
      ?: return
    val verified = server.copy(
      isAvailable = true,
      verifyState = ServerVerifyState.VERIFIED,
      verifiedPingMs = latencyMs,
    )
    runCatching { subscriptionPrefsRepository.saveLastWorkingServer(verified) }
  }

  private fun startWatchdogLoop(mixedPort: Int, serverId: String, generation: Long) {
    watchdogJob?.cancel()
    watchdogJob = serviceScope.launch {
      var consecutiveFailures = 0
      while (isActive && !isStopping.get() && singBoxActive && TunnelStateHolder.isActiveGeneration(generation)) {
        delay(WATCHDOG_INTERVAL_MS)
        if (!isActive || isStopping.get() || !singBoxActive || !TunnelStateHolder.isActiveGeneration(generation)) {
          break
        }
        val rtt = withTimeoutOrNull(AUTO_HOP_PROBE_TIMEOUT_MS) {
          probeGenerate204Once(mixedPort, AUTO_HOP_PROBE_TIMEOUT_MS)
        }
        if (!isActive || isStopping.get() || !singBoxActive || !TunnelStateHolder.isActiveGeneration(generation)) {
          break
        }
        if (rtt != null) {
          consecutiveFailures = 0
          TunnelStateHolder.updatePing(rtt)
        } else {
          consecutiveFailures++
          TunnelStateHolder.addLog(
            "Watchdog: проверка generate_204 не прошла ($consecutiveFailures/$WATCHDOG_FAILURE_THRESHOLD)",
            LogLevel.WARN,
          )
          if (shouldWatchdogTriggerAutoHop(consecutiveFailures)) {
            if (serverId.isBlank()) {
              consecutiveFailures = 0
              continue
            }
            TunnelStateHolder.addLog(
              "Watchdog: 2 проверки подряд не прошли — запуск Auto-Hop на резервный узел…",
              LogLevel.WARN,
            )
            val watchdogHopMax = if (currentIsAutoFastest) {
              AUTO_FASTEST_MAX_HOP_ATTEMPTS
            } else {
              DEFAULT_MAX_AUTO_HOP_ATTEMPTS
            }
            TunnelStateHolder.emitAutoHopTimeout(
              serverId = serverId,
              attempt = 1,
              maxAttempts = watchdogHopMax,
              generation = generation,
              strictCountryCode = currentStrictCountryCode,
            )
            runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
            performServiceAutoHop(
              failedServerId = serverId,
              attempt = 1,
              maxAttempts = watchdogHopMax,
              generation = generation,
              fromWatchdog = true,
            )
            break
          }
        }
      }
    }
  }

  private fun disconnectAndStop(errorMessage: String? = null) {
    if (!isStopping.compareAndSet(false, true)) return
    connectJob?.cancel()
    connectJob = null
    probeJob?.cancel()
    probeJob = null
    if (errorMessage.isNullOrBlank()) {
      TunnelStateHolder.setDisconnecting()
      syncWidgetAndTile()
    }
    serviceScope.launch {
      cleanupResourcesSync()
      if (!errorMessage.isNullOrBlank()) {
        TunnelStateHolder.setError(errorMessage)
      } else {
        TunnelStateHolder.setDisconnected()
      }
      syncWidgetAndTile()
      ServiceCompat.stopForeground(this@TapTunnelVpnService, ServiceCompat.STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  private fun cleanupResourcesSync() {
    probeJob?.cancel()
    probeJob = null
    statsPollingJob?.cancel()
    statsPollingJob = null
    watchdogJob?.cancel()
    watchdogJob = null

    val server = commandServer
    commandServer = null
    singBoxActive = false
    if (server != null) {
      runCatching { server.closeService() }
        .onFailure { TunnelStateHolder.addLog("sing-box closeService: ${it.message}", LogLevel.WARN) }
      runCatching { server.close() }
        .onFailure { TunnelStateHolder.addLog("sing-box close: ${it.message}", LogLevel.WARN) }
    }
    singBoxAdapter = null

    runCatching { tunInterface?.close() }
    tunInterface = null
  }

  private fun syncWidgetAndTile() {
    val state = TunnelStateHolder.state.value
    val snapshot = WidgetStateStore.fromTunnelState(
      connectionState = state.connectionState,
      isVerified = state.isChannelVerified,
      autoHopAttempt = state.autoHopAttempt,
      autoHopMaxAttempts = state.autoHopMaxAttempts,
      flag = TunnelStateHolder.activeFlag,
      countryLabel = TunnelStateHolder.activeCountryNameRu,
      exitIp = state.exitIp,
    )
    WidgetStateStore.save(applicationContext, snapshot)
    TapTunnelWidgetProvider.updateAllWidgets(applicationContext)
    TapTunnelTileService.requestTileRefresh(applicationContext)
  }

  private fun startSingBoxStatsLoop() {
    statsPollingJob?.cancel()
    statsPollingJob = serviceScope.launch {
      while (isActive && !isStopping.get() && singBoxActive) {
        delay(1000L)
        val totalTx = TrafficStats.getTotalTxBytes()
        val totalRx = TrafficStats.getTotalRxBytes()
        if (totalTx >= 0L && totalRx >= 0L) {
          val sessionTx = (totalTx - baselineTxBytes).coerceAtLeast(0L)
          val sessionRx = (totalRx - baselineRxBytes).coerceAtLeast(0L)
          val upSpeed = (sessionTx - lastBytesSent).coerceAtLeast(0L)
          val downSpeed = (sessionRx - lastBytesReceived).coerceAtLeast(0L)
          lastBytesSent = sessionTx
          lastBytesReceived = sessionRx
          TunnelStateHolder.updateTraffic(
            sent = sessionTx,
            received = sessionRx,
            upPerSec = upSpeed,
            downPerSec = downSpeed,
          )
        } else {
          TunnelStateHolder.tickElapsed()
        }
      }
    }
  }

  private suspend fun probeGenerate204Once(mixedPort: Int, timeoutMs: Long): Long? {
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    val client = OkHttpClient.Builder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", mixedPort)))
      .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(false)
      .build()
    val request = Request.Builder()
      .url("http://connectivitycheck.gstatic.com/generate_204")
      .head()
      .build()

    // Brief retry window only if local SOCKS5 socket is still binding in the first 300ms
    var attempts = 0
    while (attempts < 4) {
      val remaining = deadline - SystemClock.elapsedRealtime()
      if (remaining <= 100L) return null
      val start = SystemClock.elapsedRealtime()
      val outcome = runCatching {
        client.newCall(request).execute().use { response ->
          if (response.code == 204) {
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
          } else {
            null
          }
        }
      }
      val rtt = outcome.getOrNull()
      if (rtt != null) return rtt
      val err = outcome.exceptionOrNull()
      val isLocalBindRace = err is java.net.ConnectException && attempts < 3
      if (!isLocalBindRace) return null
      attempts++
      delay(80L)
    }
    return null
  }

  private fun verifyTunnelExitIp(mixedPort: Int, generation: Long) {
    val client = OkHttpClient.Builder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", mixedPort)))
      .connectTimeout(6000L, TimeUnit.MILLISECONDS)
      .readTimeout(6000L, TimeUnit.MILLISECONDS)
      .callTimeout(6000L, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(false)
      .build()
    val request = Request.Builder()
      .url("https://api.ipify.org")
      .header("User-Agent", "TapTunnel-Check/1.0")
      .get()
      .build()
    runCatching {
      client.newCall(request).execute().use { response ->
        if (!TunnelStateHolder.isActiveGeneration(generation)) return
        if (response.isSuccessful) {
          val exitIp = response.body?.string()?.trim().orEmpty()
          if (exitIp.isNotEmpty()) {
            TunnelStateHolder.updateExitIp(exitIp, generation)
            syncWidgetAndTile()
            TunnelStateHolder.addLog("Внешний IP через туннель: $exitIp", LogLevel.INFO)
          } else {
            TunnelStateHolder.addLog("Внешний IP через туннель: пустой ответ api.ipify.org", LogLevel.WARN)
          }
        } else {
          TunnelStateHolder.addLog("Проверка внешнего IP вернула HTTP ${response.code}", LogLevel.WARN)
        }
      }
    }.onFailure { err ->
      if (TunnelStateHolder.isActiveGeneration(generation)) {
        TunnelStateHolder.addLog(
          "Не удалось проверить внешний IP через туннель: ${err.javaClass.simpleName}: ${err.message}",
          LogLevel.WARN,
        )
      }
    }
  }

  // =========================================================================
  // Foreground Notification Helpers
  // =========================================================================

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        NOTIFICATION_CHANNEL_ID,
        getString(R.string.vpn_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.vpn_notification_channel_desc)
        setShowBadge(false)
      }
      val manager = getSystemService(NotificationManager::class.java)
      manager.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(statusText: String): Notification {
    val openAppIntent = PendingIntent.getActivity(
      this,
      1,
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      },
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    val disconnectPendingIntent = PendingIntent.getService(
      this,
      2,
      disconnectIntent(this),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_vpn_shield_notif)
      .setContentTitle(getString(R.string.app_name))
      .setContentText(statusText)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openAppIntent)
      .addAction(0, getString(R.string.action_disconnect), disconnectPendingIntent)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .build()
  }

  private fun startForegroundWithNotification(statusText: String) {
    val notification = buildNotification(statusText)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      ServiceCompat.startForeground(
        this,
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
    }
  }

  private fun updateNotification(statusText: String) {
    val manager = getSystemService(NotificationManager::class.java)
    manager.notify(NOTIFICATION_ID, buildNotification(statusText))
  }
}
