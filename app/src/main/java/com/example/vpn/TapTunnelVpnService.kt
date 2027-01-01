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
import com.example.model.LogSource
import com.example.model.TunnelSettings
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.ExitGeoInfo
import com.example.servers.data.FastNodeProber
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.NodeCooldownStore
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    const val EXTRA_ATTEMPT_ID = "extra_attempt_id"
    const val EXTRA_EXIT_IP = "extra_exit_ip"
    const val EXTRA_EXIT_COUNTRY_CODE = "extra_exit_country_code"
    const val EXTRA_STRICT_COUNTRY = "extra_strict_country"
    const val EXTRA_IS_AUTO_FASTEST = "extra_is_auto_fastest"
    const val EXTRA_EXCLUDED_SERVER_IDS = "extra_excluded_server_ids"
    const val EXTRA_ERROR_MESSAGE = "extra_error_message"

    const val AUTO_HOP_PROBE_TIMEOUT_MS = 3_800L
    const val WATCHDOG_INTERVAL_MS = 60_000L
    const val WATCHDOG_FAILURE_THRESHOLD = 2
    const val DEFAULT_MAX_AUTO_HOP_ATTEMPTS = AutoHopSelector.MAX_COUNTRY_HOP_NODES
    const val AUTO_FASTEST_MAX_HOP_ATTEMPTS = AutoHopSelector.MAX_AUTO_FASTEST_HOP_ATTEMPTS

    private const val NOTIFICATION_CHANNEL_ID = "taptunnel_vpn_channel"
    private const val NOTIFICATION_ID = 1042

    @Volatile private var activeServiceRef: TapTunnelVpnService? = null
    private val globalCleanupMutex = Mutex()

    suspend fun awaitCleanupIfActive(context: Context, errorMessage: String? = null) {
      globalCleanupMutex.withLock {
        val instance = activeServiceRef
        if (instance != null) {
          instance.cancelJobsAndCleanupSuspended()
          if (!errorMessage.isNullOrBlank()) {
            instance.stopForegroundAndSelf()
          } else {
            instance.stopForegroundAndSelf()
          }
          var waited = 0L
          while (activeServiceRef != null && waited < 1_000L) {
            delay(40L)
            waited += 40L
          }
        }
      }
    }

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
      exitIp: String? = null,
      exitCountryCode: String? = null,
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
        putExtra(EXTRA_ATTEMPT_ID, hopGeneration)
        putExtra(EXTRA_IS_AUTO_FASTEST, isAutoFastest)
        if (!strictCountryCode.isNullOrBlank()) {
          putExtra(EXTRA_STRICT_COUNTRY, strictCountryCode)
        }
        if (excludedServerIds.isNotEmpty()) {
          putStringArrayListExtra(EXTRA_EXCLUDED_SERVER_IDS, ArrayList(excludedServerIds))
        }
        if (!exitIp.isNullOrBlank()) {
          putExtra(EXTRA_EXIT_IP, exitIp)
        }
        if (!exitCountryCode.isNullOrBlank()) {
          putExtra(EXTRA_EXIT_COUNTRY_CODE, exitCountryCode)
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

    internal fun isRealityHandshakeDrop(detail: String): Boolean {
      val lower = detail.lowercase()
      return lower.contains("eof") ||
        lower.contains("handshake") ||
        lower.contains("connection reset") ||
        lower.contains("broken pipe") ||
        lower.contains("bad record") ||
        lower.contains("tls:") ||
        lower.contains("reality")
    }
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val serviceMutex = Mutex()
  private lateinit var settingsRepository: TunnelSettingsRepository
  private lateinit var splitTunnelRepository: SplitTunnelRepository
  private lateinit var subscriptionPrefsRepository: SubscriptionPreferencesRepository

  @Volatile private var commandServer: CommandServer? = null
  @Volatile private var logSubscriber: LibboxLogSubscriber? = null
  @Volatile private var singBoxAdapter: SingBoxPlatformAdapter? = null
  @Volatile private var tunInterface: ParcelFileDescriptor? = null
  private val tunCloseLock = Any()
  @Volatile private var currentSettings: TunnelSettings = TunnelSettings()
  @Volatile private var currentSplitSettings: SplitTunnelSettings = SplitTunnelSettings()
  @Volatile private var singBoxActive: Boolean = false
  @Volatile private var lastSingBoxConfig: String? = null
  @Volatile private var lastSingBoxLabel: String = "sing-box"
  @Volatile private var lastMixedPort: Int = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT
  @Volatile private var lastServerId: String = ""
  @Volatile private var lastKnownExitIp: String? = null
  @Volatile private var lastKnownExitCountry: String? = null
  @Volatile private var currentStrictCountryCode: String? = null
  @Volatile private var currentIsAutoFastest: Boolean = true
  private val triedHopServerIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
  private val isStopping = AtomicBoolean(false)
  private val sharedProbeClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .retryOnConnectionFailure(false)
      .build()
  }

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
    activeServiceRef = this
    NodeCooldownStore.init(applicationContext)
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
        val rawAttemptId = intent.getLongExtra(EXTRA_ATTEMPT_ID, 0L)
        val rawGen = if (rawAttemptId > 0L) rawAttemptId else intent.getLongExtra(EXTRA_HOP_GENERATION, 0L)
        val generation = if (rawGen > 0L) rawGen else TunnelStateHolder.nextAttemptId()
        lastKnownExitIp = intent.getStringExtra(EXTRA_EXIT_IP)?.takeIf { it.isNotBlank() }
        lastKnownExitCountry = intent.getStringExtra(EXTRA_EXIT_COUNTRY_CODE)?.takeIf { it.isNotBlank() }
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
            if (srv.uniqueConnectionKey.isNotBlank()) triedHopServerIds.add(srv.uniqueConnectionKey)
            if (srv.endpointKey.isNotBlank()) triedHopServerIds.add(srv.endpointKey)
          }
        }

        val notifText = if (serverId.isNotBlank()) {
          "Проверка узла… ($hopAttempt/$hopMax)"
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
        debugLogging = settings.debugLoggingEnabled,
        keepLegacyRealityFingerprint = settings.keepLegacyRealityFingerprint,
        realityRecordFragment = settings.realityRecordFragment,
      )
      if (!configJson.isNullOrBlank()) {
        triedHopServerIds.clear()
        triedHopServerIds.addAll(TunnelStateHolder.getSessionFailedKeys())
        triedHopServerIds.add(candidate.id)
        if (candidate.uniqueConnectionKey.isNotBlank()) triedHopServerIds.add(candidate.uniqueConnectionKey)
        if (candidate.endpointKey.isNotBlank()) {
          triedHopServerIds.add(candidate.endpointKey)
        }
        TunnelStateHolder.setActiveServerDisplay(candidate)
        TunnelStateHolder.addLog(
          "Запуск из кэша (виджет/плитка): ${candidate.effectiveCountryFlag} ${GeoIpResolver.countryNameRu(candidate.effectiveCountryCode)}",
          LogLevel.INFO,
          source = LogSource.APP,
          attemptId = generation,
        )
        val hopLimit = if (prefs.isAutoFastestSelected) AUTO_FASTEST_MAX_HOP_ATTEMPTS else DEFAULT_MAX_AUTO_HOP_ATTEMPTS
        startSingBoxTunnelInternal(
          configJson = configJson,
          serverLabel = "${candidate.effectiveCountryFlag} ${candidate.name}".trim(),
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
          srv.uniqueConnectionKey !in failedKeys &&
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
    if (activeServiceRef === this) {
      activeServiceRef = null
    }
    serviceScope.cancel()
    super.onDestroy()
  }

  private suspend fun cancelJobsAndCleanupSuspended() {
    isStopping.set(true)
    connectJob?.cancel()
    connectJob = null
    probeJob?.cancel()
    probeJob = null
    serviceMutex.withLock {
      cleanupResourcesSync()
    }
  }

  private fun stopForegroundAndSelf() {
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private suspend fun startSingBoxTunnelInternal(
    configJson: String,
    serverLabel: String,
    mixedPort: Int,
    serverId: String,
    hopAttempt: Int,
    hopMax: Int,
    generation: Long,
    isReconnect: Boolean = false,
    usedRecordFragmentRetry: Boolean = false,
    usedTcpDnsFallbackRetry: Boolean = false,
  ) {
    val startOutcome = serviceMutex.withLock {
      if (!TunnelStateHolder.isActiveAttempt(generation)) return@withLock false
      isStopping.set(false)
      val hadOpenTun = cleanupResourcesSync()
      if (hadOpenTun) {
        delay(280L)
      }

      if (configJson.isBlank()) {
        notifyMissingServerAndStop()
        return@withLock false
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
      val safeHopMax = hopMax.coerceAtLeast(shownHopAttempt.coerceAtLeast(1))
      val candidateCountry = serverId.takeIf { it.isNotBlank() }?.let { id ->
        TunnelStateHolder.getCandidatePool().firstOrNull { it.id == id }?.effectiveCountryCode
      }
      val activeCountryCode = GeoIpResolver.sanitizeCountryCode(
        lastKnownExitCountry ?: candidateCountry ?: currentStrictCountryCode.orEmpty(),
      ).takeIf { it != "UN" }
      val activeCountryName = activeCountryCode?.let { GeoIpResolver.countryNameRu(it) } ?: serverLabel
      if (isReconnect) {
        TunnelStateHolder.setReconnecting(
          regionCode = serverLabel,
          autoHopAttempt = shownHopAttempt,
          autoHopMaxAttempts = safeHopMax,
          attemptId = generation,
          targetCountryCode = activeCountryCode,
          targetRegionName = activeCountryName,
        )
      } else {
        TunnelStateHolder.setConnecting(
          regionCode = serverLabel,
          autoHopAttempt = shownHopAttempt,
          autoHopMaxAttempts = safeHopMax,
          attemptId = generation,
          targetCountryCode = activeCountryCode,
          targetRegionName = activeCountryName,
          isReconnect = false,
        )
      }
      syncWidgetAndTile()

      TunnelStateHolder.addLog(
        "Инициализация sing-box (libbox ${Libbox.version()}, stack=${settings.tunStack})${if (shownHopAttempt > 0) " [$hopAttempt/$hopMax]" else ""}…",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = generation,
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
            source = LogSource.SING_BOX,
            attemptId = generation,
            category = TunnelStateHolder.CATEGORY_CONFIG,
          )
          throw cfgErr
        }

        if (!TunnelStateHolder.isActiveAttempt(generation) || isStopping.get()) return@withLock false

        val adapter = SingBoxPlatformAdapter(
          vpnService = this,
          onTunOpened = { pfd ->
            synchronized(tunCloseLock) {
              val previous = tunInterface
              if (previous != null && previous !== pfd) {
                runCatching { previous.close() }
              }
              tunInterface = pfd
            }
          },
          onServiceStopRequested = {
            TunnelStateHolder.nextAttemptId()
            disconnectAndStop()
          },
          onServiceReloadRequested = {
            val cfg = lastSingBoxConfig
            val currentGen = TunnelStateHolder.currentAttemptId
            if (!cfg.isNullOrBlank() && !isStopping.get()) {
              connectJob?.cancel()
              connectJob = serviceScope.launch {
                startSingBoxTunnelInternal(
                  configJson = cfg,
                  serverLabel = lastSingBoxLabel,
                  mixedPort = lastMixedPort,
                  serverId = lastServerId,
                  hopAttempt = hopAttempt,
                  hopMax = hopMax,
                  generation = currentGen,
                  isReconnect = true,
                )
              }
            }
          },
          onSelfBypassProvider = { currentSettings.splitTunnelBypassSelf },
          onSplitTunnelSettingsProvider = { currentSplitSettings },
          configuredDnsProvider = { currentSettings.dnsServer },
          configuredMtuProvider = { currentSettings.mtu },
          attemptIdProvider = { generation },
          onBeforeTunOpen = {
            closeTunDescriptorLocked()
          },
        )
        singBoxAdapter = adapter

        val server = Libbox.newCommandServer(adapter, adapter)
        commandServer = server
        server.start()

        val subscriber = LibboxLogSubscriber(
          attemptIdProvider = { generation },
          debugLoggingEnabled = settings.debugLoggingEnabled,
          contextTag = activeCountryCode ?: "vpn",
          isAttemptStillActive = { TunnelStateHolder.isActiveAttempt(generation) && !isStopping.get() },
        )
        logSubscriber = subscriber
        subscriber.start()

        server.startOrReloadService(configJson, OverrideOptions())

        if (!TunnelStateHolder.isActiveAttempt(generation) || isStopping.get()) {
          cleanupResourcesSync()
          return@withLock false
        }

        singBoxActive = true
        TunnelStateHolder.updatePorts(socksPort = mixedPort, httpPort = mixedPort)
        // Stay in CONNECTING ("Проверка узла…" / "Переподключение...") until real-tunnel generate_204 passes!
        TunnelStateHolder.setVerifying(
          regionCode = serverLabel,
          autoHopAttempt = shownHopAttempt,
          autoHopMaxAttempts = safeHopMax,
          attemptId = generation,
          targetCountryCode = activeCountryCode,
          targetRegionName = activeCountryName,
          isReconnect = isReconnect,
        )
        if (!lastKnownExitIp.isNullOrBlank() || !lastKnownExitCountry.isNullOrBlank()) {
          TunnelStateHolder.updateExitGeo(lastKnownExitIp, lastKnownExitCountry, generation)
        }
        syncWidgetAndTile()
        TunnelStateHolder.addLog(
          "Ядро sing-box запущено: $serverLabel — реальная проверка HTTP 204 (до ${AUTO_HOP_PROBE_TIMEOUT_MS} мс)…",
          LogLevel.INFO,
          source = LogSource.APP,
          attemptId = generation,
        )
        updateNotification(
          when {
            isReconnect && shownHopAttempt > 0 -> "Переподключение… ($hopAttempt/$hopMax)"
            isReconnect -> "Переподключение…"
            shownHopAttempt > 0 -> "Проверка узла… ($hopAttempt/$hopMax)"
            else -> "Проверка узла… • $serverLabel"
          },
        )
        true
      } catch (e: Exception) {
        val errorMsg = "${e.javaClass.simpleName}: ${e.message?.takeIf { it.isNotBlank() } ?: "Не удалось запустить ядро sing-box"}"
        TunnelStateHolder.addLog(
          "Ошибка запуска sing-box: $errorMsg",
          LogLevel.ERROR,
          source = LogSource.SING_BOX,
          attemptId = generation,
          category = TunnelStateHolder.categorizeCoreError(errorMsg),
        )
        cleanupResourcesSync()
        if (TunnelStateHolder.isActiveAttempt(generation) && !isStopping.get()) {
          recordNodeFailure(serverId)
          if (serverId.isNotBlank() && hopAttempt < hopMax) {
            TunnelStateHolder.emitAutoHopTimeout(
              serverId = serverId,
              attempt = hopAttempt,
              maxAttempts = hopMax,
              generation = generation,
              strictCountryCode = currentStrictCountryCode,
            )
            runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
            serviceScope.launch {
              performServiceAutoHop(
                failedServerId = serverId,
                attempt = hopAttempt,
                maxAttempts = hopMax,
                generation = generation,
                fromWatchdog = false,
              )
            }
          } else {
            val strictCountry = currentStrictCountryCode
            val finalMsg = if (strictCountry != null) {
              AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
            } else {
              errorMsg
            }
            TunnelStateHolder.setError(finalMsg, attemptId = generation)
            syncWidgetAndTile()
            ServiceCompat.stopForeground(this@TapTunnelVpnService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
          }
        }
        false
      }
    }

    if (!startOutcome) return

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
        usedRecordFragmentRetry = usedRecordFragmentRetry,
        usedTcpDnsFallbackRetry = usedTcpDnsFallbackRetry,
      )
    }
  }

  private suspend fun runLiveChannelProbeOrAutoHop(
    mixedPort: Int,
    serverLabel: String,
    serverId: String,
    hopAttempt: Int,
    hopMax: Int,
    generation: Long,
    usedRecordFragmentRetry: Boolean = false,
    usedTcpDnsFallbackRetry: Boolean = false,
  ) {
    val probeResult = withTimeoutOrNull(AUTO_HOP_PROBE_TIMEOUT_MS + 200L) {
      probeGenerate204WithDetail(mixedPort, AUTO_HOP_PROBE_TIMEOUT_MS)
    } ?: (null to "Нет ответа за ${AUTO_HOP_PROBE_TIMEOUT_MS} мс")

    val latencyMs = probeResult.first
    val failureDetail = probeResult.second

    if (isStopping.get() || !singBoxActive || !TunnelStateHolder.isActiveAttempt(generation)) {
      return
    }

    if (latencyMs != null) {
      val httpsResult = withTimeoutOrNull(AUTO_HOP_PROBE_TIMEOUT_MS + 250L) {
        probeHttpsDomainWithDetail(mixedPort, AUTO_HOP_PROBE_TIMEOUT_MS)
      } ?: (null to "Таймаут HTTPS/DNS (${AUTO_HOP_PROBE_TIMEOUT_MS} мс)")

      if (isStopping.get() || !singBoxActive || !TunnelStateHolder.isActiveAttempt(generation)) {
        return
      }

      val httpsGeo = httpsResult.first
      val httpsError = httpsResult.second

      if (httpsGeo != null) {
        if (!httpsGeo.exitIp.isNullOrBlank()) {
          lastKnownExitIp = httpsGeo.exitIp
        }
        if (!httpsGeo.countryCode.isNullOrBlank()) {
          lastKnownExitCountry = httpsGeo.countryCode
        }
        recordNodeSuccess(serverId)
        val dnsModeNote = if (usedTcpDnsFallbackRetry) " • TCP:53 DNS" else ""
        TunnelStateHolder.addLog(
          "✓ Канал проверен ($serverLabel): HTTP 204 за $latencyMs мс • HTTPS DNS OK$dnsModeNote",
          LogLevel.INFO,
          source = LogSource.APP,
          attemptId = generation,
        )
        TunnelStateHolder.setChannelVerified(
          serverId = serverId,
          pingMs = latencyMs,
          exitIp = lastKnownExitIp,
          generation = generation,
          countryCode = lastKnownExitCountry,
        )
        persistLastWorkingServerById(serverId, latencyMs, lastKnownExitIp, lastKnownExitCountry)
        syncWidgetAndTile()
        updateNotification("Канал проверен • $serverLabel")
        if (!lastKnownExitIp.isNullOrBlank() && !lastKnownExitCountry.isNullOrBlank()) {
          TunnelStateHolder.markPoolServerVerified(
            serverId = serverId,
            pingMs = latencyMs,
            exitIp = lastKnownExitIp,
            countryCode = lastKnownExitCountry,
          )
          val countryText = GeoIpResolver.countryNameRu(lastKnownExitCountry!!)
          TunnelStateHolder.addLog(
            "Внешний IP через туннель: $lastKnownExitIp ($countryText / $lastKnownExitCountry)",
            LogLevel.INFO,
            source = LogSource.APP,
            attemptId = generation,
          )
        } else {
          verifyTunnelExitIp(mixedPort, serverId, latencyMs, generation)
        }
        startWatchdogLoop(mixedPort, serverId, generation)
        return
      }

      val dnsFailureDetail = httpsError ?: "HTTPS-проверка не прошла"
      if (serverId.isBlank()) {
        TunnelStateHolder.addLog(
          "HTTP 204 прошёл ($serverLabel, $latencyMs мс), но DNS/HTTPS не отвечает ($dnsFailureDetail) — оставляем пользовательский конфиг без зелёного статуса",
          LogLevel.WARN,
          source = LogSource.APP,
          attemptId = generation,
          category = TunnelStateHolder.categorizeCoreError(dnsFailureDetail) ?: TunnelStateHolder.CATEGORY_DNS,
        )
        syncWidgetAndTile()
        startWatchdogLoop(mixedPort, serverId, generation)
        return
      }

      if (!usedTcpDnsFallbackRetry) {
        val candidate = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
          ?: buildMergedCandidatePool().firstOrNull { it.id == serverId }
        if (candidate != null) {
          val tcpDnsConfig = SingBoxConfigBuilder.buildConfigJson(
            server = candidate,
            tunMtu = currentSettings.mtu,
            mixedProxyPort = mixedPort,
            dnsServer = currentSettings.dnsServer,
            bypassRuTraffic = currentSplitSettings.bypassRuTraffic,
            tunStack = currentSettings.tunStack,
            debugLogging = currentSettings.debugLoggingEnabled,
            useTcpRemoteDnsFallback = true,
            keepLegacyRealityFingerprint = currentSettings.keepLegacyRealityFingerprint,
            realityRecordFragment = currentSettings.realityRecordFragment || usedRecordFragmentRetry,
          )
          if (!tcpDnsConfig.isNullOrBlank()) {
            TunnelStateHolder.addLog(
              "HTTP 204 прошёл на $serverLabel ($latencyMs мс), но DNS/HTTPS не отвечает ($dnsFailureDetail) — повтор с TCP:53 DNS…",
              LogLevel.WARN,
              source = LogSource.APP,
              attemptId = generation,
              category = TunnelStateHolder.categorizeCoreError(dnsFailureDetail) ?: TunnelStateHolder.CATEGORY_DNS,
            )
            connectJob?.cancel()
            connectJob = serviceScope.launch {
              startSingBoxTunnelInternal(
                configJson = tcpDnsConfig,
                serverLabel = serverLabel,
                mixedPort = mixedPort,
                serverId = serverId,
                hopAttempt = hopAttempt,
                hopMax = hopMax,
                generation = generation,
                isReconnect = true,
                usedRecordFragmentRetry = usedRecordFragmentRetry,
                usedTcpDnsFallbackRetry = true,
              )
            }
            return
          }
        }
      }

      recordNodeFailure(serverId)
      if (hopAttempt < hopMax) {
        TunnelStateHolder.addLog(
          "DNS/HTTPS не проходит на $serverLabel [$hopAttempt/$hopMax] ($dnsFailureDetail) — Auto-Hop на следующий узел…",
          LogLevel.WARN,
          source = LogSource.APP,
          attemptId = generation,
          category = TunnelStateHolder.categorizeCoreError(dnsFailureDetail) ?: TunnelStateHolder.CATEGORY_DNS,
        )
        TunnelStateHolder.emitAutoHopTimeout(
          serverId = serverId,
          attempt = hopAttempt,
          maxAttempts = hopMax,
          generation = generation,
          strictCountryCode = currentStrictCountryCode,
        )
        runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
        connectJob?.cancel()
        connectJob = serviceScope.launch {
          performServiceAutoHop(
            failedServerId = serverId,
            attempt = hopAttempt,
            maxAttempts = hopMax,
            generation = generation,
            fromWatchdog = false,
          )
        }
      } else {
        val strictCountry = currentStrictCountryCode
        val finalError = if (strictCountry != null) {
          "${AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)} (DNS/HTTPS: $dnsFailureDetail)"
        } else {
          "Узел отвечает 204, но DNS/HTTPS не работает [$hopAttempt/$hopMax] ($dnsFailureDetail)"
        }
        TunnelStateHolder.addLog(
          finalError,
          LogLevel.ERROR,
          source = LogSource.APP,
          attemptId = generation,
          category = TunnelStateHolder.categorizeCoreError(dnsFailureDetail) ?: TunnelStateHolder.CATEGORY_DNS,
        )
        disconnectAndStop(errorMessage = finalError)
      }
    } else if (serverId.isBlank()) {
      val coreNote = if (failureDetail?.contains("SOCKS server general failure", ignoreCase = true) == true) {
        collectCoreIssueSummary(generation)
      } else {
        ""
      }
      TunnelStateHolder.addLog(
        "Проверка 204 не прошла ($serverLabel): ${failureDetail ?: "нет ответа"}$coreNote — оставляем пользовательский конфиг активным",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = generation,
        category = failureDetail?.let { TunnelStateHolder.categorizeCoreError(it) },
      )
      syncWidgetAndTile()
      verifyTunnelExitIp(mixedPort, serverId, 0L, generation)
      startWatchdogLoop(mixedPort, serverId, generation)
    } else if (hopAttempt < hopMax) {
      val coreNote = if (failureDetail?.contains("SOCKS server general failure", ignoreCase = true) == true) {
        collectCoreIssueSummary(generation)
      } else {
        ""
      }
      val rawCause = (failureDetail ?: "неизвестная ошибка проверки") + coreNote
      if (!usedRecordFragmentRetry && !currentSettings.realityRecordFragment && serverId.isNotBlank()) {
        val candidate = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
        if (candidate?.isReality == true && isRealityHandshakeDrop(rawCause)) {
          val fragmentConfig = SingBoxConfigBuilder.buildConfigJson(
            server = candidate,
            tunMtu = currentSettings.mtu,
            mixedProxyPort = mixedPort,
            dnsServer = currentSettings.dnsServer,
            bypassRuTraffic = currentSplitSettings.bypassRuTraffic,
            tunStack = currentSettings.tunStack,
            debugLogging = currentSettings.debugLoggingEnabled,
            useTcpRemoteDnsFallback = usedTcpDnsFallbackRetry,
            keepLegacyRealityFingerprint = currentSettings.keepLegacyRealityFingerprint,
            realityRecordFragment = true,
          )
          if (!fragmentConfig.isNullOrBlank()) {
            TunnelStateHolder.addLog(
              "REALITY рукопожатие прервалось на $serverLabel — повтор с record_fragment=true…",
              LogLevel.WARN,
              source = LogSource.APP,
              attemptId = generation,
            )
            connectJob?.cancel()
            connectJob = serviceScope.launch {
              startSingBoxTunnelInternal(
                configJson = fragmentConfig,
                serverLabel = serverLabel,
                mixedPort = mixedPort,
                serverId = serverId,
                hopAttempt = hopAttempt,
                hopMax = hopMax,
                generation = generation,
                isReconnect = true,
                usedRecordFragmentRetry = true,
                usedTcpDnsFallbackRetry = usedTcpDnsFallbackRetry,
              )
            }
            return
          }
        }
      }
      recordNodeFailure(serverId)
      TunnelStateHolder.addLog(
        "Сбой 204 на $serverLabel [$hopAttempt/$hopMax]: $rawCause — переключение…",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = generation,
        category = TunnelStateHolder.categorizeCoreError(rawCause) ?: TunnelStateHolder.CATEGORY_TCP,
      )
      TunnelStateHolder.emitAutoHopTimeout(
        serverId = serverId,
        attempt = hopAttempt,
        maxAttempts = hopMax,
        generation = generation,
        strictCountryCode = currentStrictCountryCode,
      )
      runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
      connectJob?.cancel()
      connectJob = serviceScope.launch {
        performServiceAutoHop(
          failedServerId = serverId,
          attempt = hopAttempt,
          maxAttempts = hopMax,
          generation = generation,
          fromWatchdog = false,
        )
      }
    } else {
      recordNodeFailure(serverId)
      val coreNote = if (failureDetail?.contains("SOCKS server general failure", ignoreCase = true) == true) {
        collectCoreIssueSummary(generation)
      } else {
        ""
      }
      val strictCountry = currentStrictCountryCode
      val detailSuffix = failureDetail?.let { " ($it$coreNote)" }.orEmpty()
      val finalError = if (strictCountry != null) {
        "${AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)}$detailSuffix"
      } else {
        "Не удалось подобрать живой канал [$hopAttempt/$hopMax]$detailSuffix"
      }
      TunnelStateHolder.addLog(
        finalError,
        LogLevel.ERROR,
        source = LogSource.APP,
        attemptId = generation,
        category = failureDetail?.let { TunnelStateHolder.categorizeCoreError(it) },
      )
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
      if (candidate.uniqueConnectionKey.isNotBlank()) {
       triedHopServerIds.add(candidate.uniqueConnectionKey)
      }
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
        debugLogging = currentSettings.debugLoggingEnabled,
        keepLegacyRealityFingerprint = currentSettings.keepLegacyRealityFingerprint,
        realityRecordFragment = currentSettings.realityRecordFragment,
      )
      if (configJson.isNullOrBlank()) {
        TunnelStateHolder.recordSessionFailedServer(candidate)
        TunnelStateHolder.markPoolServerTimeout(candidate.id)
        currentAttempt++
        continue
      }

      lastKnownExitIp = candidate.resolvedExitIp
      lastKnownExitCountry = candidate.resolvedCountryCode
      lastBytesSent = 0L
      lastBytesReceived = 0L
      val nextAttempt = currentAttempt + 1
      val reasonPrefix = if (fromWatchdog) "Watchdog Auto-Hop" else "Автоперебор ($nextAttempt/$maxAttempts)"
      TunnelStateHolder.addLog(
        "$reasonPrefix: переключение на ${candidate.effectiveCountryFlag} ${GeoIpResolver.countryNameRu(candidate.effectiveCountryCode)} (${candidate.protocolBadge})",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = generation,
      )
      TunnelStateHolder.emitAutoHopSwitched(
        server = candidate,
        attempt = nextAttempt,
        maxAttempts = maxAttempts,
        generation = generation,
        fromWatchdog = fromWatchdog,
      )
      syncWidgetAndTile()
      updateNotification("Переподключение… ($nextAttempt/$maxAttempts)")

      startSingBoxTunnelInternal(
        configJson = configJson,
        serverLabel = "${candidate.effectiveCountryFlag} ${candidate.name}".trim(),
        mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
        serverId = candidate.id,
        hopAttempt = nextAttempt,
        hopMax = maxAttempts,
        generation = generation,
        isReconnect = true,
      )
      return
    }

    val exhaustedMsg = if (strictCountry != null) {
      AutoHopSelector.noWorkingNodesInCountryMessage(strictCountry)
    } else {
      "Не удалось подобрать живой канал ($attempt/$maxAttempts) — обновите список серверов"
    }
    TunnelStateHolder.addLog(exhaustedMsg, LogLevel.ERROR, source = LogSource.APP, attemptId = generation)
    disconnectAndStop(errorMessage = exhaustedMsg)
  }

  private fun recordNodeFailure(serverId: String) {
    if (serverId.isBlank()) return
    val srv = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
    val key = srv?.uniqueConnectionKey ?: serverId
    NodeCooldownStore.instance().recordFailure(key)
  }

  private fun recordNodeSuccess(serverId: String) {
    if (serverId.isBlank()) return
    val srv = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
    val key = srv?.uniqueConnectionKey ?: serverId
    NodeCooldownStore.instance().recordSuccess(key)
  }

  private suspend fun persistLastWorkingServerById(
    serverId: String,
    latencyMs: Long,
    exitIp: String? = null,
    countryCode: String? = null,
  ) {
    if (serverId.isBlank()) return
    val server = TunnelStateHolder.getCandidatePool().firstOrNull { it.id == serverId }
      ?: buildMergedCandidatePool().firstOrNull { it.id == serverId }
      ?: return
    val verified = server.copy(
      isAvailable = true,
      verifyState = ServerVerifyState.VERIFIED,
      verifiedPingMs = if (latencyMs > 0L) latencyMs else server.verifiedPingMs,
      resolvedExitIp = exitIp ?: server.resolvedExitIp,
      resolvedCountryCode = countryCode ?: server.resolvedCountryCode,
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
              source = LogSource.APP,
              attemptId = generation,
            )
            val watchdogHopMax = if (currentIsAutoFastest) {
              AUTO_FASTEST_MAX_HOP_ATTEMPTS
            } else {
              DEFAULT_MAX_AUTO_HOP_ATTEMPTS
            }
            // Immediately clear stale green state, ping, timer, traffic, and IP before hopping!
            lastBytesSent = 0L
            lastBytesReceived = 0L
            lastKnownExitIp = null
            lastKnownExitCountry = null
            TunnelStateHolder.setReconnecting(
              regionCode = "",
              autoHopAttempt = 1,
              autoHopMaxAttempts = watchdogHopMax,
              attemptId = generation,
              targetCountryCode = currentStrictCountryCode,
              targetRegionName = currentStrictCountryCode?.let { GeoIpResolver.countryNameRu(it) } ?: "Самый быстрый",
              fromWatchdog = true,
            )
            syncWidgetAndTile()
            updateNotification("Переподключение…")

            TunnelStateHolder.emitAutoHopTimeout(
              serverId = serverId,
              attempt = 1,
              maxAttempts = watchdogHopMax,
              generation = generation,
              strictCountryCode = currentStrictCountryCode,
            )
            runCatching { subscriptionPrefsRepository.markCachedServerTimeout(serverId) }
            connectJob?.cancel()
            connectJob = serviceScope.launch {
              performServiceAutoHop(
                failedServerId = serverId,
                attempt = 1,
                maxAttempts = watchdogHopMax,
                generation = generation,
                fromWatchdog = true,
              )
            }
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

  private fun closeTunDescriptorLocked(): Boolean = synchronized(tunCloseLock) {
    val pfd = tunInterface
    tunInterface = null
    if (pfd != null) {
      runCatching { pfd.close() }
        .onFailure { TunnelStateHolder.addLog("tun close: ${it.message}", LogLevel.WARN) }
      true
    } else {
      false
    }
  }

  private fun cleanupResourcesSync(): Boolean {
    probeJob?.cancel()
    probeJob = null
    statsPollingJob?.cancel()
    statsPollingJob = null
    watchdogJob?.cancel()
    watchdogJob = null

    val subscriber = logSubscriber
    logSubscriber = null
    subscriber?.stop()

    val server = commandServer
    commandServer = null
    val hadServer = server != null
    singBoxActive = false
    if (server != null) {
      runCatching { server.closeService() }
        .onFailure { TunnelStateHolder.addLog("sing-box closeService: ${it.message}", LogLevel.WARN) }
    }
    singBoxAdapter = null

    val hadTun = closeTunDescriptorLocked()

    if (server != null) {
      runCatching { server.close() }
        .onFailure { TunnelStateHolder.addLog("sing-box close: ${it.message}", LogLevel.WARN) }
    }
    return hadServer || hadTun
  }

  private fun collectCoreIssueSummary(generation: Long): String {
    val fromSub = logSubscriber?.latestIssues.orEmpty()
    val fromHolder = TunnelStateHolder.recentCoreIssues(generation, limit = 2)
    val merged = (fromSub + fromHolder).distinct().take(2)
    return if (merged.isNotEmpty()) {
      " | причина sing-box: ${merged.joinToString(" ; ")}"
    } else {
      ""
    }
  }

  private fun syncWidgetAndTile() {
    val state = TunnelStateHolder.state.value
    val activeFlag = state.resolvedCountryFlag?.takeIf { it.isNotBlank() }
      ?: state.activeCountryFlag.takeIf { it.isNotBlank() }
      ?: "⚡"
    val activeLabel = state.resolvedCountryCode?.takeIf { it.isNotBlank() }?.let { GeoIpResolver.countryNameRu(it) }
      ?: state.activeRegionName.takeIf { it.isNotBlank() }
      ?: "Самый быстрый"
    val snapshot = WidgetStateStore.fromTunnelState(
      connectionState = state.connectionState,
      isVerified = state.isChannelVerified,
      autoHopAttempt = state.autoHopAttempt,
      autoHopMaxAttempts = state.autoHopMaxAttempts,
      flag = activeFlag,
      countryLabel = activeLabel,
      exitIp = state.exitIp,
      phaseLabel = state.phaseLabel,
      resolvedCountryCode = state.resolvedCountryCode,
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

  private suspend fun probeGenerate204Once(mixedPort: Int, timeoutMs: Long): Long? =
    probeGenerate204WithDetail(mixedPort, timeoutMs).first

  private suspend fun probeGenerate204WithDetail(mixedPort: Int, timeoutMs: Long): Pair<Long?, String?> {
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    val client = sharedProbeClient.newBuilder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", mixedPort)))
      .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(false)
      .build()
    val request = Request.Builder()
      .url(FastNodeProber.GENERATE_204_URL)
      .head()
      .build()

    var lastError: String? = null
    // Brief retry window only if local SOCKS5 socket is still binding in the first 300ms
    var attempts = 0
    while (attempts < 4) {
      val remaining = deadline - SystemClock.elapsedRealtime()
      if (remaining <= 100L) return null to (lastError ?: "Таймаут проверки (${timeoutMs} мс)")
      val start = SystemClock.elapsedRealtime()
      val outcome = runCatching {
        client.newCall(request).execute().use { response ->
          if (response.code == 204) {
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
          } else {
            lastError = "HTTP ${response.code}"
            null
          }
        }
      }
      val rtt = outcome.getOrNull()
      if (rtt != null) return rtt to null
      val err = outcome.exceptionOrNull()
      if (err != null) {
        lastError = "${err.javaClass.simpleName}: ${err.message ?: "error"}"
      }
      val isLocalBindRace = err is java.net.ConnectException && attempts < 3
      if (!isLocalBindRace) return null to lastError
      attempts++
      delay(80L)
    }
    return null to lastError
  }

  private fun probeHttpsDomainWithDetail(mixedPort: Int, timeoutMs: Long): Pair<ExitGeoInfo?, String?> {
    // Use HTTP CONNECT on local mixed-in so sing-box itself resolves the domain via remote-dns
    val client = sharedProbeClient.newBuilder()
      .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", mixedPort)))
      .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(false)
      .followRedirects(true)
      .build()
    val request = Request.Builder()
      .url(FastNodeProber.CLOUDFLARE_TRACE_URL)
      .header("User-Agent", "TapTunnel-Probe/1.0")
      .header("Cache-Control", "no-cache")
      .get()
      .build()

    return try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          return null to "HTTPS ${response.code}"
        }
        val body = response.body?.string().orEmpty()
        if (!body.contains("ip=") && !body.contains("fl=") && !body.contains("visit_scheme=")) {
          return null to "Некорректный ответ Cloudflare trace"
        }
        FastNodeProber.parseCloudflareTrace(body) to null
      }
    } catch (e: Exception) {
      null to "${e.javaClass.simpleName}: ${e.message ?: "error"}"
    }
  }

  private suspend fun verifyTunnelExitIp(
    mixedPort: Int,
    serverId: String,
    latencyMs: Long,
    generation: Long,
  ) {
    val geoTimeoutMs = 4_500L
    val geo = withTimeoutOrNull(geoTimeoutMs + 500L) {
      FastNodeProber.fetchExitGeoThroughSocks(mixedPort, geoTimeoutMs)
    }
    if (!TunnelStateHolder.isActiveAttempt(generation)) return
    if (geo != null && (!geo.exitIp.isNullOrBlank() || !geo.countryCode.isNullOrBlank())) {
      lastKnownExitIp = geo.exitIp ?: lastKnownExitIp
      lastKnownExitCountry = geo.countryCode ?: lastKnownExitCountry
      TunnelStateHolder.updateExitGeo(
        exitIp = lastKnownExitIp,
        countryCode = lastKnownExitCountry,
        attemptId = generation,
      )
      TunnelStateHolder.markPoolServerVerified(
        serverId = serverId,
        pingMs = latencyMs,
        exitIp = lastKnownExitIp,
        countryCode = lastKnownExitCountry,
      )
      persistLastWorkingServerById(serverId, latencyMs, lastKnownExitIp, lastKnownExitCountry)
      syncWidgetAndTile()
      val countryText = lastKnownExitCountry?.let { GeoIpResolver.countryNameRu(it) }.orEmpty()
      TunnelStateHolder.addLog(
        "Внешний IP через туннель: ${lastKnownExitIp ?: "—"}${if (countryText.isNotBlank()) " ($countryText / $lastKnownExitCountry)" else ""}",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = generation,
      )
    } else if (!lastKnownExitIp.isNullOrBlank() || !lastKnownExitCountry.isNullOrBlank()) {
      TunnelStateHolder.updateExitGeo(
        exitIp = lastKnownExitIp,
        countryCode = lastKnownExitCountry,
        attemptId = generation,
      )
      syncWidgetAndTile()
      val countryText = lastKnownExitCountry?.let { GeoIpResolver.countryNameRu(it) }.orEmpty()
      TunnelStateHolder.addLog(
        "GeoIP через tun0 недоступен — использованы данные пробы: ${lastKnownExitIp ?: "—"}${if (countryText.isNotBlank()) " ($countryText / $lastKnownExitCountry)" else ""}",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = generation,
      )
    } else {
      TunnelStateHolder.addLog(
        "GeoIP через туннель недоступен (cloudflare / ipinfo / ip-api / ipify)",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = generation,
      )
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
