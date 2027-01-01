package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.TunnelSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.tunnelDataStore: DataStore<Preferences> by preferencesDataStore(
  name = "taptunnel_settings"
)

class TunnelSettingsRepository(private val context: Context) {

  private object Keys {
    val SELECTED_REGION = stringPreferencesKey("selected_region")
    val CUSTOM_CONFIG_JSON = stringPreferencesKey("custom_config_json")
    val SPLIT_BYPASS_SELF = booleanPreferencesKey("split_bypass_self")
    val MTU = intPreferencesKey("mtu")
    val DNS_SERVER = stringPreferencesKey("dns_server")
    val TUN_STACK = stringPreferencesKey("tun_stack")
    val DEBUG_LOGGING_ENABLED = booleanPreferencesKey("debug_logging_enabled")
    val KEEP_LEGACY_REALITY_FP = booleanPreferencesKey("keep_legacy_reality_fp")
    val REALITY_RECORD_FRAGMENT = booleanPreferencesKey("reality_record_fragment")
  }

  val settingsFlow: Flow<TunnelSettings> = context.tunnelDataStore.data.map { prefs ->
    val storedMtu = prefs[Keys.MTU]
    // Automatically migrate legacy oversized values (e.g. 8500 / 9000) down to 1400
    val safeMtu = if (storedMtu == null || storedMtu > TunnelSettings.MAX_MTU) {
      TunnelSettings.DEFAULT_MTU
    } else {
      storedMtu.coerceIn(TunnelSettings.MIN_MTU, TunnelSettings.MAX_MTU)
    }

    val storedStack = prefs[Keys.TUN_STACK]?.lowercase().orEmpty()
    val safeStack = when (storedStack) {
      "mixed", "system", "gvisor" -> storedStack
      else -> TunnelSettings.DEFAULT_TUN_STACK
    }

    TunnelSettings(
      selectedRegionCode = prefs[Keys.SELECTED_REGION] ?: "",
      customConfigJson = prefs[Keys.CUSTOM_CONFIG_JSON] ?: "",
      splitTunnelBypassSelf = prefs[Keys.SPLIT_BYPASS_SELF] ?: true,
      mtu = safeMtu,
      dnsServer = prefs[Keys.DNS_SERVER]?.ifBlank { TunnelSettings.DEFAULT_DNS_SERVER }
        ?: TunnelSettings.DEFAULT_DNS_SERVER,
      tunStack = safeStack,
      debugLoggingEnabled = prefs[Keys.DEBUG_LOGGING_ENABLED] ?: false,
      keepLegacyRealityFingerprint = prefs[Keys.KEEP_LEGACY_REALITY_FP] ?: false,
      realityRecordFragment = prefs[Keys.REALITY_RECORD_FRAGMENT] ?: false,
    )
  }

  suspend fun getCurrentSettings(): TunnelSettings = settingsFlow.first()

  suspend fun updateRegion(regionCode: String) {
    context.tunnelDataStore.edit { it[Keys.SELECTED_REGION] = regionCode.trim().uppercase() }
  }

  suspend fun updateSettings(settings: TunnelSettings) {
    val safeStack = when (settings.tunStack.trim().lowercase()) {
      "mixed", "system", "gvisor" -> settings.tunStack.trim().lowercase()
      else -> TunnelSettings.DEFAULT_TUN_STACK
    }
    context.tunnelDataStore.edit { prefs ->
      prefs[Keys.SELECTED_REGION] = settings.selectedRegionCode.trim().uppercase()
      prefs[Keys.CUSTOM_CONFIG_JSON] = settings.customConfigJson.trim()
      prefs[Keys.SPLIT_BYPASS_SELF] = settings.splitTunnelBypassSelf
      prefs[Keys.MTU] = settings.mtu.coerceIn(TunnelSettings.MIN_MTU, TunnelSettings.MAX_MTU)
      prefs[Keys.DNS_SERVER] = settings.dnsServer.trim().ifBlank { TunnelSettings.DEFAULT_DNS_SERVER }
      prefs[Keys.TUN_STACK] = safeStack
      prefs[Keys.DEBUG_LOGGING_ENABLED] = settings.debugLoggingEnabled
      prefs[Keys.KEEP_LEGACY_REALITY_FP] = settings.keepLegacyRealityFingerprint
      prefs[Keys.REALITY_RECORD_FRAGMENT] = settings.realityRecordFragment
    }
  }
}
