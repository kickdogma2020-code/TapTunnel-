package com.example.servers.data

import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ServerVerifyState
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
import kotlinx.coroutines.ensureActive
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
    const val DEFAULT_TCP_CONCURRENCY = 60
    const val DEFAULT_TCP_TIMEOUT_MS = 1200
    const val MAX_TCP_CANDIDATES = 1200
    const val DEFAULT_PARALLEL_BATCH_SIZE = 10
    const val DEFAULT_BATCH_TIMEOUT_MS = 4_000L
    const val MAX_PARALLEL_CANDIDATES = 40
    const val DEFAULT_TARGET_WORKING = 5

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

  /**
   * Fast parallel Stage 2 real-channel search:
   * - Scans up to [maxCandidates] (default `100`) TCP-alive servers in parallel batches of
   *   [batchSize] (default `10`) with a hard timeout of [batchTimeoutMs] (default `3500 ms`).
   * - When [countryCode] is provided, checks **only nodes belonging to that country**.
   * - Immediately stops as soon as [targetWorkingCount] (default `3`) working servers respond
   *   with HTTP `204`. Never marks untested servers as timed out.
   */
  suspend fun findWorkingServersInBatches(
    servers: List<VpnServer>,
    batchSize: Int = DEFAULT_PARALLEL_BATCH_SIZE,
    maxCandidates: Int = MAX_PARALLEL_CANDIDATES,
    targetWorkingCount: Int = DEFAULT_TARGET_WORKING,
    batchTimeoutMs: Long = DEFAULT_BATCH_TIMEOUT_MS,
    countryCode: String? = null,
    batchProbe: suspend (
      batch: List<VpnServer>,
      remainingTarget: Int,
      timeoutMs: Long,
      onFound: suspend (VpnServer, Long) -> Unit,
    ) -> Map<String, Long>,
    onBatchStart: (checkedSoFar: Int, batch: List<VpnServer>, totalCandidates: Int, foundCount: Int) -> Unit = { _, _, _, _ -> },
    onServerResult: (server: VpnServer, latencyMs: Long?) -> Unit = { _, _ -> },
    onFirstWorking: ((VpnServer) -> Unit)? = null,
  ): List<VpnServer> = coroutineScope {
    val normalizedCountry = countryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }
    val filteredSorted = servers
      .asSequence()
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }
      .filter { SingBoxConfigBuilder.isConfigSupported(it) }
      .filter { normalizedCountry == null || it.countryCode.equals(normalizedCountry, ignoreCase = true) }
      .sortedWith(
        compareBy<VpnServer> { it.verifyState == ServerVerifyState.TIMEOUT }
          .thenBy { it.isConfirmedRuExit }
          .thenBy { it.isSuspiciousLowPing }
          .thenBy { protocolPriority(it) }
          .thenBy { it.pingMs ?: Long.MAX_VALUE },
      )
      .toList()

    val safeMaxCandidates = maxCandidates.coerceAtLeast(1)
    val candidates = if (normalizedCountry == null) {
      interleaveByCountry(filteredSorted, safeMaxCandidates)
    } else {
      filteredSorted.take(safeMaxCandidates)
    }

    if (candidates.isEmpty()) return@coroutineScope emptyList()

    val safeBatchSize = batchSize.coerceIn(1, 20)
    val safeTarget = targetWorkingCount.coerceAtLeast(1)
    val candidateDistinctCountries = candidates
      .asSequence()
      .map { it.countryCode.trim().uppercase() }
      .filter { it.isNotBlank() && it != "UN" }
      .distinct()
      .count()
    val requireDistinctCountries = normalizedCountry == null && candidateDistinctCountries >= safeTarget

    val stateMutex = Mutex()
    val verified = mutableListOf<VpnServer>()
    val verifiedIds = mutableSetOf<String>()
    val verifiedCountries = mutableSetOf<String>()
    var checkedSoFar = 0
    var notifiedFirst = false

    fun hasReachedTargetLocked(): Boolean =
      if (requireDistinctCountries) {
        verifiedCountries.size >= safeTarget
      } else {
        verified.size >= safeTarget
      }

    fun remainingTargetLocked(): Int =
      if (requireDistinctCountries) {
        (safeTarget - verifiedCountries.size).coerceAtLeast(1)
      } else {
        (safeTarget - verified.size).coerceAtLeast(1)
      }

    suspend fun recordVerified(server: VpnServer, latencyMs: Long) {
      var verifiedServer: VpnServer? = null
      var shouldNotifyFirst = false
      stateMutex.withLock {
        if (verifiedIds.add(server.id)) {
          val copy = server.copy(
            verifyState = ServerVerifyState.VERIFIED,
            verifiedPingMs = latencyMs,
            isAvailable = true,
          )
          verified += copy
          val normalizedSrvCountry = server.countryCode.trim().uppercase()
          if (normalizedSrvCountry.isNotBlank() && normalizedSrvCountry != "UN") {
            verifiedCountries += normalizedSrvCountry
          }
          verifiedServer = copy
          if (!notifiedFirst) {
            notifiedFirst = true
            shouldNotifyFirst = true
          }
        }
      }
      val recorded = verifiedServer ?: return
      onServerResult(recorded, latencyMs)
      if (shouldNotifyFirst) {
        onFirstWorking?.invoke(recorded)
      }
    }

    for (batch in candidates.chunked(safeBatchSize)) {
      coroutineContext.ensureActive()
      val (done, remainingTarget, currentProgressCount) = stateMutex.withLock {
        val progressCount = if (requireDistinctCountries) verifiedCountries.size else verified.size
        Triple(hasReachedTargetLocked(), remainingTargetLocked(), progressCount)
      }
      if (done) break

      onBatchStart(checkedSoFar, batch, candidates.size, currentProgressCount)

      val batchResults = batchProbe(batch, remainingTarget, batchTimeoutMs) { server, latencyMs ->
        recordVerified(server, latencyMs)
      }

      checkedSoFar += batch.size
      for (server in batch) {
        val latency = batchResults[server.id]
        if (latency != null) {
          recordVerified(server, latency)
        } else {
          val alreadyVerified = stateMutex.withLock { server.id in verifiedIds }
          if (!alreadyVerified) {
            onServerResult(server.copy(verifyState = ServerVerifyState.TIMEOUT), null)
          }
        }
      }

      val finished = stateMutex.withLock { hasReachedTargetLocked() }
      if (finished) break
    }

    stateMutex.withLock {
      verified.sortedBy { it.verifiedPingMs ?: Long.MAX_VALUE }
    }
  }

  internal fun interleaveByCountry(sorted: List<VpnServer>, limit: Int): List<VpnServer> {
    if (sorted.size <= 1) return sorted.take(limit)
    val buckets = LinkedHashMap<String, ArrayDeque<VpnServer>>()
    for (srv in sorted) {
      val code = srv.countryCode.trim().uppercase().ifBlank { "UN" }
      buckets.getOrPut(code) { ArrayDeque() }.addLast(srv)
    }
    val result = ArrayList<VpnServer>(minOf(sorted.size, limit))
    while (result.size < limit && buckets.isNotEmpty()) {
      val iterator = buckets.entries.iterator()
      while (iterator.hasNext() && result.size < limit) {
        val queue = iterator.next().value
        if (queue.isNotEmpty()) {
          result.add(queue.removeFirst())
        }
        if (queue.isEmpty()) {
          iterator.remove()
        }
      }
    }
    return result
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
    ConfigParser.isPlainWsTls(server) -> 5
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
            it.protocol == VpnProtocol.WIREGUARD ||
            it.isManualSource
          )
      }
      .sortedWith(
        compareBy<VpnServer> { it.isRuRelay || it.countryCode.equals("RU", ignoreCase = true) || it.isConfirmedRuExit }
          .thenBy { it.isSuspiciousLowPing }
          .thenBy { it.pingMs ?: Long.MAX_VALUE }
          .thenBy { protocolPriority(it) },
      )
}
