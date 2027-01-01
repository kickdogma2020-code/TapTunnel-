package com.example.servers.vpn

import com.example.model.TunnelSettings
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.splittunnel.DefaultRuBypassPackages
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Converts a parsed [VpnServer] into a strict `sing-box` 1.14.10 JSON configuration
 * ready for `libbox` (`CommandServer.startOrReloadService(...)`).
 *
 * Key 1.14 rules enforced:
 * - `tun` inbound uses `"address": ["172.19.0.1/30"]` (never legacy `inet4_address`).
 * - Empty string parameters (`flow`, `short_id`, `path`, `host`, `service_name`, etc.)
 *   are completely omitted from the JSON object rather than emitted as `""`.
 * - Headless HTTP 204 / speed test configs use ONLY a single `mixed` inbound on
 *   `127.0.0.1:<freePort>` and one outbound (no `tun`, no complex `route.rules`,
 *   no `auto_detect_interface` that can fail on unprivileged Android sockets).
 */
object SingBoxConfigBuilder {
  private val prettyJson = Json { prettyPrint = true }

  const val DEFAULT_TUN_MTU = TunnelSettings.DEFAULT_MTU // 1400
  const val MIN_TUN_MTU = TunnelSettings.MIN_MTU // 1280
  const val MAX_TUN_MTU = TunnelSettings.MAX_MTU // 1500
  const val DEFAULT_TUN_IPV4_ADDRESS = "172.19.0.1"
  const val DEFAULT_TUN_IPV4_PREFIX = 30
  const val DEFAULT_TUN_IPV4_CIDR = "172.19.0.1/30"
  const val DEFAULT_TUN_IPV4_DNS = "172.19.0.2"
  const val DEFAULT_TUN_IPV6_ADDRESS = "fdfe:dcba:9876::1"
  const val DEFAULT_TUN_IPV6_PREFIX = 126
  const val DEFAULT_TUN_IPV6_CIDR = "fdfe:dcba:9876::1/126"
  const val DEFAULT_TUN_IPV6_DNS = "fdfe:dcba:9876::2"
  const val DEFAULT_MIXED_PROXY_PORT = 2080
  const val DEFAULT_TUN_STACK = TunnelSettings.DEFAULT_TUN_STACK // "mixed"
  const val DEFAULT_DIRECT_DNS_GLOBAL = "8.8.8.8"
  const val DEFAULT_DIRECT_DNS_RU = "77.88.8.8"
  const val DEFAULT_DOH_PATH = "/dns-query"

  private val validUtlsFingerprints = setOf(
    "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized",
  )

  private val supportedShadowsocksMethods = setOf(
    "aes-128-gcm",
    "aes-192-gcm",
    "aes-256-gcm",
    "chacha20-ietf-poly1305",
    "xchacha20-ietf-poly1305",
    "2022-blake3-aes-128-gcm",
    "2022-blake3-aes-256-gcm",
    "2022-blake3-chacha20-poly1305",
    "none",
  )

  private val supportedTransports = setOf("", "tcp", "raw", "ws", "websocket", "grpc", "http", "h2", "httpupgrade")
  private val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
  private val hexRegex = Regex("""^[0-9a-fA-F]+$""")

  fun supportsSingBox(protocol: VpnProtocol): Boolean = protocol != VpnProtocol.OPENVPN

  /**
   * Pre-validates scraped server entries so broken/unsupported URIs are skipped before
   * starting `libbox`.
   */
  fun isConfigSupported(server: VpnServer): Boolean {
    if (!supportsSingBox(server.protocol)) return false
    if (server.host.isBlank() || server.port !in 1..65535) return false
    val p = server.params
    val transport = server.transport.trim().lowercase()

    return when (server.protocol) {
      VpnProtocol.VLESS -> {
        if (p["uuid"].isNullOrBlank()) return false
        if (transport !in supportedTransports) return false
        if (server.isReality) {
          val pbk = p["pbk"].orEmpty().trim()
          val sni = (p["sni"]?.ifBlank { p["peer"] } ?: "").trim()
          if (pbk.isEmpty() || sni.isEmpty() || ipv4Regex.matches(sni)) return false
        }
        true
      }
      VpnProtocol.VMESS -> {
        if (p["uuid"].isNullOrBlank()) return false
        transport in supportedTransports
      }
      VpnProtocol.TROJAN -> {
        if (p["password"].isNullOrBlank()) return false
        if (transport !in supportedTransports) return false
        if (server.isReality) {
          val pbk = p["pbk"].orEmpty().trim()
          val sni = (p["sni"]?.ifBlank { p["peer"] } ?: "").trim()
          if (pbk.isEmpty() || sni.isEmpty() || ipv4Regex.matches(sni)) return false
        }
        true
      }
      VpnProtocol.SHADOWSOCKS -> {
        val method = p["method"]?.trim()?.lowercase().orEmpty()
        !p["password"].isNullOrBlank() && method in supportedShadowsocksMethods
      }
      VpnProtocol.HYSTERIA2 -> !p["password"].isNullOrBlank()
      VpnProtocol.WIREGUARD -> {
        !p["privatekey"].isNullOrBlank() && !p["publickey"].isNullOrBlank()
      }
      VpnProtocol.OPENVPN -> false
    }
  }

  fun buildConfigJson(
    server: VpnServer,
    tunMtu: Int = DEFAULT_TUN_MTU,
    mixedProxyPort: Int = DEFAULT_MIXED_PROXY_PORT,
    dnsServer: String = TunnelSettings.DEFAULT_DNS_SERVER,
    bypassRuTraffic: Boolean = true,
    tunStack: String = DEFAULT_TUN_STACK,
    debugLogging: Boolean = false,
    useTcpRemoteDnsFallback: Boolean = false,
  ): String? {
    if (!isConfigSupported(server)) return null

    val cleanDnsHost = sanitizeDnsHost(dnsServer)
    val safeMtu = tunMtu.coerceIn(MIN_TUN_MTU, MAX_TUN_MTU)
    val safeStack = sanitizeTunStack(tunStack)
    val directDnsServer = DEFAULT_DIRECT_DNS_RU

    val isWireGuard = server.protocol == VpnProtocol.WIREGUARD
    val proxyOutbound = buildProxyOutbound(server, tag = "proxy")
    val wireGuardEndpoint = if (isWireGuard) buildWireGuardEndpoint(server, tag = "proxy") else null
    if (proxyOutbound == null && wireGuardEndpoint == null) return null

    val config = buildJsonObject {
      putJsonObject("log") {
        put("disabled", false)
        put("level", if (debugLogging) "info" else "warn")
        put("timestamp", true)
      }

      putJsonObject("experimental") {
        putJsonObject("cache_file") {
          put("enabled", false)
        }
      }

      putJsonObject("dns") {
        putJsonArray("servers") {
          addJsonObject {
            put("tag", "remote-dns")
            if (useTcpRemoteDnsFallback) {
              put("type", "tcp")
              put("server", cleanDnsHost)
              put("server_port", 53)
            } else {
              put("type", "https")
              put("server", cleanDnsHost)
              put("server_port", 443)
              put("path", DEFAULT_DOH_PATH)
            }
            put("detour", "proxy")
          }
          addJsonObject {
            put("tag", "direct-dns")
            put("type", "udp")
            put("server", directDnsServer)
            put("server_port", 53)
          }
        }
        if (bypassRuTraffic) {
          putJsonArray("rules") {
            addJsonObject {
              putJsonArray("domain_suffix") {
                DefaultRuBypassPackages.ruDirectDomainSuffixes.forEach { add(it) }
              }
              put("server", "direct-dns")
            }
          }
        }
        put("final", "remote-dns")
        put("strategy", "ipv4_only")
      }

      putJsonArray("inbounds") {
        addJsonObject {
          put("type", "tun")
          put("tag", "tun-in")
          put("interface_name", "tun0")
          putJsonArray("address") {
            add(DEFAULT_TUN_IPV4_CIDR)
            add(DEFAULT_TUN_IPV6_CIDR)
          }
          put("mtu", safeMtu)
          put("auto_route", true)
          put("strict_route", true)
          put("stack", safeStack)
        }
        addJsonObject {
          put("type", "mixed")
          put("tag", "mixed-in")
          put("listen", "127.0.0.1")
          put("listen_port", mixedProxyPort)
        }
      }

      if (wireGuardEndpoint != null) {
        putJsonArray("endpoints") {
          add(wireGuardEndpoint)
        }
      }

      putJsonArray("outbounds") {
        if (proxyOutbound != null) {
          add(proxyOutbound)
        }
        addJsonObject {
          put("type", "direct")
          put("tag", "direct")
        }
      }

      putJsonObject("route") {
        put("default_domain_resolver", "direct-dns")
        put("auto_detect_interface", true)
        put("final", "proxy")
        putJsonArray("rules") {
          addJsonObject {
            put("action", "sniff")
          }
          addJsonObject {
            put("protocol", "dns")
            put("action", "hijack-dns")
          }
          addJsonObject {
            put("ip_is_private", true)
            put("outbound", "direct")
          }
          if (bypassRuTraffic) {
            addJsonObject {
              putJsonArray("domain_suffix") {
                DefaultRuBypassPackages.ruDirectDomainSuffixes.forEach { add(it) }
              }
              put("outbound", "direct")
            }
          }
        }
      }
    }

    return prettyJson.encodeToString(JsonObject.serializer(), config)
  }

  /**
   * Builds a minimal headless `sing-box` 1.14.10 JSON config with ONLY one local `mixed`
   * inbound (`127.0.0.1:<localProxyPort>`) and ONE proxy outbound (or WireGuard endpoint).
   * No `tun` inbound, no `auto_detect_interface`, and no complex `route.rules`.
   */
  fun buildSpeedTestConfigJson(
    server: VpnServer,
    localProxyPort: Int,
    dnsServer: String = DEFAULT_DIRECT_DNS_GLOBAL,
  ): String? {
    if (!isConfigSupported(server)) return null

    val isWireGuard = server.protocol == VpnProtocol.WIREGUARD
    val proxyOutbound = buildProxyOutbound(server, tag = "proxy")
    val wireGuardEndpoint = if (isWireGuard) buildWireGuardEndpoint(server, tag = "proxy") else null
    if (proxyOutbound == null && wireGuardEndpoint == null) return null
    val directDns = sanitizeDnsHost(dnsServer)

    val config = buildJsonObject {
      putJsonObject("log") {
        put("disabled", false)
        put("level", "warn")
        put("timestamp", true)
      }
      putJsonObject("experimental") {
        putJsonObject("cache_file") {
          put("enabled", false)
        }
      }
      putJsonObject("dns") {
        putJsonArray("servers") {
          addJsonObject {
            put("tag", "direct-dns")
            put("type", "udp")
            put("server", directDns)
            put("server_port", 53)
          }
        }
        put("final", "direct-dns")
        put("strategy", "ipv4_only")
      }
      putJsonArray("inbounds") {
        addJsonObject {
          put("type", "mixed")
          put("tag", "mixed-in")
          put("listen", "127.0.0.1")
          put("listen_port", localProxyPort)
        }
      }
      if (wireGuardEndpoint != null) {
        putJsonArray("endpoints") {
          add(wireGuardEndpoint)
        }
      }
      putJsonArray("outbounds") {
        if (proxyOutbound != null) {
          add(proxyOutbound)
        }
      }
      putJsonObject("route") {
        put("default_domain_resolver", "direct-dns")
        put("final", "proxy")
      }
    }

    return prettyJson.encodeToString(JsonObject.serializer(), config)
  }

  /**
   * Builds a headless `sing-box` 1.14 config that exposes a dedicated local `mixed` port
   * for each candidate server in [targets], routing `in_<index>` directly to `srv_<index>`.
   */
  fun buildBatchProbeConfigJson(
    targets: List<Pair<VpnServer, Int>>,
    dnsServer: String = DEFAULT_DIRECT_DNS_GLOBAL,
    debugLogging: Boolean = false,
  ): String? = buildBatchProbeConfigInternal(
    targets = targets,
    dnsServer = dnsServer,
    inboundType = "mixed",
    debugLogging = debugLogging,
  )

  /**
   * Builds a headless `sing-box` 1.14.10 config exposing one dedicated local `socks` inbound
   * (`127.0.0.1:<freePort>`) per candidate outbound, with `cache_file.enabled = false` and no `tun`.
   */
  fun buildBatchSocksProbeConfigJson(
    targets: List<Pair<VpnServer, Int>>,
    dnsServer: String = DEFAULT_DIRECT_DNS_GLOBAL,
    debugLogging: Boolean = false,
  ): String? = buildBatchProbeConfigInternal(
    targets = targets,
    dnsServer = dnsServer,
    inboundType = "socks",
    debugLogging = debugLogging,
  )

  private fun buildBatchProbeConfigInternal(
    targets: List<Pair<VpnServer, Int>>,
    dnsServer: String,
    inboundType: String,
    debugLogging: Boolean,
  ): String? {
    val validTargets = targets.filter { (server, port) ->
      port in 1..65535 && isConfigSupported(server)
    }
    if (validTargets.isEmpty()) return null

    val directDns = sanitizeDnsHost(dnsServer)
    val wireGuardEndpoints = mutableListOf<JsonObject>()
    val proxyOutbounds = mutableListOf<JsonObject>()
    val rules = mutableListOf<Pair<String, String>>()

    validTargets.forEachIndexed { index, (server, _) ->
      val outTag = "srv_$index"
      val inTag = "in_$index"
      if (server.protocol == VpnProtocol.WIREGUARD) {
        val ep = buildWireGuardEndpoint(server, tag = outTag)
        if (ep != null) {
          wireGuardEndpoints += ep
          rules += inTag to outTag
        }
      } else {
        val out = buildProxyOutbound(server, tag = outTag)
        if (out != null) {
          proxyOutbounds += out
          rules += inTag to outTag
        }
      }
    }
    if (rules.isEmpty()) return null

    val config = buildJsonObject {
      putJsonObject("log") {
        put("disabled", false)
        put("level", if (debugLogging) "info" else "warn")
        put("timestamp", true)
      }
      putJsonObject("experimental") {
        putJsonObject("cache_file") {
          put("enabled", false)
        }
      }
      putJsonObject("dns") {
        putJsonArray("servers") {
          addJsonObject {
            put("tag", "direct-dns")
            put("type", "udp")
            put("server", directDns)
            put("server_port", 53)
          }
        }
        put("final", "direct-dns")
        put("strategy", "ipv4_only")
      }
      putJsonArray("inbounds") {
        validTargets.forEachIndexed { index, (_, port) ->
          val inTag = "in_$index"
          if (rules.any { it.first == inTag }) {
            addJsonObject {
              put("type", inboundType)
              put("tag", inTag)
              put("listen", "127.0.0.1")
              put("listen_port", port)
            }
          }
        }
      }
      if (wireGuardEndpoints.isNotEmpty()) {
        putJsonArray("endpoints") {
          wireGuardEndpoints.forEach { add(it) }
        }
      }
      putJsonArray("outbounds") {
        proxyOutbounds.forEach { add(it) }
        addJsonObject {
          put("type", "direct")
          put("tag", "direct")
        }
      }
      putJsonObject("route") {
        put("default_domain_resolver", "direct-dns")
        put("final", "direct")
        putJsonArray("rules") {
          rules.forEach { (inTag, outTag) ->
            addJsonObject {
              putJsonArray("inbound") { add(inTag) }
              put("outbound", outTag)
            }
          }
        }
      }
    }

    return prettyJson.encodeToString(JsonObject.serializer(), config)
  }

  private fun buildProxyOutbound(server: VpnServer, tag: String): JsonObject? = when (server.protocol) {
    VpnProtocol.VLESS -> buildVlessOutbound(server, tag)
    VpnProtocol.VMESS -> buildVmessOutbound(server, tag)
    VpnProtocol.TROJAN -> buildTrojanOutbound(server, tag)
    VpnProtocol.SHADOWSOCKS -> buildShadowsocksOutbound(server, tag)
    VpnProtocol.HYSTERIA2 -> buildHysteria2Outbound(server, tag)
    VpnProtocol.WIREGUARD -> null
    VpnProtocol.OPENVPN -> null
  }

  fun extractOpenVpnProfile(server: VpnServer): String? =
    if (server.protocol == VpnProtocol.OPENVPN) server.rawConfig else null

  private fun buildVlessOutbound(server: VpnServer, tag: String): JsonObject {
    val p = server.params
    val transport = server.transport.trim().lowercase()
    val isTlsEnabled = server.security.equals("tls", true) ||
      server.security.equals("xtls", true) ||
      server.isReality
    val rawFlow = p["flow"].orEmpty().trim()
    val isTcpTransport = transport.isEmpty() || transport == "tcp" || transport == "raw"
    val sanitizedFlow = when {
      !isTlsEnabled || !isTcpTransport -> ""
      rawFlow.equals("xtls-rprx-vision", true) ||
        rawFlow.equals("xtls-rprx-vision-udp443", true) -> "xtls-rprx-vision"
      else -> ""
    }

    return buildJsonObject {
      put("type", "vless")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("uuid", p["uuid"].orEmpty().trim())
      if (server.isReality && isTcpTransport) {
        put("network", "tcp")
      }
      if (sanitizedFlow.isNotEmpty()) {
        put("flow", sanitizedFlow)
      }
      put("packet_encoding", "xudp")
      putTlsObject(server, defaultEnabled = isTlsEnabled)
      putTransportObject(server)
    }
  }

  private fun buildVmessOutbound(server: VpnServer, tag: String): JsonObject {
    val p = server.params
    val allowedCiphers = setOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero")
    val rawCipher = p["cipher"]?.trim()?.lowercase().orEmpty()
    val safeCipher = if (rawCipher in allowedCiphers) rawCipher else "auto"

    return buildJsonObject {
      put("type", "vmess")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("uuid", p["uuid"].orEmpty().trim())
      put("security", safeCipher)
      put("alter_id", p["alterId"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
      put("packet_encoding", "xudp")
      putTlsObject(server, defaultEnabled = server.security.equals("tls", true))
      putTransportObject(server)
    }
  }

  private fun buildTrojanOutbound(server: VpnServer, tag: String): JsonObject {
    val p = server.params
    return buildJsonObject {
      put("type", "trojan")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("password", p["password"].orEmpty())
      putTlsObject(server, defaultEnabled = true)
      putTransportObject(server)
    }
  }

  private fun buildShadowsocksOutbound(server: VpnServer, tag: String): JsonObject {
    val p = server.params
    val method = p["method"]?.trim()?.lowercase()?.ifBlank { "aes-256-gcm" } ?: "aes-256-gcm"
    return buildJsonObject {
      put("type", "shadowsocks")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("method", method)
      put("password", p["password"].orEmpty())
    }
  }

  private fun buildHysteria2Outbound(server: VpnServer, tag: String): JsonObject {
    val p = server.params
    val obfsType = p["obfs"].orEmpty().trim().lowercase()
    val obfsPassword = p["obfs-password"].orEmpty()
    val insecure = p["insecure"] == "1" || p["insecure"].equals("true", true) || p["allowinsecure"] == "1"
    val sni = p["sni"]?.ifBlank { p["peer"] }?.ifBlank { server.host }?.trim().orEmpty()

    return buildJsonObject {
      put("type", "hysteria2")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("password", p["password"].orEmpty())
      if (obfsType == "salamander" && obfsPassword.isNotBlank()) {
        putJsonObject("obfs") {
          put("type", "salamander")
          put("password", obfsPassword)
        }
      }
      putJsonObject("tls") {
        put("enabled", true)
        if (sni.isNotEmpty()) put("server_name", sni)
        if (insecure) put("insecure", true)
        val alpn = p["alpn"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (alpn.isNotEmpty()) {
          putJsonArray("alpn") { alpn.forEach { add(it) } }
        }
      }
    }
  }

  private fun buildWireGuardEndpoint(server: VpnServer, tag: String): JsonObject? {
    val p = server.params
    val privateKey = p["privatekey"].orEmpty().trim()
    val publicKey = p["publickey"].orEmpty().trim()
    if (privateKey.isEmpty() || publicKey.isEmpty()) return null

    val addresses = p["address"]
      ?.split(',')
      ?.map { it.trim() }
      ?.filter { it.isNotEmpty() }
      ?.takeIf { it.isNotEmpty() }
      ?: listOf("10.0.0.2/32")
    val reserved = p["reserved"]
      ?.split(',')
      ?.mapNotNull { it.trim().toIntOrNull() }
      .orEmpty()
    val mtu = p["mtu"]?.toIntOrNull()?.coerceIn(MIN_TUN_MTU, DEFAULT_TUN_MTU) ?: 1380

    return buildJsonObject {
      put("type", "wireguard")
      put("tag", tag)
      put("system", false)
      putJsonArray("address") { addresses.forEach { add(it) } }
      put("private_key", privateKey)
      put("mtu", mtu)
      putJsonArray("peers") {
        addJsonObject {
          put("address", server.host.trim())
          put("port", server.port)
          put("public_key", publicKey)
          p["presharedkey"]?.takeIf { it.isNotBlank() }?.let { put("pre_shared_key", it.trim()) }
          putJsonArray("allowed_ips") { add("0.0.0.0/0") }
          if (reserved.isNotEmpty()) {
            putJsonArray("reserved") { reserved.forEach { add(it) } }
          }
        }
      }
    }
  }

  private fun JsonObjectBuilder.putTlsObject(
    server: VpnServer,
    defaultEnabled: Boolean,
  ) {
    if (!defaultEnabled) return
    val p = server.params
    val isReality = server.isReality
    val rawSni = p["sni"]?.ifBlank { p["peer"] }?.ifBlank {
      if (!isReality) p["host"] else ""
    }?.ifBlank { server.host }.orEmpty()
    val sni = rawSni.trim()
    val fp = sanitizeFingerprint(p["fp"].orEmpty())
    val insecure = p["allowinsecure"] == "1" || p["insecure"] == "1" || p["insecure"].equals("true", true)

    putJsonObject("tls") {
      put("enabled", true)
      if (sni.isNotEmpty()) {
        put("server_name", sni)
      }
      if (!isReality && insecure) put("insecure", true)

      if (!isReality) {
        val alpn = p["alpn"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (alpn.isNotEmpty()) {
          putJsonArray("alpn") { alpn.forEach { add(it) } }
        }
      }

      if (isReality || p["fp"]?.isNotBlank() == true) {
        putJsonObject("utls") {
          put("enabled", true)
          put("fingerprint", fp)
        }
      }

      if (isReality) {
        val pbk = p["pbk"].orEmpty().trim()
        val rawSid = p["sid"].orEmpty().trim()
        val validSid = rawSid.isNotEmpty() &&
          rawSid.length <= 16 &&
          rawSid.length % 2 == 0 &&
          hexRegex.matches(rawSid)
        putJsonObject("reality") {
          put("enabled", true)
          put("public_key", pbk)
          if (validSid) {
            put("short_id", rawSid)
          }
        }
      }
    }
  }

  private fun JsonObjectBuilder.putTransportObject(server: VpnServer) {
    val p = server.params
    when (server.transport.trim().lowercase()) {
      "ws", "websocket" -> {
        val rawPath = p["path"].orEmpty().trim()
        val (cleanPath, maxEarlyData) = if (rawPath.isNotEmpty()) parseWsEarlyData(rawPath) else ("" to null)
        putJsonObject("transport") {
          put("type", "ws")
          if (cleanPath.isNotEmpty()) {
            put("path", cleanPath)
          }
          val wsHost = p["host"]?.ifBlank { p["sni"] }.orEmpty().trim()
          if (wsHost.isNotEmpty()) {
            putJsonObject("headers") {
              put("Host", wsHost)
            }
          }
          if (maxEarlyData != null && maxEarlyData > 0) {
            put("max_early_data", maxEarlyData)
            put("early_data_header_name", "Sec-WebSocket-Protocol")
          }
        }
      }
      "grpc" -> {
        val serviceName = p["servicename"]?.ifBlank { p["path"] }.orEmpty().trim()
        putJsonObject("transport") {
          put("type", "grpc")
          if (serviceName.isNotEmpty()) {
            put("service_name", serviceName)
          }
        }
      }
      "http", "h2" -> {
        putJsonObject("transport") {
          put("type", "http")
          val httpHost = p["host"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
          if (httpHost.isNotEmpty()) {
            putJsonArray("host") { httpHost.forEach { add(it) } }
          }
          val cleanPath = p["path"].orEmpty().trim()
          if (cleanPath.isNotEmpty()) {
            put("path", cleanPath)
          }
        }
      }
      "httpupgrade" -> {
        putJsonObject("transport") {
          put("type", "httpupgrade")
          val upgradeHost = p["host"]?.ifBlank { p["sni"] }.orEmpty().trim()
          if (upgradeHost.isNotEmpty()) {
            put("host", upgradeHost)
          }
          val cleanPath = p["path"].orEmpty().trim()
          if (cleanPath.isNotEmpty()) {
            put("path", cleanPath)
          }
        }
      }
    }
  }

  private fun parseWsEarlyData(rawPath: String): Pair<String, Int?> {
    val edMatch = Regex("""[?&]ed=(\d+)""").find(rawPath)
    val maxEarlyData = edMatch?.groupValues?.get(1)?.toIntOrNull()
    val cleaned = if (edMatch != null) {
      rawPath.substringBefore("?ed=").substringBefore("&ed=").trim()
    } else {
      rawPath
    }
    return cleaned to maxEarlyData
  }

  private fun sanitizeFingerprint(raw: String): String {
    val lower = raw.trim().lowercase()
    return when {
      lower in validUtlsFingerprints -> lower
      lower.startsWith("chrome") -> "chrome"
      lower.startsWith("firefox") -> "firefox"
      lower.startsWith("safari") -> "safari"
      lower.startsWith("edge") -> "edge"
      lower.startsWith("random") -> "randomized"
      else -> "chrome"
    }
  }

  fun sanitizeTunStack(raw: String): String = when (raw.trim().lowercase()) {
    "mixed", "system", "gvisor" -> raw.trim().lowercase()
    else -> DEFAULT_TUN_STACK
  }

  private fun sanitizeDnsHost(raw: String): String =
    raw.trim()
      .removePrefix("https://")
      .removePrefix("http://")
      .substringBefore("/")
      .substringBefore(":")
      .ifBlank { TunnelSettings.DEFAULT_DNS_SERVER }
}
