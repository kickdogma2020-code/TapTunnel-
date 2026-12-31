package com.example.vpn

import com.example.model.AutoHopTimeoutEvent
import com.example.model.ChannelVerifiedEvent
import com.example.model.DiagnosticLogEntry
import com.example.model.LogLevel
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object TunnelStateHolder {
  private const val MAX_LOGS = 250
  const val VERIFIED_STATUS_MESSAGE = "КАНАЛ ПРОВЕРЕН • ИНТЕРНЕТ РАБОТАЕТ"

  private val logIdGen = AtomicLong(1L)
  private val generationCounter = AtomicLong(0L)

  private val _state = MutableStateFlow(TunnelUiState())
  val state: StateFlow<TunnelUiState> = _state.asStateFlow()

  private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
  val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

  private val _autoHopTimeoutEvents = MutableSharedFlow<AutoHopTimeoutEvent>(extraBufferCapacity = 16)
  val autoHopTimeoutEvents: SharedFlow<AutoHopTimeoutEvent> = _autoHopTimeoutEvents.asSharedFlow()

  private val _channelVerifiedEvents = MutableSharedFlow<ChannelVerifiedEvent>(extraBufferCapacity = 16)
  val channelVerifiedEvents: SharedFlow<ChannelVerifiedEvent> = _channelVerifiedEvents.asSharedFlow()

  val currentGeneration: Long
    get() = generationCounter.get()

  fun nextGeneration(): Long = generationCounter.incrementAndGet()

  fun isActiveGeneration(generation: Long): Boolean = generationCounter.get() == generation

  fun setConnecting(
    regionCode: String,
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
  ) {
    val msg = if (autoHopAttempt > 0) {
      "Подключение... подбор живого канала (попытка $autoHopAttempt/$autoHopMaxAttempts)"
    } else {
      "Инициализация ядра sing-box…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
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
        exitIp = null,
        errorMessage = null,
        statusMessage = msg,
      )
    }
  }

  fun setConnected(
    regionCode: String,
    autoHopAttempt: Int = 0,
    autoHopMaxAttempts: Int = 8,
  ) {
    val now = System.currentTimeMillis()
    val msg = if (autoHopAttempt > 0) {
      "Подключение... подбор живого канала (попытка $autoHopAttempt/$autoHopMaxAttempts)"
    } else {
      "Проверка живого канала…"
    }
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTED,
        connectedSinceMillis = it.connectedSinceMillis ?: now,
        activeRegionCode = regionCode.ifBlank { it.activeRegionCode },
        isChannelVerified = false,
        autoHopAttempt = autoHopAttempt,
        autoHopMaxAttempts = autoHopMaxAttempts,
        errorMessage = null,
        statusMessage = msg,
      )
    }
  }

  fun setChannelVerified(
    serverId: String,
    pingMs: Long,
    exitIp: String?,
    generation: Long,
  ) {
    if (!isActiveGeneration(generation)) return
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTED,
        isChannelVerified = true,
        pingMs = pingMs,
        exitIp = exitIp ?: it.exitIp,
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

  fun emitAutoHopTimeout(
    serverId: String,
    attempt: Int,
    maxAttempts: Int,
    generation: Long,
  ) {
    if (!isActiveGeneration(generation)) return
    _autoHopTimeoutEvents.tryEmit(
      AutoHopTimeoutEvent(
        serverId = serverId,
        attempt = attempt,
        maxAttempts = maxAttempts,
        generation = generation,
      ),
    )
  }

  fun setDisconnecting() {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.DISCONNECTING,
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
        connectedSinceMillis = null,
        elapsedSeconds = 0L,
        socksProxyPort = 0,
        httpProxyPort = 0,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = 0,
        exitIp = null,
        errorMessage = null,
        statusMessage = message,
      )
    }
  }

  fun setError(message: String) {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.ERROR,
        connectedSinceMillis = null,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
        pingMs = null,
        isChannelVerified = false,
        autoHopAttempt = 0,
        exitIp = null,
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

  fun addLog(message: String, level: LogLevel = LogLevel.INFO) {
    val entry = DiagnosticLogEntry(
      id = logIdGen.getAndIncrement(),
      timestampMillis = System.currentTimeMillis(),
      level = level,
      message = message,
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
