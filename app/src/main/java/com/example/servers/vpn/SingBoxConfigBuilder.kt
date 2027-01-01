package com.example.servers.vpn

import com.example.model.TunnelSettings
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.splittunnel.DefaultRuBypassPackages
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Converts a parsed [VpnServer] into a strict `sing-box` / `sing-box-lx` 1.14 JSON configuration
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
  private val lenientJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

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
  private val mlkemSafeRealityFingerprints = setOf(
    "chrome", "firefox", "safari", "random", "randomized",
  )
  private val xhttpAllowedModes = setOf("auto", "packet-up", "stream-up", "stream-one")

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

  private val supportedTransports = setOf(
    "", "tcp", "raw", "ws", "websocket", "grpc", "http", "h2", "httpupgrade", "xhttp", "splithttp",
  )
  private val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
  private val hexRegex = Regex("""^[0-9a-fA-F]+$""")

  fun supportsSingBox(protocol: VpnProtocol): Boolean = protocol != VpnProtocol.OPENVPN

  val supportsXhttp: Boolean
    get() = com.example.BuildConfig.IS_SING_BOX_LX

  /**
   * Pre-validates scraped server entries so broken/unsupported URIs are skipped before
   * starting `libbox`.
   */
  fun isConfigSupported(server: VpnServer): Boolean {
    if (!supportsSingBox(server.protocol)) return false
    if (server.isXhttp && !supportsXhttp) return false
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
          val sid = p["sid"].orEmpty().trim()
          if (pbk.isEmpty() || sni.isEmpty() || ipv4Regex.matches(sni)) return false
          if (!isValidRealityShortId(sid)) return false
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
          val sid = p["sid"].orEmpty().trim()
          if (pbk.isEmpty() || sni.isEmpty() || ipv4Regex.matches(sni)) return false
          if (!isValidRealityShortId(sid)) return false
        }
        true
      }
      VpnProtocol.SHADOWSOCKS -> {
        val method = p["method"]?.trim()?.lowercase().orEmpty()
        val plugin = p["plugin"].orEmpty().trim()
        !p["password"].isNullOrBlank() && method in supportedShadowsocksMethods && plugin.isEmpty()
      }
      VpnProtocol.HYSTERIA2 -> {
        if (p["password"].isNullOrBlank()) return false
        val obfsType = p["obfs"].orEmpty().trim().lowercase()
        if (obfsType.isNotEmpty() && obfsType != "none") {
          if (obfsType != "salamander" || p["obfs-password"].isNullOrBlank()) return false
        }
        true
      }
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
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ): String? {
    if (!isConfigSupported(server)) return null

    val cleanDnsHost = sanitizeDnsHost(dnsServer)
    val dohPath = extractDohPath(dnsServer)
    val safeMtu = tunMtu.coerceIn(MIN_TUN_MTU, MAX_TUN_MTU)
    val safeStack = sanitizeTunStack(tunStack)
    val directDnsServer = when {
      bypassRuTraffic -> DEFAULT_DIRECT_DNS_RU
      ipv4Regex.matches(cleanDnsHost) -> cleanDnsHost
      else -> DEFAULT_DIRECT_DNS_GLOBAL
    }
    val ruSuffixes = DefaultRuBypassPackages.ruDirectDomainSuffixes
    val applyRuBypassRules = bypassRuTraffic && ruSuffixes.isNotEmpty()

    val isWireGuard = server.protocol == VpnProtocol.WIREGUARD
    val proxyOutbound = buildProxyOutbound(
      server = server,
      tag = "proxy",
      keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
      realityRecordFragment = realityRecordFragment,
    )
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
              put("path", dohPath)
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
        if (applyRuBypassRules) {
          putJsonArray("rules") {
            addJsonObject {
              putJsonArray("domain_suffix") {
                ruSuffixes.forEach { add(it) }
              }
              put("server", "direct-dns")
            }
          }
        }
        put("final", "remote-dns")
        put("strategy", "prefer_ipv4")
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
          if (applyRuBypassRules) {
            addJsonObject {
              putJsonArray("domain_suffix") {
                ruSuffixes.forEach { add(it) }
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
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ): String? {
    if (!isConfigSupported(server)) return null

    val isWireGuard = server.protocol == VpnProtocol.WIREGUARD
    val proxyOutbound = buildProxyOutbound(
      server = server,
      tag = "proxy",
      keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
      realityRecordFragment = realityRecordFragment,
    )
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
        put("strategy", "prefer_ipv4")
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
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ): String? = buildBatchProbeConfigInternal(
    targets = targets,
    dnsServer = dnsServer,
    inboundType = "mixed",
    debugLogging = debugLogging,
    keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
    realityRecordFragment = realityRecordFragment,
  )

  /**
   * Builds a headless `sing-box` 1.14 config exposing one dedicated local `socks` inbound
   * (`127.0.0.1:<freePort>`) per candidate outbound, with `cache_file.enabled = false` and no `tun`.
   */
  fun buildBatchSocksProbeConfigJson(
    targets: List<Pair<VpnServer, Int>>,
    dnsServer: String = DEFAULT_DIRECT_DNS_GLOBAL,
    debugLogging: Boolean = false,
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ): String? = buildBatchProbeConfigInternal(
    targets = targets,
    dnsServer = dnsServer,
    inboundType = "socks",
    debugLogging = debugLogging,
    keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
    realityRecordFragment = realityRecordFragment,
  )

  private fun buildBatchProbeConfigInternal(
    targets: List<Pair<VpnServer, Int>>,
    dnsServer: String,
    inboundType: String,
    debugLogging: Boolean,
    keepLegacyRealityFingerprint: Boolean,
    realityRecordFragment: Boolean,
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
        val out = buildProxyOutbound(
          server = server,
          tag = outTag,
          keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
          realityRecordFragment = realityRecordFragment,
        )
        if (out != null) {
          proxyOutbounds += out
          rules += inTag to outTag
        }
      }
    }
    if (rules.isEmpty()) return null
    val ruleInTags = rules.mapTo(HashSet(rules.size)) { it.first }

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
        put("strategy", "prefer_ipv4")
      }
      putJsonArray("inbounds") {
        validTargets.forEachIndexed { index, (_, port) ->
          val inTag = "in_$index"
          if (inTag in ruleInTags) {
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

  private fun buildProxyOutbound(
    server: VpnServer,
    tag: String,
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ): JsonObject? = when (server.protocol) {
    VpnProtocol.VLESS -> buildVlessOutbound(server, tag, keepLegacyRealityFingerprint, realityRecordFragment)
    VpnProtocol.VMESS -> buildVmessOutbound(server, tag, keepLegacyRealityFingerprint, realityRecordFragment)
    VpnProtocol.TROJAN -> buildTrojanOutbound(server, tag, keepLegacyRealityFingerprint, realityRecordFragment)
    VpnProtocol.SHADOWSOCKS -> buildShadowsocksOutbound(server, tag)
    VpnProtocol.HYSTERIA2 -> buildHysteria2Outbound(server, tag)
    VpnProtocol.WIREGUARD -> null
    VpnProtocol.OPENVPN -> null
  }

  fun extractOpenVpnProfile(server: VpnServer): String? =
    if (server.protocol == VpnProtocol.OPENVPN) server.rawConfig else null

  private fun buildVlessOutbound(
    server: VpnServer,
    tag: String,
    keepLegacyRealityFingerprint: Boolean,
    realityRecordFragment: Boolean,
  ): JsonObject {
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
      putTlsObject(
        server = server,
        defaultEnabled = isTlsEnabled,
        keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
        realityRecordFragment = realityRecordFragment,
      )
      putTransportObject(server)
    }
  }

  private fun buildVmessOutbound(
    server: VpnServer,
    tag: String,
    keepLegacyRealityFingerprint: Boolean,
    realityRecordFragment: Boolean,
  ): JsonObject {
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
      // Note: verify p["alterId"] vs lowercase keys once URI parser source is checked
      put("alter_id", p["alterId"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
      put("packet_encoding", "xudp")
      putTlsObject(
        server = server,
        defaultEnabled = server.security.equals("tls", true) || server.isReality,
        keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
        realityRecordFragment = realityRecordFragment,
      )
      putTransportObject(server)
    }
  }

  private fun buildTrojanOutbound(
    server: VpnServer,
    tag: String,
    keepLegacyRealityFingerprint: Boolean,
    realityRecordFragment: Boolean,
  ): JsonObject {
    val p = server.params
    val isTlsEnabled = !server.security.equals("none", true)
    return buildJsonObject {
      put("type", "trojan")
      put("tag", tag)
      put("server", server.host.trim())
      put("server_port", server.port)
      put("password", p["password"].orEmpty())
      putTlsObject(
        server = server,
        defaultEnabled = isTlsEnabled,
        keepLegacyRealityFingerprint = keepLegacyRealityFingerprint,
        realityRecordFragment = realityRecordFragment,
      )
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
          putJsonArray("allowed_ips") {
            add("0.0.0.0/0")
            if (addresses.any { ':' in it }) {
              add("::/0")
            }
          }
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
    keepLegacyRealityFingerprint: Boolean = false,
    realityRecordFragment: Boolean = false,
  ) {
    if (!defaultEnabled) return
    val p = server.params
    val isReality = server.isReality
    val rawSni = p["sni"]?.ifBlank { p["peer"] }?.ifBlank {
      if (!isReality) p["host"] else ""
    }?.ifBlank { server.host }.orEmpty()
    val sni = rawSni.trim()
    val fp = if (isReality) {
      sanitizeRealityFingerprint(p["fp"].orEmpty(), keepLegacy = keepLegacyRealityFingerprint)
    } else {
      sanitizeFingerprint(p["fp"].orEmpty())
    }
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

      if (isReality && realityRecordFragment) {
        put("record_fragment", true)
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
        val validSid = rawSid.isNotEmpty() && isValidRealityShortId(rawSid)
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
      "xhttp", "splithttp" -> {
        if (!supportsXhttp) return
        val extraObj = parseExtraJsonObject(p["extra"])
        // downloadSettings / download_settings from Xray URIs are ignored by sing-box-lx
        val rawMode = (p["mode"] ?: extraObj.stringField("mode")).orEmpty().trim().lowercase()
        val mode = if (rawMode in xhttpAllowedModes) rawMode else "auto"
        val xhttpHost = (p["host"] ?: extraObj.stringField("host")).orEmpty().trim()
        val xhttpPath = (p["path"] ?: extraObj.stringField("path")).orEmpty().trim()

        putJsonObject("transport") {
          put("type", "xhttp")
          put("mode", mode)
          if (xhttpHost.isNotEmpty()) {
            put("host", xhttpHost)
          }
          if (xhttpPath.isNotEmpty()) {
            put("path", xhttpPath)
          }

          val headersObj = extraObj?.objectField("headers", "Headers")
          if (headersObj != null && headersObj.isNotEmpty()) {
            val cleanHeaders = headersObj.mapNotNull { (k, v) ->
              val key = k.trim()
              val value = (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()
              if (key.isNotEmpty() && !value.isNullOrEmpty()) key to value else null
            }
            if (cleanHeaders.isNotEmpty()) {
              putJsonObject("headers") {
                cleanHeaders.forEach { (k, v) -> put(k, v) }
              }
            }
          }

          val noGrpcHeader = extraObj?.boolField("no_grpc_header", "noGRPCHeader", "noGrpcHeader")
            ?: p["nogrpcheader"]?.trim()?.lowercase()?.let { it == "true" || it == "1" }
          if (noGrpcHeader != null) {
            put("no_grpc_header", noGrpcHeader)
          }

          sanitizeRangeString(extraObj?.anyField("x_padding_bytes", "xPaddingBytes"), requirePositive = false)
            ?.let { put("x_padding_bytes", it) }

          extraObj?.boolField("x_padding_obfs_mode", "xPaddingObfsMode")
            ?.let { put("x_padding_obfs_mode", it) }

          extraObj?.stringField("x_padding_placement", "xPaddingPlacement")
            ?.trim()?.takeIf { it.isNotEmpty() }?.let { put("x_padding_placement", it) }

          extraObj?.stringField("x_padding_key", "xPaddingKey")
            ?.trim()?.takeIf { it.isNotEmpty() }?.let { put("x_padding_key", it) }

          extraObj?.stringField("x_padding_header", "xPaddingHeader")
            ?.trim()?.takeIf { it.isNotEmpty() }?.let { put("x_padding_header", it) }

          extraObj?.stringField("x_padding_method", "xPaddingMethod")
            ?.trim()?.takeIf { it.isNotEmpty() }?.let { put("x_padding_method", it) }

          sanitizeRangeString(extraObj?.anyField("sc_max_each_post_bytes", "scMaxEachPostBytes"), requirePositive = true)
            ?.let { put("sc_max_each_post_bytes", it) }

          sanitizeRangeString(extraObj?.anyField("sc_min_posts_interval_ms", "scMinPostsIntervalMs"), requirePositive = false)
            ?.let { put("sc_min_posts_interval_ms", it) }

          sanitizeRangeString(extraObj?.anyField("sc_max_buffered_posts", "scMaxBufferedPosts"), requirePositive = true)
            ?.let { put("sc_max_buffered_posts", it) }

          val xmuxObj = extraObj?.objectField("xmux", "XMUX")
          if (xmuxObj != null && xmuxObj.isNotEmpty()) {
            val maxConcurrency = sanitizeRangeString(xmuxObj.anyField("max_concurrency", "maxConcurrency"), requirePositive = true)
            val maxConnections = sanitizeRangeString(xmuxObj.anyField("max_connections", "maxConnections"), requirePositive = true)
            val cMaxReuseTimes = sanitizeRangeString(xmuxObj.anyField("c_max_reuse_times", "cMaxReuseTimes"), requirePositive = true)
            val hMaxRequestTimes = sanitizeRangeString(xmuxObj.anyField("h_max_request_times", "hMaxRequestTimes"), requirePositive = true)
            val hMaxReusableSecs = sanitizeRangeString(xmuxObj.anyField("h_max_reusable_secs", "hMaxReusableSecs"), requirePositive = true)
            val hKeepAlivePeriod = xmuxObj.longField("h_keep_alive_period", "hKeepAlivePeriod")
            if (listOf(maxConcurrency, maxConnections, cMaxReuseTimes, hMaxRequestTimes, hMaxReusableSecs).any { it != null } ||
              hKeepAlivePeriod != null
            ) {
              putJsonObject("xmux") {
                maxConcurrency?.let { put("max_concurrency", it) }
                maxConnections?.let { put("max_connections", it) }
                cMaxReuseTimes?.let { put("c_max_reuse_times", it) }
                hMaxRequestTimes?.let { put("h_max_request_times", it) }
                hMaxReusableSecs?.let { put("h_max_reusable_secs", it) }
                hKeepAlivePeriod?.let { put("h_keep_alive_period", it) }
              }
            }
          }
        }
      }
    }
  }

  private fun parseExtraJsonObject(rawExtra: String?): JsonObject? {
    val trimmed = rawExtra?.trim().orEmpty()
    if (!trimmed.startsWith("{")) return null
    return runCatching { lenientJson.parseToJsonElement(trimmed).jsonObject }.getOrNull()
  }

  private fun JsonObject?.anyField(vararg keys: String): JsonElement? {
    if (this == null) return null
    for (k in keys) {
      this[k]?.let { return it }
    }
    return null
  }

  private fun JsonObject?.objectField(vararg keys: String): JsonObject? =
    anyField(*keys) as? JsonObject

  private fun JsonObject?.stringField(vararg keys: String): String? =
    (anyField(*keys) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

  private fun JsonObject?.boolField(vararg keys: String): Boolean? {
    val prim = anyField(*keys) as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return prim.booleanOrNull ?: when (prim.contentOrNull?.trim()?.lowercase()) {
      "true", "1" -> true
      "false", "0" -> false
      else -> null
    }
  }

  private fun JsonObject?.longField(vararg keys: String): Long? {
    val prim = anyField(*keys) as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
  }

  private fun sanitizeRangeString(elem: JsonElement?, requirePositive: Boolean): String? {
    if (elem == null) return null
    when (elem) {
      is JsonObject -> {
        val from = (elem["from"] as? kotlinx.serialization.json.JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
          ?: return null
        val to = (elem["to"] as? kotlinx.serialization.json.JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
          ?: return null
        val minVal = minOf(from, to)
        val maxVal = maxOf(from, to)
        if (requirePositive && (minVal <= 0L || maxVal <= 0L)) return null
        if (minVal < 0L || maxVal < 0L) return null
        return "$minVal-$maxVal"
      }
      is kotlinx.serialization.json.JsonPrimitive -> {
        val num = elem.longOrNull ?: elem.contentOrNull?.trim()?.toLongOrNull()
        if (num != null) {
          if (requirePositive && num <= 0L) return null
          if (num < 0L) return null
          return num.toString()
        }
        val text = elem.contentOrNull?.trim().orEmpty()
        if (!text.contains('-')) return null
        val parts = text.split('-')
        if (parts.size != 2) return null
        val a = parts[0].trim().toLongOrNull() ?: return null
        val b = parts[1].trim().toLongOrNull() ?: return null
        val minVal = minOf(a, b)
        val maxVal = maxOf(a, b)
        if (requirePositive && (minVal <= 0L || maxVal <= 0L)) return null
        if (minVal < 0L || maxVal < 0L) return null
        return "$minVal-$maxVal"
      }
      else -> return null
    }
  }

  private fun isValidRealityShortId(rawSid: String): Boolean =
    rawSid.isEmpty() || (rawSid.length <= 16 && rawSid.length % 2 == 0 && hexRegex.matches(rawSid))

  private fun parseWsEarlyData(rawPath: String): Pair<String, Int?> {
    val edRegex = Regex("""([?&])ed=(\d+)(?:&|$)""")
    val edMatch = edRegex.find(rawPath) ?: return rawPath to null
    val maxEarlyData = edMatch.groupValues[2].toIntOrNull()
    val queryIdx = rawPath.indexOf('?')
    if (queryIdx < 0) return rawPath to maxEarlyData
    val basePath = rawPath.substring(0, queryIdx)
    val query = rawPath.substring(queryIdx + 1)
    val remainingParams = query.split('&')
      .filter { it.isNotEmpty() && !it.startsWith("ed=") }
    val cleaned = if (remainingParams.isEmpty()) {
      basePath.trim()
    } else {
      "$basePath?${remainingParams.joinToString("&")}".trim()
    }
    return cleaned to maxEarlyData
  }

  internal fun sanitizeRealityFingerprint(raw: String, keepLegacy: Boolean = false): String {
    val normalized = sanitizeFingerprint(raw)
    if (keepLegacy) return normalized
    return if (normalized in mlkemSafeRealityFingerprints) normalized else "chrome"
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

  private fun sanitizeDnsHost(raw: String): String {
    val authority = raw.trim()
      .removePrefix("https://")
      .removePrefix("http://")
      .substringBefore("/")
      .substringBefore("?")
      .trim()
    if (authority.isEmpty()) return TunnelSettings.DEFAULT_DNS_SERVER
    val host = when {
      authority.startsWith("[") -> authority.substringAfter("[").substringBefore("]")
      authority.count { it == ':' } == 1 -> authority.substringBefore(":")
      else -> authority
    }.trim()
    return host.ifBlank { TunnelSettings.DEFAULT_DNS_SERVER }
  }

  private fun extractDohPath(raw: String): String {
    val trimmed = raw.trim()
      .removePrefix("https://")
      .removePrefix("http://")
    val slashIdx = trimmed.indexOf('/')
    if (slashIdx < 0) return DEFAULT_DOH_PATH
    val pathPart = trimmed.substring(slashIdx).substringBefore('#').trim()
    return if (pathPart.startsWith("/") && pathPart.length > 1) pathPart else DEFAULT_DOH_PATH
  }
}
