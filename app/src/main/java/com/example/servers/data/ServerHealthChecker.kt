package com.example.servers.data

import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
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
 * Fast, reliable Stage 1 TCP prefilter for discovered VPN servers.
 *
 * Never hides servers due to headless `libbox` HTTP 204 failures — every node responding
 * within [tcpTimeoutMs] (default `1200 ms`) is streamed directly into the UI list with
 * [ServerVerifyState.UNCHECKED] (`TCP: XX мс`). UDP-based `Hysteria2` / `WireGuard` nodes
 * are kept in the list as well so TCP connect never discards them.
 */
class ServerHealthChecker(
  private val maxConcurrency: Int = DEFAULT_TCP_CONCURRENCY,
  private val tcpTimeoutMs: Int = DEFAULT_TCP_TIMEOUT_MS,
  private val timeoutMs: Int = DEFAULT_TCP_TIMEOUT_MS,
  private val tcpPrefilterProbe: ((host: String, port: Int, timeoutMs: Int) -> Long?) = ::defaultTcpPing,
  private val probe: ((host: String, port: Int, timeoutMs: Int) -> Long?)? = null,
) {

  companion object {
    const val DEFAULT_TCP_CONCURRENCY = 40
    const val DEFAULT_TCP_TIMEOUT_MS = 1200
    const val MAX_TCP_CANDIDATES = 500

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

    val finalSorted: List<VpnServer> = if (probe != null) {
      runPerServerProbe(servers, probe, onProgress)
    } else {
      runFastTcpPrefilter(servers, onStageMessage, onProgress)
    }

    onProgress(
      HealthCheckProgress(
        checked = total,
        total = total,
        alive = finalSorted.size,
        isRunning = false,
      ),
      finalSorted,
    )

    finalSorted
  }

  private suspend fun runFastTcpPrefilter(
    servers: List<VpnServer>,
    onStageMessage: ((String) -> Unit)?,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> = coroutineScope {
    val prioritized = servers
      .sortedBy { protocolPriority(it) }
      .take(MAX_TCP_CANDIDATES)
    val tcpNodes = prioritized.filter { it.protocol != VpnProtocol.HYSTERIA2 && it.protocol != VpnProtocol.WIREGUARD }
    val udpNodes = prioritized
      .filter { it.protocol == VpnProtocol.HYSTERIA2 || it.protocol == VpnProtocol.WIREGUARD }
      .map { it.copy(isAvailable = true, verifyState = ServerVerifyState.UNCHECKED) }

    val total = prioritized.size
    val tcpTotal = tcpNodes.size
    val semaphore = Semaphore(maxConcurrency.coerceIn(1, 50))
    val checkedCounter = AtomicInteger(udpNodes.size)
    val aliveCounter = AtomicInteger(udpNodes.size)
    val resultsMutex = Mutex()
    val liveResults = mutableListOf<VpnServer>().apply { addAll(udpNodes) }

    if (udpNodes.isNotEmpty()) {
      val initialSnapshot = sortAliveByTcpPing(liveResults)
      onProgress(
        HealthCheckProgress(
          checked = udpNodes.size,
          total = total,
          alive = udpNodes.size,
          isRunning = tcpTotal > 0,
        ),
        initialSnapshot,
      )
    }

    if (tcpTotal > 0) {
      onStageMessage?.invoke("Быстрый TCP-фильтр 0/$tcpTotal…")
    }

    val jobs = tcpNodes.map { server ->
      async(Dispatchers.IO) {
        val ping = semaphore.withPermit {
          withContext(Dispatchers.IO) {
            tcpPrefilterProbe(server.host, server.port, tcpTimeoutMs)
          }
        }
        val checked = checkedCounter.incrementAndGet()
        val updated = if (ping != null) {
          server.copy(
            pingMs = ping,
            isAvailable = true,
            verifyState = ServerVerifyState.UNCHECKED,
          )
        } else {
          null
        }
        val alive = if (updated != null) aliveCounter.incrementAndGet() else aliveCounter.get()

        val snapshot = resultsMutex.withLock {
          if (updated != null) {
            liveResults.add(updated)
          }
          if (checked == total || checked % 10 == 0 || (updated != null && alive <= 25)) {
            sortAliveByTcpPing(liveResults)
          } else {
            null
          }
        }

        if (snapshot != null) {
          val tcpDone = (checked - udpNodes.size).coerceAtLeast(0)
          onStageMessage?.invoke("TCP-фильтр: $tcpDone/$tcpTotal, живых: $alive")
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

    jobs.awaitAll()
    sortAliveByTcpPing(liveResults)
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
        val updated = server.copy(
          pingMs = ping,
          isAvailable = ping != null,
          verifyState = ServerVerifyState.UNCHECKED,
        )
        val checked = checkedCounter.incrementAndGet()
        val alive = if (ping != null) aliveCounter.incrementAndGet() else aliveCounter.get()

        val snapshot = resultsMutex.withLock {
          checkedResults.add(updated)
          if (checked == total || checked % 3 == 0 || ping != null) {
            sortAliveByTcpPing(checkedResults)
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

    sortAliveByTcpPing(jobs.awaitAll())
  }

  private fun protocolPriority(server: VpnServer): Int = when {
    server.isReality -> 0
    server.protocol == VpnProtocol.HYSTERIA2 -> 1
    server.protocol == VpnProtocol.TROJAN -> 2
    server.protocol == VpnProtocol.VLESS -> 3
    else -> 4
  }

  private fun sortAliveByTcpPing(items: List<VpnServer>): List<VpnServer> =
    items
      .filter {
        it.isAvailable == true && (
          it.pingMs != null ||
            it.protocol == VpnProtocol.HYSTERIA2 ||
            it.protocol == VpnProtocol.WIREGUARD
          )
      }
      .sortedWith(
        compareBy<VpnServer> { it.isRuRelay || it.countryCode.equals("RU", ignoreCase = true) }
          .thenBy { it.pingMs ?: Long.MAX_VALUE }
          .thenBy { protocolPriority(it) },
      )
}
