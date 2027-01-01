package com.example.servers.data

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
)

data class FetchResult(
  val servers: List<VpnServer>,
  val totalParsedBeforeFilter: Int = servers.size,
  val filteredRuCount: Int = 0,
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
    const val MAX_CHECK_CANDIDATES = 500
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
    )

    val defaultFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "aviamasters_verified",
        label = "AviaMastersGH Verified",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/verified_configs.txt",
          "https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/verified_configs.txt",
        ),
      ),
      SubscriptionFeed(
        id = "aviamasters_all",
        label = "AviaMastersGH All",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/all_configs.txt",
          "https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/all_configs.txt",
        ),
      ),
      SubscriptionFeed(
        id = "luxxuria_speed",
        label = "Luxxuria Speed Tested",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/speed_tested.txt",
          "https://raw.githubusercontent.com/luxxuria/harvester/main/speed_tested.txt",
        ),
      ),
      SubscriptionFeed(
        id = "luxxuria_ping",
        label = "Luxxuria Ping Tested",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/ping_tested.txt",
          "https://raw.githubusercontent.com/luxxuria/harvester/main/ping_tested.txt",
        ),
      ),
      SubscriptionFeed(
        id = "luxxuria_non_ru",
        label = "Luxxuria Non-RU",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/non_ru.txt",
          "https://raw.githubusercontent.com/luxxuria/harvester/main/non_ru.txt",
        ),
      ),
      SubscriptionFeed(
        id = "flaafix_aetris_lite",
        label = "Flaafix AetrisVPN",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/flaafix/AetrisVPN-white-list-lite@main/AetrisVPN.txt",
          "https://raw.githubusercontent.com/flaafix/AetrisVPN-white-list-lite/main/AetrisVPN.txt",
        ),
      ),
      SubscriptionFeed(
        id = "subzio_hysteria2",
        label = "Subzio Hysteria2",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/HYSTERIA2.txt",
          "https://raw.githubusercontent.com/Subzio/subzio/main/HYSTERIA2.txt",
        ),
      ),
      SubscriptionFeed(
        id = "subzio_trojan",
        label = "Subzio Trojan",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/TROJAN.txt",
          "https://raw.githubusercontent.com/Subzio/subzio/main/TROJAN.txt",
        ),
      ),
      SubscriptionFeed(
        id = "subzio_whitelist",
        label = "Subzio White List",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/Subzio/subzio@main/WHITE_LIST_PROXY_COLLECTION.txt",
          "https://raw.githubusercontent.com/Subzio/subzio/main/WHITE_LIST_PROXY_COLLECTION.txt",
        ),
      ),
      SubscriptionFeed(
        id = "igareck_black_mobile",
        label = "Igareck Black Mobile (РФ)",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS_mobile.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS_mobile.txt",
          "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS_mobile.txt",
        ),
      ),
    )

    val vpnGateFeed = SubscriptionFeed(
      id = "vpn_gate",
      label = "VPN Gate (OpenVPN)",
      urls = listOf("http://www.vpngate.net/api/iphone/"),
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
            val jsDelivrUrl = "https://cdn.jsdelivr.net/gh/$fullName@$branch/$path"
            val rawUrl = "https://raw.githubusercontent.com/$fullName/$branch/$path"
            for (candidateUrl in listOf(jsDelivrUrl, rawUrl)) {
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
  ): FetchResult = coroutineScope {
    val customFeeds = customUrls.mapIndexed { index, rawUrl ->
      val mirror = toJsDelivrMirror(rawUrl)
      val orderedUrls = listOfNotNull(mirror, rawUrl.trim()).distinct()
      SubscriptionFeed(
        id = "custom_$index",
        label = "Пользовательский #${index + 1}",
        urls = orderedUrls,
        isCustom = true,
      )
    }

    val knownUrls = (defaultFeeds.flatMap { it.urls } + customUrls.map { it.trim() }).toSet()
    val discoveredFeeds = discoveredUrls
      .map { it.trim() }
      .filter { it.startsWith("http://") || it.startsWith("https://") }
      .filterNot { it in knownUrls }
      .distinct()
      .mapIndexed { index, rawUrl ->
        val mirror = toJsDelivrMirror(rawUrl)
        val orderedUrls = listOfNotNull(mirror, rawUrl).distinct()
        SubscriptionFeed(
          id = "github_discovered_$index",
          label = "GitHub Auto #${index + 1}",
          urls = orderedUrls,
        )
      }

    val allFeeds = buildList {
      addAll(customFeeds)
      addAll(defaultFeeds)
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

    for (outcome in outcomes) {
      if (outcome.servers.isNotEmpty()) {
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

    // Prioritize Reality and Hysteria2, and push/hide plain WS+TLS without Reality
    val sampled = selectPriorityShuffledCandidates(prioritized, maxCandidates)

    FetchResult(
      servers = sampled,
      totalParsedBeforeFilter = deduped.size,
      filteredRuCount = filteredRuCount,
      succeededSources = succeeded,
      totalSources = allFeeds.size,
      errors = errors,
      feedOutcomes = outcomes,
    )
  }

  internal fun selectPriorityShuffledCandidates(servers: List<VpnServer>, limit: Int): List<VpnServer> {
    val supported = ConfigParser.prioritizeAndFilterByCountry(
      servers.filter { SingBoxConfigBuilder.isConfigSupported(it) },
      hideWsTlsWhenCountryHasReality = true,
    )

    val reality = supported.filter { it.isReality }.shuffled()
    val hysteria2 = supported.filter { it.protocol == VpnProtocol.HYSTERIA2 }.shuffled()
    val nonWsTrojan = supported.filter {
      it.protocol == VpnProtocol.TROJAN && !it.isReality && !ConfigParser.isPlainWsTls(it)
    }.shuffled()
    val nonWsOthers = supported.filter {
      !it.isReality &&
        it.protocol != VpnProtocol.HYSTERIA2 &&
        it.protocol != VpnProtocol.TROJAN &&
        !ConfigParser.isPlainWsTls(it)
    }.shuffled()
    val plainWsTlsFallback = supported.filter { ConfigParser.isPlainWsTls(it) }.shuffled()

    val priorityPool = (reality + hysteria2 + nonWsTrojan + nonWsOthers + plainWsTlsFallback)
      .distinctBy { it.id }

    return if (priorityPool.size <= limit) priorityPool else priorityPool.take(limit)
  }

  private suspend fun fetchFeedWithFallback(feed: SubscriptionFeed): FeedFetchOutcome {
    var lastError: String? = null
    for (url in feed.urls) {
      try {
        val body = downloadText(url)
        val parsed = if (feed.isOpenVpnCsv) {
          ConfigParser.parseVpnGateCsv(body, sourceLabel = feed.label)
        } else {
          ConfigParser.parseSubscription(body, sourceLabel = feed.label)
        }
        if (parsed.isNotEmpty()) {
          return FeedFetchOutcome(
            feedId = feed.id,
            label = feed.label,
            servers = parsed,
            error = null,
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
