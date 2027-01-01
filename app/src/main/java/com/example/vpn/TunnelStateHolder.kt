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

  val currentGeneration: Long
    get() = generationCounter.get()

  val currentAttemptId: Long
    get() = generationCounter.get()

  val activeFlag: String
    get() = _state.value.let { s ->
      s.resolvedCountryFlag?.takeIf { it.isNotBlank() }
        ?: s.activeCountryFlag.takeIf { it.isNotBlank() }
        ?: "⚡"
    }

  val activeCountryNameRu: String
    get() = _state.value.let { s ->
      s.resolvedCountryCode?.takeIf { it.isNotBlank() }?.let { GeoIpResolver.countryNameRu(it) }
        ?: s.activeRegionName.takeIf { it.isNotBlank() }
        ?: "Самый быстрый"
    }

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

  fun setActiveRegionDisplay(flag: String, countryNameRu: String, countryCode: String? = null) {
    val cleanCode = normalizeCountryCode(countryCode)
    val safeFlag = flag.ifBlank { cleanCode?.let { CountryFlagResolver.codeToFlag(it) } ?: "⚡" }
    val safeName = countryNameRu.ifBlank { cleanCode?.let { GeoIpResolver.countryNameRu(it) } ?: "Самый быстрый" }
    _state.update {
      it.copy(
        activeCountryCode = cleanCode ?: it.activeCountryCode,
        activeCountryFlag = safeFlag,
        activeRegionName = safeName,
      )
    }
  }

  fun setActiveServerDisplay(server: VpnServer?) {
    if (server == null) {
      _state.update {
        it.copy(
          activeCountryCode = null,
          activeCountryFlag = "⚡",
          activeRegionName = "Самый быстрый",
        )
      }
    } else {
      val code = normalizeCountryCode(server.effectiveCountryCode)
      val flag = server.effectiveCountryFlag.ifBlank {
        code?.let { CountryFlagResolver.codeToFlag(it) } ?: "🌐"
      }
      val name = code?.let { GeoIpResolver.countryNameRu(it) } ?: server.name.ifBlank { "Самый быстрый" }
      _state.update {
        it.copy(
          activeCountryCode = code,
          activeCountryFlag = flag,
          activeRegionName = name,
        )
      }
    }
  }

  private fun normalizeCountryCode(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { it.length == 2 && it != "UN" && it.all { c -> c in 'A'..'Z' } }

  fun setSearching(
    regionCode: String,
    checked: Int,
    total: Int,
    attemptId: Long,
    targetCountryCode: String? = null,
    targetRegionName: String = "",
  ) {
    if (!isActiveAttempt(attemptId)) return
    val cleanCode = normalizeCountryCode(targetCountryCode)
    val resolvedTargetName = targetRegionName.ifBlank {
      when {
        cleanCode != null -> GeoIpResolver.countryNameRu(cleanCode)
        else -> "Все страны"
      }
    }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) } ?: "🌐"
    val probingText = if (total > 0) {
      "$resolvedTargetName ($checked/$total)"
    } else {
      resolvedTargetName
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
        socksProxyPort = 0,
        httpProxyPort = 0,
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
        activeCountryCode = cleanCode,
        activeCountryFlag = flag,
        activeRegionName = resolvedTargetName,
        probingLabel = probingText,
        errorMessage = null,
        statusMessage = status,
      )
    }
  }

  /**
   * Immediately switches unified UI state to yellow `"Переподключение..."` and clears
   * all previous node metrics (ping, timer, traffic, exit IP, country) so stale data
   * from a dropped connection can never linger or mix with the next candidate.
   */
  fun setReconnecting(
    regionCode: String = "",
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
    attemptId: Long = currentAttemptId,
    targetCountryCode: String? = null,
    targetRegionName: String = "",
    fromWatchdog: Boolean = false,
  ) {
    if (attemptId > 0L && !isActiveAttempt(attemptId)) return
    val cleanCode = normalizeCountryCode(targetCountryCode)
    val resolvedName = targetRegionName.ifBlank {
      when {
        cleanCode != null -> GeoIpResolver.countryNameRu(cleanCode)
        regionCode.isNotBlank() -> regionCode
        else -> "Самый быстрый"
      }
    }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) } ?: "🌐"
    val safeMax = autoHopMaxAttempts.coerceAtLeast(autoHopAttempt.coerceAtLeast(1))
    val probingText = if (autoHopAttempt > 0) {
      "$resolvedName ($autoHopAttempt/$safeMax)"
    } else {
      resolvedName
    }
    val statusMsg = when {
      fromWatchdog && autoHopAttempt > 0 -> "Переподключение… ($autoHopAttempt/$safeMax)"
      fromWatchdog -> "Переподключение…"
      autoHopAttempt > 0 -> "Переподключение к $resolvedName ($autoHopAttempt/$safeMax)…"
      else -> "Переподключение…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = "Переподключение...",
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
        activeRegionCode = regionCode.ifBlank { resolvedName },
        socksProxyPort = 0,
        httpProxyPort = 0,
        bytesSent = 0L,
        bytesReceived = 0L,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = autoHopAttempt,
        autoHopMaxAttempts = safeMax,
        searchProgress = SearchProgressState(
          targetRegionName = resolvedName,
          targetCountryCode = cleanCode,
          checkedCount = 0,
          totalCount = 0,
          attemptIndex = autoHopAttempt,
          attemptTotal = safeMax,
        ),
        exitIp = null,
        resolvedCountryCode = null,
        resolvedCountryFlag = null,
        activeCountryCode = cleanCode,
        activeCountryFlag = flag,
        activeRegionName = resolvedName,
        probingLabel = probingText,
        errorMessage = null,
        statusMessage = statusMsg,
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
    isReconnect: Boolean = false,
  ) {
    if (attemptId > 0L && !isActiveAttempt(attemptId)) return
    val cleanCode = normalizeCountryCode(targetCountryCode)
    val resolvedTargetName = targetRegionName.ifBlank {
      cleanCode?.let { GeoIpResolver.countryNameRu(it) } ?: regionCode
    }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) } ?: "🌐"
    val safeMax = autoHopMaxAttempts.coerceAtLeast(autoHopAttempt.coerceAtLeast(1))
    val phase = if (isReconnect) "Переподключение..." else "Подключение…"
    val probingText = if (autoHopAttempt > 0) {
      "$resolvedTargetName ($autoHopAttempt/$safeMax)"
    } else {
      resolvedTargetName
    }
    val msg = if (autoHopAttempt > 0) {
      "$phase ($autoHopAttempt/$safeMax)"
    } else {
      phase
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = phase,
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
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
        autoHopMaxAttempts = safeMax,
        searchProgress = SearchProgressState(
          targetRegionName = resolvedTargetName,
          targetCountryCode = cleanCode,
          checkedCount = it.probeChecked,
          totalCount = it.probeTotal,
          attemptIndex = autoHopAttempt,
          attemptTotal = safeMax,
        ),
        exitIp = null,
        resolvedCountryCode = null,
        resolvedCountryFlag = null,
        activeCountryCode = cleanCode,
        activeCountryFlag = flag,
        activeRegionName = resolvedTargetName,
        probingLabel = probingText,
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
    isReconnect: Boolean = false,
  ) {
    if (attemptId > 0L && !isActiveAttempt(attemptId)) return
    val cleanCode = normalizeCountryCode(targetCountryCode)
    val resolvedTargetName = targetRegionName.ifBlank {
      cleanCode?.let { GeoIpResolver.countryNameRu(it) } ?: regionCode
    }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) }
    val safeMax = autoHopMaxAttempts.coerceAtLeast(autoHopAttempt.coerceAtLeast(1))
    val phase = if (isReconnect) "Переподключение..." else "Проверка узла…"
    val probingText = if (autoHopAttempt > 0) {
      "$resolvedTargetName ($autoHopAttempt/$safeMax)"
    } else {
      resolvedTargetName
    }
    val msg = if (autoHopAttempt > 0) {
      "$phase ($autoHopAttempt/$safeMax)"
    } else {
      phase
    }
    _state.update {
      val keepExitIp = it.resolvedCountryCode != null && cleanCode != null && it.resolvedCountryCode == cleanCode
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
        attemptId = attemptId,
        phaseLabel = phase,
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
        activeRegionCode = regionCode.ifBlank { it.activeRegionCode },
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = autoHopAttempt,
        autoHopMaxAttempts = safeMax,
        searchProgress = SearchProgressState(
          targetRegionName = resolvedTargetName,
          targetCountryCode = cleanCode,
          checkedCount = it.probeChecked,
          totalCount = it.probeTotal,
          attemptIndex = autoHopAttempt,
          attemptTotal = safeMax,
        ),
        exitIp = if (keepExitIp) it.exitIp else null,
        resolvedCountryCode = if (keepExitIp) it.resolvedCountryCode else null,
        resolvedCountryFlag = if (keepExitIp) it.resolvedCountryFlag else null,
        activeCountryCode = cleanCode,
        activeCountryFlag = flag ?: if (cleanCode == null) "🌐" else it.activeCountryFlag,
        activeRegionName = resolvedTargetName,
        probingLabel = probingText,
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
    val cleanCode = normalizeCountryCode(countryCode)
    val cleanIp = exitIp?.trim()?.takeIf { it.isNotEmpty() }
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) }
    markPoolServerVerified(serverId, pingMs, exitIp = cleanIp, countryCode = cleanCode)
    val now = System.currentTimeMillis()
    _state.update {
      val countryChanged = cleanCode != null && it.resolvedCountryCode != null && cleanCode != it.resolvedCountryCode
      val resolvedCode = cleanCode ?: it.resolvedCountryCode ?: it.activeCountryCode
      val resolvedFlag = flag ?: it.resolvedCountryFlag ?: resolvedCode?.let { c -> CountryFlagResolver.codeToFlag(c) }
      val resolvedName = resolvedCode?.let { c -> GeoIpResolver.countryNameRu(c) } ?: it.activeRegionName
      val finalIp = when {
        cleanIp != null -> cleanIp
        countryChanged -> null
        else -> it.exitIp
      }
      it.copy(
        connectionState = VpnConnectionState.CONNECTED,
        attemptId = generation,
        phaseLabel = "Канал проверен",
        connectedSinceMillis = it.connectedSinceMillis ?: now,
        isChannelVerified = true,
        pingMs = pingMs,
        exitIp = finalIp,
        resolvedCountryCode = resolvedCode,
        resolvedCountryFlag = resolvedFlag,
        activeCountryCode = resolvedCode,
        activeCountryFlag = resolvedFlag ?: it.activeCountryFlag,
        activeRegionName = resolvedName,
        probingLabel = "",
        errorMessage = null,
        statusMessage = VERIFIED_STATUS_MESSAGE,
      )
    }
    if (serverId.isNotBlank()) {
      _channelVerifiedEvents.tryEmit(
        ChannelVerifiedEvent(
          serverId = serverId,
          pingMs = pingMs,
          exitIp = cleanIp,
          generation = generation,
        ),
      )
    }
  }

  fun updateExitIp(exitIp: String, generation: Long) {
    if (!isActiveGeneration(generation)) return
    val cleanIp = exitIp.trim().takeIf { it.isNotEmpty() } ?: return
    _state.update { it.copy(exitIp = cleanIp) }
  }

  fun updateExitGeo(exitIp: String?, countryCode: String?, attemptId: Long) {
    if (!isActiveAttempt(attemptId)) return
    val cleanIp = exitIp?.trim()?.takeIf { it.isNotEmpty() }
    val cleanCode = normalizeCountryCode(countryCode)
    val flag = cleanCode?.let { CountryFlagResolver.codeToFlag(it) }
    _state.update {
      val countryChanged = cleanCode != null && it.resolvedCountryCode != null && cleanCode != it.resolvedCountryCode
      val finalIp = when {
        cleanIp != null -> cleanIp
        countryChanged -> null
        else -> it.exitIp
      }
      val finalCode = cleanCode ?: it.resolvedCountryCode
      val finalFlag = flag ?: it.resolvedCountryFlag
      val finalRegionName = finalCode?.let { c -> GeoIpResolver.countryNameRu(c) } ?: it.activeRegionName
      it.copy(
        exitIp = finalIp,
        resolvedCountryCode = finalCode,
        resolvedCountryFlag = finalFlag,
        activeCountryCode = finalCode ?: it.activeCountryCode,
        activeCountryFlag = finalFlag ?: it.activeCountryFlag,
        activeRegionName = finalRegionName,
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
    setReconnecting(
      regionCode = "${server.effectiveCountryFlag} ${server.name}".trim(),
      autoHopAttempt = attempt,
      autoHopMaxAttempts = maxAttempts,
      attemptId = generation,
      targetCountryCode = server.effectiveCountryCode,
      targetRegionName = GeoIpResolver.countryNameRu(server.effectiveCountryCode),
      fromWatchdog = fromWatchdog,
    )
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
        bytesSent = 0L,
        bytesReceived = 0L,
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
        probingLabel = "",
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
        elapsedSeconds = 0L,
        bytesSent = 0L,
        bytesReceived = 0L,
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
        probingLabel = "",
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
