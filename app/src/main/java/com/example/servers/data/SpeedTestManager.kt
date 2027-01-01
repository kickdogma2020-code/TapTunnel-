package com.example.servers.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.TunnelSettingsRepository
import com.example.model.LogLevel
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.vpn.LibboxRuntime
import com.example.vpn.TunnelStateHolder
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class SpeedResult(
  val serverId: String,
  val pingMs: Long?,
  val downloadMbps: Double?,
  val bytesDownloaded: Long = 0L,
  val elapsedMs: Long = 0L,
  val error: String? = null,
)

/**
 * Runs:
 * 1. Minimal single-inbound HTTP `204` checks (`https://www.gstatic.com/generate_204`)
 *    through a temporary headless `libbox` proxy (1 `mixed` inbound, 1 `outbound`, no `tun`).
 * 2. Real download throughput tests (Mbps) through a temporary headless `libbox` local HTTP
 *    mixed proxy with a strict 4-second budget per server.
 *
 * Logs concrete `libbox` and HTTP errors directly to [TunnelStateHolder] with `LogLevel.ERROR`
 * («ОШИБКА») so the user can immediately diagnose rejected JSON fields or proxy failures.
 */
class SpeedTestManager(private val context: Context) {

  companion object {
    const val PRIMARY_TEST_URL = "https://speed.cloudflare.com/__down?bytes=5000000"
    const val FALLBACK_TEST_URL = "http://cachefly.cachefly.net/10mb.test"
    const val GENERATE_204_URL = "http://connectivitycheck.gstatic.com/generate_204"
    const val API_IPIFY_URL = "https://api.ipify.org"
    const val HARD_TIMEOUT_MS = 4_000L
    const val PROBE_TIMEOUT_MS = 5_000L
    const val BATCH_PROBE_TIMEOUT_MS = 4_000L
    const val PARALLEL_BATCH_SIZE = 10
    const val MAX_PARALLEL_CANDIDATES = 40
    const val TARGET_WORKING_SERVERS = 5
    const val SEQUENTIAL_COOLDOWN_MS = 300L
    const val BATCH_COOLDOWN_MS = 120L
    const val TOP_SERVERS_COUNT = 10
    const val TOP_VERIFY_COUNT = 15
    private const val MAX_LOGGED_PROBE_ERRORS = 8

    // Serialize headless CommandServer lifetimes so libbox command sockets never clash,
    // while probing up to 10 distinct local SOCKS5 ports simultaneously inside each batch.
    private val commandServerMutex = Mutex()

    fun calculateMbps(downloadedBytes: Long, elapsedMillis: Long): Double {
      if (downloadedBytes <= 0L || elapsedMillis <= 0L) return 0.0
      return (downloadedBytes * 8.0) / (elapsedMillis / 1000.0) / 1_000_000.0
    }

    private fun findFreeLocalPort(): Int =
      ServerSocket(0).use { socket ->
        socket.reuseAddress = true
        socket.localPort
      }
  }

  private val loggedProbeErrors = AtomicInteger(0)
  private val seenErrorSignatures = Collections.synchronizedSet(mutableSetOf<String>())

  fun resetErrorLogBudget() {
    loggedProbeErrors.set(0)
    seenErrorSignatures.clear()
  }

  private fun logProbeError(
    server: VpnServer,
    stage: String,
    message: String,
    forceLog: Boolean,
    jsonSnippet: String? = null,
  ) {
    val cleanMsg = message.trim().ifBlank { "неизвестная ошибка" }
    val signature = "$stage:${cleanMsg.take(80)}"
    val shouldLog = forceLog || (
      loggedProbeErrors.get() < MAX_LOGGED_PROBE_ERRORS && seenErrorSignatures.add(signature)
    )
    if (!shouldLog) return
    loggedProbeErrors.incrementAndGet()
    val label = "${server.protocol.shortTag} ${server.host}:${server.port}"
    val snippetSuffix = if (forceLog && !jsonSnippet.isNullOrBlank()) {
      "\nJSON: ${jsonSnippet.replace("\n", " ").take(260)}"
    } else {
      ""
    }
    TunnelStateHolder.addLog(
      "[$stage] $label — $cleanMsg$snippetSuffix",
      LogLevel.ERROR,
    )
  }

  /**
   * Strict sequential real-channel check for one server at a time.
   * Ensures `closeService()`, `close()`, and a mandatory 300 ms cooldown before the next
   * `libbox` instance can start.
   */
  suspend fun probeSequentialHttp204(
    server: VpnServer,
    timeoutMs: Int = PROBE_TIMEOUT_MS.toInt(),
    logErrors: Boolean = false,
  ): Long? = probeHttp204Single(server = server, timeoutMs = timeoutMs, logErrors = logErrors)

  /**
   * Checks a batch of up to 10 servers **simultaneously** inside a single headless `libbox`
   * service where every node gets its own dedicated local SOCKS5 port (`freePort`) and disabled
   * `cache_file`. Runs all HTTP `204` probes in parallel via `coroutineScope` + `async` with a
   * strict [timeoutMs] (default `3500 ms`) budget. Cancels remaining probes in the batch
   * immediately (`cancelChildren()`) once [targetWorkingCount] working nodes respond with `204`.
   */
  suspend fun probeBatchHttp204(
    batch: List<VpnServer>,
    targetWorkingCount: Int = TARGET_WORKING_SERVERS,
    timeoutMs: Long = BATCH_PROBE_TIMEOUT_MS,
    logErrors: Boolean = false,
    onServerVerified: (suspend (VpnServer, Long) -> Unit)? = null,
  ): Map<String, Long> = withContext(Dispatchers.IO) {
    if (batch.isEmpty() || targetWorkingCount <= 0) return@withContext emptyMap()

    LibboxRuntime.ensureInitialized(context)

    val settings = runCatching { TunnelSettingsRepository(context.applicationContext).getCurrentSettings() }.getOrNull()
    val keepLegacyFp = settings?.keepLegacyRealityFingerprint ?: false
    val recordFragment = settings?.realityRecordFragment ?: false

    val validTargets = mutableListOf<Pair<VpnServer, Int>>()
    val reservedPorts = mutableSetOf<Int>()
    for (server in batch) {
      if (!SingBoxConfigBuilder.isConfigSupported(server)) continue
      val freePort = allocateUniqueFreePort(reservedPorts) ?: continue
      val singleJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(
        server = server,
        localProxyPort = freePort,
        keepLegacyRealityFingerprint = keepLegacyFp,
        realityRecordFragment = recordFragment,
      ) ?: continue
      val valid = runCatching { Libbox.checkConfig(singleJson) }.isSuccess
      if (valid) {
        reservedPorts += freePort
        validTargets += server to freePort
      } else if (logErrors) {
        logProbeError(server, "libbox.checkConfig", "Конфиг отклонён и исключён из пачки", forceLog = false)
      }
    }

    if (validTargets.isEmpty()) return@withContext emptyMap()

    val batchConfigJson = SingBoxConfigBuilder.buildBatchProbeConfigJson(
      targets = validTargets,
      keepLegacyRealityFingerprint = keepLegacyFp,
      realityRecordFragment = recordFragment,
    ) ?: return@withContext emptyMap()

    commandServerMutex.withLock {
      var commandServer: CommandServer? = null
      val adapter = HeadlessSpeedTestPlatformAdapter(context.applicationContext)
      val results = ConcurrentHashMap<String, Long>()
      val foundCounter = AtomicInteger(0)

      try {
        try {
          Libbox.checkConfig(batchConfigJson)
        } catch (e: Exception) {
          logProbeError(
            server = validTargets.first().first,
            stage = "libbox.batchConfig",
            message = "${e.javaClass.simpleName}: ${e.message}",
            forceLog = logErrors,
            jsonSnippet = batchConfigJson,
          )
          return@withLock emptyMap()
        }

        val serverInstance = Libbox.newCommandServer(adapter, adapter)
        commandServer = serverInstance
        serverInstance.start()
        try {
          serverInstance.startOrReloadService(batchConfigJson, OverrideOptions())
        } catch (e: Exception) {
          logProbeError(
            server = validTargets.first().first,
            stage = "libbox.batchStart",
            message = "${e.javaClass.simpleName}: ${e.message}",
            forceLog = logErrors,
          )
          return@withLock emptyMap()
        }

        val firstPort = validTargets.first().second
        if (!waitForLocalPort(firstPort, maxWaitMs = 900L)) {
          val detail = adapter.lastErrorMessage ?: "порт пачки 127.0.0.1:$firstPort не открылся"
          logProbeError(validTargets.first().first, "libbox.batchListen", detail, forceLog = logErrors)
          return@withLock emptyMap()
        }

        val safeTimeout = timeoutMs.coerceIn(1_500L, 6_000L)
        val probeClient = OkHttpClient.Builder()
          .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .retryOnConnectionFailure(false)
          .followRedirects(false)
          .build()

        withTimeoutOrNull(safeTimeout) {
          coroutineScope {
            val batchScopeContext = coroutineContext
            val jobs = validTargets.map { (server, port) ->
              async(Dispatchers.IO) {
                if (foundCounter.get() >= targetWorkingCount) return@async
                val latency = executeSingleBatchGenerate204(
                  baseClient = probeClient,
                  localProxyPort = port,
                  timeoutMs = safeTimeout,
                )
                if (latency != null) {
                  val currentCount = foundCounter.incrementAndGet()
                  results[server.id] = latency
                  onServerVerified?.invoke(server, latency)
                  if (currentCount >= targetWorkingCount) {
                    batchScopeContext.cancelChildren()
                  }
                }
              }
            }
            jobs.forEach { job ->
              try {
                job.await()
              } catch (_: CancellationException) {
                // Expected when targetWorkingCount is reached and siblings are cancelled immediately
              }
            }
          }
        }

        // Propagate cancellation only if our caller itself was cancelled
        coroutineContext.ensureActive()
        if (results.isEmpty() && logErrors) {
          val coreDetail = adapter.lastErrorMessage?.let { " | libbox: $it" }.orEmpty()
          logProbeError(
            server = validTargets.first().first,
            stage = "Пачка 204",
            message = "0/${validTargets.size} ответили 204 за ${safeTimeout} мс$coreDetail",
            forceLog = true,
          )
        }
        results.toMap()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logProbeError(
          server = validTargets.first().first,
          stage = "libbox.batchProbe",
          message = "${e.javaClass.simpleName}: ${e.message}",
          forceLog = logErrors,
        )
        results.toMap()
      } finally {
        commandServer?.let { srv ->
          runCatching { srv.closeService() }
          runCatching { srv.close() }
        }
        delay(BATCH_COOLDOWN_MS)
      }
    }
  }

  private fun executeSingleBatchGenerate204(
    baseClient: OkHttpClient,
    localProxyPort: Int,
    timeoutMs: Long,
  ): Long? {
    val client = baseClient.newBuilder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localProxyPort)))
      .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .build()

    val request = Request.Builder()
      .url(GENERATE_204_URL)
      .header("User-Agent", "TapTunnel-BatchProbe/1.0")
      .header("Cache-Control", "no-cache")
      .head()
      .build()

    val startNanos = System.nanoTime()
    return try {
      client.newCall(request).execute().use { response ->
        if (response.code == 204) {
          ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
        } else {
          null
        }
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun allocateUniqueFreePort(used: Set<Int>): Int? {
    repeat(6) {
      val port = runCatching { findFreeLocalPort() }.getOrNull() ?: return@repeat
      if (port in 1..65535 && port !in used) return port
    }
    return null
  }

  /**
   * Probes ONE server using a minimal headless `sing-box` config (1 `mixed` inbound on a random
   * free port, 1 `outbound`, no `tun` inbound, no complex `route.rules`).
   * Returns round-trip latency in ms if `http://connectivitycheck.gstatic.com/generate_204`
   * returns HTTP `204` or fallback `https://cp.cloudflare.com/` returns HTTP `200`/`204`.
   */
  suspend fun probeHttp204Single(
    server: VpnServer,
    timeoutMs: Int = PROBE_TIMEOUT_MS.toInt(),
    logErrors: Boolean = false,
  ): Long? = withContext(Dispatchers.IO) {
    if (!SingBoxConfigBuilder.isConfigSupported(server)) {
      if (logErrors) {
        logProbeError(server, "CONFIG", "Неподдерживаемые параметры ${server.protocol.displayName}", forceLog = true)
      }
      return@withContext null
    }

    commandServerMutex.withLock {
      val freePort = runCatching { findFreeLocalPort() }.getOrElse { e ->
        logProbeError(server, "PORT", "${e.javaClass.simpleName}: ${e.message}", forceLog = logErrors)
        return@withLock null
      }

      val settings = runCatching { TunnelSettingsRepository(context.applicationContext).getCurrentSettings() }.getOrNull()
      val configJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(
        server = server,
        localProxyPort = freePort,
        keepLegacyRealityFingerprint = settings?.keepLegacyRealityFingerprint ?: false,
        realityRecordFragment = settings?.realityRecordFragment ?: false,
      ) ?: run {
        logProbeError(server, "CONFIG", "Не удалось собрать JSON для ${server.protocol.displayName}", forceLog = logErrors)
        return@withLock null
      }

      var commandServer: CommandServer? = null
      val adapter = HeadlessSpeedTestPlatformAdapter(context.applicationContext)
      try {
        LibboxRuntime.ensureInitialized(context)

        try {
          Libbox.checkConfig(configJson)
        } catch (e: Exception) {
          logProbeError(
            server = server,
            stage = "libbox.checkConfig",
            message = "${e.javaClass.simpleName}: ${e.message}",
            forceLog = logErrors,
            jsonSnippet = configJson,
          )
          return@withLock null
        }

        val serverInstance = Libbox.newCommandServer(adapter, adapter)
        commandServer = serverInstance
        serverInstance.start()
        try {
          serverInstance.startOrReloadService(configJson, OverrideOptions())
        } catch (e: Exception) {
          logProbeError(
            server = server,
            stage = "libbox.start",
            message = "${e.javaClass.simpleName}: ${e.message}",
            forceLog = logErrors,
            jsonSnippet = configJson,
          )
          return@withLock null
        }

        if (!waitForLocalPort(freePort, maxWaitMs = 1_200L)) {
          val detail = adapter.lastErrorMessage ?: "порт 127.0.0.1:$freePort не открылся"
          logProbeError(server, "libbox.listen", detail, forceLog = logErrors)
          return@withLock null
        }

        val safeTimeout = timeoutMs.toLong().coerceIn(2_000L, 10_000L)
        executeHttp204Head(
          server = server,
          localProxyPort = freePort,
          timeoutMs = safeTimeout,
          logErrors = logErrors,
          adapter = adapter,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        logProbeError(
          server = server,
          stage = "libbox.probe",
          message = "${e.javaClass.simpleName}: ${e.message}",
          forceLog = logErrors,
          jsonSnippet = configJson,
        )
        null
      } finally {
        commandServer?.let { srv ->
          runCatching { srv.closeService() }
          runCatching { srv.close() }
        }
        delay(SEQUENTIAL_COOLDOWN_MS)
      }
    }
  }

  private fun executeHttp204Head(
    server: VpnServer,
    localProxyPort: Int,
    timeoutMs: Long,
    logErrors: Boolean,
    adapter: HeadlessSpeedTestPlatformAdapter,
  ): Long? {
    val budgetMs = timeoutMs.coerceIn(2_000L, 10_000L)
    val deadlineNanos = System.nanoTime() + budgetMs * 1_000_000L

    val targets = listOf(
      Triple(GENERATE_204_URL, "HEAD", setOf(204)),
      Triple(API_IPIFY_URL, "GET", setOf(200)),
    )

    var lastFailure: String? = null
    for ((url, method, acceptedCodes) in targets) {
      val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L)
      if (remainingMs < 500L) break

      val client = OkHttpClient.Builder()
        .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localProxyPort)))
        .connectTimeout(remainingMs, TimeUnit.MILLISECONDS)
        .readTimeout(remainingMs, TimeUnit.MILLISECONDS)
        .callTimeout(remainingMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

      val requestBuilder = Request.Builder()
        .url(url)
        .header("User-Agent", "TapTunnel-Probe/1.0")
        .header("Cache-Control", "no-cache")
      val request = if (method == "HEAD") requestBuilder.head().build() else requestBuilder.get().build()

      val startNanos = System.nanoTime()
      try {
        client.newCall(request).execute().use { response ->
          if (response.code in acceptedCodes) {
            if (url == API_IPIFY_URL) {
              val ipText = response.body?.string()?.trim().orEmpty()
              if (ipText.isBlank()) {
                lastFailure = "$url -> пустой ответ"
                return@use
              }
              TunnelStateHolder.addLog(
                "Проверен выходной IP (${server.name}): $ipText",
                LogLevel.INFO,
              )
            }
            return ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
          } else {
            lastFailure = "$url -> HTTP ${response.code}"
          }
        }
      } catch (e: Exception) {
        val coreDetail = adapter.lastErrorMessage?.let { " | libbox: $it" }.orEmpty()
        lastFailure = "$url -> ${e.javaClass.simpleName}: ${e.message}$coreDetail"
      }
    }

    logProbeError(
      server = server,
      stage = "Проверка канала",
      message = lastFailure ?: "Таймаут проверки (${budgetMs / 1000} сек)",
      forceLog = logErrors,
    )
    return null
  }

  suspend fun measureRealSpeed(server: VpnServer): SpeedResult = withContext(Dispatchers.IO) {
    if (!SingBoxConfigBuilder.isConfigSupported(server)) {
      val err = "Некорректные или неподдерживаемые параметры ${server.protocol.displayName}"
      TunnelStateHolder.addLog("[SpeedTest] ${server.name}: $err", LogLevel.ERROR)
      return@withContext SpeedResult(
        serverId = server.id,
        pingMs = server.pingMs,
        downloadMbps = null,
        error = err,
      )
    }

    commandServerMutex.withLock {
      val localPort = runCatching { findFreeLocalPort() }.getOrElse { e ->
        TunnelStateHolder.addLog("[SpeedTest] Ошибка порта: ${e.message}", LogLevel.ERROR)
        return@withLock SpeedResult(server.id, server.pingMs, null, error = e.message)
      }

      val settings = runCatching { TunnelSettingsRepository(context.applicationContext).getCurrentSettings() }.getOrNull()
      val configJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(
        server = server,
        localProxyPort = localPort,
        keepLegacyRealityFingerprint = settings?.keepLegacyRealityFingerprint ?: false,
        realityRecordFragment = settings?.realityRecordFragment ?: false,
      ) ?: return@withLock SpeedResult(server.id, server.pingMs, null, error = "Не удалось собрать конфиг")

      var commandServer: CommandServer? = null
      val adapter = HeadlessSpeedTestPlatformAdapter(context.applicationContext)
      try {
        LibboxRuntime.ensureInitialized(context)
        Libbox.checkConfig(configJson)

        val serverInstance = Libbox.newCommandServer(adapter, adapter)
        commandServer = serverInstance
        serverInstance.start()
        serverInstance.startOrReloadService(configJson, OverrideOptions())

        if (!waitForLocalPort(localPort, maxWaitMs = 1_500L)) {
          val msg = adapter.lastErrorMessage ?: "Локальный прокси libbox не запустился"
          TunnelStateHolder.addLog("[SpeedTest] ${server.name}: $msg", LogLevel.ERROR)
          return@withLock SpeedResult(server.id, server.pingMs, null, error = msg)
        }

        val client = OkHttpClient.Builder()
          .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localPort)))
          .connectTimeout(6_000L, TimeUnit.MILLISECONDS)
          .readTimeout(6_000L, TimeUnit.MILLISECONDS)
          .callTimeout(6_000L, TimeUnit.MILLISECONDS)
          .retryOnConnectionFailure(false)
          .build()

        val urls = listOf(PRIMARY_TEST_URL, FALLBACK_TEST_URL)
        var lastError: String? = null
        for (url in urls) {
          coroutineContext.ensureActive()
          val result = runDownloadThroughProxy(server, client, url)
          if (result.downloadMbps != null && result.downloadMbps > 0.0) {
            return@withLock result
          }
          lastError = result.error
        }

        val detail = adapter.lastErrorMessage?.takeIf { it.isNotBlank() }
        val finalErr = lastError ?: detail ?: "Таймаут 4 сек"
        TunnelStateHolder.addLog("[SpeedTest] ${server.name}: $finalErr", LogLevel.ERROR)
        SpeedResult(
          serverId = server.id,
          pingMs = server.pingMs,
          downloadMbps = 0.0,
          error = finalErr,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        val msg = "${e.javaClass.simpleName}: ${e.message ?: adapter.lastErrorMessage ?: "Ошибка теста скорости"}"
        TunnelStateHolder.addLog("[SpeedTest] ${server.name}: $msg", LogLevel.ERROR)
        SpeedResult(
          serverId = server.id,
          pingMs = server.pingMs,
          downloadMbps = null,
          error = msg,
        )
      } finally {
        commandServer?.let { srv ->
          runCatching { srv.closeService() }
          runCatching { srv.close() }
        }
        delay(SEQUENTIAL_COOLDOWN_MS)
      }
    }
  }

  private fun runDownloadThroughProxy(
    server: VpnServer,
    client: OkHttpClient,
    url: String,
  ): SpeedResult {
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", "TapTunnel-SpeedTest/1.0")
      .header("Cache-Control", "no-cache")
      .build()

    val startNanos = System.nanoTime()
    return try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          return SpeedResult(
            serverId = server.id,
            pingMs = server.pingMs,
            downloadMbps = null,
            error = "HTTP ${response.code}",
          )
        }
        val firstBytePingMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
        val bodyStream = response.body?.byteStream() ?: return SpeedResult(
          serverId = server.id,
          pingMs = firstBytePingMs,
          downloadMbps = null,
          error = "Пустой ответ сервера",
        )

        val transferStartNanos = System.nanoTime()
        val buffer = ByteArray(32 * 1024)
        var totalBytes = 0L

        while (true) {
          val elapsedMs = (System.nanoTime() - transferStartNanos) / 1_000_000L
          if (elapsedMs >= HARD_TIMEOUT_MS) break
          val read = bodyStream.read(buffer)
          if (read == -1) break
          totalBytes += read
        }

        val totalTransferMs = ((System.nanoTime() - transferStartNanos) / 1_000_000L).coerceAtLeast(1L)
        val mbps = calculateMbps(totalBytes, totalTransferMs)
        SpeedResult(
          serverId = server.id,
          pingMs = firstBytePingMs,
          downloadMbps = mbps,
          bytesDownloaded = totalBytes,
          elapsedMs = totalTransferMs,
        )
      }
    } catch (e: Exception) {
      SpeedResult(
        serverId = server.id,
        pingMs = server.pingMs,
        downloadMbps = null,
        error = "${e.javaClass.simpleName}: ${e.message ?: "Сбой загрузки"}",
      )
    }
  }

  private suspend fun waitForLocalPort(port: Int, maxWaitMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + maxWaitMs
    while (System.currentTimeMillis() < deadline) {
      val open = runCatching {
        Socket().use { socket ->
          socket.connect(InetSocketAddress("127.0.0.1", port), 150)
        }
      }.isSuccess
      if (open) return true
      delay(50L)
    }
    return false
  }

  /**
   * Minimal headless [PlatformInterface] & [CommandServerHandler] for temporary
   * outbound speed tests and HTTP 204 health checks without creating a TUN interface.
   */
  private class HeadlessSpeedTestPlatformAdapter(
    context: Context,
  ) : PlatformInterface, CommandServerHandler {

    @Volatile
    var lastErrorMessage: String? = null
      private set

    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = false
    override fun autoDetectInterfaceControl(fd: Int) = Unit
    override fun openTun(options: TunOptions): Int {
      throw UnsupportedOperationException("TUN is not used during headless probes")
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
      val activeNetwork = connectivityManager.activeNetwork ?: return
      val linkProps = connectivityManager.getLinkProperties(activeNetwork) ?: return
      val ifName = linkProps.interfaceName ?: return
      val ifIndex = runCatching { JavaNetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
      val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
      val isExpensive = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
      listener.updateDefaultInterface(ifName, ifIndex, isExpensive, false)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) = Unit

    override fun getInterfaces(): NetworkInterfaceIterator {
      val result = mutableListOf<LibboxNetworkInterface>()
      val all = runCatching {
        Collections.list(JavaNetworkInterface.getNetworkInterfaces())
      }.getOrDefault(emptyList())
      for (nif in all) {
        if (nif.isLoopback || !nif.isUp) continue
        val addrs = nif.interfaceAddresses.mapNotNull { ia ->
          val addr = ia.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
          "$addr/${ia.networkPrefixLength}"
        }
        if (addrs.isEmpty()) continue
        result += LibboxNetworkInterface().apply {
          index = nif.index
          name = nif.name
          mtu = runCatching { nif.mtu }.getOrDefault(1500)
          addresses = SimpleStringIterator(addrs)
          type = Libbox.InterfaceTypeOther
        }
      }
      return SimpleNetworkInterfaceIterator(result)
    }

    override fun findConnectionOwner(
      ipProtocol: Int,
      sourceAddress: String,
      sourcePort: Int,
      destinationAddress: String,
      destinationPort: Int,
    ): ConnectionOwner = ConnectionOwner()

    override fun clearDNSCache() = Unit
    override fun includeAllNetworks(): Boolean = false
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String) = Unit
    override fun sendNotification(notification: Notification) = Unit
    override fun cancelNotification(identifier: String, id: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit
    override fun tailscaleHostname(): String = ""
    override fun underAppStore(): Boolean = false
    override fun underNetworkExtension(): Boolean = false
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions): BridgeSession {
      throw UnsupportedOperationException("Bridge disabled")
    }
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() {
      throw UnsupportedOperationException("Shell disabled")
    }
    override fun lookupSFTPServer(): String {
      throw UnsupportedOperationException("SFTP disabled")
    }
    override fun lookupUser(name: String): PlatformUser {
      throw UnsupportedOperationException("User lookup disabled")
    }
    override fun openShellSession(
      user: PlatformUser,
      shell: String,
      env: StringIterator,
      workDir: String,
      cols: Int,
      rows: Int,
    ): ShellSession {
      throw UnsupportedOperationException("Shell disabled")
    }
    override fun readSystemSSHHostKey(): String {
      throw UnsupportedOperationException("SSH disabled")
    }

    override fun serviceReload() = Unit
    override fun serviceStop() = Unit
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
      available = false
      enabled = false
    }
    override fun setSystemProxyEnabled(isEnabled: Boolean) = Unit
    override fun writeDebugMessage(message: String?) {
      if (!message.isNullOrBlank() &&
        (message.contains("ERROR", ignoreCase = true) ||
          message.contains("FATAL", ignoreCase = true) ||
          message.contains("WARN", ignoreCase = true))
      ) {
        lastErrorMessage = message.take(200)
      }
    }
    override fun connectSSHAgent(): Int {
      throw UnsupportedOperationException("SSH agent disabled")
    }
    override fun triggerNativeCrash() {
      throw UnsupportedOperationException("Disabled")
    }
  }

  private class SimpleStringIterator(private val items: List<String>) : StringIterator {
    private var idx = 0
    override fun hasNext(): Boolean = idx < items.size
    override fun len(): Int = items.size
    override fun next(): String = items[idx++]
  }

  private class SimpleNetworkInterfaceIterator(
    private val items: List<LibboxNetworkInterface>,
  ) : NetworkInterfaceIterator {
    private var idx = 0
    override fun hasNext(): Boolean = idx < items.size
    override fun next(): LibboxNetworkInterface = items[idx++]
  }
}
