package com.example.servers.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.servers.model.CountryWinnerCacheEntry
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.SourceAnalyticsEntry
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.subscriptionDataStore: DataStore<Preferences> by preferencesDataStore(
  name = "taptunnel_subscriptions"
)

@Serializable
data class CachedFeedEntry(
  val feedId: String,
  val label: String,
  val updatedMillis: Long,
  val servers: List<VpnServer>,
)

data class SubscriptionPrefs(
  val customUrls: List<String> = emptyList(),
  val manualLinks: List<String> = emptyList(),
  val openVpnEnabled: Boolean = false,
  val selectedServer: VpnServer? = null,
  val verifiedServers: List<VpnServer> = emptyList(),
  val cachedServers: List<VpnServer> = emptyList(),
  val lastWorkingServer: VpnServer? = null,
  val isAutoFastestSelected: Boolean = true,
  val selectedCountryCode: String = "",
  val lastUpdatedMillis: Long? = null,
  val discoveredUrls: List<String> = emptyList(),
  val discoveryLastUpdatedMillis: Long? = null,
  val feedCacheMap: Map<String, CachedFeedEntry> = emptyMap(),
  val refreshIntervalHours: Int = 6,
  val countryWinnersMap: Map<String, CountryWinnerCacheEntry> = emptyMap(),
  val sourceAnalyticsMap: Map<String, SourceAnalyticsEntry> = emptyMap(),
  val enabledOptionalFeedIds: Set<String> = emptySet(),
)

class SubscriptionPreferencesRepository(private val context: Context) {

  private val json = Json { ignoreUnknownKeys = true }

  private object Keys {
    val CUSTOM_URLS = stringPreferencesKey("custom_subscription_urls_json")
    val MANUAL_LINKS = stringPreferencesKey("manual_server_links_json")
    val OPENVPN_ENABLED = booleanPreferencesKey("openvpn_vpngate_enabled")
    val SELECTED_SERVER = stringPreferencesKey("selected_vpn_server_json")
    val VERIFIED_SERVERS = stringPreferencesKey("verified_vpn_servers_json")
    val CACHED_SERVERS = stringPreferencesKey("cached_vpn_servers_json")
    val LAST_WORKING_SERVER = stringPreferencesKey("last_working_vpn_server_json")
    val IS_AUTO_FASTEST = booleanPreferencesKey("is_auto_fastest_selected")
    val SELECTED_COUNTRY_CODE = stringPreferencesKey("selected_country_code")
    val LAST_UPDATED_MILLIS = longPreferencesKey("servers_last_updated_millis")
    val DISCOVERED_URLS = stringPreferencesKey("github_discovered_feed_urls_json")
    val DISCOVERY_LAST_UPDATED_MILLIS = longPreferencesKey("github_discovery_last_updated_millis")
    val FEED_CACHE_MAP = stringPreferencesKey("per_source_feed_cache_map_json")
    val REFRESH_INTERVAL_HOURS = intPreferencesKey("auto_refresh_interval_hours")
    val COUNTRY_WINNERS_MAP = stringPreferencesKey("country_winners_cache_map_json")
    val SOURCE_ANALYTICS_MAP = stringPreferencesKey("source_analytics_map_json")
    val ENABLED_OPTIONAL_FEEDS = stringPreferencesKey("enabled_optional_feeds_json")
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
    val verified = prefs[Keys.VERIFIED_SERVERS]
      ?.let { raw -> runCatching { json.decodeFromString<List<VpnServer>>(raw) }.getOrNull() }
      .orEmpty()
    val cached = prefs[Keys.CACHED_SERVERS]
      ?.let { raw -> runCatching { json.decodeFromString<List<VpnServer>>(raw) }.getOrNull() }
      .orEmpty()
    val lastWorking = prefs[Keys.LAST_WORKING_SERVER]
      ?.let { raw -> runCatching { json.decodeFromString<VpnServer>(raw) }.getOrNull() }
    val discovered = prefs[Keys.DISCOVERED_URLS]
      ?.let { raw -> runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull() }
      .orEmpty()
    val feedCache = prefs[Keys.FEED_CACHE_MAP]
      ?.let { raw -> runCatching { json.decodeFromString<Map<String, CachedFeedEntry>>(raw) }.getOrNull() }
      .orEmpty()
    val countryWinners = prefs[Keys.COUNTRY_WINNERS_MAP]
      ?.let { raw -> runCatching { json.decodeFromString<Map<String, CountryWinnerCacheEntry>>(raw) }.getOrNull() }
      .orEmpty()
    val sourceAnalytics = prefs[Keys.SOURCE_ANALYTICS_MAP]
      ?.let { raw -> runCatching { json.decodeFromString<Map<String, SourceAnalyticsEntry>>(raw) }.getOrNull() }
      .orEmpty()
    val enabledOptional = prefs[Keys.ENABLED_OPTIONAL_FEEDS]
      ?.let { raw -> runCatching { json.decodeFromString<Set<String>>(raw) }.getOrNull() }
      .orEmpty()
    SubscriptionPrefs(
      customUrls = urls,
      manualLinks = manualLinks,
      openVpnEnabled = prefs[Keys.OPENVPN_ENABLED] ?: false,
      selectedServer = selected,
      verifiedServers = verified,
      cachedServers = cached,
      lastWorkingServer = lastWorking,
      isAutoFastestSelected = prefs[Keys.IS_AUTO_FASTEST] ?: true,
      selectedCountryCode = prefs[Keys.SELECTED_COUNTRY_CODE] ?: "",
      lastUpdatedMillis = prefs[Keys.LAST_UPDATED_MILLIS],
      discoveredUrls = discovered,
      discoveryLastUpdatedMillis = prefs[Keys.DISCOVERY_LAST_UPDATED_MILLIS],
      feedCacheMap = feedCache,
      refreshIntervalHours = prefs[Keys.REFRESH_INTERVAL_HOURS] ?: 6,
      countryWinnersMap = countryWinners,
      sourceAnalyticsMap = sourceAnalytics,
      enabledOptionalFeedIds = enabledOptional,
    )
  }

  suspend fun getCurrentPrefs(): SubscriptionPrefs = prefsFlow.first()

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

  suspend fun saveDiscoveredUrls(
    urls: List<String>,
    timestampMillis: Long = System.currentTimeMillis(),
  ) {
    val cleaned = urls
      .map { it.trim() }
      .filter { it.startsWith("http://") || it.startsWith("https://") }
      .distinct()
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.DISCOVERED_URLS] = json.encodeToString(cleaned)
      prefs[Keys.DISCOVERY_LAST_UPDATED_MILLIS] = timestampMillis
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

  suspend fun saveRegionSelection(
    isAutoFastest: Boolean,
    countryCode: String,
    selectedServer: VpnServer?,
  ) {
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.IS_AUTO_FASTEST] = isAutoFastest
      prefs[Keys.SELECTED_COUNTRY_CODE] = countryCode.trim().uppercase()
      if (selectedServer == null) {
        prefs.remove(Keys.SELECTED_SERVER)
      } else {
        prefs[Keys.SELECTED_SERVER] = json.encodeToString(selectedServer)
      }
    }
  }

  suspend fun saveServerCache(
    verifiedServers: List<VpnServer>,
    cachedServers: List<VpnServer>,
  ) {
    val cleanVerified = verifiedServers
      .filter { it.verifyState == ServerVerifyState.VERIFIED && SingBoxConfigBuilder.isConfigSupported(it) }
      .distinctBy { it.id }
      .take(MAX_PERSISTED_VERIFIED)
    val cleanCached = cachedServers
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) && SingBoxConfigBuilder.isConfigSupported(it) }
      .sortedWith(
        compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
          .thenBy { it.verifyState == ServerVerifyState.TIMEOUT }
          .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE },
      )
      .distinctBy { it.id }
      .take(MAX_PERSISTED_CACHED)

    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.VERIFIED_SERVERS] = json.encodeToString(cleanVerified)
      prefs[Keys.CACHED_SERVERS] = json.encodeToString(cleanCached)
      prefs[Keys.LAST_UPDATED_MILLIS] = System.currentTimeMillis()
    }
  }

  suspend fun saveLastWorkingServer(server: VpnServer) {
    val promoted = server.copy(
      isAvailable = true,
      verifyState = ServerVerifyState.VERIFIED,
    )
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.LAST_WORKING_SERVER] = json.encodeToString(promoted)
      val currentIsAuto = prefs[Keys.IS_AUTO_FASTEST] ?: true
      val currentCountry = prefs[Keys.SELECTED_COUNTRY_CODE].orEmpty().trim().uppercase()
      if (currentIsAuto || currentCountry.isBlank() || currentCountry.equals(promoted.countryCode, ignoreCase = true)) {
        prefs[Keys.SELECTED_SERVER] = json.encodeToString(promoted)
      }

      val existingVerified = prefs[Keys.VERIFIED_SERVERS]
        ?.let { runCatching { json.decodeFromString<List<VpnServer>>(it) }.getOrNull() }
        .orEmpty()
        .filterNot { it.id == promoted.id }
      val nextVerified = (listOf(promoted) + existingVerified).take(MAX_PERSISTED_VERIFIED)
      prefs[Keys.VERIFIED_SERVERS] = json.encodeToString(nextVerified)

      val existingCached = prefs[Keys.CACHED_SERVERS]
        ?.let { runCatching { json.decodeFromString<List<VpnServer>>(it) }.getOrNull() }
        .orEmpty()
        .filterNot { it.id == promoted.id }
      val nextCached = (listOf(promoted) + existingCached).take(MAX_PERSISTED_CACHED)
      prefs[Keys.CACHED_SERVERS] = json.encodeToString(nextCached)
    }
  }

  suspend fun markCachedServerTimeout(serverId: String) {
    if (serverId.isBlank()) return
    context.subscriptionDataStore.edit { prefs ->
      val existingVerified = prefs[Keys.VERIFIED_SERVERS]
        ?.let { runCatching { json.decodeFromString<List<VpnServer>>(it) }.getOrNull() }
        .orEmpty()
        .filterNot { it.id == serverId }
      prefs[Keys.VERIFIED_SERVERS] = json.encodeToString(existingVerified)

      val existingCached = prefs[Keys.CACHED_SERVERS]
        ?.let { runCatching { json.decodeFromString<List<VpnServer>>(it) }.getOrNull() }
        .orEmpty()
        .map { srv ->
          if (srv.id == serverId) srv.copy(verifyState = ServerVerifyState.TIMEOUT) else srv
        }
      prefs[Keys.CACHED_SERVERS] = json.encodeToString(existingCached)

      val lastWorking = prefs[Keys.LAST_WORKING_SERVER]
        ?.let { runCatching { json.decodeFromString<VpnServer>(it) }.getOrNull() }
      if (lastWorking?.id == serverId) {
        prefs.remove(Keys.LAST_WORKING_SERVER)
      }
    }
  }

  suspend fun saveFeedCacheMap(cacheMap: Map<String, CachedFeedEntry>) {
    val trimmed = cacheMap.mapValues { (_, entry) ->
      entry.copy(
        servers = entry.servers
          .filter { SingBoxConfigBuilder.isConfigSupported(it) }
          .distinctBy { it.uniqueConnectionKey }
          .take(MAX_PERSISTED_PER_FEED),
      )
    }
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.FEED_CACHE_MAP] = json.encodeToString(trimmed)
    }
  }

  suspend fun clearFeedCache() {
    context.subscriptionDataStore.edit { prefs ->
      prefs.remove(Keys.FEED_CACHE_MAP)
      prefs.remove(Keys.CACHED_SERVERS)
      prefs.remove(Keys.VERIFIED_SERVERS)
      prefs.remove(Keys.LAST_WORKING_SERVER)
      prefs.remove(Keys.LAST_UPDATED_MILLIS)
    }
  }

  suspend fun saveRefreshIntervalHours(hours: Int) {
    val sanitized = if (hours in setOf(0, 1, 2, 6)) hours else 6
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.REFRESH_INTERVAL_HOURS] = sanitized
    }
  }

  suspend fun saveCountryWinners(winners: Map<String, CountryWinnerCacheEntry>) {
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.COUNTRY_WINNERS_MAP] = json.encodeToString(winners)
    }
  }

  suspend fun saveSourceAnalytics(analytics: Map<String, SourceAnalyticsEntry>) {
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.SOURCE_ANALYTICS_MAP] = json.encodeToString(analytics)
    }
  }

  suspend fun saveEnabledOptionalFeedIds(ids: Set<String>) {
    context.subscriptionDataStore.edit { prefs ->
      prefs[Keys.ENABLED_OPTIONAL_FEEDS] = json.encodeToString(ids)
    }
  }

  suspend fun incrementSourceOutcome(
    sourceLabel: String,
    success: Boolean,
  ): Map<String, SourceAnalyticsEntry> {
    val normalized = sourceLabel.trim()
    if (normalized.isEmpty()) {
      return getCurrentPrefs().sourceAnalyticsMap
    }
    var updatedMap: Map<String, SourceAnalyticsEntry> = emptyMap()
    context.subscriptionDataStore.edit { prefs ->
      val current = prefs[Keys.SOURCE_ANALYTICS_MAP]
        ?.let { raw -> runCatching { json.decodeFromString<Map<String, SourceAnalyticsEntry>>(raw) }.getOrNull() }
        .orEmpty()
        .toMutableMap()
      val matchedKey = current.entries.firstOrNull { (_, entry) ->
        entry.label.equals(normalized, ignoreCase = true)
      }?.key ?: (ServerRepository.defaultFeeds + ServerRepository.optionalFeeds).firstOrNull { feed ->
        feed.label.equals(normalized, ignoreCase = true)
      }?.id ?: return@edit

      val existing = current[matchedKey] ?: SourceAnalyticsEntry(
        feedId = matchedKey,
        label = normalized,
      )
      current[matchedKey] = if (success) {
        existing.copy(verifySuccessCount = existing.verifySuccessCount + 1)
      } else {
        existing.copy(verifyFailureCount = existing.verifyFailureCount + 1)
      }
      updatedMap = current.toMap()
      prefs[Keys.SOURCE_ANALYTICS_MAP] = json.encodeToString(updatedMap)
    }
    return updatedMap
  }

  companion object {
    const val MAX_PERSISTED_VERIFIED = 60
    const val MAX_PERSISTED_CACHED = 120
    const val MAX_PERSISTED_PER_FEED = 80
    const val COUNTRY_WINNER_TTL_MS = 15L * 60L * 1000L

    fun isCountryWinnerFresh(
      entry: CountryWinnerCacheEntry,
      currentNetworkType: String,
      nowMillis: Long = System.currentTimeMillis(),
      ttlMillis: Long = COUNTRY_WINNER_TTL_MS,
    ): Boolean {
      if (entry.checkedAtMillis <= 0L) return false
      val age = nowMillis - entry.checkedAtMillis
      if (age < 0L || age > ttlMillis) return false
      if (currentNetworkType.isNotBlank() &&
        entry.networkType.isNotBlank() &&
        !entry.networkType.equals(currentNetworkType, ignoreCase = true)
      ) {
        return false
      }
      return true
    }
  }
}
