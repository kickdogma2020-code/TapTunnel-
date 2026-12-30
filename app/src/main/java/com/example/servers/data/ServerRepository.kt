package com.example.servers.data

import com.example.servers.model.SubscriptionFeed
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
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
  val succeededSources: Int,
  val totalSources: Int,
  val errors: List<String>,
)

class ServerRepository(
  private val httpClient: OkHttpClient = defaultHttpClient(),
) {

  companion object {
    const val TIMEOUT_SECONDS = 10L
    const val MAX_CHECK_CANDIDATES = 300

    val defaultFeeds: List<SubscriptionFeed> = listOf(
      SubscriptionFeed(
        id = "barry_far",
        label = "Barry-Far V2Ray",
        urls = listOf(
          "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/All_Configs_Sub.txt",
          "https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/All_Configs_Sub.txt",
        ),
      ),
      SubscriptionFeed(
        id = "epodonios",
        label = "Epodonios V2Ray",
        urls = listOf(
          "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/All_Configs_Sub.txt",
          "https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/All_Configs_Sub.txt",
        ),
      ),
      SubscriptionFeed(
        id = "yebekhe_tvc",
        label = "Yebekhe TVC Mix",
        urls = listOf(
          "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/mix",
          "https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/mix",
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
      SubscriptionFeed(
        id = "custom_$index",
        label = "Пользовательский #${index + 1}",
        urls = listOfNotNull(rawUrl.trim(), mirror).distinct(),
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
    val balanced = balanceProtocolSample(deduped, maxCandidates)

    FetchResult(
      servers = balanced,
      succeededSources = succeeded,
      totalSources = allFeeds.size,
      errors = errors,
    )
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
          lastError = "${feed.label}: пустой список"
        }
      } catch (e: Exception) {
        lastError = "${feed.label}: ${e.message ?: "ошибка сети"}"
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

  /**
   * Selects up to [limit] servers while keeping protocol diversity (VLESS, VMess, Trojan,
   * Shadowsocks, Hysteria2, WireGuard, OpenVPN) instead of letting one huge protocol dominate.
   */
  private fun balanceProtocolSample(servers: List<VpnServer>, limit: Int): List<VpnServer> {
    if (servers.size <= limit) return servers

    val grouped = servers.groupBy { it.protocol }
    val priorityOrder = listOf(
      VpnProtocol.VLESS,
      VpnProtocol.HYSTERIA2,
      VpnProtocol.TROJAN,
      VpnProtocol.SHADOWSOCKS,
      VpnProtocol.VMESS,
      VpnProtocol.WIREGUARD,
      VpnProtocol.OPENVPN,
    )

    val result = mutableListOf<VpnServer>()
    val iterators = priorityOrder.mapNotNull { proto -> grouped[proto]?.iterator() }.toMutableList()
    // Round-robin across protocols until limit is reached
    while (result.size < limit && iterators.isNotEmpty()) {
      val iterator = iterators.iterator()
      while (iterator.hasNext() && result.size < limit) {
        val protoIter = iterator.next()
        if (protoIter.hasNext()) {
          result.add(protoIter.next())
        } else {
          iterator.remove()
        }
      }
    }
    return result
  }

  private data class FeedOutcome(
    val servers: List<VpnServer>,
    val error: String?,
  )
}
