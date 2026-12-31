package com.example.servers.data

import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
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
 * Probes a single VPN server via headless `libbox` and returns latency in ms
 * ONLY if `HEAD https://www.gstatic.com/generate_204` genuinely returned HTTP `204`.
 */
fun interface SingleServerHttp204Probe {
  suspend fun probe(server: VpnServer, timeoutMs: Int, logErrors: Boolean): Long?
}

class ServerHealthChecker(
  private val maxConcurrency: Int = DEFAULT_CONCURRENCY,
  private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
  private val probe: ((host: String, port: Int, timeoutMs: Int) -> Long?)? = null,
  private val singleProbe: SingleServerHttp204Probe? = null,
) {

  companion object {
    const val DEFAULT_CONCURRENCY = 12
    const val DEFAULT_TIMEOUT_MS = 3000
    const val GENERATE_204_URL = "https://www.gstatic.com/generate_204"
  }

  /**
   * Verifies real end-to-end tunnel connectivity (strict HTTP 204 via minimal headless
   * `libbox` `mixed` inbound when [singleProbe] is provided) and streams EVERY working server
   * immediately to [onProgress] as soon as it responds with HTTP `204`.
   */
  suspend fun checkServers(
    servers: List<VpnServer>,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> = coroutineScope {
    val total = servers.size
    if (total == 0) {
      onProgress(HealthCheckProgress(0, 0, 0, isRunning = false), emptyList())
      return@coroutineScope emptyList()
    }

    onProgress(HealthCheckProgress(0, total, 0, isRunning = true), emptyList())

    val finalSorted: List<VpnServer> = when {
      singleProbe != null -> runLiveStreamingProbe(servers, singleProbe, onProgress)
      probe != null -> runPerServerProbe(servers, probe, onProgress)
      else -> emptyList()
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

  private suspend fun runLiveStreamingProbe(
    servers: List<VpnServer>,
    probeRunner: SingleServerHttp204Probe,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> {
    val total = servers.size
    val checkedResults = mutableListOf<VpnServer>()
    var checkedCount = 0
    var aliveCount = 0

    for ((index, server) in servers.withIndex()) {
      val supported = SingBoxConfigBuilder.isConfigSupported(server)
      val ping = if (supported) {
        withContext(Dispatchers.IO) {
          // Force detailed error + JSON snippet logging on the very first server
          probeRunner.probe(server, timeoutMs, logErrors = index == 0)
        }
      } else {
        null
      }

      val updated = server.copy(pingMs = ping, isAvailable = ping != null)
      checkedResults += updated
      checkedCount++
      if (ping != null) {
        aliveCount++
      }

      // Stream working HTTP 204 servers immediately into UI; update progress every check
      val snapshot = sortAlive(checkedResults)
      onProgress(
        HealthCheckProgress(
          checked = checkedCount,
          total = total,
          alive = aliveCount,
          isRunning = checkedCount < total,
        ),
        snapshot,
      )
    }

    return sortAlive(checkedResults)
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
