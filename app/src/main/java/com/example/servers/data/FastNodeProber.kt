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
import com.example.vpn.LibboxLogSubscriber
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
  val speedKbps: Long? = null,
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
    const val SPEED_TEST_PRIMARY_URL = "https://speed.cloudflare.com/__down?bytes=131072"
    const val SPEED_TEST_FALLBACK_URL = "https://proof.ovh.net/files/1Mb.dat"
    const val SPEED_TEST_TARGET_BYTES = 131_072
    const val SPEED_TEST_TIMEOUT_MS = 2_800L
    const val MIN_FAST_SPEED_KBPS = VpnServer.MIN_FAST_SPEED_KBPS
    const val MAX_QUALIFIED_PING_MS = 300L
    const val DEFAULT_PER_COUNTRY_LIMIT = 8
    const val IP_INFO_URL = "https://ipinfo.io/json"
    const val IP_API_URL = "http://ip-api.com/json/?fields=status,countryCode,query"
    const val IPIFY_URL = "https://api.ipify.org"
    const val DEFAULT_BATCH_SIZE = 25
    const val DEFAULT_PROBE_TIMEOUT_MS = 3_500L
    const val DEFAULT_GEO_TIMEOUT_MS = 3_000L
    private const val MIN_SPEED_TEST_BYTES = 4_096
    private const val BATCH_CLOSE_SETTLE_MS = 100L

    private val probeServerMutex = Mutex()
    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val sharedBaseOkHttpClient: OkHttpClient by lazy {
      OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .build()
    }

    fun currentNetworkType(context: Context): String {
      val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return "OTHER"
      val network = cm.activeNetwork ?: return "OTHER"
      val caps = cm.getNetworkCapabilities(network) ?: return "OTHER"
      return when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
        else -> "OTHER"
      }
    }

    fun formatSpeedSuffix(speedKbps: Long?): String = when {
      speedKbps == null -> "скорость: таймаут"
      speedKbps < MIN_FAST_SPEED_KBPS -> "медленный $speedKbps КБ/с"
      speedKbps >= 1024L -> String.format(java.util.Locale.US, "%.1f Мбит/с", speedKbps * 8.0 / 1000.0)
      else -> "$speedKbps КБ/с"
    }

    fun miniSpeedTestThroughSocks(
      localProxyPort: Int,
      targetBytes: Int = SPEED_TEST_TARGET_BYTES,
      timeoutMs: Long = SPEED_TEST_TIMEOUT_MS,
      baseClient: OkHttpClient = sharedBaseOkHttpClient,
    ): Long? {
      val safeTimeout = timeoutMs.coerceIn(1_200L, 4_000L)
      val safeTarget = targetBytes.coerceIn(65_536, 262_144)
      val overallDeadlineNanos = System.nanoTime() + safeTimeout * 1_000_000L
      val urls = listOf(SPEED_TEST_PRIMARY_URL, SPEED_TEST_FALLBACK_URL)

      for (url in urls) {
        val remainingMs = (overallDeadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingMs < 700L) break
        val attemptTimeout = remainingMs.coerceAtMost(2_400L)
        val client = baseClient.newBuilder()
          .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", localProxyPort)))
          .connectTimeout(attemptTimeout, TimeUnit.MILLISECONDS)
          .readTimeout(attemptTimeout, TimeUnit.MILLISECONDS)
          .callTimeout(attemptTimeout, TimeUnit.MILLISECONDS)
          .retryOnConnectionFailure(false)
          .followRedirects(true)
          .build()

        val reqBuilder = Request.Builder()
          .url(url)
          .header("User-Agent", "TapTunnel-SpeedProbe/1.0")
          .header("Cache-Control", "no-cache")
          .get()
        if (url == SPEED_TEST_FALLBACK_URL) {
          reqBuilder.header("Range", "bytes=0-${safeTarget - 1}")
        }

        val kbps = runCatching {
          val startNanos = System.nanoTime()
          client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) return@use null
            val stream = resp.body?.byteStream() ?: return@use null
            val buffer = ByteArray(8 * 1024)
            var totalRead = 0
            while (totalRead < safeTarget && System.nanoTime() < overallDeadlineNanos) {
              val toRead = minOf(buffer.size, safeTarget - totalRead)
              val read = stream.read(buffer, 0, toRead)
              if (read <= 0) break
              totalRead += read
            }
            if (totalRead < MIN_SPEED_TEST_BYTES) return@use null
            val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
            val measured = ((totalRead.toDouble() / 1024.0) / (elapsedMs.toDouble() / 1000.0)).toLong()
            measured.coerceAtLeast(1L)
          }
        }.getOrNull()

        if (kbps != null && kbps > 0L) return kbps
      }
      return null
    }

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
      val client = sharedBaseOkHttpClient.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .build()
      return fetchGeoWithClient(client, timeoutMs)
    }

    fun fetchExitGeoThroughSocks(
      localProxyPort: Int,
      timeoutMs: Long = DEFAULT_GEO_TIMEOUT_MS,
    ): ExitGeoInfo {
      val client = sharedBaseOkHttpClient.newBuilder()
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
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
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
    var bestDeferredFallback: FastProbeWinner? = null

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
        val singleJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(
          server = server,
          localProxyPort = freePort,
          dnsServer = dnsServer,
          keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
          realityRecordFragment = realityRecordFragment,
        )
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

      val hasRemainingBatches = batchIndex < batches.lastIndex
      val batchResult = probeSingleBatch(
        validTargets = validTargets,
        attemptId = attemptId,
        dnsServer = dnsServer,
        debugLogging = debugLogging,
        keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
        realityRecordFragment = realityRecordFragment,
        probeTimeoutMs = probeTimeoutMs,
        geoTimeoutMs = geoTimeoutMs,
        hasRemainingBatches = hasRemainingBatches,
      )

      when (batchResult) {
        is BatchProbeResult.Winner -> {
          val checkedAtWin = (checkedCount + validTargets.size).coerceAtMost(totalCount)
          val candidateWinner = buildProbeWinner(
            server = batchResult.server,
            latencyMs = batchResult.latencyMs,
            exitGeo = batchResult.exitGeo,
            speedKbps = batchResult.speedKbps,
            checkedCount = checkedAtWin,
            totalCount = totalCount,
          )
          val chosenWinner = if (!isWinnerQualifiedFast(candidateWinner) &&
            bestDeferredFallback != null &&
            isBetterWinner(bestDeferredFallback, candidateWinner)
          ) {
            bestDeferredFallback.copy(checkedCount = checkedAtWin, totalCount = totalCount)
          } else {
            candidateWinner
          }
          NodeCooldownStore.instance().recordSuccess(chosenWinner.server.uniqueConnectionKey)
          onProgress(checkedAtWin, totalCount)
          return@withContext FastProbeOutcome.Found(chosenWinner)
        }
        is BatchProbeResult.DeferredFallback -> {
          checkedCount = (checkedCount + validTargets.size).coerceAtMost(totalCount)
          val candidateFallback = buildProbeWinner(
            server = batchResult.server,
            latencyMs = batchResult.latencyMs,
            exitGeo = batchResult.exitGeo,
            speedKbps = batchResult.speedKbps,
            checkedCount = checkedCount,
            totalCount = totalCount,
          )
          if (isBetterWinner(candidateFallback, bestDeferredFallback)) {
            bestDeferredFallback = candidateFallback
          }
          for ((srv, _) in validTargets) {
            if (srv.id != batchResult.server.id) {
              NodeCooldownStore.instance().recordFailure(srv.uniqueConnectionKey)
              onNodeFailed(srv, "Не опередил порог отбора")
            }
          }
          onProgress(checkedCount, totalCount)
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

    if (bestDeferredFallback != null) {
      val fallbackWinner = bestDeferredFallback.copy(checkedCount = checkedCount, totalCount = totalCount)
      NodeCooldownStore.instance().recordSuccess(fallbackWinner.server.uniqueConnectionKey)
      TunnelStateHolder.addLog(
        "Быстрых узлов (<=${MAX_QUALIFIED_PING_MS} мс и >=${MIN_FAST_SPEED_KBPS} КБ/с) не найдено — выбран резервный: ${fallbackWinner.server.protocol.shortTag} ${fallbackWinner.server.host}:${fallbackWinner.server.port} (${fallbackWinner.latencyMs} мс • ${formatSpeedSuffix(fallbackWinner.speedKbps)})",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = attemptId,
      )
      return@withContext FastProbeOutcome.Found(fallbackWinner)
    }

    FastProbeOutcome.NoAliveNodes(
      checkedCount = checkedCount,
      totalCount = totalCount,
      lastError = lastError,
    )
  }

  private fun buildProbeWinner(
    server: VpnServer,
    latencyMs: Long,
    exitGeo: ExitGeoInfo,
    speedKbps: Long?,
    checkedCount: Int,
    totalCount: Int,
  ): FastProbeWinner {
    val updatedServer = server.copy(
      isAvailable = true,
      verifyState = ServerVerifyState.VERIFIED,
      verifiedPingMs = latencyMs,
      downloadKbps = speedKbps ?: server.downloadKbps,
      downloadMbps = speedKbps?.let { it * 8.0 / 1000.0 } ?: server.downloadMbps,
      resolvedExitIp = exitGeo.exitIp ?: server.resolvedExitIp,
      resolvedCountryCode = exitGeo.countryCode ?: server.resolvedCountryCode,
    )
    return FastProbeWinner(
      server = updatedServer,
      latencyMs = latencyMs,
      exitGeo = exitGeo,
      checkedCount = checkedCount,
      totalCount = totalCount,
      speedKbps = speedKbps,
    )
  }

  private fun isWinnerQualifiedFast(winner: FastProbeWinner): Boolean =
    winner.speedKbps != null &&
      winner.speedKbps >= MIN_FAST_SPEED_KBPS &&
      winner.latencyMs <= MAX_QUALIFIED_PING_MS

  private fun isBetterWinner(candidate: FastProbeWinner, existing: FastProbeWinner?): Boolean {
    if (existing == null) return true
    val candQualified = isWinnerQualifiedFast(candidate)
    val existQualified = isWinnerQualifiedFast(existing)
    if (candQualified != existQualified) return candQualified
    val candFast = candidate.speedKbps != null && candidate.speedKbps >= MIN_FAST_SPEED_KBPS
    val existFast = existing.speedKbps != null && existing.speedKbps >= MIN_FAST_SPEED_KBPS
    if (candFast != existFast) return candFast
    val candSpeed = candidate.speedKbps ?: -1L
    val existSpeed = existing.speedKbps ?: -1L
    if (candSpeed != existSpeed && (candidate.speedKbps != null || existing.speedKbps != null)) {
      return candSpeed > existSpeed
    }
    return candidate.latencyMs < existing.latencyMs
  }

  private data class ProbeHit(
    val server: VpnServer,
    val port: Int,
    val latencyMs: Long,
    val speedKbps: Long?,
  ) {
    val isFast: Boolean get() = speedKbps != null && speedKbps >= MIN_FAST_SPEED_KBPS
    val isQualifiedFast: Boolean get() = isFast && latencyMs <= MAX_QUALIFIED_PING_MS
  }

  private fun isBetterHit(candidate: ProbeHit, existing: ProbeHit?): Boolean {
    if (existing == null) return true
    if (candidate.isQualifiedFast != existing.isQualifiedFast) return candidate.isQualifiedFast
    if (candidate.isFast != existing.isFast) return candidate.isFast
    val candSpeed = candidate.speedKbps ?: -1L
    val existSpeed = existing.speedKbps ?: -1L
    if (candSpeed != existSpeed && (candidate.speedKbps != null || existing.speedKbps != null)) {
      return candSpeed > existSpeed
    }
    return candidate.latencyMs < existing.latencyMs
  }

  /**
   * Probes up to [perCountryLimit] best candidate nodes (default 8) for each country group using
   * temporary headless `CommandServer` batches (no `tun0`). Runs a short mini speed test after
   * `HTTP 204`, stops probing a country as soon as its first fast (`>= 80 КБ/с`) node is found,
   * and falls back to the best slow node if no fast node exists for that country.
   */
  suspend fun probeCountryRepresentatives(
    countryGroups: List<RegionGroup>,
    dnsServer: String,
    debugLogging: Boolean = false,
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
    perCountryLimit: Int = DEFAULT_PER_COUNTRY_LIMIT,
    batchSize: Int = 18,
    probeTimeoutMs: Long = 3_200L,
    geoTimeoutMs: Long = 2_400L,
    isCancelled: () -> Boolean = { false },
    onNodeOutcome: (VpnServer, Boolean) -> Unit = { _, _ -> },
    onCountryResult: suspend (countryCode: String, winner: VpnServer?, latencyMs: Long?, geo: ExitGeoInfo, speedKbps: Long?) -> Unit,
  ) = withContext(Dispatchers.IO) {
    if (countryGroups.isEmpty() || isCancelled()) return@withContext
    LibboxRuntime.ensureInitialized(context)

    val safePerCountry = perCountryLimit.coerceIn(1, 8)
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
            .thenBy { it.isSlowSpeed }
            .thenBy { if (it.isSuspiciousLowPing) 1 else 0 }
            .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE }
            .thenByDescending { it.effectiveSpeedKbps ?: -1L },
        )
        .take(safePerCountry)
      if (picked.isEmpty()) {
        emptyCountries += code
      } else {
        picked.forEach { srv -> planned += code to srv }
      }
    }
    emptyCountries.forEach { code ->
      if (!isCancelled()) onCountryResult(code, null, null, ExitGeoInfo(), null)
    }

    val settledCountries = Collections.synchronizedSet(mutableSetOf<String>())
    val bestByCountry = Collections.synchronizedMap(mutableMapOf<String, Pair<ProbeHit, ExitGeoInfo>>())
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
        val singleJson = SingBoxConfigBuilder.buildSpeedTestConfigJson(
          server = srv,
          localProxyPort = freePort,
          dnsServer = dnsServer,
          keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
          realityRecordFragment = realityRecordFragment,
        ) ?: continue
        if (runCatching { Libbox.checkConfig(singleJson) }.isSuccess) {
          reservedPorts += freePort
          validTargets += Triple(code, srv, freePort)
        } else {
          onNodeOutcome(srv, false)
        }
      }

      val batchCountries = filteredBatch.map { it.first }.distinct()
      val remainingCountries = batches.drop(batchIdx + 1).flatten().map { it.first }.toSet()
      if (validTargets.isEmpty()) {
        for (code in batchCountries) {
          if (code !in settledCountries && code !in remainingCountries) {
            settledCountries += code
            val best = bestByCountry[code]
            if (best != null) {
              onCountryResult(code, best.first.server, best.first.latencyMs, best.second, best.first.speedKbps)
            } else {
              onCountryResult(code, null, null, ExitGeoInfo(), null)
            }
          }
        }
        continue
      }

      val serverTargets = validTargets.map { (_, srv, port) -> srv to port }
      val batchConfigJson = SingBoxConfigBuilder.buildBatchSocksProbeConfigJson(
        targets = serverTargets,
        dnsServer = dnsServer,
        debugLogging = debugLogging,
        keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
        realityRecordFragment = realityRecordFragment,
      ) ?: run {
        for (code in batchCountries) {
          if (code !in settledCountries && code !in remainingCountries) {
            settledCountries += code
            val best = bestByCountry[code]
            if (best != null) {
              onCountryResult(code, best.first.server, best.first.latencyMs, best.second, best.first.speedKbps)
            } else {
              onCountryResult(code, null, null, ExitGeoInfo(), null)
            }
          }
        }
        continue
      }

      probeServerMutex.withLock {
        if (isCancelled()) return@withLock
        var commandServer: CommandServer? = null
        var logSubscriber: LibboxLogSubscriber? = null
        val countrySummary = batchCountries.take(4).joinToString(",")
        val adapter = HeadlessProbePlatformAdapter(
          context = context.applicationContext,
          attemptId = 0L,
        )
        try {
          if (runCatching { Libbox.checkConfig(batchConfigJson) }.isFailure) return@withLock
          val serverInstance = Libbox.newCommandServer(adapter, adapter)
          commandServer = serverInstance
          serverInstance.start()
          logSubscriber = LibboxLogSubscriber(
            attemptIdProvider = { TunnelStateHolder.currentAttemptId },
            debugLoggingEnabled = debugLogging,
            contextTag = "check:$countrySummary",
            maxEntries = 12,
            isAttemptStillActive = { !isCancelled() },
          ).also { it.start() }
          if (runCatching { serverInstance.startOrReloadService(batchConfigJson, OverrideOptions()) }.isFailure) {
            return@withLock
          }
          if (!waitForLocalPort(serverTargets.first().second, maxWaitMs = 900L)) {
            return@withLock
          }

          val baseClient = sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()

          val batchHits = Collections.synchronizedMap(mutableMapOf<String, ProbeHit>())
          val fastCountriesInBatch = Collections.synchronizedSet(mutableSetOf<String>())
          withTimeoutOrNull(safeTimeout + SPEED_TEST_TIMEOUT_MS) {
            coroutineScope {
              val jobs = validTargets.map { (code, srv, port) ->
                async(Dispatchers.IO) {
                  if (isCancelled() || code in settledCountries || code in fastCountriesInBatch) return@async
                  val latency = executeSingleGenerate204(baseClient, port, safeTimeout).first
                  if (latency == null) {
                    onNodeOutcome(srv, false)
                    return@async
                  }
                  if (isCancelled() || code in fastCountriesInBatch) return@async
                  val speedKbps = miniSpeedTestThroughSocks(port, timeoutMs = 2_200L, baseClient = baseClient)
                  onNodeOutcome(srv, true)
                  val hit = ProbeHit(srv, port, latency, speedKbps)
                  synchronized(batchHits) {
                    val prev = batchHits[code]
                    if (isBetterHit(hit, prev)) {
                      batchHits[code] = hit
                    }
                    if (hit.isFast) {
                      fastCountriesInBatch += code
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
            val hit = batchHits[code] ?: continue
            val existing = bestByCountry[code]?.first
            if (isBetterHit(hit, existing)) {
              val geo = withTimeoutOrNull(geoTimeoutMs + 250L) {
                fetchExitGeoThroughSocks(hit.port, geoTimeoutMs)
              } ?: ExitGeoInfo()
              bestByCountry[code] = hit to geo
            }
            if (hit.isFast && code !in settledCountries) {
              settledCountries += code
              val best = bestByCountry[code] ?: (hit to ExitGeoInfo())
              TunnelStateHolder.addLog(
                "Страна $code: быстрый узел ${best.first.server.host}:${best.first.server.port} (${best.first.latencyMs} мс • ${formatSpeedSuffix(best.first.speedKbps)})",
                LogLevel.INFO,
                source = LogSource.APP,
              )
              onCountryResult(code, best.first.server, best.first.latencyMs, best.second, best.first.speedKbps)
            }
          }
        } catch (_: CancellationException) {
          return@withContext
        } finally {
          logSubscriber?.stop()
          commandServer?.let { srv ->
            runCatching { srv.closeService() }
            runCatching { srv.close() }
          }
          delay(BATCH_CLOSE_SETTLE_MS)
        }
      }

      // Finalize countries with no more candidates in remaining batches (emit slow fallback if found, else DEAD)
      for (code in batchCountries) {
        if (code !in settledCountries && code !in remainingCountries) {
          settledCountries += code
          val best = bestByCountry[code]
          if (best != null) {
            TunnelStateHolder.addLog(
              "Страна $code: резервный узел ${best.first.server.host}:${best.first.server.port} (${best.first.latencyMs} мс • ${formatSpeedSuffix(best.first.speedKbps)})",
              LogLevel.INFO,
              source = LogSource.APP,
            )
            onCountryResult(code, best.first.server, best.first.latencyMs, best.second, best.first.speedKbps)
          } else {
            onCountryResult(code, null, null, ExitGeoInfo(), null)
          }
        }
      }
    }
  }

  private sealed interface BatchProbeResult {
    data class Winner(
      val server: VpnServer,
      val latencyMs: Long,
      val exitGeo: ExitGeoInfo,
      val speedKbps: Long? = null,
    ) : BatchProbeResult
    data class DeferredFallback(
      val server: VpnServer,
      val latencyMs: Long,
      val exitGeo: ExitGeoInfo,
      val speedKbps: Long? = null,
    ) : BatchProbeResult
    data class Failed(val errorDetail: String?) : BatchProbeResult
    data object Cancelled : BatchProbeResult
  }

  private suspend fun probeSingleBatch(
    validTargets: List<Pair<VpnServer, Int>>,
    attemptId: Long,
    dnsServer: String,
    debugLogging: Boolean,
    keepLegacyRealityFingerprint: Boolean,
    realityRecordFragment: Boolean,
    probeTimeoutMs: Long,
    geoTimeoutMs: Long,
    hasRemainingBatches: Boolean = false,
  ): BatchProbeResult {
    val batchConfigJson = SingBoxConfigBuilder.buildBatchSocksProbeConfigJson(
      targets = validTargets,
      dnsServer = dnsServer,
      debugLogging = debugLogging,
      keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
      realityRecordFragment = realityRecordFragment,
    ) ?: return BatchProbeResult.Failed("Не удалось собрать batch JSON")

    return probeServerMutex.withLock {
      if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
        return@withLock BatchProbeResult.Cancelled
      }
      var commandServer: CommandServer? = null
      var logSubscriber: LibboxLogSubscriber? = null
      val contextCountries = validTargets
        .map { GeoIpResolver.sanitizeCountryCode(it.first.effectiveCountryCode) }
        .distinct()
        .take(3)
        .joinToString(",")
      val contextHost = validTargets.firstOrNull()?.first?.let { "${it.host}:${it.port}" }.orEmpty()
      val batchContextTag = buildString {
        append("probe:")
        if (contextCountries.isNotBlank()) append(contextCountries)
        if (contextCountries.length <= 2 && contextHost.isNotBlank()) append(" $contextHost")
      }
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
        logSubscriber = LibboxLogSubscriber(
          attemptIdProvider = { attemptId },
          debugLoggingEnabled = debugLogging,
          contextTag = batchContextTag,
          maxEntries = 18,
          isAttemptStillActive = { TunnelStateHolder.isActiveAttempt(attemptId) },
        ).also { it.start() }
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
        val fastWinnerRef = AtomicReference<ProbeHit?>(null)
        val slowFallbackRef = AtomicReference<ProbeHit?>(null)
        val winnerDeferred = CompletableDeferred<ProbeHit?>()
        val lastProbeErr = AtomicReference<String?>(null)

        val baseClient = sharedBaseOkHttpClient.newBuilder()
          .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .callTimeout(safeTimeout, TimeUnit.MILLISECONDS)
          .retryOnConnectionFailure(false)
          .followRedirects(false)
          .build()

        withTimeoutOrNull(safeTimeout + SPEED_TEST_TIMEOUT_MS) {
          coroutineScope {
            val batchScopeCtx = coroutineContext
            val jobs = validTargets.map { (server, port) ->
              async(Dispatchers.IO) {
                if (!TunnelStateHolder.isActiveAttempt(attemptId) || fastWinnerRef.get() != null) {
                  return@async
                }
                val res = executeSingleGenerate204(baseClient, port, safeTimeout)
                val latency = res.first
                if (latency != null) {
                  if (!TunnelStateHolder.isActiveAttempt(attemptId) || fastWinnerRef.get() != null) return@async
                  val speedKbps = miniSpeedTestThroughSocks(port, timeoutMs = 2_400L, baseClient = baseClient)
                  if (!TunnelStateHolder.isActiveAttempt(attemptId)) return@async
                  val hit = ProbeHit(server, port, latency, speedKbps)
                  if (hit.isQualifiedFast) {
                    if (fastWinnerRef.compareAndSet(null, hit)) {
                      winnerDeferred.complete(hit)
                      batchScopeCtx.cancelChildren()
                    }
                  } else {
                    synchronized(slowFallbackRef) {
                      if (isBetterHit(hit, slowFallbackRef.get())) {
                        slowFallbackRef.set(hit)
                      }
                    }
                  }
                } else if (!res.second.isNullOrBlank()) {
                  val formattedErr = "${server.effectiveCountryCode} ${server.host}:${server.port} — ${res.second}"
                  lastProbeErr.compareAndSet(null, formattedErr)
                }
              }
            }
            jobs.forEach { job ->
              try {
                job.await()
              } catch (_: CancellationException) {
                // Expected as soon as the first fast winner cancels sibling probes.
              }
            }
            if (!winnerDeferred.isCompleted) {
              winnerDeferred.complete(fastWinnerRef.get() ?: slowFallbackRef.get())
            }
          }
        }

        coroutineContext.ensureActive()
        if (!TunnelStateHolder.isActiveAttempt(attemptId)) {
          return@withLock BatchProbeResult.Cancelled
        }

        val fastWinner = fastWinnerRef.get()
        val fallbackHit = slowFallbackRef.get()
        if (fastWinner != null) {
          val geo = withTimeoutOrNull(geoTimeoutMs + 300L) {
            fetchExitGeoThroughSocks(fastWinner.port, geoTimeoutMs)
          } ?: ExitGeoInfo()
          val geoText = buildString {
            if (!geo.countryCode.isNullOrBlank()) append("страна=${geo.countryCode}")
            if (!geo.exitIp.isNullOrBlank()) {
              if (isNotEmpty()) append(", ")
              append("ip=${geo.exitIp}")
            }
          }.ifBlank { "GeoIP недоступен" }
          val speedText = formatSpeedSuffix(fastWinner.speedKbps)
          TunnelStateHolder.addLog(
            "Найден живой узел: ${fastWinner.server.protocol.shortTag} ${fastWinner.server.host}:${fastWinner.server.port} (${fastWinner.latencyMs} мс • $speedText, $geoText)",
            LogLevel.INFO,
            source = LogSource.APP,
            attemptId = attemptId,
          )
          BatchProbeResult.Winner(fastWinner.server, fastWinner.latencyMs, geo, fastWinner.speedKbps)
        } else if (fallbackHit != null && hasRemainingBatches) {
          val geo = withTimeoutOrNull(minOf(geoTimeoutMs, 1_800L) + 200L) {
            fetchExitGeoThroughSocks(fallbackHit.port, minOf(geoTimeoutMs, 1_800L))
          } ?: ExitGeoInfo()
          TunnelStateHolder.addLog(
            "Пачка дала только резервный узел ${fallbackHit.server.protocol.shortTag} ${fallbackHit.server.host}:${fallbackHit.server.port} (${fallbackHit.latencyMs} мс • ${formatSpeedSuffix(fallbackHit.speedKbps)}) — продолжаем поиск (<=${MAX_QUALIFIED_PING_MS} мс, >=${MIN_FAST_SPEED_KBPS} КБ/с)…",
            LogLevel.INFO,
            source = LogSource.APP,
            attemptId = attemptId,
          )
          BatchProbeResult.DeferredFallback(fallbackHit.server, fallbackHit.latencyMs, geo, fallbackHit.speedKbps)
        } else if (fallbackHit != null) {
          val geo = withTimeoutOrNull(geoTimeoutMs + 300L) {
            fetchExitGeoThroughSocks(fallbackHit.port, geoTimeoutMs)
          } ?: ExitGeoInfo()
          val geoText = buildString {
            if (!geo.countryCode.isNullOrBlank()) append("страна=${geo.countryCode}")
            if (!geo.exitIp.isNullOrBlank()) {
              if (isNotEmpty()) append(", ")
              append("ip=${geo.exitIp}")
            }
          }.ifBlank { "GeoIP недоступен" }
          val speedText = formatSpeedSuffix(fallbackHit.speedKbps)
          TunnelStateHolder.addLog(
            "Найден резервный узел: ${fallbackHit.server.protocol.shortTag} ${fallbackHit.server.host}:${fallbackHit.server.port} (${fallbackHit.latencyMs} мс • $speedText, $geoText)",
            LogLevel.INFO,
            source = LogSource.APP,
            attemptId = attemptId,
          )
          BatchProbeResult.Winner(fallbackHit.server, fallbackHit.latencyMs, geo, fallbackHit.speedKbps)
        } else {
          val rawCore = adapter.lastErrorMessage?.takeIf { it.isNotBlank() }
          val rawProbe = lastProbeErr.get()?.takeIf { it.isNotBlank() }
          val coreIssues = (logSubscriber.latestIssues + TunnelStateHolder.recentCoreIssues(attemptId, limit = 2))
            .distinct()
            .take(2)
          val extraCore = if (rawProbe?.contains("SOCKS server general failure", ignoreCase = true) == true || coreIssues.isNotEmpty()) {
            coreIssues.takeIf { it.isNotEmpty() }?.joinToString(" ; ")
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
        logSubscriber?.stop()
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
