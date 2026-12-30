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
 * Probes a batch of VPN servers and returns a map of `server.id -> realHttp204LatencyMs`
 * ONLY for servers that genuinely completed an HTTPS request to
 * `https://www.gstatic.com/generate_204` and returned HTTP `204`.
 */
fun interface BatchServerProbe {
  suspend fun probeBatch(servers: List<VpnServer>, timeoutMs: Int): Map<String, Long>
}

class ServerHealthChecker(
  private val maxConcurrency: Int = DEFAULT_CONCURRENCY,
  private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
  private val batchSize: Int = DEFAULT_BATCH_SIZE,
  private val probe: ((host: String, port: Int, timeoutMs: Int) -> Long?)? = null,
  private val batchProbe: BatchServerProbe? = null,
) {

  companion object {
    const val DEFAULT_CONCURRENCY = 16
    const val DEFAULT_BATCH_SIZE = 16
    const val DEFAULT_TIMEOUT_MS = 3000
    const val GENERATE_204_URL = "https://www.gstatic.com/generate_204"
  }

  /**
   * Verifies real end-to-end tunnel connectivity (strict HTTP 204 via headless `libbox` when
   * [batchProbe] is supplied), emits incremental progress and live-sorted available servers via
   * [onProgress], and returns available servers sorted with foreign nodes ahead of RU relays.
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

    val finalSorted: List<VpnServer> = if (batchProbe != null) {
      runBatchedProbe(servers, batchProbe, onProgress)
    } else if (probe != null) {
      runPerServerProbe(servers, probe, onProgress)
    } else {
      // No probe configured: mark unchecked as unavailable rather than trusting fake TCP pings
      servers.map { it.copy(pingMs = null, isAvailable = false) }.filter { it.isAvailable == true }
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

  private suspend fun runBatchedProbe(
    servers: List<VpnServer>,
    probeRunner: BatchServerProbe,
    onProgress: (HealthCheckProgress, List<VpnServer>) -> Unit,
  ): List<VpnServer> {
    val total = servers.size
    val checkedResults = mutableListOf<VpnServer>()
    var checkedCount = 0
    var aliveCount = 0

    // Prioritize foreign sing-box compatible servers first so working nodes appear immediately
    val ordered = servers.sortedWith(
      compareBy<VpnServer> { it.isRuRelay || it.countryCode.equals("RU", ignoreCase = true) }
        .thenByDescending { SingBoxConfigBuilder.isConfigSupported(it) },
    )

    val batches = ordered.chunked(batchSize.coerceIn(1, 24))
    for (batch in batches) {
      val supported = batch.filter { SingBoxConfigBuilder.isConfigSupported(it) }
      val unsupported = batch.filterNot { SingBoxConfigBuilder.isConfigSupported(it) }

      for (srv in unsupported) {
        checkedResults += srv.copy(pingMs = null, isAvailable = false)
        checkedCount++
      }

      if (supported.isNotEmpty()) {
        val latencies = withContext(Dispatchers.IO) {
          probeRunner.probeBatch(supported, timeoutMs)
        }
        for (srv in supported) {
          val latency = latencies[srv.id]
          if (latency != null) {
            aliveCount++
            checkedResults += srv.copy(pingMs = latency, isAvailable = true)
          } else {
            checkedResults += srv.copy(pingMs = null, isAvailable = false)
          }
          checkedCount++
        }
      }

      val snapshot = sortAlive(checkedResults)
      onProgress(
        HealthCheckProgress(
          checked = checkedCount.coerceAtMost(total),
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
