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
    const val MAX_CHECK_CANDIDATES = 150

    val defaultFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "barry_far_vless",
        label = "Barry-Far VLESS",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/vless.txt",
          "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Splitted-By-Protocol/vless.txt",
        ),
      ),
      SubscriptionFeed(
        id = "epodonios_vless",
        label = "Epodonios VLESS",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/Splitted-By-Protocol/vless.txt",
          "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/vless.txt",
        ),
      ),
      SubscriptionFeed(
        id = "yebekhe_tvc_vless",
        label = "Yebekhe TVC VLESS",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/vless",
          "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/vless",
        ),
      ),
      SubscriptionFeed(
        id = "yebekhe_tvc_reality",
        label = "Yebekhe TVC Reality",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/reality",
          "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/reality",
        ),
      ),
      SubscriptionFeed(
        id = "yebekhe_tvc_hy2",
        label = "Yebekhe TVC Hysteria2",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/hy2",
          "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/hy2",
        ),
      ),
      SubscriptionFeed(
        id = "barry_far_mix",
        label = "Barry-Far All",
        urls = listOf(
          "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/All_Configs_Sub.txt",
          "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/All_Configs_Sub.txt",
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
    includeOpenVpn: Boolean = true,
    maxCandidates: Int = MAX_CHECK_CANDIDATES,
  ): FetchResult = coroutineScope {
    val customFeeds = customUrls.mapIndexed { index, rawUrl ->
      val mirror = toJsDelivrMirror(rawUrl)
      // Prefer jsDelivr mirror first for better reachability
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

    // Shuffle and pick up to 150 foreign sing-box-compatible candidates,
    // prioritizing VLESS / Reality / Hysteria2 over slower/older protocols.
    val sampled = selectShuffledCandidates(nonRu, maxCandidates)

    FetchResult(
      servers = sampled,
      totalParsedBeforeFilter = deduped.size,
      filteredRuCount = filteredRuCount,
      succeededSources = succeeded,
      totalSources = allFeeds.size,
      errors = errors,
    )
  }

  private fun selectShuffledCandidates(servers: List<VpnServer>, limit: Int): List<VpnServer> {
    val supported = servers.filter { SingBoxConfigBuilder.isConfigSupported(it) }

    val reality = supported.filter { it.protocol == VpnProtocol.VLESS && it.isReality }.shuffled()
    val hysteria2 = supported.filter { it.protocol == VpnProtocol.HYSTERIA2 }.shuffled()
    val vless = supported.filter { it.protocol == VpnProtocol.VLESS && !it.isReality }.shuffled()
    val others = supported.filter {
      it.protocol != VpnProtocol.VLESS && it.protocol != VpnProtocol.HYSTERIA2
    }.shuffled()

    // Take a rich randomized pool led by Reality + Hysteria2 + VLESS
    val priorityPool = (reality + hysteria2 + vless + others)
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
      .header("Accept", "text/plain, */*")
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
