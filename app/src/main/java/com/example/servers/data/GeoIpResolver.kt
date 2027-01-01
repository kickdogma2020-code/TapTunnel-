package com.example.servers.data

import com.example.servers.model.CountryFlagResolver
import com.example.servers.model.VpnServer
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Resolves real countries for servers labeled `UN` using an in-memory cache and a lightweight
 * batch lookup against `http://ip-api.com/batch` (max 100 queries per request), plus provides
 * Russian country names for clean Psiphon-style grouping.
 */
object GeoIpResolver {

  private const val IP_API_BATCH_URL = "http://ip-api.com/batch?fields=query,status,countryCode"
  private const val MAX_BATCH_SIZE = 100

  private val json = Json { ignoreUnknownKeys = true }
  private val countryCache = ConcurrentHashMap<String, String>()

  private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .writeTimeout(5, TimeUnit.SECONDS)
      .callTimeout(7, TimeUnit.SECONDS)
      .build()
  }

  private val russianCountryNames: Map<String, String> = mapOf(
    "DE" to "Германия",
    "NL" to "Нидерланды",
    "FI" to "Финляндия",
    "PL" to "Польша",
    "US" to "США",
    "GB" to "Великобритания",
    "UK" to "Великобритания",
    "FR" to "Франция",
    "SE" to "Швеция",
    "CH" to "Швейцария",
    "TR" to "Турция",
    "JP" to "Япония",
    "SG" to "Сингапур",
    "CA" to "Канада",
    "AT" to "Австрия",
    "IT" to "Италия",
    "ES" to "Испания",
    "NO" to "Норвегия",
    "CZ" to "Чехия",
    "RO" to "Румыния",
    "LV" to "Латвия",
    "LT" to "Литва",
    "EE" to "Эстония",
    "KZ" to "Казахстан",
    "UA" to "Украина",
    "HK" to "Гонконг",
    "KR" to "Южная Корея",
    "IE" to "Ирландия",
    "BE" to "Бельгия",
    "DK" to "Дания",
    "HU" to "Венгрия",
    "BG" to "Болгария",
    "RS" to "Сербия",
    "PT" to "Португалия",
    "LU" to "Люксембург",
    "MD" to "Молдова",
    "GE" to "Грузия",
    "AM" to "Армения",
    "AZ" to "Азербайджан",
    "BY" to "Беларусь",
    "BR" to "Бразилия",
    "AR" to "Аргентина",
    "CL" to "Чили",
    "MX" to "Мексика",
    "IN" to "Индия",
    "AU" to "Австралия",
    "NZ" to "Новая Зеландия",
    "AE" to "ОАЭ",
    "IL" to "Израиль",
    "TW" to "Тайвань",
    "VN" to "Вьетнам",
    "TH" to "Таиланд",
    "ID" to "Индонезия",
    "MY" to "Малайзия",
    "PH" to "Филиппины",
    "IR" to "Иран",
    "ZA" to "ЮАР",
    "GR" to "Греция",
    "SK" to "Словакия",
    "SI" to "Словения",
    "HR" to "Хорватия",
    "IS" to "Исландия",
    "CY" to "Кипр",
    "MT" to "Мальта",
    "AL" to "Албания",
    "BA" to "Босния и Герцеговина",
    "MK" to "Северная Македония",
    "CR" to "Коста-Рика",
    "SA" to "Саудовская Аравия",
    "SV" to "Сальвадор",
    "PA" to "Панама",
    "CO" to "Колумбия",
    "PE" to "Перу",
    "EC" to "Эквадор",
    "UY" to "Уругвай",
    "PY" to "Парагвай",
    "EG" to "Египет",
    "MA" to "Марокко",
    "NG" to "Нигерия",
    "KE" to "Кения",
    "PK" to "Пакистан",
    "BD" to "Бангладеш",
    "LK" to "Шри-Ланка",
    "NP" to "Непал",
    "UZ" to "Узбекистан",
    "KG" to "Кыргызстан",
    "TJ" to "Таджикистан",
    "TM" to "Туркменистан",
    "QA" to "Катар",
    "KW" to "Кувейт",
    "BH" to "Бахрейн",
    "OM" to "Оман",
    "JO" to "Иордания",
    "LB" to "Ливан",
    "IQ" to "Ирак",
    "ME" to "Черногория",
    "RU" to "Россия",
    "CN" to "Китай",
    "SC" to "Сейшелы",
    "ZW" to "Зимбабве",
    "VI" to "Виргинские о-ва (США)",
    "IO" to "Брит. терр. в Индийском ок.",
    "CP" to "Остров Клиппертон",
  )

  private val russianLocale = Locale("ru")

  private val PRIMARY_VPN_COUNTRY_CODES: Set<String> = setOf(
    // Europe
    "DE", "NL", "FI", "GB", "FR", "SE", "CH", "PL", "AT", "IT", "ES", "NO",
    "CZ", "RO", "LV", "LT", "EE", "IE", "BE", "DK", "HU", "BG", "RS", "PT",
    "LU", "MD", "SK", "SI", "HR", "GR", "IS", "CY", "UA",
    // Eurasia & Middle East
    "TR", "KZ", "GE", "AM", "AZ", "BY", "AE", "IL",
    // Americas
    "US", "CA", "MX", "BR", "AR", "CL", "CO",
    // Asia-Pacific & Africa
    "JP", "SG", "HK", "KR", "TW", "IN", "AU", "NZ", "VN", "TH", "ID", "MY", "PH", "ZA",
  )

  fun isPrimaryVpnCountry(countryCode: String?): Boolean {
    val clean = sanitizeCountryCode(countryCode)
    return clean in PRIMARY_VPN_COUNTRY_CODES
  }

  fun sanitizeCountryCode(raw: String?): String {
    val upper = raw?.trim()?.uppercase().orEmpty()
    if (upper.length == 2 && upper.all { it in 'A'..'Z' }) {
      return if (upper == "UK") "GB" else upper
    }
    return "UN"
  }

  fun flagEmoji(countryCode: String?): String {
    val clean = sanitizeCountryCode(countryCode)
    return if (clean == "UN") "🌐" else CountryFlagResolver.codeToFlag(clean)
  }

  fun countryNameRu(countryCode: String): String {
    val rawUpper = countryCode.trim().uppercase()
    if (rawUpper.isBlank() || rawUpper == "UN") return "Другие регионы"
    val clean = sanitizeCountryCode(rawUpper)
    if (clean == "UN") return "Другие регионы"
    russianCountryNames[clean]?.let { return it }
    russianCountryNames[rawUpper]?.let { return it }
    val localized = runCatching {
      Locale("", clean).getDisplayCountry(russianLocale).trim()
    }.getOrDefault("")
    if (localized.isNotEmpty() && !localized.equals(clean, ignoreCase = true)) {
      return localized
    }
    return "Регион $clean"
  }

  private val russianCountryInPhrases: Map<String, String> = mapOf(
    "DE" to "в Германии",
    "NL" to "в Нидерландах",
    "FI" to "в Финляндии",
    "PL" to "в Польше",
    "US" to "в США",
    "GB" to "в Великобритании",
    "UK" to "в Великобритании",
    "FR" to "во Франции",
    "SE" to "в Швеции",
    "CH" to "в Швейцарии",
    "TR" to "в Турции",
    "JP" to "в Японии",
    "SG" to "в Сингапуре",
    "CA" to "в Канаде",
    "AT" to "в Австрии",
    "IT" to "в Италии",
    "ES" to "в Испании",
    "NO" to "в Норвегии",
    "CZ" to "в Чехии",
    "RO" to "в Румынии",
    "LV" to "в Латвии",
    "LT" to "в Литве",
    "EE" to "в Эстонии",
    "KZ" to "в Казахстане",
    "UA" to "в Украине",
    "HK" to "в Гонконге",
    "KR" to "в Южной Корее",
    "IE" to "в Ирландии",
    "BE" to "в Бельгии",
    "DK" to "в Дании",
    "HU" to "в Венгрии",
    "BG" to "в Болгарии",
    "RS" to "в Сербии",
    "PT" to "в Португалии",
    "LU" to "в Люксембурге",
    "MD" to "в Молдове",
    "GE" to "в Грузии",
    "AM" to "в Армении",
  )

  fun countryInPhraseRu(countryCode: String): String {
    val upper = countryCode.trim().uppercase()
    return russianCountryInPhrases[upper] ?: "в регионе ${countryNameRu(upper)}"
  }

  /**
   * Resolves `UN` country codes for [servers] via `http://ip-api.com/batch` (max 100 unique IPs),
   * updates their `countryCode` and `countryFlag`, and excludes any newly discovered `RU` nodes.
   */
  suspend fun resolveUnknownCountries(servers: List<VpnServer>): List<VpnServer> = withContext(Dispatchers.IO) {
    val unknowns = servers.filter { it.countryCode.isBlank() || it.countryCode.equals("UN", ignoreCase = true) }
    if (unknowns.isEmpty()) return@withContext servers

    val hostToQueryIp = LinkedHashMap<String, String>()
    for (server in unknowns) {
      val host = server.host.trim().lowercase()
      if (host.isEmpty() || countryCache.containsKey(host)) continue
      val resolvedIp = if (isIpv4Literal(host)) {
        host
      } else {
        runCatching {
          InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }?.hostAddress
        }.getOrNull()
      }
      if (!resolvedIp.isNullOrBlank()) {
        hostToQueryIp[host] = resolvedIp
      }
      if (hostToQueryIp.size >= MAX_BATCH_SIZE) break
    }

    val uniqueIps = hostToQueryIp.values.distinct().take(MAX_BATCH_SIZE)
    if (uniqueIps.isNotEmpty()) {
      val ipToCode = fetchBatchFromIpApi(uniqueIps)
      for ((host, ip) in hostToQueryIp) {
        val code = ipToCode[ip]?.trim()?.uppercase()
        if (!code.isNullOrBlank() && code.length == 2) {
          countryCache[host] = code
        }
      }
    }

    servers.mapNotNull { server ->
      val code = if (server.countryCode.isBlank() || server.countryCode.equals("UN", ignoreCase = true)) {
        countryCache[server.host.trim().lowercase()] ?: server.countryCode
      } else {
        server.countryCode
      }
      val normalizedCode = code.trim().uppercase().ifBlank { "UN" }
      if (normalizedCode == "RU") return@mapNotNull null

      val updated = if (normalizedCode != server.countryCode) {
        val (_, flag) = CountryFlagResolver.resolve("", normalizedCode)
        server.copy(
          countryCode = normalizedCode,
          countryFlag = flag,
        )
      } else {
        server
      }
      updated
    }
  }

  private fun fetchBatchFromIpApi(ips: List<String>): Map<String, String> {
    if (ips.isEmpty()) return emptyMap()
    val payload = json.encodeToString(ips)
    val mediaType = "application/json; charset=utf-8".toMediaType()
    val request = Request.Builder()
      .url(IP_API_BATCH_URL)
      .post(payload.toRequestBody(mediaType))
      .header("User-Agent", "TapTunnel-GeoIP/1.0")
      .build()

    return runCatching {
      httpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return emptyMap()
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) return emptyMap()
        val entries = json.decodeFromString<List<IpApiBatchEntry>>(body)
        entries
          .filter { it.status == "success" && !it.query.isNullOrBlank() && !it.countryCode.isNullOrBlank() }
          .associate { it.query!!.lowercase() to it.countryCode!!.uppercase() }
      }
    }.getOrDefault(emptyMap())
  }

  private fun isIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
  }

  @Serializable
  private data class IpApiBatchEntry(
    val query: String? = null,
    val status: String? = null,
    val countryCode: String? = null,
  )
}
