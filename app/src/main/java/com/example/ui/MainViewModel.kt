package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.TunnelSettingsRepository
import com.example.model.DiagnosticLogEntry
import com.example.model.KnownRegions
import com.example.model.LogLevel
import com.example.model.RegionOption
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

  private val settingsRepository = TunnelSettingsRepository(application)

  val tunnelState: StateFlow<TunnelUiState> = TunnelStateHolder.state

  val settings: StateFlow<TunnelSettings> = settingsRepository.settingsFlow
    .stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = TunnelSettings(),
    )

  val logs: StateFlow<List<DiagnosticLogEntry>> = TunnelStateHolder.logs

  val regions: StateFlow<List<RegionOption>> = combine(
    tunnelState,
    settings,
  ) { state, currentSettings ->
    val base = KnownRegions.defaults.toMutableList()
    val existingCodes = base.map { it.code }.toMutableSet()
    state.availableRegionCodes.forEach { rawCode ->
      val code = rawCode.trim().uppercase()
      if (code.isNotEmpty() && existingCodes.add(code)) {
        base.add(KnownRegions.findByCode(code))
      }
    }
    val selected = currentSettings.selectedRegionCode.trim().uppercase()
    if (selected.isNotEmpty() && existingCodes.add(selected)) {
      base.add(KnownRegions.findByCode(selected))
    }
    base
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.WhileSubscribed(5_000L),
    initialValue = KnownRegions.defaults,
  )

  fun prepareVpnIntent(): Intent? = VpnService.prepare(getApplication())

  /**
   * Single-tap connect / disconnect action.
   * Returns an Intent if Android OS VPN consent is needed first, or null if handled immediately.
   */
  fun onSingleTapPowerButton(): Intent? {
    val current = tunnelState.value.connectionState
    return when (current) {
      VpnConnectionState.DISCONNECTED,
      VpnConnectionState.ERROR -> {
        val prepareIntent = prepareVpnIntent()
        if (prepareIntent != null) {
          TunnelStateHolder.addLog("Запрос системного разрешения VPN", LogLevel.INFO)
          prepareIntent
        } else {
          startVpnService()
          null
        }
      }
      VpnConnectionState.CONNECTING,
      VpnConnectionState.CONNECTED -> {
        stopVpnService()
        null
      }
      VpnConnectionState.DISCONNECTING -> null
    }
  }

  fun startVpnService() {
    val context = getApplication<Application>()
    val intent = TapTunnelVpnService.connectIntent(context)
    ContextCompat.startForegroundService(context, intent)
  }

  /**
   * Starts the real `sing-box` (libbox) VPN tunnel for the chosen [server].
   * Returns a VPN permission consent [Intent] if Android OS requires approval first,
   * or null if the foreground VPN service has been started immediately.
   */
  fun connectSingBoxOrPrepare(
    server: VpnServer,
    bypassRuTraffic: Boolean = true,
    hopAttempt: Int = 1,
    hopMaxAttempts: Int = TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
    hopGeneration: Long = 0L,
    strictCountryCode: String? = null,
    isAutoFastest: Boolean = strictCountryCode.isNullOrBlank(),
    excludedServerIds: List<String> = emptyList(),
  ): Intent? {
    val currentSettings = settings.value
    val mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT
    val configJson = SingBoxConfigBuilder.buildConfigJson(
      server = server,
      tunMtu = currentSettings.mtu,
      mixedProxyPort = mixedPort,
      dnsServer = currentSettings.dnsServer,
      bypassRuTraffic = bypassRuTraffic,
      tunStack = currentSettings.tunStack,
      debugLogging = currentSettings.debugLoggingEnabled,
      keepLegacyRealityFingerprint = currentSettings.keepLegacyRealityFingerprint,
      realityRecordFragment = currentSettings.realityRecordFragment,
    ) ?: run {
      TunnelStateHolder.setError("Сервер ${server.name} (${server.protocol.displayName}) не поддерживается или имеет некорректные параметры sing-box.")
      return null
    }

    val prepareIntent = prepareVpnIntent()
    if (prepareIntent != null) {
      TunnelStateHolder.addLog("Запрос системного разрешения VPN для ${server.name}", LogLevel.INFO)
      return prepareIntent
    }

    startSingBoxService(
      server = server,
      configJsonOverride = configJson,
      bypassRuTraffic = bypassRuTraffic,
      hopAttempt = hopAttempt,
      hopMaxAttempts = hopMaxAttempts,
      hopGeneration = hopGeneration,
      strictCountryCode = strictCountryCode,
      isAutoFastest = isAutoFastest,
      excludedServerIds = excludedServerIds,
    )
    return null
  }

  fun startSingBoxService(
    server: VpnServer,
    configJsonOverride: String? = null,
    bypassRuTraffic: Boolean = true,
    hopAttempt: Int = 1,
    hopMaxAttempts: Int = TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
    hopGeneration: Long = 0L,
    strictCountryCode: String? = null,
    isAutoFastest: Boolean = strictCountryCode.isNullOrBlank(),
    excludedServerIds: List<String> = emptyList(),
  ) {
    val currentSettings = settings.value
    val mixedPort = SingBoxConfigBuilder.DEFAULT_MIXED_PROXY_PORT
    val configJson = configJsonOverride ?: SingBoxConfigBuilder.buildConfigJson(
      server = server,
      tunMtu = currentSettings.mtu,
      mixedProxyPort = mixedPort,
      dnsServer = currentSettings.dnsServer,
      bypassRuTraffic = bypassRuTraffic,
      tunStack = currentSettings.tunStack,
      debugLogging = currentSettings.debugLoggingEnabled,
      keepLegacyRealityFingerprint = currentSettings.keepLegacyRealityFingerprint,
      realityRecordFragment = currentSettings.realityRecordFragment,
    ) ?: return

    val context = getApplication<Application>()
    val label = "${server.countryFlag} ${server.name}".trim()
    val intent = TapTunnelVpnService.connectSingBoxIntent(
      context = context,
      configJson = configJson,
      serverLabel = label,
      mixedProxyPort = mixedPort,
      serverId = server.id,
      hopAttempt = hopAttempt,
      hopMaxAttempts = hopMaxAttempts,
      hopGeneration = hopGeneration,
      strictCountryCode = strictCountryCode,
      isAutoFastest = isAutoFastest,
      excludedServerIds = excludedServerIds,
    )
    ContextCompat.startForegroundService(context, intent)
  }

  fun stopVpnService() {
    val context = getApplication<Application>()
    context.startService(TapTunnelVpnService.disconnectIntent(context))
  }

  fun stopVpnServiceWithError(errorMessage: String) {
    val context = getApplication<Application>()
    context.startService(TapTunnelVpnService.disconnectIntent(context, errorMessage = errorMessage))
  }

  fun selectRegion(regionCode: String) {
    val normalized = regionCode.trim().uppercase()
    viewModelScope.launch {
      settingsRepository.updateRegion(normalized)
      val currentState = tunnelState.value.connectionState
      if (currentState == VpnConnectionState.CONNECTED || currentState == VpnConnectionState.CONNECTING) {
        val context = getApplication<Application>()
        ContextCompat.startForegroundService(
          context,
          TapTunnelVpnService.switchRegionIntent(context, normalized),
        )
      }
    }
  }

  fun saveSettings(updated: TunnelSettings) {
    viewModelScope.launch {
      settingsRepository.updateSettings(updated)
      TunnelStateHolder.addLog("Параметры туннеля сохранены", LogLevel.INFO)
    }
  }

  fun resetSettings() {
    viewModelScope.launch {
      settingsRepository.updateSettings(TunnelSettings())
      TunnelStateHolder.addLog("Параметры сброшены по умолчанию", LogLevel.INFO)
    }
  }

  fun clearLogs() {
    TunnelStateHolder.clearLogs()
  }
}
