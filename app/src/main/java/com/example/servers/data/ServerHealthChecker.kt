package com.example.servers.data

import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Probes a single VPN server via headless `libbox` (`mixed` inbound + SOCKS5) and returns
 * latency in ms ONLY if `http://connectivitycheck.gstatic.com/generate_204` returns HTTP `204`.
 */
fun interface SingleServerHttp204Probe {
  suspend fun probe(server: VpnServer, timeoutMs: Int, logErrors: Boolean): Long?
}

class ServerHealthChecker(
  private val maxConcurrency: Int = DEFAULT_TCP_CONCURRENCY,
  private val tcpTimeoutMs: Int = DEFAULT_TCP_TIMEOUT_MS,
  private val timeoutMs: Int = DEFAULT_HTTP_TIMEOUT_MS,
  private val maxHttpCandidates: Int = MAX_HTTP_204_CANDIDATES,
  private val tcpPrefilterProbe: ((host: String, port: Int, timeoutMs: Int) -> Long?) = ::defaultTcpPing,
  private val probe: ((host: String, port: Int, timeoutMs: Int) -> Long?)? = null,
  private val singleProbe: SingleServerHttp204Probe? = null,
) {

  companion object {
    const val DEFAULT_TCP_CONCURRENCY = 40
    const val DEFAULT_TCP_TIMEOUT_MS = 1000
    const val DEFAULT_HTTP_TIMEOUT_MS = 6000
    const val MAX_HTTP_204_CANDIDATES = 60
    const val GENERATE_204_URL = "http://connectivitycheck.gstatic.com/generate_204"

    fun defaultTcpPing(host: String, port: Int, timeoutMs: Int): Long? {
      if (host.isBlank() || port !in 1..65535) return null
      return try {
        val startNanos = System.nanoTime()
        Socket().use { socket ->
          socket.connect(InetSocketAddress(host, port), timeoutMs)
        }
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
      } catch (_: Exception) {
        null
      }
    }
  }

  /**
   * Two-stage health check when [singleProbe] is provided:
   * - Stage 1 (Fast TCP Prefilter): scans up to 400 prioritized foreign servers in parallel
   *   with `Semaphore(40)` and 1000 ms timeout (UDP-based Hysteria2/WireGuard bypass TCP kill).
   * - Stage 2 (Real HTTP 204 via `libbox` SOCKS5): checks up to 60 alive candidates with a
   *   6-second timeout against `http://connectivitycheck.gstatic.com/generate_204`, streaming
   *   each working server into the UI immediately on HTTP `204`.
   */
  suspend fun checkServers(
    servers: List<VpnServer>,
    onStageMessage: ((String) -> Unit)? = null,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> = coroutineScope {
    val total = servers.size
    if (total == 0) {
      onProgress(HealthCheckProgress(0, 0, 0, isRunning = false), emptyList())
      return@coroutineScope emptyList()
    }

    onProgress(HealthCheckProgress(0, total, 0, isRunning = true), emptyList())

    val finalSorted: List<VpnServer> = when {
      singleProbe != null -> runTwoStageProbe(servers, singleProbe, onStageMessage, onProgress)
      probe != null -> runPerServerProbe(servers, probe, onProgress)
      else -> emptyList()
    }

    onProgress(
      HealthCheckProgress(
        checked = finalSorted.size.coerceAtLeast(if (singleProbe != null) minOf(total, maxHttpCandidates) else total),
        total = if (singleProbe != null) minOf(total, maxHttpCandidates) else total,
        alive = finalSorted.size,
        isRunning = false,
      ),
      finalSorted,
    )

    finalSorted
  }

  private suspend fun runTwoStageProbe(
    servers: List<VpnServer>,
    probeRunner: SingleServerHttp204Probe,
    onStageMessage: ((String) -> Unit)?,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> = coroutineScope {
    // Stage 1: Fast TCP prefilter (Semaphore 40, 1000ms) for TCP-based nodes
    val prioritized = servers.sortedBy { protocolPriority(it) }
    val tcpNodes = prioritized.filter { it.protocol != VpnProtocol.HYSTERIA2 && it.protocol != VpnProtocol.WIREGUARD }
    val udpNodes = prioritized.filter { it.protocol == VpnProtocol.HYSTERIA2 || it.protocol == VpnProtocol.WIREGUARD }

    val semaphore = Semaphore(maxConcurrency.coerceIn(1, 50))
    val tcpChecked = AtomicInteger(0)
    val tcpAlive = AtomicInteger(0)
    val tcpTotal = tcpNodes.size

    if (tcpTotal > 0) {
      onStageMessage?.invoke("Этап 1/2: быстрый TCP-префильтр 0/$tcpTotal…")
    }

    val tcpPassed = tcpNodes.map { server ->
      async(Dispatchers.IO) {
        val ping = semaphore.withPermit {
          withContext(Dispatchers.IO) {
            tcpPrefilterProbe(server.host, server.port, tcpTimeoutMs)
          }
        }
        val done = tcpChecked.incrementAndGet()
        val aliveCount = if (ping != null) tcpAlive.incrementAndGet() else tcpAlive.get()
        if (done == tcpTotal || done % 20 == 0) {
          onStageMessage?.invoke("Этап 1/2: TCP-префильтр $done/$tcpTotal, живых IP: $aliveCount")
          onProgress(
            HealthCheckProgress(
              checked = done,
              total = tcpTotal,
              alive = 0,
              isRunning = true,
            ),
            emptyList(),
          )
        }
        if (ping != null) server.copy(pingMs = ping) else null
      }
    }.awaitAll().filterNotNull()

    // Merge TCP-alive Reality/Trojan/others with UDP Hysteria2/WireGuard (keep top 60)
    val stage2Candidates = (tcpPassed + udpNodes)
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .sortedWith(
        compareBy<VpnServer> { protocolPriority(it) }
          .thenBy { it.pingMs ?: Long.MAX_VALUE },
      )
      .take(maxHttpCandidates)

    if (stage2Candidates.isEmpty()) {
      onStageMessage?.invoke("TCP-префильтр не нашёл живых узлов из $tcpTotal")
      return@coroutineScope emptyList()
    }

    // Stage 2: Real HTTP 204 via headless libbox SOCKS5 (6s timeout, live UI streaming)
    val stage2Total = stage2Candidates.size
    onStageMessage?.invoke(
      "Этап 2/2: проверка HTTP 204 (0/$stage2Total из ${tcpPassed.size + udpNodes.size} живых)…",
    )

    val checkedResults = mutableListOf<VpnServer>()
    var checkedCount = 0
    var aliveCount = 0

    for ((index, server) in stage2Candidates.withIndex()) {
      val latency = withContext(Dispatchers.IO) {
        // Always log detailed diagnostics for the very first server tested
        probeRunner.probe(server, timeoutMs, logErrors = index == 0)
      }

      val updated = server.copy(pingMs = latency, isAvailable = latency != null)
      checkedResults += updated
      checkedCount++
      if (latency != null) {
        aliveCount++
      }

      val snapshot = sortAlive(checkedResults)
      onStageMessage?.invoke(
        "Этап 2/2: HTTP 204 ($checkedCount/$stage2Total), рабочих: $aliveCount",
      )
      onProgress(
        HealthCheckProgress(
          checked = checkedCount,
          total = stage2Total,
          alive = aliveCount,
          isRunning = checkedCount < stage2Total,
        ),
        snapshot,
      )
    }

    sortAlive(checkedResults)
  }

  private fun protocolPriority(server: VpnServer): Int = when {
    server.isReality -> 0
    server.protocol == VpnProtocol.HYSTERIA2 -> 1
    server.protocol == VpnProtocol.TROJAN -> 2
    server.protocol == VpnProtocol.VLESS -> 3
    else -> 4
  }

  private suspend fun runPerServerProbe(
    servers: List<VpnServer>,
    probeFn: (host: String, port: Int, timeoutMs: Int) -> Long?,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> = coroutineScope {
    val total = servers.size
    val semaphore = Semaphore(maxConcurrency.coerceIn(1, 50))
    val checkedCounter = AtomicInteger(0)
    val aliveCounter = AtomicInteger(0)
    val resultsMutex = Mutex()
    val checkedResults = mutableListOf<VpnServer>()

    val jobs = servers.map { server ->
      async(Dispatchers.IO) {
        val ping = semaphore.withPermit {
          withContext(Dispatchers.IO) {
            probeFn(server.host, server.port, timeoutMs)
          }
        }
        val updated = server.copy(pingMs = ping, isAvailable = ping != null)
        val checked = checkedCounter.incrementAndGet()
        val alive = if (ping != null) aliveCounter.incrementAndGet() else aliveCounter.get()

        val snapshot = resultsMutex.withLock {
          checkedResults.add(updated)
          if (checked == total || checked % 3 == 0 || ping != null) {
            sortAlive(checkedResults)
          } else {
            null
          }
        }

        if (snapshot != null) {
          onProgress(
            HealthCheckProgress(
              checked = checked,
              total = total,
              alive = alive,
              isRunning = checked < total,
            ),
            snapshot,
          )
        }
        updated
      }
    }

    sortAlive(jobs.awaitAll())
  }

  private fun sortAlive(items: List<VpnServer>): List<VpnServer> =
    items
      .filter { it.isAvailable == true && it.pingMs != null }
      .sortedWith(
        compareBy<VpnServer> { it.isRuRelay || it.countryCode.equals("RU", ignoreCase = true) }
          .thenBy { it.pingMs ?: Long.MAX_VALUE },
      )
}
