package com.example.servers.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.servers.model.RegionGroup
import com.example.servers.model.ServerVerifyState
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class ExitGeoInfo(
  val exitIp: String? = null,
  val countryCode: String? = null,
)

data class FastProbeWinner(
  val server: VpnServer,
  val latencyMs: Long,
  val exitGeo: ExitGeoInfo = ExitGeoInfo(),
  val checkedCount: Int,
  val totalCount: Int,
)

sealed interface FastProbeOutcome {
  data class Found(val winner: FastProbeWinner) : FastProbeOutcome
  data class NoAliveNodes(
    val checkedCount: Int,
    val totalCount: Int,
    val lastError: String?,
  ) : FastProbeOutcome
  data object Cancelled : FastProbeOutcome
}

/**
 * Multi-batch parallel pre-TUN node prober using a single temporary headless `CommandServer`
 * per batch (one dedicated `127.0.0.1:<freePort>` `socks` inbound per candidate, no `tun`,
 * `experimental.cache_file.enabled = false`).
 *
 * Returns immediately upon the FIRST `HTTP 204` response matching `attemptId`, cancels all
 * sibling probes, fetches a short exit IP/country trace over the winning proxy before closing
 * the headless `CommandServer`, and records successes/failures in [NodeCooldownStore].
 */
class FastNodeProber(private val context: Context) {

  companion object {
    const val GENERATE_204_URL = "http://connectivitycheck.gstatic.com/generate_204"
    const val CLOUDFLARE_TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
    const val IP_INFO_URL = "https://ipinfo.io/json"
    const val IP_API_URL = "http://ip-api.com/json/?fields=status,countryCode,query"
    const val IPIFY_URL = "https://api.ipify.org"
    const val DEFAULT_BATCH_SIZE = 25
    const val DEFAULT_PROBE_TIMEOUT_MS = 3_500L
    const val DEFAULT_GEO_TIMEOUT_MS = 3_000L
    private const val BATCH_CLOSE_SETTLE_MS = 100L

    private val probeServerMutex = Mutex()
    private val jsonParser = Json { ignoreUnknownKeys = true }

    private fun findFreeLocalPort(): Int =
      ServerSocket(0).use { socket ->
        socket.reuseAddress = true
        socket.localPort
      }

    fun parseCloudflareTrace(body: String): ExitGeoInfo {
      var ip: String? = null
      var loc: String? = null
      body.lineSequence().forEach { line ->
        val idx = line.indexOf('=')
        if (idx <= 0) return@forEach
        val key = line.substring(0, idx).trim().lowercase()
        val value = line.substring(idx + 1).trim()
        when (key) {
          "ip" -> if (value.isNotEmpty()) ip = value
          "loc" -> if (value.length == 2 && value.all { it.isLetter() } && !value.equals("XX", ignoreCase = true)) {
            loc = value.uppercase()
          }
        }
      }
      return ExitGeoInfo(exitIp = ip, countryCode = loc)
    }

    fun parseIpApiJson(body: String): ExitGeoInfo = runCatching {
      val obj = jsonParser.parseToJsonElement(body).jsonObject
      val status = obj["status"]?.jsonPrimitive?.content?.trim().orEmpty()
      if (!status.equals("success", ignoreCase = true)) return@runCatching ExitGeoInfo()
      val ip = obj["query"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
      val code = obj["countryCode"]?.jsonPrimitive?.content?.trim()?.uppercase()
        ?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
      ExitGeoInfo(exitIp = ip, countryCode = code)
    }.getOrDefault(ExitGeoInfo())

    fun parseIpInfoJson(body: String): ExitGeoInfo = runCatching {
      val obj = jsonParser.parseToJsonElement(body).jsonObject
      val ip = obj["ip"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
      val code = obj["country"]?.jsonPrimitive?.content?.trim()?.uppercase()
        ?.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } && !it.equals("XX", ignoreCase = true) }
      ExitGeoInfo(exitIp = ip, countryCode = code)
    }.getOrDefault(ExitGeoInfo())

    private fun fetchGeoWithClient(
      baseClient: OkHttpClient,
      timeoutMs: Long,
    ): ExitGeoInfo {
      val safeTimeout = timeoutMs.coerceIn(1_000L, 6_000L)
      val deadlineNanos = System.nanoTime() + safeTimeout * 1_000_000L
      fun remainingMs(): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L
      fun clientForBudget(ms: Long): OkHttpClient = baseClient.newBuilder()
        .connectTimeout(ms, TimeUnit.MILLISECONDS)
        .readTimeout(ms, TimeUnit.MILLISECONDS)
        .callTimeout(ms, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .build()

      var ip: String? = null
      var country: String? = null

      fun merge(info: ExitGeoInfo) {
        if (ip.isNullOrBlank() && !info.exitIp.isNullOrBlank()) ip = info.exitIp
        if (country.isNullOrBlank() && !info.countryCode.isNullOrBlank()) country = info.countryCode
      }

      // 1) Cloudflare trace (HTTPS, returns ip= and loc=)
      val firstBudget = remainingMs().coerceAtMost((safeTimeout * 0.55).toLong().coerceAtLeast(1_200L))
      runCatching {
        val req = Request.Builder()
          .url(CLOUDFLARE_TRACE_URL)
          .header("User-Agent", "TapTunnel-Geo/1.0")
          .header("Cache-Control", "no-cache")
          .get()
          .build()
        clientForBudget(firstBudget).newCall(req).execute().use { resp ->
          if (resp.isSuccessful) merge(parseCloudflareTrace(resp.body?.string().orEmpty()))
        }
      }
      if (!ip.isNullOrBlank() && !country.isNullOrBlank()) return ExitGeoInfo(ip, country)

      // 2) ipinfo.io (HTTPS JSON, returns ip and country)
      val b2 = remainingMs()
      if (b2 >= 600L) {
        runCatching {
          val req = Request.Builder()
            .url(IP_INFO_URL)
            .header("User-Agent", "TapTunnel-Geo/1.0")
            .header("Cache-Control", "no-cache")
            .get()
            .build()
          clientForBudget(b2.coerceAtMost(2_500L)).newCall(req).execute().use { resp ->
            if (resp.isSuccessful) merge(parseIpInfoJson(resp.body?.string().orEmpty()))
          }
        }
      }
      if (!ip.isNullOrBlank() && !country.isNullOrBlank()) return ExitGeoInfo(ip, country)

      // 3) ip-api.com (HTTP JSON, returns query and countryCode)
      val b3 = remainingMs()
      if (b3 >= 500L) {
        runCatching {
          val req = Request.Builder()
            .url(IP_API_URL)
            .header("User-Agent", "TapTunnel-Geo/1.0")
            .header("Cache-Control", "no-cache")
            .get()
            .build()
          clientForBudget(b3.coerceAtMost(2_000L)).newCall(req).execute().use { resp ->
            if (resp.isSuccessful) merge(parseIpApiJson(resp.body?.string().orEmpty()))
          }
        }
      }
      if (!ip.isNullOrBlank() && !country.isNullOrBlank()) return ExitGeoInfo(ip, country)

      // 4) api.ipify.org (plain IP fallback if IP is still missing)
      val b4 = remainingMs()
      if (ip.isNullOrBlank() && b4 >= 450L) {
        runCatching {
          val req = Request.Builder()
            .url(IPIFY_URL)
            .header("User-Agent", "TapTunnel-Geo/1.0")
            .header("Cache-Control", "no-cache")
            .get()
            .build()
          clientForBudget(b4).newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
              val plainIp = resp.body?.string()?.trim().orEmpty()
              if (plainIp.isNotEmpty() && plainIp.length <= 45 && !plainIp.contains('<')) {
                ip = plainIp
              }
            }
          }
        }
      }

      return ExitGeoInfo(exitIp = ip, countryCode = country)
    }

    fun fetchDirectGeo(timeoutMs: Long = 3_500L): ExitGeoInfo {
      val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .build()
      return fetchGeoWithClient(client, timeoutMs)
    }

    fun fetchExitGeoThroughSocks(
      localProxyPort: Int,
      timeoutMs: Long = DEFAULT_GEO_TIMEOUT_MS,
    ): ExitGeoInfo {
      val client = OkHttpClient.Builder()
        .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localProxyPort)))
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .build()
      return fetchGeoWithClient(client, timeoutMs)
    }
  }

  suspend fun findFirstAliveNode(
    candidates: List<VpnServer>,
    attemptId: Long,
    dnsServer: String,
    debugLogging: Boolean = false,
    batchSize: Int = DEFAULT_BATCH_SIZE,
    probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
    geoTimeoutMs: Long = DEFAULT_GEO_TIMEOUT_MS,
    onProgress: (checked: Int, total: Int) -> Unit = { _, _ -> },
    onNodeFailed: (VpnServer, String?) -> Unit = { _, _ -> },
  ): FastProbeOutcome = withContext(Dispatchers.IO) {
    if (candidates.isEmpty()) {
      return@withContext FastProbeOutcome.NoAliveNodes(0, 0, "Список кандидатов пуст")
    }
    if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
      return@withContext FastProbeOutcome.Cancelled
    }

    LibboxRuntime.ensureInitialized(context)

    val safeBatchSize = batchSize.coerceIn(1, 30)
    val totalCount = candidates.size
    var checkedCount = 0
    var lastError: String? = null

    val batches = candidates.chunked(safeBatchSize)
    for ((batchIndex, rawBatch) in batches.withIndex()) {
      coroutineContext.ensureActive()
      if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
        return@withContext FastProbeOutcome.Cancelled
      }

      onProgress(checkedCount, totalCount)

      val validTargets = mutableListOf<Pair<VpnServer, Int>>()
      val reservedPorts = mutableSetOf<Int>()
      for (server in rawBatch) {
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
          return@withContext FastProbeOutcome.Cancelled
        }
        if (!SingBoxConfigBuilder.isConfigSupported(server)) {
          checkedCount++
          onNodeFailed(server, "Неподдерживаемые параметры ${server.protocol.shortTag}")
          continue
        }
        val freePort = allocateUniqueFreePort(reservedPorts)
        if (freePort == null) {
          checkedCount++
          lastError = "Не удалось выделить локальный порт для пробы"
          continue
        }
        val singleJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(server, localProxyPort = freePort, dnsServer = dnsServer)
        if (singleJson == null) {
          checkedCount++
          onNodeFailed(server, "Ошибка сборки JSON")
          continue
        }
        val checkResult = runCatching { Libbox.checkConfig(singleJson) }
        if (checkResult.isSuccess) {
          reservedPorts += freePort
          validTargets += server to freePort
        } else {
          checkedCount++
          val rawErr = checkResult.exceptionOrNull()?.message ?: "Конфиг отклонён libbox"
          lastError = rawErr
          TunnelStateHolder.addLog(
            "checkConfig ${server.protocol.shortTag} ${server.host}:${server.port} — $rawErr",
            LogLevel.WARN,
            source = LogSource.SING_BOX,
            attemptId = attemptId,
            category = TunnelStateHolder.CATEGORY_CONFIG,
          )
          NodeCooldownStore.instance().recordFailure(server.uniqueConnectionKey)
          onNodeFailed(server, rawErr)
        }
      }

      if (validTargets.isEmpty()) {
        onProgress(checkedCount, totalCount)
        continue
      }

      TunnelStateHolder.addLog(
        "Пачка #${batchIndex + 1}/${batches.size}: параллельная проверка ${validTargets.size} узлов (socks, до ${probeTimeoutMs} мс)…",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = attemptId,
      )

      val batchResult = probeSingleBatch(
        validTargets = validTargets,
        attemptId = attemptId,
        dnsServer = dnsServer,
        debugLogging = debugLogging,
        probeTimeoutMs = probeTimeoutMs,
        geoTimeoutMs = geoTimeoutMs,
      )

      when (batchResult) {
        is BatchProbeResult.Winner -> {
          val checkedAtWin = (checkedCount + validTargets.size).coerceAtMost(totalCount)
          val winnerServer = batchResult.server.copy(
            isAvailable = true,
            verifyState = ServerVerifyState.VERIFIED,
            verifiedPingMs = batchResult.latencyMs,
            resolvedExitIp = batchResult.exitGeo.exitIp ?: batchResult.server.resolvedExitIp,
            resolvedCountryCode = batchResult.exitGeo.countryCode ?: batchResult.server.resolvedCountryCode,
          )
          NodeCooldownStore.instance().recordSuccess(winnerServer.uniqueConnectionKey)
          onProgress(checkedAtWin, totalCount)
          return@withContext FastProbeOutcome.Found(
            FastProbeWinner(
              server = winnerServer,
              latencyMs = batchResult.latencyMs,
              exitGeo = batchResult.exitGeo,
              checkedCount = checkedAtWin,
              totalCount = totalCount,
            ),
          )
        }
        BatchProbeResult.Cancelled -> return@withContext FastProbeOutcome.Cancelled
        is BatchProbeResult.Failed -> {
          checkedCount = (checkedCount + validTargets.size).coerceAtMost(totalCount)
          lastError = batchResult.errorDetail ?: lastError
          for ((srv, _) in validTargets) {
            NodeCooldownStore.instance().recordFailure(srv.uniqueConnectionKey)
            onNodeFailed(srv, batchResult.errorDetail)
          }
          onProgress(checkedCount, totalCount)
        }
      }
    }

    FastProbeOutcome.NoAliveNodes(
      checkedCount = checkedCount,
      totalCount = totalCount,
      lastError = lastError,
    )
  }

  /**
   * Probes up to [perCountryLimit] best candidate nodes for each country group using temporary
   * headless `CommandServer` batches (no `tun0`). Alive countries return their winning node,
   * real HTTP 204 latency, and optional exit GeoIP as soon as the batch finishes.
   */
  suspend fun probeCountryRepresentatives(
    countryGroups: List<RegionGroup>,
    dnsServer: String,
    debugLogging: Boolean = false,
    perCountryLimit: Int = 3,
    batchSize: Int = 18,
    probeTimeoutMs: Long = 3_200L,
    geoTimeoutMs: Long = 2_400L,
    isCancelled: () -> Boolean = { false },
    onCountryResult: suspend (countryCode: String, winner: VpnServer?, latencyMs: Long?, geo: ExitGeoInfo) -> Unit,
  ) = withContext(Dispatchers.IO) {
    if (countryGroups.isEmpty() || isCancelled()) return@withContext
    LibboxRuntime.ensureInitialized(context)

    val safePerCountry = perCountryLimit.coerceIn(1, 4)
    val safeBatchSize = batchSize.coerceIn(4, 24)
    val safeTimeout = probeTimeoutMs.coerceIn(1_500L, 5_000L)

    // Build flat list of (countryCode, candidate) preserving country grouping
    val planned = mutableListOf<Pair<String, VpnServer>>()
    val emptyCountries = mutableListOf<String>()
    for (group in countryGroups) {
      val code = GeoIpResolver.sanitizeCountryCode(group.countryCode)
      val picked = group.servers
        .filter { SingBoxConfigBuilder.isConfigSupported(it) }
        .distinctBy { it.uniqueConnectionKey }
        .sortedWith(
          compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
            .thenBy { if (it.isSuspiciousLowPing) 1 else 0 }
            .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE },
        )
        .take(safePerCountry)
      if (picked.isEmpty()) {
        emptyCountries += code
      } else {
        picked.forEach { srv -> planned += code to srv }
      }
    }
    emptyCountries.forEach { code ->
      if (!isCancelled()) onCountryResult(code, null, null, ExitGeoInfo())
    }

    val settledCountries = Collections.synchronizedSet(mutableSetOf<String>())
    val batches = planned.chunked(safeBatchSize)
    for ((batchIdx, batch) in batches.withIndex()) {
      coroutineContext.ensureActive()
      if (isCancelled()) return@withContext

      val filteredBatch = batch.filter { (code, _) -> code !in settledCountries }
      if (filteredBatch.isEmpty()) continue

      val validTargets = mutableListOf<Triple<String, VpnServer, Int>>()
      val reservedPorts = mutableSetOf<Int>()
      for ((code, srv) in filteredBatch) {
        if (isCancelled()) return@withContext
        val freePort = allocateUniqueFreePort(reservedPorts) ?: continue
        val singleJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(srv, localProxyPort = freePort, dnsServer = dnsServer) ?: continue
        if (runCatching { Libbox.checkConfig(singleJson) }.isSuccess) {
          reservedPorts += freePort
          validTargets += Triple(code, srv, freePort)
        }
      }

      val batchCountries = filteredBatch.map { it.first }.distinct()
      val remainingCountries = batches.drop(batchIdx + 1).flatten().map { it.first }.toSet()
      if (validTargets.isEmpty()) {
        for (code in batchCountries) {
          if (code !in settledCountries && code !in remainingCountries) {
            settledCountries += code
            onCountryResult(code, null, null, ExitGeoInfo())
          }
        }
        continue
      }

      val serverTargets = validTargets.map { (_, srv, port) -> srv to port }
      val batchConfigJson = SingBoxConfigBuilder.buildBatchSocksProbeConfigJson(
        targets = serverTargets,
        dnsServer = dnsServer,
        debugLogging = debugLogging,
      ) ?: run {
        for (code in batchCountries) {
          if (code !in settledCountries && code !in remainingCountries) {
            settledCountries += code
            onCountryResult(code, null, null, ExitGeoInfo())
          }
        }
        continue
      }

      probeServerMutex.withLock {
        if (isCancelled()) return@withLock
        var commandServer: CommandServer? = null
        val adapter = HeadlessProbePlatformAdapter(
          context = context.applicationContext,
          attemptId = 0L,
        )
        try {
          if (runCatching { Libbox.checkConfig(batchConfigJson) }.isFailure) return@withLock
          val serverInstance = Libbox.newCommandServer(adapter, adapter)
          commandServer = serverInstance
          serverInstance.start()
          if (runCatching { serverInstance.startOrReloadService(batchConfigJson, OverrideOptions()) }.isFailure) {
            return@withLock
          }
          if (!waitForLocalPort(serverTargets.first().second, maxWaitMs = 900L)) {
            return@withLock
          }

          val baseClient = OkHttpClient.Builder()
            .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()

          val winnersByCountry = Collections.synchronizedMap(mutableMapOf<String, Triple<VpnServer, Int, Long>>())
          withTimeoutOrNull(safeTimeout) {
            coroutineScope {
              val jobs = validTargets.map { (code, srv, port) ->
                async(Dispatchers.IO) {
                  if (isCancelled() || winnersByCountry.containsKey(code)) return@async
                  val latency = executeSingleGenerate204(baseClient, port, safeTimeout).first ?: return@async
                  if (isCancelled()) return@async
                  synchronized(winnersByCountry) {
                    val prev = winnersByCountry[code]
                    if (prev == null || latency < prev.third) {
                      winnersByCountry[code] = Triple(srv, port, latency)
                    }
                  }
                }
              }
              jobs.forEach { job ->
                try {
                  job.await()
                } catch (_: CancellationException) {
                  // Expected if cancelled
                }
              }
            }
          }

          if (isCancelled()) return@withLock
          for (code in batchCountries) {
            val win = winnersByCountry[code]
            if (win != null) {
              settledCountries += code
              val (srv, port, latency) = win
              val geo = withTimeoutOrNull(geoTimeoutMs + 250L) {
                fetchExitGeoThroughSocks(port, geoTimeoutMs)
              } ?: ExitGeoInfo()
              onCountryResult(code, srv, latency, geo)
            }
          }
        } catch (_: CancellationException) {
          return@withContext
        } finally {
          commandServer?.let { srv ->
            runCatching { srv.closeService() }
            runCatching { srv.close() }
          }
          delay(BATCH_CLOSE_SETTLE_MS)
        }
      }

      // Mark countries whose candidates were all checked across remaining batches as DEAD
      for (code in batchCountries) {
        if (code !in settledCountries && code !in remainingCountries) {
          settledCountries += code
          onCountryResult(code, null, null, ExitGeoInfo())
        }
      }
    }
  }

  private sealed interface BatchProbeResult {
    data class Winner(
      val server: VpnServer,
      val latencyMs: Long,
      val exitGeo: ExitGeoInfo,
    ) : BatchProbeResult
    data class Failed(val errorDetail: String?) : BatchProbeResult
    data object Cancelled : BatchProbeResult
  }

  private suspend fun probeSingleBatch(
    validTargets: List<Pair<VpnServer, Int>>,
    attemptId: Long,
    dnsServer: String,
    debugLogging: Boolean,
    probeTimeoutMs: Long,
    geoTimeoutMs: Long,
  ): BatchProbeResult {
    val batchConfigJson = SingBoxConfigBuilder.buildBatchSocksProbeConfigJson(
      targets = validTargets,
      dnsServer = dnsServer,
      debugLogging = debugLogging,
    ) ?: return BatchProbeResult.Failed("Не удалось собрать batch JSON")

    return probeServerMutex.withLock {
      if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
        return@withLock BatchProbeResult.Cancelled
      }
      var commandServer: CommandServer? = null
      val adapter = HeadlessProbePlatformAdapter(
        context = context.applicationContext,
        attemptId = attemptId,
      )
      try {
        try {
          Libbox.checkConfig(batchConfigJson)
        } catch (e: Exception) {
          val msg = "${e.javaClass.simpleName}: ${e.message}"
          TunnelStateHolder.addLog(
            "batch checkConfig: $msg",
            LogLevel.ERROR,
            source = LogSource.SING_BOX,
            attemptId = attemptId,
            category = TunnelStateHolder.CATEGORY_CONFIG,
          )
          return@withLock BatchProbeResult.Failed(msg)
        }

        val serverInstance = Libbox.newCommandServer(adapter, adapter)
        commandServer = serverInstance
        serverInstance.start()
        try {
          serverInstance.startOrReloadService(batchConfigJson, OverrideOptions())
        } catch (e: Exception) {
          val msg = "${e.javaClass.simpleName}: ${e.message}"
          TunnelStateHolder.addLog(
            "batch startOrReloadService: $msg",
            LogLevel.ERROR,
            source = LogSource.SING_BOX,
            attemptId = attemptId,
            category = TunnelStateHolder.categorizeCoreError(msg),
          )
          return@withLock BatchProbeResult.Failed(msg)
        }

        if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
          return@withLock BatchProbeResult.Cancelled
        }

        val firstPort = validTargets.first().second
        if (!waitForLocalPort(firstPort, maxWaitMs = 900L)) {
          val detail = adapter.lastErrorMessage ?: "Локальный SOCKS5 порт 127.0.0.1:$firstPort не открылся"
          TunnelStateHolder.addLog(
            "batch listen: $detail",
            LogLevel.ERROR,
            source = LogSource.SING_BOX,
            attemptId = attemptId,
            category = TunnelStateHolder.categorizeCoreError(detail),
          )
          return@withLock BatchProbeResult.Failed(detail)
        }

        val safeTimeout = probeTimeoutMs.coerceIn(1_500L, 6_000L)
        val winnerRef = AtomicReference<Triple<VpnServer, Int, Long>?>(null)
        val winnerDeferred = CompletableDeferred<Triple<VpnServer, Int, Long>?>()
        val lastProbeErr = AtomicReference<String?>(null)

        val baseClient = OkHttpClient.Builder()
          .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .retryOnConnectionFailure(false)
          .followRedirects(false)
          .build()

        withTimeoutOrNull(safeTimeout) {
          coroutineScope {
            val batchScopeCtx = coroutineContext
            val jobs = validTargets.map { (server, port) ->
              async(Dispatchers.IO) {
                if (!TunnelStateHolder.isActiveAttempt(attemptId) || winnerRef.get() != null) {
                  return@async
                }
                val res = executeSingleGenerate204(baseClient, port, safeTimeout)
                val latency = res.first
                if (latency != null) {
                  if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@async
                  val triple = Triple(server, port, latency)
                  if (winnerRef.compareAndSet(null, triple)) {
                    winnerDeferred.complete(triple)
                    batchScopeCtx.cancelChildren()
                  }
                } else if (!res.second.isNullOrBlank()) {
                  lastProbeErr.compareAndSet(null, res.second)
                }
              }
            }
            jobs.forEach { job ->
              try {
                job.await()
              } catch (_: CancellationException) {
                // Expected as soon as the first winner cancels sibling probes.
              }
            }
            if (!winnerDeferred.isCompleted) {
              winnerDeferred.complete(null)
            }
          }
        }

        coroutineContext.ensureActive()
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
          return@withLock BatchProbeResult.Cancelled
        }

        val winner = winnerRef.get()
        if (winner != null) {
          val (winServer, winPort, winLatency) = winner
          // One short exit IP/country trace over the winning proxy BEFORE closing CommandServer.
          val geo = withTimeoutOrNull(geoTimeoutMs + 300L) {
            fetchExitGeoThroughSocks(winPort, geoTimeoutMs)
          } ?: ExitGeoInfo()
          val geoText = buildString {
            if (!geo.countryCode.isNullOrBlank()) append("страна=${geo.countryCode}")
            if (!geo.exitIp.isNullOrBlank()) {
              if (isNotEmpty()) append(", ")
              append("ip=${geo.exitIp}")
            }
          }.ifBlank { "GeoIP недоступен" }
          TunnelStateHolder.addLog(
            "Найден живой узел: ${winServer.protocol.shortTag} ${winServer.host}:${winServer.port} (${winLatency} мс, $geoText)",
            LogLevel.INFO,
            source = LogSource.APP,
            attemptId = attemptId,
          )
          BatchProbeResult.Winner(winServer, winLatency, geo)
        } else {
          val rawCore = adapter.lastErrorMessage?.takeIf { it.isNotBlank() }
          val rawProbe = lastProbeErr.get()?.takeIf { it.isNotBlank() }
          val extraCore = if (rawProbe?.contains("SOCKS server general failure", ignoreCase = true) == true) {
            TunnelStateHolder.recentCoreIssues(attemptId, limit = 2)
              .takeIf { it.isNotEmpty() }
              ?.joinToString(" ; ")
          } else {
            null
          }
          val detail = listOfNotNull(
            rawCore?.let { "libbox: $it" },
            rawProbe?.let { "probe: $it" },
            extraCore?.let { "причина sing-box: $it" },
          ).joinToString(" | ").ifBlank { "0/${validTargets.size} узлов ответили HTTP 204 за ${safeTimeout} мс" }
          TunnelStateHolder.addLog(
            "Пачка не дала живых узлов: $detail",
            LogLevel.WARN,
            source = LogSource.APP,
            attemptId = attemptId,
            category = TunnelStateHolder.categorizeCoreError(detail) ?: TunnelStateHolder.CATEGORY_TCP,
          )
          BatchProbeResult.Failed(detail)
        }
      } catch (e: CancellationException) {
        BatchProbeResult.Cancelled
      } catch (e: Exception) {
        val msg = "${e.javaClass.simpleName}: ${e.message}"
        TunnelStateHolder.addLog(
          "Ошибка пачечного подбора: $msg",
          LogLevel.ERROR,
          source = LogSource.APP,
          attemptId = attemptId,
          category = TunnelStateHolder.categorizeCoreError(msg),
        )
        BatchProbeResult.Failed(msg)
      } finally {
        commandServer?.let { srv ->
          runCatching { srv.closeService() }
          runCatching { srv.close() }
        }
        delay(BATCH_CLOSE_SETTLE_MS)
      }
    }
  }

  private fun executeSingleGenerate204(
    baseClient: OkHttpClient,
    localProxyPort: Int,
    timeoutMs: Long,
  ): Pair<Long?, String?> {
    val client = baseClient.newBuilder()
      .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localProxyPort)))
      .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .build()
    val request = Request.Builder()
      .url(GENERATE_204_URL)
      .header("User-Agent", "TapTunnel-FastProbe/1.0")
      .header("Cache-Control", "no-cache")
      .head()
      .build()

    val startNanos = System.nanoTime()
    return try {
      client.newCall(request).execute().use { response ->
        if (response.code == 204) {
          ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L) to null
        } else {
          null to "HTTP ${response.code}"
        }
      }
    } catch (e: Exception) {
      null to "${e.javaClass.simpleName}: ${e.message ?: "error"}"
    }
  }

  private fun allocateUniqueFreePort(used: Set<Int>): Int? {
    repeat(8) {
      val port = runCatching { findFreeLocalPort() }.getOrNull() ?: return@repeat
      if (port in 1..65535 && port !in used) return port
    }
    return null
  }

  private suspend fun waitForLocalPort(port: Int, maxWaitMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + maxWaitMs
    while (System.currentTimeMillis() < deadline) {
      val open = runCatching {
        Socket().use { socket ->
          socket.connect(InetSocketAddress("127.0.0.1", port), 120)
        }
      }.isSuccess
      if (open) return true
      delay(40L)
    }
    return false
  }

  private class HeadlessProbePlatformAdapter(
    context: Context,
    private val attemptId: Long,
  ) : PlatformInterface, CommandServerHandler {

    @Volatile
    var lastErrorMessage: String? = null
      private set

    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = false
    override fun autoDetectInterfaceControl(fd: Int) = Unit
    override fun openTun(options: TunOptions): Int {
      throw UnsupportedOperationException("TUN is disabled during headless fast probe")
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
          addresses = ProbeStringIterator(addrs)
          type = Libbox.InterfaceTypeOther
        }
      }
      return ProbeNetworkInterfaceIterator(result)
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
      val clean = message?.trim().orEmpty()
      if (clean.isEmpty()) return
      val upper = clean.uppercase()
      val level = when {
        upper.contains("ERROR") || upper.contains("FATAL") -> LogLevel.ERROR
        upper.contains("WARN") -> LogLevel.WARN
        else -> LogLevel.INFO
      }
      if (level != LogLevel.INFO) {
        lastErrorMessage = clean.take(220)
      }
      if (TunnelStateHolder.isActiveAttempt(attemptId)) {
        TunnelStateHolder.addLog(
          message = clean,
          level = level,
          source = LogSource.SING_BOX,
          attemptId = attemptId,
          category = TunnelStateHolder.categorizeCoreError(clean),
        )
      }
    }

    override fun connectSSHAgent(): Int {
      throw UnsupportedOperationException("SSH agent disabled")
    }
    override fun triggerNativeCrash() {
      throw UnsupportedOperationException("Disabled")
    }
  }

  private class ProbeStringIterator(private val items: List<String>) : StringIterator {
    private var idx = 0
    override fun hasNext(): Boolean = idx < items.size
    override fun len(): Int = items.size
    override fun next(): String = items[idx++]
  }

  private class ProbeNetworkInterfaceIterator(
    private val items: List<LibboxNetworkInterface>,
  ) : NetworkInterfaceIterator {
    private var idx = 0
    override fun hasNext(): Boolean = idx < items.size
    override fun next(): LibboxNetworkInterface = items[idx++]
  }
}
