package com.example.servers.data

import com.example.servers.model.CountryFlagResolver
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

object ConfigParser {
  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  private val allowedSingBoxTransports = setOf("tcp", "ws", "grpc", "http", "httpupgrade", "xhttp", "splithttp")

  private val supportedPrefixes = listOf(
    "vless://",
    "vmess://",
    "trojan://",
    "ss://",
    "hy2://",
    "hysteria2://",
    "wireguard://",
    "wg://",
  )

  private val ovpnRemoteRegex = Regex("""^remote\s+([^\s]+)\s+(\d+)""", RegexOption.MULTILINE)
  private val chineseCharRegex = Regex("""[\u4e00-\u9fff]""")

  /**
   * Returns `true` when [name] contains CJK Unified Ideographs (Chinese relay labels).
   */
  fun isChineseLabel(name: String): Boolean = chineseCharRegex.containsMatchIn(name)

  /**
   * Returns `true` for Cloudflare anycast IPv4 ranges `104.16.0.0/12` (`104.16.*`–`104.31.*`)
   * and `172.64.0.0/13` (`172.64.*`–`172.71.*`).
   */
  fun isCloudflareIpv4(host: String): Boolean {
    val parts = host.trim().split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    val a = octets[0]
    val b = octets[1]
    return (a == 104 && b in 16..31) || (a == 172 && b in 64..71)
  }

  /**
   * Parses raw subscription text (plain URI lines, JSON payload like `keys.json`, or Base64-encoded list)
   * and returns deduplicated [VpnServer] entries keyed by host:port.
   */
  fun parseSubscription(
    rawContent: String,
    sourceLabel: String = "",
    isWhitelistSource: Boolean = false,
  ): List<VpnServer> {
    val trimmed = rawContent.trim().trimStart('\uFEFF')
    if (trimmed.isEmpty()) return emptyList()

    val candidateLines: Sequence<String> = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
      extractUrisFromJson(trimmed).asSequence()
    } else {
      maybeDecodeBase64Subscription(trimmed).lineSequence()
    }

    val parsed = candidateLines
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
      .mapNotNull { line -> parseLine(line, sourceLabel, isWhitelistSource) }
      .toList()

    val deduped = deduplicateServers(parsed)
    return prioritizeAndFilterByCountry(deduped, hideWsTlsWhenCountryHasReality = true)
  }

  private fun extractUrisFromJson(jsonText: String): List<String> {
    val root = runCatching { json.parseToJsonElement(jsonText) }.getOrNull()
    if (root == null) {
      return Regex("""(?:vless|vmess|trojan|ss|hy2|hysteria2|wireguard|wg)://[^\s"']+""", RegexOption.IGNORE_CASE)
        .findAll(jsonText)
        .map { it.value }
        .toList()
    }

    val extracted = mutableListOf<String>()
    fun walk(element: JsonElement) {
      when (element) {
        is JsonPrimitive -> {
          if (element.isString) {
            val content = element.content.trim()
            if (content.isNotEmpty()) {
              content.lineSequence()
                .map { it.trim() }
                .filter { line -> supportedPrefixes.any { prefix -> line.startsWith(prefix, ignoreCase = true) } }
                .forEach { extracted.add(it) }
            }
          }
        }
        is JsonArray -> element.forEach(::walk)
        is JsonObject -> element.values.forEach(::walk)
      }
    }
    walk(root)
    return extracted
  }

  /**
   * Parses the official VPN Gate CSV API (`http://www.vpngate.net/api/iphone/`).
   */
  fun parseVpnGateCsv(csvContent: String, sourceLabel: String = "VPN Gate"): List<VpnServer> {
    val results = mutableListOf<VpnServer>()
    val lines = csvContent.lineSequence()

    for (rawLine in lines) {
      val line = rawLine.trim()
      if (line.isEmpty() || line.startsWith("*") || line.startsWith("#")) continue

      val cols = line.split(',')
      if (cols.size < 15) continue

      val hostName = cols[0].trim()
      val ip = cols[1].trim()
      val countryLong = cols[5].trim()
      val countryShort = cols[6].trim().uppercase()
      val ovpnBase64 = cols.last().trim()
      if (ovpnBase64.length < 32) continue

      val ovpnText = decodeBase64ToString(ovpnBase64) ?: continue
      if (!ovpnText.contains("remote ") && !ovpnText.contains("<ca>")) continue

      val remoteMatch = ovpnRemoteRegex.find(ovpnText)
      val host = remoteMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: ip
      val port = remoteMatch?.groupValues?.get(2)?.toIntOrNull() ?: 1194
      if (host.isBlank() || port !in 1..65535) continue

      val proto = if (ovpnText.contains("proto tcp", ignoreCase = true)) "TCP" else "UDP"
      val (resolvedCode, flag) = CountryFlagResolver.resolve(countryLong, countryShort)
      val displayName = buildString {
        if (countryLong.isNotBlank()) append(countryLong) else append(resolvedCode)
        if (hostName.isNotBlank()) append(" • ").append(hostName)
      }

      results += VpnServer(
        id = "ovpn_${host.lowercase()}_$port",
        name = displayName,
        countryCode = resolvedCode,
        countryFlag = flag,
        protocol = VpnProtocol.OPENVPN,
        transport = proto,
        security = "TLS",
        host = host,
        port = port,
        rawConfig = ovpnText,
        params = mapOf(
          "hostName" to hostName,
          "countryLong" to countryLong,
          "proto" to proto.lowercase(),
        ),
        isRuRelay = CountryFlagResolver.isRussianServer(resolvedCode, displayName, host),
        sourceLabel = sourceLabel,
      )
    }

    return deduplicateServers(results)
  }

  fun parseLine(
    rawLine: String,
    sourceLabel: String = "",
    isWhitelistSource: Boolean = false,
  ): VpnServer? {
    val line = rawLine.trim()
    val lower = line.lowercase()
    val parsed = when {
      lower.startsWith("vless://") -> parseVless(line, sourceLabel, isWhitelistSource)
      lower.startsWith("vmess://") -> parseVmess(line, sourceLabel, isWhitelistSource)
      lower.startsWith("trojan://") -> parseTrojan(line, sourceLabel, isWhitelistSource)
      lower.startsWith("ss://") -> parseShadowsocks(line, sourceLabel, isWhitelistSource)
      lower.startsWith("hy2://") || lower.startsWith("hysteria2://") -> parseHysteria2(line, sourceLabel, isWhitelistSource)
      lower.startsWith("wireguard://") || lower.startsWith("wg://") -> parseWireGuard(line, sourceLabel, isWhitelistSource)
      else -> null
    } ?: return null

    // Drop Chinese CDN relays, Russian servers, and Cloudflare non-Reality dummy nodes
    if (isChineseLabel(parsed.name)) return null
    if (parsed.isRuRelay || parsed.countryCode.equals("RU", ignoreCase = true)) return null
    if (!parsed.isReality && isCloudflareIpv4(parsed.host)) return null
    return parsed
  }

  fun deduplicateServers(servers: List<VpnServer>): List<VpnServer> {
    val byKey = LinkedHashMap<String, VpnServer>(servers.size)
    for (server in servers) {
      val key = server.uniqueConnectionKey
      val existing = byKey[key]
      if (existing == null) {
        byKey[key] = server
      } else if (existing.name == existing.host && server.name != server.host) {
        // Prefer the entry with a more descriptive label
        byKey[key] = server
      }
    }
    return byKey.values.toList()
  }

  private fun buildServerId(prefix: String, host: String, port: Int, keyId: String): String {
    val hash = (keyId.hashCode() and 0x7FFFFFFF).toString(16).take(6)
    return "${prefix}_${host.lowercase()}_${port}_$hash"
  }

  fun isPlainWsTls(server: VpnServer): Boolean =
    !server.isReality &&
      server.protocol != VpnProtocol.HYSTERIA2 &&
      server.transport.equals("ws", ignoreCase = true) &&
      server.security.equals("tls", ignoreCase = true)

  fun protocolDisguiseRank(server: VpnServer): Int = when {
    server.isReality -> 0
    server.protocol == VpnProtocol.HYSTERIA2 -> 1
    isPlainWsTls(server) -> 3
    else -> 2
  }

  /**
   * Within each country, puts `Reality` and `Hysteria2` nodes strictly at the top and
   * pushes plain `ws + tls` nodes (without Reality) to the bottom — or hides plain `ws + tls`
   * completely when that known country already has at least one `Reality` node.
   */
  fun prioritizeAndFilterByCountry(
    servers: List<VpnServer>,
    hideWsTlsWhenCountryHasReality: Boolean = true,
  ): List<VpnServer> {
    if (servers.isEmpty()) return servers

    val countriesWithReality = if (hideWsTlsWhenCountryHasReality) {
      servers
        .asSequence()
        .filter { it.isReality }
        .map { it.countryCode.trim().uppercase().ifBlank { "UN" } }
        .filter { it != "UN" }
        .toSet()
    } else {
      emptySet()
    }

    val groupedByCountry = LinkedHashMap<String, MutableList<VpnServer>>()
    for (server in servers) {
      val code = server.countryCode.trim().uppercase().ifBlank { "UN" }
      if (hideWsTlsWhenCountryHasReality && code in countriesWithReality && isPlainWsTls(server)) {
        continue
      }
      groupedByCountry.getOrPut(code) { mutableListOf() }.add(server)
    }

    val result = ArrayList<VpnServer>(servers.size)
    for (countryServers in groupedByCountry.values) {
      result.addAll(countryServers.sortedBy { protocolDisguiseRank(it) })
    }
    return result
  }

  private fun normalizeAndValidateTransport(rawTransport: String?): String? {
    val normalized = when (val lower = rawTransport?.trim()?.lowercase().orEmpty()) {
      "", "raw" -> "tcp"
      "websocket" -> "ws"
      "h2" -> "http"
      else -> lower
    }
    return normalized.takeIf { it in allowedSingBoxTransports }
  }

  private fun parseVless(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val parts = splitUriComponents(uri.substringAfter("://")) ?: return null
    val uuid = parts.userInfo.trim()
    if (uuid.isEmpty() || parts.host.isEmpty() || parts.port !in 1..65535) return null

    val query = parts.query
    val transport = normalizeAndValidateTransport(query["type"] ?: query["net"]) ?: return null
    val security = (query["security"] ?: "none").lowercase()
    if (security == "reality" && query["pbk"].isNullOrBlank()) return null
    val displayName = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)

    val params = buildMap {
      put("uuid", uuid)
      query.forEach { (k, v) -> put(k, v) }
    }

    return VpnServer(
      id = buildServerId("vless", parts.host, parts.port, uuid),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.VLESS,
      transport = transport,
      security = security,
      host = parts.host,
      port = parts.port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, parts.host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun parseVmess(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val encoded = uri.substringAfter("://").substringBefore("#").trim()
    val jsonText = decodeBase64ToString(encoded) ?: return null
    val obj = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null

    val host = obj.stringValue("add")?.trim().orEmpty()
    val port = obj.intValue("port") ?: return null
    val uuid = obj.stringValue("id")?.trim().orEmpty()
    if (host.isEmpty() || uuid.isEmpty() || port !in 1..65535) return null

    val transport = normalizeAndValidateTransport(obj.stringValue("net")) ?: return null
    val tlsValue = obj.stringValue("tls")?.lowercase().orEmpty()
    val rawSecurity = obj.stringValue("security")?.lowercase().orEmpty()
    val security = when {
      rawSecurity == "reality" -> "reality"
      tlsValue == "reality" -> "reality"
      tlsValue == "tls" || tlsValue == "true" || tlsValue == "1" -> "tls"
      else -> "none"
    }
    if (security == "reality" && obj.stringValue("pbk").isNullOrBlank()) return null
 val rawName = obj.stringValue("ps")?.trim().orEmpty()
    val displayName = rawName.ifBlank { "$host:$port" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)

    val params = buildMap {
      put("uuid", uuid)
      put("alterId", (obj.intValue("aid") ?: 0).toString())
      put("cipher", obj.stringValue("scy")?.ifBlank { "auto" } ?: "auto")
      put("net", transport)
      obj.stringValue("type")?.takeIf { it.isNotBlank() }?.let { put("headerType", it) }
      obj.stringValue("mode")?.takeIf { it.isNotBlank() }?.let { put("mode", it) }
      obj.stringValue("host")?.takeIf { it.isNotBlank() }?.let { put("host", it) }
      obj.stringValue("path")?.takeIf { it.isNotBlank() }?.let { put("path", it) }
      obj.stringValue("sni")?.takeIf { it.isNotBlank() }?.let { put("sni", it) }
      obj.stringValue("fp")?.takeIf { it.isNotBlank() }?.let { put("fp", it) }
      obj.stringValue("alpn")?.takeIf { it.isNotBlank() }?.let { put("alpn", it) }
      obj.stringValue("pbk")?.takeIf { it.isNotBlank() }?.let { put("pbk", it) }
      obj.stringValue("sid")?.takeIf { it.isNotBlank() }?.let { put("sid", it) }
      obj["extra"]?.let { elem ->
        val rawExtra = (elem as? JsonPrimitive)?.contentOrNull ?: elem.toString()
        if (rawExtra.isNotBlank()) put("extra", rawExtra)
      }
    }

    return VpnServer(
      id = buildServerId("vmess", host, port, uuid),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.VMESS,
      transport = transport,
      security = security,
      host = host,
      port = port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun parseTrojan(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val parts = splitUriComponents(uri.substringAfter("://")) ?: return null
    val password = parts.userInfo.trim()
    if (password.isEmpty() || parts.host.isEmpty() || parts.port !in 1..65535) return null

    val query = parts.query
    val transport = normalizeAndValidateTransport(query["type"] ?: query["net"]) ?: return null
    val security = (query["security"] ?: "tls").lowercase()
    if (security == "reality" && query["pbk"].isNullOrBlank()) return null
    val displayName = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)

    val params = buildMap {
      put("password", password)
      query.forEach { (k, v) -> put(k, v) }
    }

    return VpnServer(
      id = buildServerId("trojan", parts.host, parts.port, password),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.TROJAN,
      transport = transport,
      security = security,
      host = parts.host,
      port = parts.port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, parts.host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun parseShadowsocks(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val withoutScheme = uri.substringAfter("://")
    val fragmentRaw = withoutScheme.substringAfter("#", "")
    val fragment = urlDecode(fragmentRaw).trim()
    val mainPart = withoutScheme.substringBefore("#").substringBefore("?").trim()
    val queryRaw = withoutScheme.substringBefore("#").substringAfter("?", "")
    val query = parseQueryParams(queryRaw)

    val method: String
    val password: String
    val host: String
    val port: Int

    if (mainPart.contains("@")) {
      // SIP002 format: base64(method:password)@host:port or plain method:password@host:port
      val userPart = mainPart.substringBeforeLast("@")
      val hostPortPart = mainPart.substringAfterLast("@")
      val (h, p) = parseHostPort(hostPortPart) ?: return null
      host = h
      port = p

      val decodedUser = decodeBase64ToString(userPart)
        ?.takeIf { it.contains(":") }
        ?: urlDecode(userPart)
      if (!decodedUser.contains(":")) return null
      method = decodedUser.substringBefore(":").trim()
      password = decodedUser.substringAfter(":").trim()
    } else {
      // Legacy format: base64(method:password@host:port)
      val decoded = decodeBase64ToString(mainPart) ?: return null
      val userPart = decoded.substringBeforeLast("@", "")
      val hostPortPart = decoded.substringAfterLast("@", "")
      if (userPart.isEmpty() || hostPortPart.isEmpty() || !userPart.contains(":")) return null
      val (h, p) = parseHostPort(hostPortPart) ?: return null
      method = userPart.substringBefore(":").trim()
      password = userPart.substringAfter(":").trim()
      host = h
      port = p
    }

    if (method.isEmpty() || password.isEmpty() || host.isEmpty() || port !in 1..65535) return null

    val displayName = fragment.ifBlank { "$host:$port" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)
    val params = buildMap {
      put("method", method)
      put("password", password)
      query.forEach { (k, v) -> put(k, v) }
    }

    return VpnServer(
      id = buildServerId("ss", host, port, "$method:$password"),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.SHADOWSOCKS,
      transport = "tcp",
      security = if (query["plugin"]?.contains("tls", ignoreCase = true) == true) "tls" else "aead",
      host = host,
      port = port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun parseHysteria2(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val parts = splitUriComponents(uri.substringAfter("://")) ?: return null
    val auth = parts.userInfo.trim()
    if (auth.isEmpty() || parts.host.isEmpty() || parts.port !in 1..65535) return null

    val query = parts.query
    val displayName = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)

    val params = buildMap {
      put("password", auth)
      query.forEach { (k, v) -> put(k, v) }
    }

    return VpnServer(
      id = buildServerId("hy2", parts.host, parts.port, auth),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.HYSTERIA2,
      transport = "quic",
      security = "tls",
      host = parts.host,
      port = parts.port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, parts.host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun parseWireGuard(
    uri: String,
    sourceLabel: String,
    isWhitelistSource: Boolean,
  ): VpnServer? {
    val parts = splitUriComponents(uri.substringAfter("://")) ?: return null
    val privateKey = parts.userInfo.trim()
    if (privateKey.isEmpty() || parts.host.isEmpty() || parts.port !in 1..65535) return null

    val query = parts.query
    val displayName = parts.fragment.ifBlank { "${parts.host}:${parts.port}" }
    val (countryCode, flag) = CountryFlagResolver.resolve(displayName)

    val params = buildMap {
      put("privatekey", privateKey)
      query.forEach { (k, v) -> put(k, v) }
    }

    return VpnServer(
      id = buildServerId("wg", parts.host, parts.port, privateKey),
      name = displayName,
      countryCode = countryCode,
      countryFlag = flag,
      protocol = VpnProtocol.WIREGUARD,
      transport = "udp",
      security = "noise",
      host = parts.host,
      port = parts.port,
      rawConfig = uri,
      params = params,
      isRuRelay = CountryFlagResolver.isRussianServer(countryCode, displayName, parts.host),
      sourceLabel = sourceLabel,
      isWhitelistSource = isWhitelistSource,
    )
  }

  private fun maybeDecodeBase64Subscription(trimmed: String): String {
    val looksLikePlainList = trimmed.lineSequence()
      .map { it.trim() }
      .any { line -> supportedPrefixes.any { prefix -> line.startsWith(prefix, ignoreCase = true) } }
    if (looksLikePlainList) return trimmed

    val base64Candidate = trimmed.lineSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
      .joinToString("")
      .ifBlank { trimmed }

    val decoded = decodeBase64ToString(base64Candidate) ?: return trimmed
    val decodedHasLinks = decoded.lineSequence()
      .map { it.trim() }
      .any { line -> supportedPrefixes.any { prefix -> line.startsWith(prefix, ignoreCase = true) } }
    return if (decodedHasLinks) decoded else trimmed
  }

  /**
   * Pure Kotlin Base64 decoder supporting standard, URL-safe, unpadded, and multiline strings.
   * Works across Android API 24+ and plain JVM unit tests.
   */
  fun decodeBase64ToString(input: String): String? {
    val bytes = decodeBase64(input) ?: return null
    return String(bytes, Charsets.UTF_8)
  }

  private fun decodeBase64(input: String): ByteArray? {
    val cleaned = buildString(input.length) {
      for (ch in input) {
        when (ch) {
          '-' -> append('+')
          '_' -> append('/')
          ' ', '\n', '\r', '\t', '\uFEFF' -> Unit
          else -> append(ch)
        }
      }
    }
    if (cleaned.isEmpty()) return null

    // Add missing padding if needed
    val rem = cleaned.length % 4
    val padded = when (rem) {
      0 -> cleaned
      2 -> "$cleaned=="
      3 -> "$cleaned="
      else -> return null
    }

    val out = ArrayList<Byte>((padded.length / 4) * 3)
    var i = 0
    while (i < padded.length) {
      val c0 = base64Index(padded[i]) ?: return null
      val c1 = base64Index(padded[i + 1]) ?: return null
      val ch2 = padded[i + 2]
      val ch3 = padded[i + 3]

      out.add(((c0 shl 2) or (c1 ushr 4)).toByte())
      if (ch2 != '=') {
        val c2 = base64Index(ch2) ?: return null
        out.add((((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte())
        if (ch3 != '=') {
          val c3 = base64Index(ch3) ?: return null
          out.add((((c2 and 0x03) shl 6) or c3).toByte())
        }
      } else if (ch3 != '=') {
        return null
      }
      i += 4
    }
    return out.toByteArray()
  }

  private fun base64Index(ch: Char): Int? = when (ch) {
    in 'A'..'Z' -> ch - 'A'
    in 'a'..'z' -> ch - 'a' + 26
    in '0'..'9' -> ch - '0' + 52
    '+' -> 62
    '/' -> 63
    else -> null
  }

  private data class ParsedUriParts(
    val userInfo: String,
    val host: String,
    val port: Int,
    val query: Map<String, String>,
    val fragment: String,
  )

  private fun splitUriComponents(withoutScheme: String): ParsedUriParts? {
    val fragmentRaw = withoutScheme.substringAfter("#", "")
    val fragment = urlDecode(fragmentRaw).trim()
    val beforeHash = withoutScheme.substringBefore("#")
    val queryRaw = beforeHash.substringAfter("?", "")
    val authorityAndPath = beforeHash.substringBefore("?")
    val authority = authorityAndPath.substringBefore("/")

    val atIdx = authority.lastIndexOf('@')
    if (atIdx <= 0 || atIdx >= authority.length - 1) return null

    val userInfo = urlDecode(authority.substring(0, atIdx))
    val hostPortPart = authority.substring(atIdx + 1)
    val (host, port) = parseHostPort(hostPortPart) ?: return null
    val query = parseQueryParams(queryRaw)

    return ParsedUriParts(
      userInfo = userInfo,
      host = host,
      port = port,
      query = query,
      fragment = fragment,
    )
  }

  private fun parseHostPort(rawHostPort: String): Pair<String, Int>? {
    val trimmed = rawHostPort.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith("[")) {
      // IPv6 host: [::1]:443
      val closeBracket = trimmed.indexOf(']')
      if (closeBracket <= 1) return null
      val host = trimmed.substring(1, closeBracket)
      val after = trimmed.substring(closeBracket + 1)
      if (!after.startsWith(":")) return null
      val port = after.drop(1).toIntOrNull() ?: return null
      host to port
    } else {
      val colonIdx = trimmed.lastIndexOf(':')
      if (colonIdx <= 0 || colonIdx >= trimmed.length - 1) return null
      val host = trimmed.substring(0, colonIdx).trim()
      val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
      host to port
    }
  }

  private fun parseQueryParams(queryRaw: String): Map<String, String> {
    if (queryRaw.isBlank()) return emptyMap()
    val map = LinkedHashMap<String, String>()
    for (pair in queryRaw.split('&')) {
      if (pair.isBlank()) continue
      val key = urlDecode(pair.substringBefore('=')).trim().lowercase()
      val value = urlDecode(pair.substringAfter('=', "")).trim()
      if (key.isNotEmpty()) {
        map[key] = value
      }
    }
    return map
  }

  private fun urlDecode(value: String): String {
    if (value.isEmpty() || !value.contains('%')) return value
    val out = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
      val ch = value[i]
      if (ch == '%' && i + 2 < value.length) {
        val hi = Character.digit(value[i + 1], 16)
        val lo = Character.digit(value[i + 2], 16)
        if (hi >= 0 && lo >= 0) {
          out.write((hi shl 4) or lo)
          i += 3
          continue
        }
      }
      val bytes = ch.toString().toByteArray(Charsets.UTF_8)
      out.write(bytes)
      i++
    }
    return String(out.toByteArray(), Charsets.UTF_8)
  }

  private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.intValue(key: String): Int? =
    (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
}
