package com.example.vpn

import com.example.model.DiagnosticLogEntry
import com.example.model.LogLevel
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object TunnelStateHolder {
  private const val MAX_LOGS = 250

  private val logIdGen = AtomicLong(1L)
  private val _state = MutableStateFlow(TunnelUiState())
  val state: StateFlow<TunnelUiState> = _state.asStateFlow()

  private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
  val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

  fun setConnecting(regionCode: String) {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTING,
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
        errorMessage = null,
        statusMessage = "Инициализация ядра sing-box…",
      )
    }
  }

  fun setConnected(regionCode: String) {
    val now = System.currentTimeMillis()
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.CONNECTED,
        connectedSinceMillis = it.connectedSinceMillis ?: now,
        activeRegionCode = regionCode.ifBlank { it.activeRegionCode },
        errorMessage = null,
        statusMessage = "Защищённый канал активен",
      )
    }
  }

  fun setDisconnecting() {
    _state.update {
      it.copy(
        connectionState = VpnConnectionState.DISCONNECTING,
        uploadSpeedBytesPerSec = 0L,
        downloadSpeedBytesPerSec = 0L,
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
