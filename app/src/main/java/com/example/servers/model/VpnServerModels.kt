package com.example.servers.model

import com.example.servers.data.ConfigParser
import com.example.servers.data.GeoIpResolver
import kotlinx.serialization.Serializable

@Serializable
enum class VpnProtocol(
  val displayName: String,
  val shortTag: String,
) {
  VLESS("VLESS", "VLESS"),
  VMESS("VMess", "VMESS"),
  TROJAN("Trojan", "TROJAN"),
  SHADOWSOCKS("Shadowsocks", "SS"),
  HYSTERIA2("Hysteria2", "HY2"),
  WIREGUARD("WireGuard", "WG"),
  OPENVPN("OpenVPN", "OVPN"),
}

enum class ProtocolFilter(val label: String) {
  ALL("Все"),
  VLESS_REALITY("VLESS / Reality"),
  VMESS("VMess"),
  TROJAN("Trojan"),
  SHADOWSOCKS("Shadowsocks"),
  HYSTERIA2("Hysteria2"),
  WIREGUARD("WireGuard"),
  OPENVPN("OpenVPN"),
}

@Serializable
enum class ServerVerifyState {
  UNCHECKED,
  CHECKING,
  VERIFIED,
  TIMEOUT,
}

@Serializable
data class VpnServer(
  val id: String,
  val name: String,
  val countryCode: String,
  val countryFlag: String,
  val protocol: VpnProtocol,
  val transport: String,
  val security: String,
  val host: String,
  val port: Int,
  val rawConfig: String,
  val params: Map<String, String> = emptyMap(),
  val pingMs: Long? = null,
  val verifiedPingMs: Long? = null,
  val verifyState: ServerVerifyState = ServerVerifyState.UNCHECKED,
  val downloadMbps: Double? = null,
  val downloadKbps: Long? = null,
  val isSpeedTesting: Boolean = false,
  val isAvailable: Boolean? = null,
  val isRuRelay: Boolean = false,
  val sourceLabel: String = "",
  val resolvedCountryCode: String? = null,
  val resolvedExitIp: String? = null,
  val isWhitelistSource: Boolean = false,
) {
  companion object {
    const val MIN_FAST_SPEED_KBPS = 80L
  }

  val effectiveSpeedKbps: Long?
    get() = downloadKbps ?: downloadMbps?.let { (it * 1000.0 / 8.0).toLong().coerceAtLeast(1L) }

  val isSlowSpeed: Boolean
    get() {
      val kbps = effectiveSpeedKbps ?: return false
      return kbps < MIN_FAST_SPEED_KBPS
    }

  val formattedSpeed: String?
    get() {
      val kbps = effectiveSpeedKbps ?: return null
      return if (kbps >= 1024L) {
        String.format(java.util.Locale.US, "%.1f Мбит/с", kbps * 8.0 / 1000.0)
      } else {
        "$kbps КБ/с"
      }
    }

  val endpointKey: String
    get() = "${host.trim().lowercase()}:$port"

  val keyIdentifier: String
    get() = params["uuid"]?.trim()?.takeIf { it.isNotEmpty() }
      ?: params["password"]?.trim()?.takeIf { it.isNotEmpty() }
      ?: params["publickey"]?.trim()?.takeIf { it.isNotEmpty() }
      ?: params["privatekey"]?.trim()?.takeIf { it.isNotEmpty() }
      ?: rawConfig.trim()

  val uniqueConnectionKey: String
    get() = "${protocol.shortTag}|${host.trim().lowercase()}|$port|$keyIdentifier"

  val isManualSource: Boolean
    get() = sourceLabel == "Вручную"

  val isSuspiciousLowPing: Boolean
    get() = !isManualSource && !isWhitelistSource && pingMs != null && pingMs < 18L

  val isConfirmedRuExit: Boolean
    get() = resolvedCountryCode.equals("RU", ignoreCase = true)

  val isXhttp: Boolean
    get() = transport.equals("xhttp", ignoreCase = true) ||
      transport.equals("splithttp", ignoreCase = true)

  val effectiveCountryCode: String
    get() = resolvedCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }
      ?: countryCode.trim().uppercase().ifBlank { "UN" }

  val effectiveCountryFlag: String
    get() = resolvedCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }
      ?.let { CountryFlagResolver.codeToFlag(it) }
      ?: countryFlag

  val isReality: Boolean
    get() = security.equals("reality", ignoreCase = true)

  val protocolBadge: String
    get() = buildString {
      append(protocol.shortTag)
      when {
        isXhttp && isReality -> append(" • XHTTP • REALITY")
        isXhttp && security.equals("tls", ignoreCase = true) -> append(" • XHTTP • TLS")
        isXhttp -> append(" • XHTTP")
        isReality -> append(" • REALITY")
        security.equals("tls", ignoreCase = true) && transport.isNotBlank() && !transport.equals("tcp", ignoreCase = true) -> {
          append(" • ${transport.uppercase()} • TLS")
        }
        security.equals("tls", ignoreCase = true) -> append(" • TLS")
        transport.isNotBlank() && !transport.equals("tcp", ignoreCase = true) && !transport.equals("udp", ignoreCase = true) -> {
          append(" • ${transport.uppercase()}")
        }
      }
      if (isWhitelistSource) {
        append(" • WL")
      }
    }

  fun matchesFilter(filter: ProtocolFilter): Boolean = when (filter) {
    ProtocolFilter.ALL -> true
    ProtocolFilter.VLESS_REALITY -> protocol == VpnProtocol.VLESS
    ProtocolFilter.VMESS -> protocol == VpnProtocol.VMESS
    ProtocolFilter.TROJAN -> protocol == VpnProtocol.TROJAN
    ProtocolFilter.SHADOWSOCKS -> protocol == VpnProtocol.SHADOWSOCKS
    ProtocolFilter.HYSTERIA2 -> protocol == VpnProtocol.HYSTERIA2
    ProtocolFilter.WIREGUARD -> protocol == VpnProtocol.WIREGUARD
    ProtocolFilter.OPENVPN -> protocol == VpnProtocol.OPENVPN
  }
}

enum class FeedCategory(
  val tag: String,
  val labelRu: String,
) {
  VERIFIED_GLOBAL("verified_global", "Проверенные зарубежные"),
  BYPASS_BLACKLIST("bypass", "Обход ЧС"),
  WHITELIST("whitelist", "Белые списки РФ"),
  GENERAL("general", "Зарубежные списки"),
  CUSTOM("custom", "Свои URL"),
}

data class SubscriptionFeed(
  val id: String,
  val label: String,
  val urls: List<String>,
  val category: FeedCategory = FeedCategory.GENERAL,
  val enabledByDefault: Boolean = true,
  val isOpenVpnCsv: Boolean = false,
  val isCustom: Boolean = false,
)

@Serializable
enum class RefreshIntervalOption(
  val hours: Int,
  val label: String,
) {
  ONE_HOUR(1, "1 ч"),
  TWO_HOURS(2, "2 ч"),
  SIX_HOURS(6, "6 ч"),
  MANUAL(0, "Вручную");

  companion object {
    fun fromHours(hours: Int): RefreshIntervalOption =
      entries.firstOrNull { it.hours == hours } ?: SIX_HOURS
  }
}

@Serializable
data class CountryWinnerCacheEntry(
  val countryCode: String,
  val server: VpnServer,
  val latencyMs: Long,
  val speedKbps: Long? = null,
  val exitIp: String? = null,
  val resolvedCountryCode: String? = null,
  val checkedAtMillis: Long,
  val networkType: String,
)

@Serializable
data class SourceAnalyticsEntry(
  val feedId: String,
  val label: String,
  val lastMirror: String = "",
  val lastKeyCount: Int = 0,
  val lastSuccessMillis: Long? = null,
  val lastError: String? = null,
  val verifySuccessCount: Int = 0,
  val verifyFailureCount: Int = 0,
  val categoryTag: String = "",
  val deferredXhttpCount: Int = 0,
)

data class HealthCheckProgress(
  val checked: Int = 0,
  val total: Int = 0,
  val alive: Int = 0,
  val isRunning: Boolean = false,
)

enum class CountryCheckStatus {
  UNCHECKED,
  CHECKING,
  ALIVE,
  DEAD,
}

data class RegionGroup(
  val countryCode: String,
  val countryNameRu: String,
  val countryFlag: String,
  val servers: List<VpnServer>,
  val checkStatus: CountryCheckStatus = CountryCheckStatus.UNCHECKED,
) {
  val bestServer: VpnServer
    get() = servers.firstOrNull { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
      ?: servers.firstOrNull { it.verifyState != ServerVerifyState.TIMEOUT }
      ?: servers.first()
  val verifiedCount: Int get() = servers.count { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
  val hasVerified: Boolean get() = verifiedCount > 0 || checkStatus == CountryCheckStatus.ALIVE
  val isDead: Boolean get() = checkStatus == CountryCheckStatus.DEAD && verifiedCount == 0
  val hasUncheckedOrVerified: Boolean get() = servers.any { it.verifyState != ServerVerifyState.TIMEOUT } && !isDead
  val bestLatencyMs: Long?
    get() = bestServer.verifiedPingMs ?: bestServer.pingMs
}

data class ServerListUiState(
  val allCheckedServers: List<VpnServer> = emptyList(),
  val selectedServer: VpnServer? = null,
  val isAutoFastestSelected: Boolean = true,
  val selectedCountryCode: String? = null,
  val selectedFilter: ProtocolFilter = ProtocolFilter.ALL,
  val searchQuery: String = "",
  val isFetching: Boolean = false,
  val isVerifyingTop15: Boolean = false,
  val verifyChecked: Int = 0,
  val verifyTotal: Int = 0,
  val verifyStatusMessage: String = "",
  val isSpeedTesting: Boolean = false,
  val speedTestChecked: Int = 0,
  val speedTestTotal: Int = 0,
  val speedTestStatusMessage: String = "",
  val fetchStatusMessage: String = "Нажмите «Обновить списки», чтобы загрузить и проверить серверы",
  val errorMessage: String? = null,
  val healthProgress: HealthCheckProgress = HealthCheckProgress(),
  val customSubscriptionUrls: List<String> = emptyList(),
  val manualLinks: List<String> = emptyList(),
  val openVpnEnabled: Boolean = false,
  val lastUpdatedMillis: Long? = null,
  val totalParsedCount: Int = 0,
  val succeededSources: Int = 0,
  val totalSources: Int = 0,
  val isCheckingCountries: Boolean = false,
  val countryCheckChecked: Int = 0,
  val countryCheckTotal: Int = 0,
  val countryCheckStates: Map<String, CountryCheckStatus> = emptyMap(),
  val refreshInterval: RefreshIntervalOption = RefreshIntervalOption.SIX_HOURS,
  val sourceAnalytics: List<SourceAnalyticsEntry> = emptyList(),
  val cachedCountryWinners: Map<String, CountryWinnerCacheEntry> = emptyMap(),
  val enabledOptionalFeedIds: Set<String> = emptySet(),
) {
  val deferredXhttpTotal: Int
    get() = sourceAnalytics.sumOf { it.deferredXhttpCount }

  val visibleServers: List<VpnServer>
    get() {
      val query = searchQuery.trim().lowercase()
      return allCheckedServers
        .asSequence()
        .filter { !it.isRuRelay && !it.effectiveCountryCode.equals("RU", ignoreCase = true) }
        .filter { !it.isXhttp || com.example.servers.vpn.SingBoxConfigBuilder.supportsXhttp }
        .filter {
          it.isAvailable == true && (
            it.pingMs != null ||
              it.verifiedPingMs != null ||
              it.protocol == VpnProtocol.HYSTERIA2 ||
              it.protocol == VpnProtocol.WIREGUARD ||
              it.sourceLabel == "Вручную"
            )
        }
        .filter { it.matchesFilter(selectedFilter) }
        .filter { server ->
          if (query.isEmpty()) true
          else {
            val ruName = GeoIpResolver.countryNameRu(server.effectiveCountryCode).lowercase()
            server.name.lowercase().contains(query) ||
              ruName.contains(query) ||
              server.host.lowercase().contains(query) ||
              server.effectiveCountryCode.lowercase().contains(query) ||
              server.protocolBadge.lowercase().contains(query)
          }
        }
        .sortedWith(
          compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
            .thenBy { it.isConfirmedRuExit }
            .thenBy { it.isSlowSpeed }
            .thenBy {
              if (it.verifyState == ServerVerifyState.VERIFIED) it.verifiedPingMs ?: Long.MAX_VALUE
              else Long.MAX_VALUE
            }
            .thenByDescending { it.effectiveSpeedKbps != null }
            .thenByDescending { it.effectiveSpeedKbps ?: -1L }
            .thenBy { it.verifyState == ServerVerifyState.TIMEOUT }
            .thenBy { it.isSuspiciousLowPing }
            .thenBy { it.pingMs ?: Long.MAX_VALUE }
            .thenBy { protocolRank(it) },
        )
        .toList()
    }

  val regionGroups: List<RegionGroup>
    get() {
      val grouped = visibleServers.groupBy { server ->
        GeoIpResolver.sanitizeCountryCode(server.effectiveCountryCode)
      }
      return grouped.entries.map { (code, list) ->
        val sortedMembers = list.sortedWith(
          compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
            .thenBy { it.isSlowSpeed }
            .thenBy {
              if (it.verifyState == ServerVerifyState.VERIFIED) it.verifiedPingMs ?: Long.MAX_VALUE
              else Long.MAX_VALUE
            }
            .thenByDescending { it.effectiveSpeedKbps ?: -1L }
            .thenBy { it.verifyState == ServerVerifyState.TIMEOUT }
            .thenBy { it.isSuspiciousLowPing }
            .thenBy { protocolRank(it) }
            .thenBy { it.pingMs ?: Long.MAX_VALUE }
            .thenBy { it.id },
        )
        val flag = GeoIpResolver.flagEmoji(code)
        val explicitStatus = countryCheckStates[code]
        val status = when {
          sortedMembers.any { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit } ->
            CountryCheckStatus.ALIVE
          explicitStatus != null -> explicitStatus
          else -> CountryCheckStatus.UNCHECKED
        }
        RegionGroup(
          countryCode = code,
          countryNameRu = GeoIpResolver.countryNameRu(code),
          countryFlag = flag,
          servers = sortedMembers,
          checkStatus = status,
        )
      }.sortedWith(
        compareByDescending<RegionGroup> { it.hasVerified }
          .thenBy { it.hasVerified && it.bestServer.isSlowSpeed }
          .thenBy {
            if (it.hasVerified) it.bestServer.verifiedPingMs ?: Long.MAX_VALUE
            else Long.MAX_VALUE
          }
          .thenByDescending { if (it.hasVerified) it.bestServer.effectiveSpeedKbps ?: -1L else -1L }
          .thenBy { it.isDead }
          .thenByDescending { it.checkStatus == CountryCheckStatus.CHECKING }
          .thenByDescending { it.hasUncheckedOrVerified }
          .thenBy { it.countryCode == "UN" }
          .thenBy { it.bestLatencyMs ?: Long.MAX_VALUE }
          .thenBy { it.countryNameRu },
      )
    }

  val primaryRegionGroups: List<RegionGroup>
    get() = regionGroups.filter { GeoIpResolver.isPrimaryVpnCountry(it.countryCode) }

  val otherRegionGroups: List<RegionGroup>
    get() = regionGroups.filter { !GeoIpResolver.isPrimaryVpnCountry(it.countryCode) }

  val bestForeignServer: VpnServer?
    get() = allCheckedServers
      .asSequence()
      .filter {
        it.isAvailable == true && (
          it.pingMs != null ||
            it.verifiedPingMs != null ||
            it.protocol == VpnProtocol.HYSTERIA2 ||
            it.protocol == VpnProtocol.WIREGUARD ||
            it.sourceLabel == "Вручную"
          )
      }
      .filter { !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true) }
      .filter { it.protocol != VpnProtocol.OPENVPN }
      .sortedWith(
        compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
          .thenBy { it.isConfirmedRuExit }
          .thenBy { it.isSlowSpeed }
          .thenBy {
            if (it.verifyState == ServerVerifyState.VERIFIED) it.verifiedPingMs ?: Long.MAX_VALUE
            else Long.MAX_VALUE
          }
          .thenByDescending { it.effectiveSpeedKbps != null }
          .thenByDescending { it.effectiveSpeedKbps ?: -1L }
          .thenBy { it.verifyState == ServerVerifyState.TIMEOUT }
          .thenBy { it.isSuspiciousLowPing }
          .thenBy { it.pingMs ?: Long.MAX_VALUE }
          .thenBy { protocolRank(it) },
      )
      .firstOrNull()

  fun selectedServerNumberInCountry(server: VpnServer?): Int {
    if (server == null) return 1
    val targetCode = GeoIpResolver.sanitizeCountryCode(server.effectiveCountryCode)
    val countryNodes = visibleServers
      .filter { GeoIpResolver.sanitizeCountryCode(it.effectiveCountryCode) == targetCode }
      .sortedWith(
        compareBy<VpnServer> { it.isSuspiciousLowPing }
          .thenBy { protocolRank(it) }
          .thenBy { it.pingMs ?: Long.MAX_VALUE }
          .thenBy { it.id },
      )
    val idx = countryNodes.indexOfFirst { it.id == server.id }
    return if (idx >= 0) idx + 1 else 1
  }

  private fun protocolRank(server: VpnServer): Int = when {
    server.isReality -> 0
    server.protocol == VpnProtocol.HYSTERIA2 -> 1
    ConfigParser.isPlainWsTls(server) -> 5
    server.protocol == VpnProtocol.TROJAN -> 2
    server.protocol == VpnProtocol.VLESS -> 3
    else -> 4
  }
}

object CountryFlagResolver {
  private val keywordToCode: List<Pair<String, String>> = listOf(
    "germany" to "DE", "frankfurt" to "DE", "германи" to "DE", "de-" to "DE",
    "netherlands" to "NL", "amsterdam" to "NL", "нидерланд" to "NL", "holland" to "NL",
    "united states" to "US", "usa" to "US", "america" to "US", "new york" to "US",
    "los angeles" to "US", "miami" to "US", "chicago" to "US", "dallas" to "US",
    "ashburn" to "US", "сша" to "US",
    "united kingdom" to "GB", "london" to "GB", "england" to "GB", "uk-" to "GB",
    "britain" to "GB", "великобритан" to "GB",
    "france" to "FR", "paris" to "FR", "франци" to "FR",
    "switzerland" to "CH", "zurich" to "CH", "geneva" to "CH", "швейцари" to "CH",
    "sweden" to "SE", "stockholm" to "SE", "швеци" to "SE",
    "finland" to "FI", "helsinki" to "FI", "финлянд" to "FI",
    "poland" to "PL", "warsaw" to "PL", "польш" to "PL",
    "turkey" to "TR", "istanbul" to "TR", "турци" to "TR",
    "japan" to "JP", "tokyo" to "JP", "osaka" to "JP", "япони" to "JP",
    "singapore" to "SG", "сингапур" to "SG",
    "canada" to "CA", "toronto" to "CA", "montreal" to "CA", "канад" to "CA",
    "russia" to "RU", "moscow" to "RU", "росси" to "RU",
    "korea" to "KR", "seoul" to "KR", "коре" to "KR",
    "hong kong" to "HK", "гонконг" to "HK",
    "italy" to "IT", "milan" to "IT", "итали" to "IT",
    "spain" to "ES", "madrid" to "ES", "испани" to "ES",
    "austria" to "AT", "vienna" to "AT", "австри" to "AT",
    "norway" to "NO", "oslo" to "NO", "норвег" to "NO",
    "ireland" to "IE", "dublin" to "IE",
    "romania" to "RO", "bucharest" to "RO",
    "czech" to "CZ", "prague" to "CZ",
    "latvia" to "LV", "riga" to "LV",
    "lithuania" to "LT", "vilnius" to "LT",
    "estonia" to "EE", "tallinn" to "EE",
    "kazakhstan" to "KZ", "almaty" to "KZ", "казахстан" to "KZ",
    "ukraine" to "UA", "kyiv" to "UA", "украин" to "UA",
    "brazil" to "BR", "india" to "IN", "australia" to "AU", "sydney" to "AU",
    "uae" to "AE", "dubai" to "AE", "оаэ" to "AE",
    "israel" to "IL", "taiwan" to "TW", "vietnam" to "VN", "thailand" to "TH",
    "indonesia" to "ID", "iran" to "IR", "belgium" to "BE", "denmark" to "DK",
    "hungary" to "HU", "bulgaria" to "BG", "serbia" to "RS", "portugal" to "PT",
    "luxembourg" to "LU", "moldova" to "MD", "georgia" to "GE", "armenia" to "AM",
  )

  private val isoBracketRegex = Regex("""(?:^|[\s\[\(\|\-_/])([A-Z]{2})(?:$|[\s\]\)\|\-_/\d])""")

  fun resolve(name: String, explicitCountryCode: String = ""): Pair<String, String> {
    val cleanExplicit = explicitCountryCode.trim().uppercase()
    if (cleanExplicit.length == 2 && cleanExplicit.all { it in 'A'..'Z' }) {
      return cleanExplicit to codeToFlag(cleanExplicit)
    }

    // Check if the name contains a Unicode regional indicator flag pair
    extractFlagCode(name)?.let { code ->
      return code to codeToFlag(code)
    }

    val lower = name.lowercase()
    for ((keyword, code) in keywordToCode) {
      if (lower.contains(keyword)) {
        return code to codeToFlag(code)
      }
    }

    // Fallback: look for uppercase ISO-2 tag like [DE] or |US|
    val match = isoBracketRegex.find(name)
    if (match != null) {
      val candidate = match.groupValues[1]
      if (candidate in VALID_COMMON_CODES) {
        return candidate to codeToFlag(candidate)
      }
    }

    return "UN" to "🌐"
  }

  private fun extractFlagCode(text: String): String? {
    var i = 0
    while (i < text.length) {
      val cp1 = text.codePointAt(i)
      val len1 = Character.charCount(cp1)
      if (cp1 in 0x1F1E6..0x1F1FF && i + len1 < text.length) {
        val cp2 = text.codePointAt(i + len1)
        if (cp2 in 0x1F1E6..0x1F1FF) {
          val c1 = ('A'.code + (cp1 - 0x1F1E6)).toChar()
          val c2 = ('A'.code + (cp2 - 0x1F1E6)).toChar()
          return "$c1$c2"
        }
      }
      i += len1
    }
    return null
  }

  fun codeToFlag(countryCode: String): String {
    val upper = countryCode.trim().uppercase()
    if (upper.length != 2 || !upper.all { it in 'A'..'Z' }) return "🌐"
    val first = Character.codePointAt(upper, 0) - 0x41 + 0x1F1E6
    val second = Character.codePointAt(upper, 1) - 0x41 + 0x1F1E6
    return String(Character.toChars(first)) + String(Character.toChars(second))
  }

  fun isRussianServer(countryCode: String, name: String, host: String): Boolean {
    if (countryCode.equals("RU", ignoreCase = true)) return true
    val lowerHost = host.trim().lowercase()
    if (lowerHost.endsWith(".ru") || lowerHost.endsWith(".su") || lowerHost.endsWith(".xn--p1ai")) {
      return true
    }
    val lowerName = name.lowercase()
    return ruNameKeywords.any { lowerName.contains(it) }
  }

  private val ruNameKeywords = listOf(
    "russia", "moscow", "россия", "москва", "санкт-петербург", "питер",
    "spb", "saint petersburg", "novosibirsk", "новосибирск", "ekaterinburg",
    "екатеринбург", "kazan", "казань", "🇷🇺", "релей рф", "rf relay",
  )

  private val VALID_COMMON_CODES = setOf(
    "US", "DE", "NL", "GB", "UK", "FR", "CH", "SE", "FI", "PL", "TR", "JP",
    "SG", "CA", "RU", "KR", "HK", "IT", "ES", "AT", "NO", "IE", "RO", "CZ",
    "LV", "LT", "EE", "KZ", "UA", "BR", "IN", "AU", "AE", "IL", "TW", "VN",
    "TH", "ID", "IR", "BE", "DK", "HU", "BG", "RS", "PT", "LU", "MD", "GE", "AM",
  )
}
