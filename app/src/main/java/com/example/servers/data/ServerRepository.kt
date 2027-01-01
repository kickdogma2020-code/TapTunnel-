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
import okhttp3.OkHttpClient
import okhttp3.Request

data class FetchResult(
  val servers: List<VpnServer>,
  val totalParsedBeforeFilter: Int = servers.size,
  val filteredRuCount: Int = 0,
  val succeededSources: Int,
  val totalSources: Int,
  val errors: List<String>,
)

class ServerRepository(
  private val httpClient: OkHttpClient = defaultHttpClient(),
) {

  companion object {
    const val TIMEOUT_SECONDS = 15L
    const val MAX_CHECK_CANDIDATES = 500

    val defaultFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "igareck_black_mobile",
        label = "Igareck Black Mobile (РФ)",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS_mobile.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS_mobile.txt",
          "https://raw.githack.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS_mobile.txt",
        ),
      ),
      SubscriptionFeed(
        id = "igareck_black_all",
        label = "Igareck Black All (РФ)",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS.txt",
          "https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS.txt",
          "https://raw.githack.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS.txt",
        ),
      ),
      SubscriptionFeed(
        id = "sakha1370_openray",
        label = "Sakha1370 OpenRay (Valid Proxies)",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/sakha1370/OpenRay@main/output/all_valid_proxies.txt",
          "https://raw.githubusercontent.com/sakha1370/OpenRay/main/output/all_valid_proxies.txt",
        ),
      ),
      SubscriptionFeed(
        id = "barryfar_vless",
        label = "Barry-far VLESS Pool",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/vless.txt",
          "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Splitted-By-Protocol/vless.txt",
        ),
      ),
      SubscriptionFeed(
        id = "yebekhe_reality",
        label = "Yebekhe Reality Pool",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/yebekhe/vpn-configs@main/subscriptions/xray/normal/reality",
          "https://raw.githubusercontent.com/yebekhe/vpn-configs/main/subscriptions/xray/normal/reality",
        ),
      ),
      SubscriptionFeed(
        id = "zieng2_vless",
        label = "Zieng2 VLESS Pool",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/zieng2/wl@main/vless.txt",
          "https://raw.githubusercontent.com/zieng2/wl/main/vless.txt",
        ),
      ),
      SubscriptionFeed(
        id = "tiagorrg_vless_json",
        label = "Tiagorrg Checker (JSON)",
        urls = listOf(
          "https://tiagorrg.github.io/vless-checker/docs/keys.json",
          "https://cdn.jsdelivr.net/gh/tiagorrg/vless-checker@main/docs/keys.json",
        ),
      ),
    )

    val vpnGateFeed = SubscriptionFeed(
      id = "vpn_gate",
      label = "VPN Gate (OpenVPN)",
      urls = listOf("http://www.vpngate.net/api/iphone/"),
      isOpenVpnCsv = true,
    )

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

    fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  suspend fun fetchAllServers(
    customUrls: List<String> = emptyList(),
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

    val allFeeds = buildList {
      addAll(customFeeds)
      addAll(defaultFeeds)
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

  private suspend fun fetchFeedWithFallback(feed: SubscriptionFeed): FeedOutcome {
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
          return FeedOutcome(servers = parsed, error = null)
        } else {
          lastError = "${feed.label}: пустой список ($url)"
        }
      } catch (e: Exception) {
        lastError = "${feed.label}: ${e.javaClass.simpleName}: ${e.message ?: "ошибка сети"}"
      }
    }
    return FeedOutcome(servers = emptyList(), error = lastError)
  }

  private suspend fun downloadText(url: String): String = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url(url)
      .header("User-Agent", "TapTunnel-Android/1.0")
      .header("Accept", "application/json, text/plain, */*")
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

  private data class FeedOutcome(
    val servers: List<VpnServer>,
    val error: String?,
  )
}
