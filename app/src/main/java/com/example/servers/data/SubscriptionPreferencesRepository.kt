package com.example.servers.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.servers.model.VpnServer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.subscriptionDataStore: DataStore<Preferences> by preferencesDataStore(
  name = "taptunnel_subscriptions"
)

data class SubscriptionPrefs(
  val customUrls: List<String> = emptyList(),
  val manualLinks: List<String> = emptyList(),
  val openVpnEnabled: Boolean = false,
  val selectedServer: VpnServer? = null,
)

class SubscriptionPreferencesRepository(private val context: Context) {

  private val json = Json { ignoreUnknownKeys = true }

  private object Keys {
    val CUSTOM_URLS = stringPreferencesKey("custom_subscription_urls_json")
    val MANUAL_LINKS = stringPreferencesKey("manual_server_links_json")
    val OPENVPN_ENABLED = booleanPreferencesKey("openvpn_vpngate_enabled")
    val SELECTED_SERVER = stringPreferencesKey("selected_vpn_server_json")
  }

  val prefsFlow: Flow<SubscriptionPrefs> = context.subscriptionDataStore.data.map { prefs ->
    val urls = prefs[Keys.CUSTOM_URLS]
      ?.let { raw -> runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull() }
      .orEmpty()
    val manualLinks = prefs[Keys.MANUAL_LINKS]
      ?.let { raw -> runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull() }
      .orEmpty()
    val selected = prefs[Keys.SELECTED_SERVER]
      ?.let { raw -> runCatching { json.decodeFromString<VpnServer>(raw) }.getOrNull() }
    SubscriptionPrefs(
      customUrls = urls,
      manualLinks = manualLinks,
      openVpnEnabled = prefs[Keys.OPENVPN_ENABLED] ?: false,
      selectedServer = selected,
    )
  }

  suspend fun saveCustomUrls(urls: List<String>) {
    val cleaned = urls.map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.CUSTOM_URLS] = json.encodeToString(cleaned)
    }
  }

  suspend fun saveManualLinks(links: List<String>) {
    val cleaned = links.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.MANUAL_LINKS] = json.encodeToString(cleaned)
    }
  }

  suspend fun setOpenVpnEnabled(enabled: Boolean) {
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.OPENVPN_ENABLED] = enabled
    }
  }

  suspend fun saveSelectedServer(server: VpnServer?) {
    context.subscriptionDataStore.edit { prefs ->
      if (server == null) {
        prefs.remove(Keys.SELECTED_SERVER)
      } else {
        prefs[Keys.SELECTED_SERVER] = json.encodeToString(server)
      }
    }
  }
}
