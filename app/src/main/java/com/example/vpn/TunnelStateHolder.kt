package com.example.vpn

import com.example.model.AutoHopSwitchedEvent
import com.example.model.AutoHopTimeoutEvent
import com.example.model.ChannelVerifiedEvent
import com.example.model.DiagnosticLogEntry
import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.model.SearchProgressState
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.servers.data.GeoIpResolver
import com.example.servers.model.CountryFlagResolver
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object TunnelStateHolder {
  const val MAX_LOGS = 800
  const val VERIFIED_STATUS_MESSAGE = "КАНАЛ ПРОВЕРЕН • ИНТЕРНЕТ РАБОТАЕТ"

  const val CATEGORY_CONNECTION_RESET = "Разрыв соединения / DPI или неверный ключ"
  const val CATEGORY_OUTBOUND_FAILURE = "Ошибка outbound sing-box (см. лог sing-box)"
  const val CATEGORY_HTTP_TIMEOUT = "Таймаут HTTP 204"
  const val CATEGORY_TCP = "Соединение отклонено (TCP refused)"
  const val CATEGORY_TLS_REALITY = "Ошибка TLS / REALITY"
  const val CATEGORY_DNS = "Ошибка DNS"
  const val CATEGORY_CONFIG = "Ошибка JSON-конфига"
  const val CATEGORY_CANCELLED = "Отмена по новому attemptId"

  private val logIdGen = AtomicLong(1L)
  private val generationCounter = AtomicLong(0L)

  private val _state = MutableStateFlow(TunnelUiState())
  val state: StateFlow<TunnelUiState> = _state.asStateFlow()

  private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
  val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

  private val _autoHopTimeoutEvents = MutableSharedFlow<AutoHopTimeoutEvent>(extraBufferCapacity = 16)
  val autoHopTimeoutEvents: SharedFlow<AutoHopTimeoutEvent> = _autoHopTimeoutEvents.asSharedFlow()

  private val _autoHopSwitchedEvents = MutableSharedFlow<AutoHopSwitchedEvent>(extraBufferCapacity = 16)
  val autoHopSwitchedEvents: SharedFlow<AutoHopSwitchedEvent> = _autoHopSwitchedEvents.asSharedFlow()

  private val _channelVerifiedEvents = MutableSharedFlow<ChannelVerifiedEvent>(extraBufferCapacity = 16)
  val channelVerifiedEvents: SharedFlow<ChannelVerifiedEvent> = _channelVerifiedEvents.asSharedFlow()

  private val candidatePoolRef = AtomicReference<List<VpnServer>>(emptyList())
  private val strictCountryRef = AtomicReference<String?>(null)
  private val isAutoFastestRef = AtomicBoolean(true)
  val sessionFailedServerIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
  @Volatile private var activeFlagValue: String = "⚡"
  @Volatile private var activeCountryNameRuValue: String = "Самый быстрый"

  val currentGeneration: Long
    get() = generationCounter.get()

  val currentAttemptId: Long
    get() = generationCounter.get()

  val activeFlag: String
    get() = activeFlagValue

  val activeCountryNameRu: String
    get() = activeCountryNameRuValue

  fun nextGeneration(): Long = generationCounter.incrementAndGet()

  fun nextAttemptId(): Long = generationCounter.incrementAndGet()

  fun isActiveGeneration(generation: Long): Boolean = generationCounter.get() == generation

  fun isActiveAttempt(attemptId: Long): Boolean = generationCounter.get() == attemptId

  fun categorizeCoreError(raw: String): String? {
    val lower = raw.lowercase()
    return when {
      lower.contains("cancel") || lower.contains("attemptid") -> CATEGORY_CANCELLED
      lower.contains("socks server general failure") || lower.contains("general socks server failure") ->
        CATEGORY_OUTBOUND_FAILURE
      lower.contains("unexpected end of stream") || lower.contains("eof") ||
        lower.contains("connection reset") || lower.contains("reset by peer") ||
        lower.contains("broken pipe") ->
        CATEGORY_CONNECTION_RESET
      lower.contains("reality") || lower.contains("tls") || lower.contains("handshake") ||
        lower.contains("certificate") || lower.contains("x509") || lower.contains("bad record mac") ||
        lower.contains("short_id") || lower.contains("public_key") ->
        CATEGORY_TLS_REALITY
      lower.contains("checkconfig") || lower.contains("decode config") || lower.contains("json") ||
        lower.contains("invalid option") || lower.contains("unknown field") || lower.contains("missing") ->
        CATEGORY_CONFIG
      lower.contains("dns") || lower.contains("lookup") || lower.contains("no such host") ||
        lower.contains("nxdomain") || lower.contains("resolve") ->
        CATEGORY_DNS
      lower.contains("interruptedioexception") || lower.contains("timeout") ||
        lower.contains("timed out") || lower.contains("deadline exceeded") ||
        lower.contains("i/o timeout") ->
        CATEGORY_HTTP_TIMEOUT
      lower.contains("connection refused") || lower.contains("unreachable") || lower.contains("dial tcp") ->
        CATEGORY_TCP
      else -> null
    }
  }

  fun recentCoreIssues(attemptId: Long? = null, limit: Int = 2): List<String> =
    _logs.value
      .asReversed()
      .asSequence()
      .filter { it.source == LogSource.SING_BOX && it.level != LogLevel.INFO }
      .filter { attemptId == null || it.attemptId == null || it.attemptId == attemptId }
      .map { it.message }
      .distinct()
      .take(limit)
      .toList()

  fun setCandidatePool(
    servers: List<VpnServer>,
    strictCountryCode: String?,
    isAutoFastest: Boolean,
  ) {
    candidatePoolRef.set(servers)
    isAutoFastestRef.set(isAutoFastest)
    val normalizedStrict = strictCountryCode
      ?.trim()
      ?.uppercase()
      ?.takeIf { it.isNotBlank() && it != "UN" && !isAutoFastest }
    strictCountryRef.set(normalizedStrict)
  }

  fun getCandidatePool(): List<VpnServer> = candidatePoolRef.get()

  fun getStrictCountryCode(): String? = strictCountryRef.get()

  fun isAutoFastestMode(): Boolean = isAutoFastestRef.get()

  fun recordSessionFailedServer(server: VpnServer?) {
    if (server == null) return
    if (server.id.isNotBlank()) {
      sessionFailedServerIds.add(server.id)
    }
    if (server.uniqueConnectionKey.isNotBlank()) {
      sessionFailedServerIds.add(server.uniqueConnectionKey)
    }
    if (server.endpointKey.isNotBlank()) {
      sessionFailedServerIds.add(server.endpointKey)
    }
  }

  fun recordSessionFailedServerId(serverId: String) {
    if (serverId.isBlank()) return
    sessionFailedServerIds.add(serverId)
    candidatePoolRef.get().firstOrNull { it.id == serverId }?.let { srv ->
      if (srv.uniqueConnectionKey.isNotBlank()) {
        sessionFailedServerIds.add(srv.uniqueConnectionKey)
      }
      if (srv.endpointKey.isNotBlank()) {
        sessionFailedServerIds.add(srv.endpointKey)
      }
    }
  }

  fun getSessionFailedKeys(): Set<String> = synchronized(sessionFailedServerIds) {
    sessionFailedServerIds.toSet()
  }

  fun isSessionFailed(server: VpnServer): Boolean = synchronized(sessionFailedServerIds) {
    server.id in sessionFailedServerIds ||
      server.uniqueConnectionKey in sessionFailedServerIds ||
      server.endpointKey in sessionFailedServerIds
  }

  fun clearSessionFailedServers() {
    sessionFailedServerIds.clear()
  }

  fun markPoolServerTimeout(serverId: String) {
    if (serverId.isBlank()) return
    recordSessionFailedServerId(serverId)
    candidatePoolRef.updateAndGet { pool ->
      pool.map { srv ->
        if (srv.id == serverId && srv.verifyState != ServerVerifyState.VERIFIED) {
          srv.copy(verifyState = ServerVerifyState.TIMEOUT)
        } else {
          srv
        }
      }
    }
  }

  fun markPoolServerVerified(serverId: String, pingMs: Long, exitIp: String? = null, countryCode: String? = null) {
    if (serverId.isBlank()) return
    candidatePoolRef.updateAndGet { pool ->
      pool.map { srv ->
        if (srv.id == serverId) {
          srv.copy(
            isAvailable = true,
            verifyState = ServerVerifyState.VERIFIED,
            verifiedPingMs = pingMs,
            resolvedExitIp = exitIp ?: srv.resolvedExitIp,
            resolvedCountryCode = countryCode ?: srv.resolvedCountryCode,
          )
        } else {
          srv
        }
      }
    }
  }

  fun setActiveRegionDisplay(flag: String, countryNameRu: String) {
    activeFlagValue = flag.ifBlank { "⚡" }
    activeCountryNameRuValue = countryNameRu.ifBlank { "Самый быстрый" }
  }

  fun setActiveServerDisplay(server: VpnServer?) {
    if (server == null) {
      activeFlagValue = "⚡"
      activeCountryNameRuValue = "Самый быстрый"
    } else {
      activeFlagValue = server.effectiveCountryFlag.ifBlank { "🌐" }
      activeCountryNameRuValue = GeoIpResolver.countryNameRu(server.effectiveCountryCode)
    }
  }

  fun setSearching(
    regionCode: String,
    checked: Int,
    total: Int,
    attemptId: Long,
    targetCountryCode: String? = null,
    targetRegionName: String = "",
  ) {
    if (!isActiveAttempt(attemptId)) return
    val cleanCode = targetCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 && it != "UN" && it.all { c -> c in 'A'..'Z' } }
    val resolvedTargetName = targetRegionName.ifBlank {
      when {
        cleanCode != null -> GeoIpResolver.countryNameRu(cleanCode)
        else -> "Все страны"
      }
    }
    val status = if (total > 0) {
      if (cleanCode != null) {
        "Поиск ${GeoIpResolver.countryInPhraseRu(cleanCode)}: проверено $checked/$total"
      } else {
        "Поиск по всем странам… проверено $checked/$total"
      }
    } else {
      if (cleanCode != null) "Поиск ${GeoIpResolver.countryInPhraseRu(cleanCode)}…" else "Поиск по всем странам…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = if (cleanCode != null) "Поиск в $resolvedTargetName…" else "Поиск по всем странам…",
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
        activeRegionCode = regionCode,
        bytesSent = 0L,
        bytesReceived = 0L,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        probeChecked = checked,
        probeTotal = total,
        autoHopAttempt = checked,
        autoHopMaxAttempts = total.coerceAtLeast(1),
        searchProgress = SearchProgressState(
          targetRegionName = resolvedTargetName,
          targetCountryCode = cleanCode,
          checkedCount = checked,
          totalCount = total,
          attemptIndex = checked,
          attemptTotal = total.coerceAtLeast(1),
        ),
        exitIp = null,
        resolvedCountryCode = null,
        resolvedCountryFlag = null,
        errorMessage = null,
        statusMessage = status,
      )
    }
  }

  fun setConnecting(
    regionCode: String,
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
    attemptId: Long = currentAttemptId,
    targetCountryCode: String? = null,
    targetRegionName: String = "",
  ) {
    if (attemptId > 0L && !isActiveAttempt(attemptId)) return
    val cleanCode = targetCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 && it != "UN" && it.all { c -> c in 'A'..'Z' } }
    val resolvedTargetName = targetRegionName.ifBlank {
      cleanCode?.let { GeoIpResolver.countryNameRu(it) } ?: regionCode
    }
    val msg = if (autoHopAttempt > 0) {
      "Подключение… ($autoHopAttempt/$autoHopMaxAttempts)"
    } else {
      "Подключение…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = "Подключение…",
        connectedSinceMillis = if (autoHopAttempt > 1) it.connectedSinceMillis else null,
        elapsedSeconds = if (autoHopAttempt > 1) it.elapsedSeconds else 0L,
        activeRegionCode = regionCode,
        socksProxyPort = 0,
        httpProxyPort = 0,
        bytesSent = 0L,
        bytesReceived = 0L,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = autoHopAttempt,
        autoHopMaxAttempts = autoHopMaxAttempts,
        searchProgress = SearchProgressState(
          targetRegionName = resolvedTargetName,
          targetCountryCode = cleanCode ?: it.searchProgress.targetCountryCode,
          checkedCount = it.probeChecked,
          totalCount = it.probeTotal,
          attemptIndex = autoHopAttempt,
          attemptTotal = autoHopMaxAttempts,
        ),
        errorMessage = null,
        statusMessage = msg,
      )
    }
  }

  /**
   * Called once `CommandServer.startOrReloadService` succeeds — keeps state as [VpnConnectionState.CONNECTING]
   * until real-tunnel `generate_204` verification succeeds! Never emits `CONNECTED` prematurely.
   */
  fun setVerifying(
    regionCode: String,
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
    attemptId: Long = currentAttemptId,
    targetCountryCode: String? = null,
    targetRegionName: String = "",
  ) {
    if (attemptId > 0L && !isActiveAttempt(attemptId)) return
    val cleanCode = targetCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 && it != "UN" && it.all { c -> c in 'A'..'Z' } }
    val resolvedTargetName = targetRegionName.ifBlank {
      cleanCode?.let { GeoIpResolver.countryNameRu(it) } ?: regionCode
    }
    val msg = if (autoHopAttempt > 0) {
      "Проверка узла… ($autoHopAttempt/$autoHopMaxAttempts)"
    } else {
      "Проверка узла…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = "Проверка узла…",
        activeRegionCode = regionCode.ifBlank { it.activeRegionCode },
        isChannelVerified = false,
        autoHopAttempt = autoHopAttempt,
        autoHopMaxAttempts = autoHopMaxAttempts,
        searchProgress = SearchProgressState(
          targetRegionName = resolvedTargetName,
          targetCountryCode = cleanCode ?: it.searchProgress.targetCountryCode,
          checkedCount = it.probeChecked,
          totalCount = it.probeTotal,
          attemptIndex = autoHopAttempt,
          attemptTotal = autoHopMaxAttempts,
        ),
        errorMessage = null,
        statusMessage = msg,
      )
    }
  }

  /**
   * Backwards-compatible alias that intentionally stays in `CONNECTING` ("Проверка узла…")
   * so callers cannot accidentally show `CONNECTED` before `generate_204` passes.
   */
  fun setConnected(
    regionCode: String,
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
  ) {
    setVerifying(
      regionCode = regionCode,
      autoHopAttempt = autoHopAttempt,
      autoHopMaxAttempts = autoHopMaxAttempts,
      attemptId = currentAttemptId,
    )
  }

  fun setChannelVerified(
    serverId: String,
    pingMs: Long,
    exitIp: String?,
    generation: Long,
    countryCode: String? = null,
  ) {
    if (!isActiveGeneration(generation)) return
    val cleanCode = countryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) }
    if (cleanCode != null) {
      setActiveRegionDisplay(flag ?: activeFlagValue, GeoIpResolver.countryNameRu(cleanCode))
    }
    markPoolServerVerified(serverId, pingMs, exitIp = exitIp, countryCode = cleanCode)
    val now = System.currentTimeMillis()
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTED,
        attemptId = generation,
        phaseLabel = "Канал проверен",
        connectedSinceMillis = it.connectedSinceMillis ?: now,
        isChannelVerified = true,
        pingMs = pingMs,
        exitIp = exitIp?.takeIf { ip -> ip.isNotBlank() } ?: it.exitIp,
        resolvedCountryCode = cleanCode ?: it.resolvedCountryCode,
        resolvedCountryFlag = flag ?: it.resolvedCountryFlag,
        errorMessage = null,
        statusMessage = VERIFIED_STATUS_MESSAGE,
      )
    }
    if (serverId.isNotBlank()) {
      _channelVerifiedEvents.tryEmit(
        ChannelVerifiedEvent(
          serverId = serverId,
          pingMs = pingMs,
          exitIp = exitIp,
          generation = generation,
        ),
      )
    }
  }

  fun updateExitIp(exitIp: String, generation: Long) {
    if (!isActiveGeneration(generation)) return
    _state.update { it.copy(exitIp = exitIp) }
  }

  fun updateExitGeo(exitIp: String?, countryCode: String?, attemptId: Long) {
    if (!isActiveAttempt(attemptId)) return
    val cleanIp = exitIp?.trim()?.takeIf { it.isNotEmpty() }
    val cleanCode = countryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) }
    if (cleanCode != null) {
      setActiveRegionDisplay(flag ?: activeFlagValue, GeoIpResolver.countryNameRu(cleanCode))
    }
    _state.update {
      it.copy(
        exitIp = cleanIp ?: it.exitIp,
        resolvedCountryCode = cleanCode ?: it.resolvedCountryCode,
        resolvedCountryFlag = flag ?: it.resolvedCountryFlag,
      )
    }
  }

  fun emitAutoHopTimeout(
    serverId: String,
    attempt: Int,
    maxAttempts: Int,
    generation: Long,
    strictCountryCode: String? = null,
  ) {
    if (!isActiveGeneration(generation)) return
    markPoolServerTimeout(serverId)
    _autoHopTimeoutEvents.tryEmit(
      AutoHopTimeoutEvent(
        serverId = serverId,
        attempt = attempt,
        maxAttempts = maxAttempts,
        generation = generation,
        strictCountryCode = strictCountryCode,
      ),
    )
  }

  fun emitAutoHopSwitched(
    server: VpnServer,
    attempt: Int,
    maxAttempts: Int,
    generation: Long,
    fromWatchdog: Boolean = false,
  ) {
    if (!isActiveGeneration(generation)) return
    setActiveServerDisplay(server)
    _autoHopSwitchedEvents.tryEmit(
      AutoHopSwitchedEvent(
        server = server,
        attempt = attempt,
        maxAttempts = maxAttempts,
        generation = generation,
        fromWatchdog = fromWatchdog,
      ),
    )
  }

  fun setDisconnecting() {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.DISCONNECTING,
        phaseLabel = "Отключение…",
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        isChannelVerified = false,
        statusMessage = "Закрытие туннеля…",
      )
    }
  }

  fun setDisconnected(message: String = "Готов к подключению одним касанием") {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.DISCONNECTED,
        phaseLabel = "",
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
        socksProxyPort = 0,
        httpProxyPort = 0,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = 0,
        probeChecked = 0,
        probeTotal = 0,
        searchProgress = SearchProgressState(),
        exitIp = null,
        resolvedCountryCode = null,
        resolvedCountryFlag = null,
        errorMessage = null,
        statusMessage = message,
      )
    }
  }

  fun setError(message: String, attemptId: Long? = null) {
    if (attemptId != null && attemptId > 0L && !isActiveAttempt(attemptId)) return
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.ERROR,
        phaseLabel = "Ошибка",
        connectedSinceMillis = null,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = 0,
        probeChecked = 0,
        probeTotal = 0,
        searchProgress = SearchProgressState(),
        exitIp = null,
        resolvedCountryCode = null,
        resolvedCountryFlag = null,
        errorMessage = message,
        statusMessage = message,
      )
    }
  }

  fun updatePorts(socksPort: Int? = null, httpPort: Int? = null) {
    _state.update {
      it.copy(
        socksProxyPort = socksPort ?: it.socksProxyPort,
        httpProxyPort = httpPort ?: it.httpProxyPort,
      )
    }
  }

  fun updateAvailableRegions(regions: List<String>) {
    _state.update { it.copy(availableRegionCodes = regions.distinct().sorted()) }
  }

  fun updateTraffic(sent: Long, received: Long, upPerSec: Long, downPerSec: Long) {
    _state.update {
      val startedAt = it.connectedSinceMillis
      val elapsed = if (startedAt != null) ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0L) else 0L
      it.copy(
        elapsedSeconds = elapsed,
        bytesSent = sent,
        bytesReceived = received,
        uploadSpeedBytesPerSec = upPerSec,
        downloadSpeedBytesPerSec = downPerSec,
      )
    }
  }

  fun tickElapsed() {
    _state.update {
      val startedAt = it.connectedSinceMillis ?: return@update it
      val elapsed = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0L)
      it.copy(elapsedSeconds = elapsed)
    }
  }

  fun updatePing(pingMs: Long?) {
    _state.update { it.copy(pingMs = pingMs) }
  }

  fun addLog(
    message: String,
    level: LogLevel = LogLevel.INFO,
    source: LogSource = LogSource.APP,
    attemptId: Long? = null,
    category: String? = null,
  ) {
    val resolvedCategory = category ?: if (level != LogLevel.INFO || source == LogSource.SING_BOX) {
      categorizeCoreError(message)
    } else {
      null
    }
    val entry = DiagnosticLogEntry(
      id = logIdGen.getAndIncrement(),
      timestampMillis = System.currentTimeMillis(),
      level = level,
      message = message,
      source = source,
      attemptId = attemptId,
      category = resolvedCategory,
    )
    _logs.update { current ->
      val next = current + entry
      if (next.size > MAX_LOGS) next.drop(next.size - MAX_LOGS) else next
    }
  }

  fun clearLogs() {
    _logs.value = emptyList()
  }
}
