package com.example.servers.data

import com.example.servers.model.FeedCategory
import com.example.servers.model.SourceAnalyticsEntry
import com.example.servers.model.SubscriptionFeed
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class FeedFetchOutcome(
  val feedId: String,
  val label: String,
  val servers: List<VpnServer>,
  val error: String?,
  val resolvedUrl: String? = null,
  val mirrorUsed: String = "",
  val categoryTag: String = "",
  val deferredXhttpCount: Int = 0,
)

data class FetchResult(
  val servers: List<VpnServer>,
  val totalParsedBeforeFilter: Int = servers.size,
  val filteredRuCount: Int = 0,
  val deferredXhttpCount: Int = 0,
  val succeededSources: Int,
  val totalSources: Int,
  val errors: List<String>,
  val feedOutcomes: List<FeedFetchOutcome> = emptyList(),
)

class ServerRepository(
  private val httpClient: OkHttpClient = defaultHttpClient(),
) {

  companion object {
    const val TIMEOUT_SECONDS = 15L
    const val MAX_CHECK_CANDIDATES = 1200
    const val MIN_QUOTA_PER_COUNTRY = 15
    const val GITHUB_TOPIC_SEARCH_URL =
      "https://api.github.com/search/repositories?q=topic:vpn-keys+russia&sort=updated&order=desc&per_page=10"
    const val DISCOVERY_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private const val MAX_DISCOVERED_FEED_URLS = 10

    private val discoveryCandidatePaths = listOf(
      "verified_configs.txt",
      "speed_tested.txt",
      "all_configs.txt",
      "vless.txt",
      "HYSTERIA2.txt",
      "sub.txt",
    )

    private val knownFeedRepoSlugs = setOf(
      "aviamastersgh/vpn-free-russia",
      "luxxuria/harvester",
      "flaafix/aetrisvpn-white-list-lite",
      "subzio/subzio",
      "igareck/vpn-configs-for-russia",
      "au1rxx/free-vpn-subscriptions",
      "matinghanbari/v2ray-configs",
      "kort0881/vpn-vless-configs-russia",
    )

    val defaultFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "au1rxx_verified",
        label = "Au1rxx Verified (Base64)",
        urls = listOf(
          "https://raw.githubusercontent.com/Au1rxx/free-vpn-subscriptions/main/output/v2ray-base64.txt",
          "https://github.com/Au1rxx/free-vpn-subscriptions/raw/main/output/v2ray-base64.txt",
          "https://cdn.jsdelivr.net/gh/Au1rxx/free-vpn-subscriptions@main/output/v2ray-base64.txt",
          "https://raw.githack.com/Au1rxx/free-vpn-subscriptions/main/output/v2ray-base64.txt",
        ),
        category = FeedCategory.VERIFIED_GLOBAL,
      ),
      SubscriptionFeed(
        id = "aviamasters_verified",
        label = "AviaMastersGH Verified",
        urls = listOf(
          "https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/verified_configs.txt",
          "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/verified_configs.txt",
        ),
        category = FeedCategory.VERIFIED_GLOBAL,
      ),
      SubscriptionFeed(
        id = "aviamasters_all",
        label = "AviaMastersGH All",
        urls = listOf(
          "https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/all_configs.txt",
          "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/all_configs.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "aviamasters_ru",
        label = "AviaMastersGH RU Whitelist",
        urls = listOf(
          "https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/ru_configs.txt",
          "https://raw.githack.com/aviamastersgh/vpn-free-russia/main/ru_configs.txt",
          "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/ru_configs.txt",
        ),
        category = FeedCategory.WHITELIST,
      ),
      SubscriptionFeed(
        id = "luxxuria_speed",
        label = "Luxxuria Speed Tested",
        urls = listOf(
          "https://raw.githubusercontent.com/luxxuria/harvester/main/speed_tested.txt",
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/speed_tested.txt",
        ),
        category = FeedCategory.VERIFIED_GLOBAL,
      ),
      SubscriptionFeed(
        id = "luxxuria_ping",
        label = "Luxxuria Ping Tested",
        urls = listOf(
          "https://raw.githubusercontent.com/luxxuria/harvester/main/ping_tested.txt",
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/ping_tested.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "luxxuria_non_ru",
        label = "Luxxuria Non-RU",
        urls = listOf(
          "https://raw.githubusercontent.com/luxxuria/harvester/main/non_ru.txt",
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/non_ru.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "flaafix_aetris_lite",
        label = "Flaafix AetrisVPN",
        urls = listOf(
          "https://raw.githubusercontent.com/flaafix/AetrisVPN-white-list-lite/main/AetrisVPN.txt",
          "https://cdn.jsdelivr.net/gh/flaafix/AetrisVPN-white-list-lite@main/AetrisVPN.txt",
        ),
        category = FeedCategory.BYPASS_BLACKLIST,
      ),
      SubscriptionFeed(
        id = "subzio_hysteria2",
        label = "Subzio Hysteria2",
        urls = listOf(
          "https://raw.githubusercontent.com/Subzio/subzio/main/HYSTERIA2.txt",
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/HYSTERIA2.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "subzio_trojan",
        label = "Subzio Trojan",
        urls = listOf(
          "https://raw.githubusercontent.com/Subzio/subzio/main/TROJAN.txt",
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/TROJAN.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "subzio_whitelist",
        label = "Subzio White List",
        urls = listOf(
          "https://raw.githubusercontent.com/Subzio/subzio/main/WHITE_LIST_PROXY_COLLECTION.txt",
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/WHITE_LIST_PROXY_COLLECTION.txt",
        ),
        category = FeedCategory.WHITELIST,
      ),
      SubscriptionFeed(
        id = "igareck_black_mobile",
        label = "Igareck Black Mobile (РФ)",
        urls = listOf(
          "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS_mobile.txt",
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS_mobile.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS_mobile.txt",
        ),
        category = FeedCategory.BYPASS_BLACKLIST,
      ),
      SubscriptionFeed(
        id = "igareck_vless_whitelist",
        label = "Igareck White Lists Mobile",
        urls = listOf(
          "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/Vless-Reality-White-Lists-Rus-Mobile.txt",
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/Vless-Reality-White-Lists-Rus-Mobile.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/Vless-Reality-White-Lists-Rus-Mobile.txt",
        ),
        category = FeedCategory.WHITELIST,
      ),
      SubscriptionFeed(
        id = "igareck_black_ss_all",
        label = "Igareck SS+All RUS",
        urls = listOf(
          "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_SS%2BAll_RUS.txt",
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_SS%2BAll_RUS.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_SS%2BAll_RUS.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "matin_hysteria2",
        label = "MatinGhanbari Hysteria2",
        urls = listOf(
          "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/hysteria2.txt",
          "https://cdn.jsdelivr.net/gh/MatinGhanbari/v2ray-configs@main/subscriptions/filtered/subs/hysteria2.txt",
          "https://raw.githack.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/hysteria2.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "matin_vless",
        label = "MatinGhanbari VLESS",
        urls = listOf(
          "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt",
          "https://cdn.jsdelivr.net/gh/MatinGhanbari/v2ray-configs@main/subscriptions/filtered/subs/vless.txt",
          "https://raw.githack.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
      SubscriptionFeed(
        id = "matin_trojan",
        label = "MatinGhanbari Trojan",
        urls = listOf(
          "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/trojan.txt",
          "https://cdn.jsdelivr.net/gh/MatinGhanbari/v2ray-configs@main/subscriptions/filtered/subs/trojan.txt",
          "https://raw.githack.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/trojan.txt",
        ),
        category = FeedCategory.GENERAL,
      ),
    )

    val optionalFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "matin_all_sub",
        label = "MatinGhanbari All Sub",
        urls = listOf(
          "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/v2ray/all_sub.txt",
          "https://cdn.jsdelivr.net/gh/MatinGhanbari/v2ray-configs@main/subscriptions/v2ray/all_sub.txt",
          "https://raw.githack.com/MatinGhanbari/v2ray-configs/main/subscriptions/v2ray/all_sub.txt",
        ),
        category = FeedCategory.GENERAL,
        enabledByDefault = false,
      ),
      SubscriptionFeed(
        id = "kort0881_vless",
        label = "Kort0881 VLESS Clean",
        urls = listOf(
          "https://raw.githubusercontent.com/kort0881/vpn-vless-configs-russia/main/githubmirror/clean/vless.txt",
          "https://cdn.jsdelivr.net/gh/kort0881/vpn-vless-configs-russia@main/githubmirror/clean/vless.txt",
          "https://raw.githack.com/kort0881/vpn-vless-configs-russia/main/githubmirror/clean/vless.txt",
        ),
        category = FeedCategory.BYPASS_BLACKLIST,
        enabledByDefault = false,
      ),
    )

    val vpnGateFeed = SubscriptionFeed(
      id = "vpn_gate",
      label = "VPN Gate (OpenVPN)",
      urls = listOf("http://www.vpngate.net/api/iphone/"),
      category = FeedCategory.GENERAL,
      isOpenVpnCsv = true,
    )

    fun shouldRunGitHubDiscovery(
      lastDiscoveryMillis: Long?,
      nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
      if (lastDiscoveryMillis == null || lastDiscoveryMillis <= 0L) return true
      return (nowMillis - lastDiscoveryMillis) >= DISCOVERY_MAX_AGE_MS
    }

    internal fun parseGitHubSearchRepos(jsonPayload: String): List<Pair<String, String>> = runCatching {
      val root = Json.parseToJsonElement(jsonPayload).jsonObject
      val items = root["items"]?.jsonArray ?: return@runCatching emptyList()
      items.mapNotNull { elem ->
        val obj = elem.jsonObject
        val fullName = obj["full_name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val branch = obj["default_branch"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "main" }
        if (fullName.contains("/") && fullName.lowercase() !in knownFeedRepoSlugs) {
          fullName to branch
        } else {
          null
        }
      }
    }.getOrDefault(emptyList())

    /**
     * Converts a `raw.githubusercontent.com` URL into a `cdn.jsdelivr.net` mirror URL
     * to help bypass domain blocks automatically.
     */
    fun toJsDelivrMirror(url: String): String? {
      val regex = Regex("""^https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$""")
      val match = regex.matchEntire(url.trim()) ?: return null
      val (user, repo, branch, path) = match.destructured
      return "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$path"
    }

    fun toRawGitHubUrl(url: String): String? {
      val regex = Regex("""^https://cdn\.jsdelivr\.net/gh/([^/]+)/([^/@]+)@([^/]+)/(.+)$""")
      val match = regex.matchEntire(url.trim()) ?: return null
      val (user, repo, branch, path) = match.destructured
      return "https://raw.githubusercontent.com/$user/$repo/$branch/$path"
    }

    fun toRawGitHackUrl(url: String): String? {
      val regex = Regex("""^https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$""")
      val match = regex.matchEntire(url.trim()) ?: return null
      val (user, repo, branch, path) = match.destructured
      return "https://raw.githack.com/$user/$repo/$branch/$path"
    }

    fun classifyMirror(url: String?): String {
      val lower = url?.trim()?.lowercase().orEmpty()
      return when {
        lower.contains("raw.githubusercontent.com") -> "raw"
        lower.contains("cdn.jsdelivr.net") -> "jsDelivr"
        lower.contains("raw.githack.com") -> "githack"
        lower.contains("gitlab.com") -> "gitlab"
        lower.contains("github.com") -> "github"
        lower.isBlank() -> "ошибка"
        else -> "direct"
      }
    }

    fun updateSourceAnalytics(
      previous: Map<String, SourceAnalyticsEntry>,
      outcomes: List<FeedFetchOutcome>,
      nowMillis: Long = System.currentTimeMillis(),
    ): Map<String, SourceAnalyticsEntry> {
      val next = LinkedHashMap<String, SourceAnalyticsEntry>(previous)
      for (outcome in outcomes) {
        val prev = next[outcome.feedId]
        val succeeded = outcome.servers.isNotEmpty() || outcome.deferredXhttpCount > 0
        next[outcome.feedId] = SourceAnalyticsEntry(
          feedId = outcome.feedId,
          label = outcome.label,
          lastMirror = if (succeeded) outcome.mirrorUsed.ifBlank { classifyMirror(outcome.resolvedUrl) } else "ошибка",
          lastKeyCount = if (succeeded) outcome.servers.size else (prev?.lastKeyCount ?: 0),
          lastSuccessMillis = if (succeeded) nowMillis else prev?.lastSuccessMillis,
          lastError = if (succeeded) null else outcome.error,
          verifySuccessCount = prev?.verifySuccessCount ?: 0,
          verifyFailureCount = prev?.verifyFailureCount ?: 0,
          categoryTag = outcome.categoryTag.ifBlank { prev?.categoryTag.orEmpty() },
          deferredXhttpCount = if (succeeded) outcome.deferredXhttpCount else (prev?.deferredXhttpCount ?: 0),
        )
      }
      return next
    }

    /**
     * Merges fresh per-source outcomes with the previous per-source cache.
     * Any source that returned non-empty servers replaces its own cache entry;
     * any source that failed or returned empty retains its previous cached servers intact.
     */
    fun mergePerSourceCache(
      previous: Map<String, CachedFeedEntry>,
      outcomes: List<FeedFetchOutcome>,
      nowMillis: Long = System.currentTimeMillis(),
    ): Map<String, CachedFeedEntry> {
      val next = LinkedHashMap<String, CachedFeedEntry>(previous)
      for (outcome in outcomes) {
        if (outcome.servers.isNotEmpty()) {
          next[outcome.feedId] = CachedFeedEntry(
            feedId = outcome.feedId,
            label = outcome.label,
            updatedMillis = nowMillis,
            servers = outcome.servers.distinctBy { it.uniqueConnectionKey },
          )
        }
        // On failure/empty result, intentionally retain previous[outcome.feedId]
      }
      return next
    }

    fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  suspend fun discoverFreshFeedUrls(): List<String> = coroutineScope {
    val searchBody = runCatching {
      downloadText(
        url = GITHUB_TOPIC_SEARCH_URL,
        acceptHeader = "application/vnd.github+json",
      )
    }.getOrNull() ?: return@coroutineScope emptyList()

    val repos = parseGitHubSearchRepos(searchBody)
    if (repos.isEmpty()) return@coroutineScope emptyList()

    val probeJobs = repos.map { (fullName, defaultBranch) ->
      async(Dispatchers.IO) {
        val branches = listOf(defaultBranch, "main", "master").distinct()
        for (branch in branches) {
          for (path in discoveryCandidatePaths) {
            val rawUrl = "https://raw.githubusercontent.com/$fullName/$branch/$path"
            val jsDelivrUrl = "https://cdn.jsdelivr.net/gh/$fullName@$branch/$path"
            for (candidateUrl in listOf(rawUrl, jsDelivrUrl)) {
              val body = runCatching { downloadText(candidateUrl) }.getOrNull() ?: continue
              val parsed = ConfigParser.parseSubscription(body, sourceLabel = "GitHub:$fullName")
              if (parsed.isNotEmpty()) {
                return@async candidateUrl
              }
            }
          }
        }
        null
      }
    }

    probeJobs.awaitAll()
      .filterNotNull()
      .distinct()
      .take(MAX_DISCOVERED_FEED_URLS)
  }

  suspend fun fetchAllServers(
    customUrls: List<String> = emptyList(),
    discoveredUrls: List<String> = emptyList(),
    includeOpenVpn: Boolean = false,
    maxCandidates: Int = MAX_CHECK_CANDIDATES,
    enabledOptionalFeedIds: Set<String> = emptySet(),
  ): FetchResult = coroutineScope {
    val customFeeds = customUrls.mapIndexed { index, rawUrl ->
      val trimmed = rawUrl.trim()
      val primaryRaw = toRawGitHubUrl(trimmed) ?: trimmed
      val fallbackMirror = toJsDelivrMirror(primaryRaw) ?: trimmed
      val fallbackGitHack = toRawGitHackUrl(primaryRaw)
      val orderedUrls = listOfNotNull(primaryRaw, fallbackMirror, fallbackGitHack, trimmed).distinct()
      SubscriptionFeed(
        id = "custom_$index",
        label = "Пользовательский #${index + 1}",
        urls = orderedUrls,
        category = FeedCategory.CUSTOM,
        isCustom = true,
      )
    }

    val knownUrls = (
      defaultFeeds.flatMap { it.urls } +
        optionalFeeds.flatMap { it.urls } +
        customUrls.map { it.trim() }
      ).toSet()
    val discoveredFeeds = discoveredUrls
      .map { it.trim() }
      .filter { it.startsWith("http://") || it.startsWith("https://") }
      .filterNot { it in knownUrls }
      .distinct()
      .mapIndexed { index, rawUrl ->
        val primaryRaw = toRawGitHubUrl(rawUrl) ?: rawUrl
        val fallbackMirror = toJsDelivrMirror(primaryRaw) ?: rawUrl
        val orderedUrls = listOf(primaryRaw, fallbackMirror, rawUrl).distinct()
        SubscriptionFeed(
          id = "github_discovered_$index",
          label = "GitHub Auto #${index + 1}",
          urls = orderedUrls,
          category = FeedCategory.GENERAL,
        )
      }

    val activeOptionalFeeds = optionalFeeds.filter { it.id in enabledOptionalFeedIds }

    val allFeeds = buildList {
      addAll(customFeeds)
      addAll(defaultFeeds)
      addAll(activeOptionalFeeds)
      addAll(discoveredFeeds)
      if (includeOpenVpn) add(vpnGateFeed)
    }

    val deferred = allFeeds.map { feed ->
      async(Dispatchers.IO) { fetchFeedWithFallback(feed) }
    }
    val outcomes = deferred.awaitAll()

    val combined = mutableListOf<VpnServer>()
    val errors = mutableListOf<String>()
    var succeeded = 0
    var deferredXhttpTotal = 0

    for (outcome in outcomes) {
      deferredXhttpTotal += outcome.deferredXhttpCount
      if (outcome.servers.isNotEmpty() || outcome.deferredXhttpCount > 0) {
        succeeded++
        combined.addAll(outcome.servers)
      } else if (outcome.error != null) {
        errors.add(outcome.error)
      }
    }

    val deduped = ConfigParser.deduplicateServers(combined)
    val nonRu = deduped.filterNot { it.isRuRelay || it.countryCode.equals("RU", ignoreCase = true) }
    val filteredRuCount = deduped.size - nonRu.size

    val prioritized = ConfigParser.prioritizeAndFilterByCountry(
      nonRu,
      hideWsTlsWhenCountryHasReality = true,
    )

    // Prioritize Au1rxx -> verified_configs -> speed_tested -> Hysteria2 -> Trojan -> general
    val sampled = selectPriorityShuffledCandidates(prioritized, maxCandidates)

    FetchResult(
      servers = sampled,
      totalParsedBeforeFilter = deduped.size,
      filteredRuCount = filteredRuCount,
      deferredXhttpCount = deferredXhttpTotal,
      succeededSources = succeeded,
      totalSources = allFeeds.size,
      errors = errors,
      feedOutcomes = outcomes,
    )
  }

  internal fun feedPriorityRank(server: VpnServer): Int {
    val label = server.sourceLabel.lowercase()
    return when {
      label.contains("au1rxx") -> 0
      label.contains("verified") -> 1
      label.contains("speed tested") || label.contains("speed_tested") -> 2
      label.contains("hysteria2") || server.protocol == VpnProtocol.HYSTERIA2 -> 3
      label.contains("trojan") || server.protocol == VpnProtocol.TROJAN -> 4
      label.contains("ping tested") || label.contains("ping_tested") -> 5
      label.contains("non-ru") || label.contains("non_ru") -> 6
      server.isWhitelistSource || label.contains("white") || label.contains("ru whitelist") -> 7
      else -> 8
    }
  }

  private fun candidateQualityComparator(): Comparator<VpnServer> =
    compareBy<VpnServer> { ConfigParser.protocolDisguiseRank(it) }
      .thenBy { feedPriorityRank(it) }

  internal fun selectPriorityShuffledCandidates(servers: List<VpnServer>, limit: Int): List<VpnServer> {
    if (servers.isEmpty() || limit <= 0) return emptyList()
    val supported = ConfigParser.prioritizeAndFilterByCountry(
      servers.filter { SingBoxConfigBuilder.isConfigSupported(it) },
      hideWsTlsWhenCountryHasReality = true,
    )
    if (supported.size <= limit) return supported

    // Group by sanitized ISO country code and rank each country's nodes by freshness/protocol quality
    val buckets = LinkedHashMap<String, MutableList<VpnServer>>()
    for (server in supported) {
      val code = GeoIpResolver.sanitizeCountryCode(server.effectiveCountryCode)
      buckets.getOrPut(code) { mutableListOf() }.add(server)
    }
    val orderedQueues = LinkedHashMap<String, ArrayDeque<VpnServer>>(buckets.size)
    for ((code, list) in buckets) {
      val ranked = list.shuffled().sortedWith(candidateQualityComparator())
      orderedQueues[code] = ArrayDeque(ranked)
    }

    val selected = LinkedHashMap<String, VpnServer>(minOf(limit, supported.size))

    // Pass 1: reserve balanced per-country quota (up to MIN_QUOTA_PER_COUNTRY = 15 per country)
    // Prioritizing known countries before UN so small countries (DK, ES, PL, FR) keep rich pools.
    val knownCodesFirst = orderedQueues.keys.sortedBy { it == "UN" }
    for (round in 0 until MIN_QUOTA_PER_COUNTRY) {
      if (selected.size >= limit) break
      for (code in knownCodesFirst) {
        if (selected.size >= limit) break
        val queue = orderedQueues[code] ?: continue
        val next = queue.removeFirstOrNull() ?: continue
        selected.putIfAbsent(next.uniqueConnectionKey, next)
      }
    }

    // Pass 2: fill remaining capacity round-robin across countries with leftover high-priority nodes
    var progressed = true
    while (selected.size < limit && progressed) {
      progressed = false
      for (code in knownCodesFirst) {
        if (selected.size >= limit) break
        val queue = orderedQueues[code] ?: continue
        val next = queue.removeFirstOrNull() ?: continue
        selected.putIfAbsent(next.uniqueConnectionKey, next)
        progressed = true
      }
    }

    return selected.values.toList()
  }

  private suspend fun fetchFeedWithFallback(feed: SubscriptionFeed): FeedFetchOutcome {
    var lastError: String? = null
    val isWhitelist = feed.category == FeedCategory.WHITELIST
    for (url in feed.urls) {
      try {
        val body = downloadText(url)
        val parsed = if (feed.isOpenVpnCsv) {
          ConfigParser.parseVpnGateCsv(body, sourceLabel = feed.label)
        } else {
          ConfigParser.parseSubscription(
            rawContent = body,
            sourceLabel = feed.label,
            isWhitelistSource = isWhitelist,
          )
        }
        if (parsed.isNotEmpty()) {
          val deferredXhttp = if (SingBoxConfigBuilder.supportsXhttp) {
            0
          } else {
            parsed.count { it.isXhttp }
          }
          val readyServers = if (SingBoxConfigBuilder.supportsXhttp) {
            parsed
          } else {
            parsed.filterNot { it.isXhttp }
          }
          return FeedFetchOutcome(
            feedId = feed.id,
            label = feed.label,
            servers = readyServers,
            error = null,
            resolvedUrl = url,
            mirrorUsed = classifyMirror(url),
            categoryTag = feed.category.tag,
            deferredXhttpCount = deferredXhttp,
          )
        } else {
          lastError = "${feed.label}: пустой список ($url)"
        }
      } catch (e: Exception) {
        lastError = "${feed.label}: ${e.javaClass.simpleName}: ${e.message ?: "ошибка сети"}"
      }
    }
    return FeedFetchOutcome(
      feedId = feed.id,
      label = feed.label,
      servers = emptyList(),
      error = lastError,
      resolvedUrl = null,
      mirrorUsed = "ошибка",
      categoryTag = feed.category.tag,
      deferredXhttpCount = 0,
    )
  }

  private suspend fun downloadText(
    url: String,
    acceptHeader: String = "application/json, text/plain, */*",
  ): String = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", "TapTunnel-Android/1.0")
      .header("Accept", acceptHeader)
      .get()
      .build()

    httpClient.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        throw IOException("HTTP ${response.code}")
      }
      val body = response.body ?: throw IOException("Пустой ответ")
      body.string()
    }
  }
}
