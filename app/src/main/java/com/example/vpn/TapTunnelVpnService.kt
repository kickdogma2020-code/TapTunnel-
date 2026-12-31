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
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.splittunnel.SplitTunnelRepository
import com.example.splittunnel.SplitTunnelSettings
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OverrideOptions
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android [VpnService] powered directly by `sing-box` 1.14 (`libbox`).
 * Receives a generated JSON configuration from [SingBoxConfigBuilder], validates it via
 * [Libbox.checkConfig], opens the system `tun` interface through [SingBoxPlatformAdapter],
 * and runs the core tunnel via [CommandServer].
 */
class TapTunnelVpnService : VpnService() {

  companion object {
    const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
    const val ACTION_CONNECT_SINGBOX = "com.example.vpn.ACTION_CONNECT_SINGBOX"
    const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
    const val ACTION_SWITCH_REGION = "com.example.vpn.ACTION_SWITCH_REGION"
    const val EXTRA_REGION_CODE = "extra_region_code"
    const val EXTRA_SINGBOX_CONFIG = "extra_singbox_config"
    const val EXTRA_SERVER_LABEL = "extra_server_label"
    const val EXTRA_MIXED_PORT = "extra_mixed_port"
    const val EXTRA_SERVER_ID = "extra_server_id"
    const val EXTRA_HOP_ATTEMPT = "extra_hop_attempt"
    const val EXTRA_HOP_MAX = "extra_hop_max"
    const val EXTRA_HOP_GENERATION = "extra_hop_generation"
    const val EXTRA_ERROR_MESSAGE = "extra_error_message"

    const val AUTO_HOP_PROBE_TIMEOUT_MS = 3_000L
    const val DEFAULT_MAX_AUTO_HOP_ATTEMPTS = 8

    private const val NOTIFICATION_CHANNEL_ID = "taptunnel_vpn_channel"
    private const val NOTIFICATION_ID = 1042

    fun connectIntent(context: Context): Intent =
      Intent(context, TapTunnelVpnService::class.java).apply { action = ACTION_CONNECT }

    fun connectSingBoxIntent(
      context: Context,
      configJson: String,
      serverLabel: String,
      mixedProxyPort: Int = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT,
      serverId: String = "",
      hopAttempt: Int = 1,
      hopMaxAttempts: Int = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
      hopGeneration: Long = 0L,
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
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private lateinit var settingsRepository: TunnelSettingsRepository
  private lateinit var splitTunnelRepository: SplitTunnelRepository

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
  private val isStopping = AtomicBoolean(false)

  private var connectJob: Job? = null
  private var probeJob: Job? = null
  private var statsPollingJob: Job? = null
  private var pingPollingJob: Job? = null
  private var lastBytesSent: Long = 0L
  private var lastBytesReceived: Long = 0L
  private var baselineTxBytes: Long = 0L
  private var baselineRxBytes: Long = 0L

  override fun onCreate() {
    super.onCreate()
    settingsRepository = TunnelSettingsRepository(applicationContext)
    splitTunnelRepository = SplitTunnelRepository(applicationContext)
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
      ACTION_CONNECT_SINGBOX -> {
        val configJson = intent.getStringExtra(EXTRA_SINGBOX_CONFIG).orEmpty()
        val serverLabel = intent.getStringExtra(EXTRA_SERVER_LABEL).orEmpty().ifBlank { "sing-box" }
        val mixedPort = intent.getIntExtra(EXTRA_MIXED_PORT, SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT)
        val serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()
        val hopAttempt = intent.getIntExtra(EXTRA_HOP_ATTEMPT, 1).coerceAtLeast(1)
        val hopMax = intent.getIntExtra(EXTRA_HOP_MAX, DEFAULT_MAX_AUTO_HOP_ATTEMPTS).coerceAtLeast(1)
        val rawGen = intent.getLongExtra(EXTRA_HOP_GENERATION, 0L)
        val generation = if (rawGen > 0L) rawGen else TunnelStateHolder.nextGeneration()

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
          val cfg = lastSingBoxConfig
          if (!cfg.isNullOrBlank()) {
            startForegroundWithNotification("Переключение туннеля…")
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
          val resolvedConfig = when {
            customConfig.startsWith("{") -> customConfig
            fallbackConfig.isNotEmpty() -> fallbackConfig
            else -> ""
          }
          if (resolvedConfig.isNotEmpty()) {
            startSingBoxTunnelInternal(
              configJson = resolvedConfig,
              serverLabel = if (customConfig.startsWith("{")) "Custom sing-box" else lastSingBoxLabel,
              mixedPort = lastMixedPort,
              serverId = if (customConfig.startsWith("{")) "" else lastServerId,
              hopAttempt = 1,
              hopMax = DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
              generation = generation,
            )
          } else {
            notifyMissingServerAndStop()
          }
        }
      }
    }
    return START_STICKY
  }

  private fun notifyMissingServerAndStop() {
    val msg = "Выберите рабочий сервер во вкладке «Серверы» или вставьте JSON-конфиг sing-box в «Параметрах»."
    TunnelStateHolder.addLog(msg, LogLevel.WARN)
    TunnelStateHolder.setError(msg)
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
      TunnelStateHolder.addLog(
        "VPN sing-box запущен: $serverLabel (прокси 127.0.0.1:$mixedPort), проверка 204 (лимит 3 сек)…",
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
        )
      } else if (TunnelStateHolder.isActiveGeneration(generation)) {
        TunnelStateHolder.setError(errorMsg)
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
      updateNotification("Канал проверен • $serverLabel")
      startPingLoop(mixedPort)
      verifyTunnelExitIp(mixedPort, generation)
    } else if (serverId.isBlank()) {
      TunnelStateHolder.addLog(
        "Проверка 204 не ответила за 3 сек ($serverLabel), продолжаем для пользовательского конфига",
        LogLevel.WARN,
      )
      startPingLoop(mixedPort)
      verifyTunnelExitIp(mixedPort, generation)
    } else if (hopAttempt < hopMax) {
      TunnelStateHolder.addLog(
        "Таймаут 204 (3 сек) на узле $serverLabel [попытка $hopAttempt/$hopMax] — автопереключение…",
        LogLevel.WARN,
      )
      TunnelStateHolder.emitAutoHopTimeout(
        serverId = serverId,
        attempt = hopAttempt,
        maxAttempts = hopMax,
        generation = generation,
      )
    } else {
      val finalError = "Не удалось подобрать живой канал за $hopMax попыток — обновите список серверов"
      TunnelStateHolder.addLog(finalError, LogLevel.ERROR)
      disconnectAndStop(errorMessage = finalError)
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
    }
    serviceScope.launch {
      cleanupResourcesSync()
      if (!errorMessage.isNullOrBlank()) {
        TunnelStateHolder.setError(errorMessage)
      } else {
        TunnelStateHolder.setDisconnected()
      }
      ServiceCompat.stopForeground(this@TapTunnelVpnService, ServiceCompat.STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  private fun cleanupResourcesSync() {
    probeJob?.cancel()
    probeJob = null
    statsPollingJob?.cancel()
    statsPollingJob = null
    pingPollingJob?.cancel()
    pingPollingJob = null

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

  private fun startPingLoop(mixedPort: Int) {
    pingPollingJob?.cancel()
    pingPollingJob = serviceScope.launch {
      while (isActive && !isStopping.get() && singBoxActive) {
        val rtt = measureTunnelPingMs(mixedPort)
        TunnelStateHolder.updatePing(rtt)
        delay(4000L)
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

  private fun measureTunnelPingMs(mixedPort: Int): Long? {
    val client = OkHttpClient.Builder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", mixedPort)))
      .connectTimeout(5000L, TimeUnit.MILLISECONDS)
      .readTimeout(5000L, TimeUnit.MILLISECONDS)
      .callTimeout(5000L, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(false)
      .build()
    val checks = listOf(
      Request.Builder().url("http://connectivitycheck.gstatic.com/generate_204").head().build() to setOf(204),
      Request.Builder().url("https://api.ipify.org").get().build() to setOf(200),
    )
    for ((request, validCodes) in checks) {
      val latency = runCatching {
        val start = SystemClock.elapsedRealtime()
        client.newCall(request).execute().use { response ->
          if (response.code in validCodes) {
            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
          } else {
            null
          }
        }
      }.getOrNull()
      if (latency != null) return latency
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
