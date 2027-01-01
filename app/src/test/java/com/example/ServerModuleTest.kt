package com.example

import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.model.VpnConnectionState
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.CachedFeedEntry
import com.example.servers.data.ConfigParser
import com.example.servers.data.FastNodeProber
import com.example.servers.data.FeedFetchOutcome
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.InMemoryCooldownPersistence
import com.example.servers.data.NodeCooldownTracker
import com.example.servers.data.ServerHealthChecker
import com.example.servers.data.ServerRepository
import com.example.servers.data.SpeedTestManager
import com.example.servers.data.SubscriptionPrefs
import com.example.servers.model.FeedCategory
import com.example.servers.model.HealthCheckProgress
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.ui.ServerListViewModel
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder
import com.example.widget.WidgetStateStore
import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerModuleTest {

  private fun b64(text: String): String =
    Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

  @Test
  fun parseSubscription_parsesAllModernProtocolsAndDeduplicatesHostPort() {
    val vmessJson = """
      {"v":"2","ps":"🇩🇪 Frankfurt VMess","add":"de.example.net","port":"443","id":"11111111-1111-1111-1111-111111111111","aid":"0","net":"ws","type":"none","host":"cdn.example.net","path":"/ws","tls":"tls","sni":"de.example.net"}
    """.trimIndent()
    val ssUserInfo = b64("aes-256-gcm:secretpass")
    val ssLegacy = b64("chacha20-ietf-poly1305:mypass@jp.example.net:8388")

    val rawLines = listOf(
      "vless://22222222-2222-2222-2222-222222222222@nl.example.net:443?encryption=none&security=reality&sni=www.microsoft.com&fp=chrome&pbk=pubKey123&sid=abcd&type=tcp&flow=xtls-rprx-vision#%F0%9F%87%B3%F0%9F%87%B1%20Amsterdam%20Reality",
      // Same host:port with DIFFERENT protocol/key -> preserved under uniqueConnectionKey
      "trojan://dupPass@nl.example.net:443?security=tls&sni=nl.example.net#DifferentKey",
      // Exact duplicate protocol+host+port+keyId -> deduplicated
      "trojan://dupPass@nl.example.net:443?security=tls&sni=nl.example.net#ExactDup",
      "vmess://${b64(vmessJson)}",
      "trojan://trojanPass@fi.example.net:443?security=tls&sni=fi.example.net&type=grpc&serviceName=grpcSvc#Finland%20Trojan",
      "ss://$ssUserInfo@sg.example.net:8388#Singapore%20SS",
      "ss://$ssLegacy#Tokyo%20SS",
      "hy2://hyPass@se.example.net:8443?sni=se.example.net&obfs=salamander&obfs-password=obfsPass#Sweden%20Hy2",
      "wireguard://privKeyBase64@ch.example.net:51820?publickey=peerPubKey&address=10.0.0.2/32&mtu=1420#Switzerland%20WG",
    ).joinToString("\n")

    val parsed = ConfigParser.parseSubscription(rawLines, sourceLabel = "TestFeed")
    assertEquals(8, parsed.size)

    val vless = parsed.first { it.protocol == VpnProtocol.VLESS }
    assertEquals("nl.example.net", vless.host)
    assertEquals(443, vless.port)
    assertTrue(vless.isReality)
    assertEquals("NL", vless.countryCode)

    val vmess = parsed.first { it.protocol == VpnProtocol.VMESS }
    assertEquals("de.example.net", vmess.host)
    assertEquals("ws", vmess.transport)
    assertEquals("DE", vmess.countryCode)

    val trojanServers = parsed.filter { it.protocol == VpnProtocol.TROJAN }
    assertEquals(2, trojanServers.size)
    assertTrue(trojanServers.any { it.host == "nl.example.net" && it.port == 443 })
    val fiTrojan = trojanServers.first { it.host == "fi.example.net" }
    assertEquals("grpc", fiTrojan.transport)

    val ssServers = parsed.filter { it.protocol == VpnProtocol.SHADOWSOCKS }
    assertEquals(2, ssServers.size)
    assertTrue(ssServers.any { it.host == "sg.example.net" && it.port == 8388 })
    assertTrue(ssServers.any { it.host == "jp.example.net" && it.port == 8388 })

    val hy2 = parsed.first { it.protocol == VpnProtocol.HYSTERIA2 }
    assertEquals("se.example.net", hy2.host)
    assertEquals(8443, hy2.port)

    val wg = parsed.first { it.protocol == VpnProtocol.WIREGUARD }
    assertEquals("ch.example.net", wg.host)
    assertEquals("privKeyBase64", wg.params["privatekey"])
    assertEquals("peerPubKey", wg.params["publickey"])
  }

  @Test
  fun parseSubscription_decodesBase64SubscriptionPayload() {
    val plain = listOf(
      "vless://33333333-3333-3333-3333-333333333333@us.example.net:443?security=tls&sni=us.example.net#US%20Node",
      "trojan://pass@uk.example.net:443?security=tls#UK%20Node",
    ).joinToString("\n")

    val encoded = b64(plain)
    val parsed = ConfigParser.parseSubscription(encoded, sourceLabel = "Base64Feed")

    assertEquals(2, parsed.size)
    assertEquals(VpnProtocol.VLESS, parsed[0].protocol)
    assertEquals(VpnProtocol.TROJAN, parsed[1].protocol)
  }

  @Test
  fun parseVpnGateCsv_extractsOpenVpnProfile() {
    val ovpn = """
      client
      dev tun
      proto tcp
      remote 203.0.113.10 443
      <ca>
      -----BEGIN CERTIFICATE-----
      MIIB
      -----END CERTIFICATE-----
      </ca>
    """.trimIndent()
    val csv = """
      *vpn_servers
      #HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
      public-vpn-101,203.0.113.10,100000,15,50000000,Japan,JP,10,1000,50,10000,2weeks,VPNGate,,${b64(ovpn)}
    """.trimIndent()

    val parsed = ConfigParser.parseVpnGateCsv(csv)
    assertEquals(1, parsed.size)
    val server = parsed.first()
    assertEquals(VpnProtocol.OPENVPN, server.protocol)
    assertEquals("203.0.113.10", server.host)
    assertEquals(443, server.port)
    assertEquals("TCP", server.transport)
    assertEquals("JP", server.countryCode)
    assertNotNull(SingBoxConfigBuilder.extractOpenVpnProfile(server))
    assertNull(SingBoxConfigBuilder.buildConfigJson(server))
  }

  @Test
  fun healthChecker_filtersUnreachableAndSortsAliveByPingAscending() = runTest {
    val raw = listOf(
      "trojan://p@slow.example.net:443#Slow",
      "trojan://p@dead.example.net:443#Dead",
      "trojan://p@fast.example.net:443#Fast",
      "trojan://p@mid.example.net:443#Mid",
    ).joinToString("\n")
    val servers = ConfigParser.parseSubscription(raw)

    val checker = ServerHealthChecker(
      maxConcurrency = 4,
      timeoutMs = 2000,
      probe = { host, _, _ ->
        when (host) {
          "slow.example.net" -> 310L
          "dead.example.net" -> null
          "fast.example.net" -> 42L
          "mid.example.net" -> 125L
          else -> null
        }
      },
    )

    val progressEvents = mutableListOf<HealthCheckProgress>()
    val alive = checker.checkServers(servers) { progress, _ ->
      progressEvents.add(progress)
    }

    assertEquals(listOf("fast.example.net", "mid.example.net", "slow.example.net"), alive.map { it.host })
    assertEquals(listOf(42L, 125L, 310L), alive.map { it.pingMs })
    val lastProgress = progressEvents.last()
    assertEquals(4, lastProgress.checked)
    assertEquals(4, lastProgress.total)
    assertEquals(3, lastProgress.alive)
    assertEquals(false, lastProgress.isRunning)
  }

  @Test
  fun singBoxConfigBuilder_generatesValidJsonForAllSupportedProtocols() {
    val vmessJson = """
      {"v":"2","ps":"VMess","add":"vm.example.net","port":"443","id":"11111111-1111-1111-1111-111111111111","net":"ws","host":"vm.example.net","path":"/v","tls":"tls"}
    """.trimIndent()
    val raw = listOf(
      "vless://22222222-2222-2222-2222-222222222222@vl.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&sid=1234&flow=xtls-rprx-vision#VLESS",
      "vmess://${b64(vmessJson)}",
      "trojan://trPass@tr.example.net:443?security=tls&sni=tr.example.net#Trojan",
      "ss://${b64("aes-128-gcm:ssPass")}@ss.example.net:8388#SS",
      "hy2://hyPass@hy.example.net:8443?sni=hy.example.net&obfs=salamander&obfs-password=op#Hy2",
      "wireguard://privKey@wg.example.net:51820?publickey=peerPub&address=10.8.0.2/32#WG",
    ).joinToString("\n")

    val servers = ConfigParser.parseSubscription(raw)
    assertEquals(6, servers.size)

    val expectedTypes = mapOf(
      VpnProtocol.VLESS to "vless",
      VpnProtocol.VMESS to "vmess",
      VpnProtocol.TROJAN to "trojan",
      VpnProtocol.SHADOWSOCKS to "shadowsocks",
      VpnProtocol.HYSTERIA2 to "hysteria2",
      VpnProtocol.WIREGUARD to "wireguard",
    )

    for (server in servers) {
      val configText = SingBoxConfigBuilder.buildConfigJson(server)
      assertNotNull("Expected sing-box config for ${server.protocol}", configText)
      val root = Json.parseToJsonElement(configText!!).jsonObject
      val experimental = root["experimental"]?.jsonObject
      assertEquals("false", experimental?.get("cache_file")?.jsonObject?.get("enabled")?.jsonPrimitive?.content)
      val dnsObj = root["dns"]!!.jsonObject
      assertEquals("prefer_ipv4", dnsObj["strategy"]?.jsonPrimitive?.content)
      val dnsServers = dnsObj["servers"]!!.jsonArray
      assertEquals("https", dnsServers[0].jsonObject["type"]?.jsonPrimitive?.content)
      assertEquals("443", dnsServers[0].jsonObject["server_port"]?.jsonPrimitive?.content)
      assertEquals("/dns-query", dnsServers[0].jsonObject["path"]?.jsonPrimitive?.content)
      assertEquals("proxy", dnsServers[0].jsonObject["detour"]?.jsonPrimitive?.content)
      assertEquals("udp", dnsServers[1].jsonObject["type"]?.jsonPrimitive?.content)
      assertEquals("77.88.8.8", dnsServers[1].jsonObject["server"]?.jsonPrimitive?.content)

      val tcpDnsConfig = SingBoxConfigBuilder.buildConfigJson(server, useTcpRemoteDnsFallback = true)!!
      val tcpDnsObj = Json.parseToJsonElement(tcpDnsConfig).jsonObject["dns"]!!.jsonObject
      assertEquals("prefer_ipv4", tcpDnsObj["strategy"]?.jsonPrimitive?.content)
      val tcpRemoteDns = tcpDnsObj["servers"]!!.jsonArray[0].jsonObject
      assertEquals("remote-dns", tcpRemoteDns["tag"]?.jsonPrimitive?.content)
      assertEquals("tcp", tcpRemoteDns["type"]?.jsonPrimitive?.content)
      assertEquals("53", tcpRemoteDns["server_port"]?.jsonPrimitive?.content)
      assertEquals("proxy", tcpRemoteDns["detour"]?.jsonPrimitive?.content)
      val tunInbound = root["inbounds"]!!.jsonArray[0].jsonObject
      assertEquals("tun0", tunInbound["interface_name"]?.jsonPrimitive?.content)
      val tunAddresses = tunInbound["address"]!!.jsonArray.map { it.jsonPrimitive.content }
      assertEquals(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"), tunAddresses)
      assertEquals("1400", tunInbound["mtu"]?.jsonPrimitive?.content)
      assertEquals("mixed", tunInbound["stack"]?.jsonPrimitive?.content)
      assertNull(tunInbound["dns_mode"])
      val routeObj = root["route"]!!.jsonObject
      assertEquals("direct-dns", routeObj["default_domain_resolver"]?.jsonPrimitive?.content)
      val routeRules = routeObj["rules"]!!.jsonArray
      assertEquals("sniff", routeRules[0].jsonObject["action"]?.jsonPrimitive?.content)
      assertEquals("hijack-dns", routeRules[1].jsonObject["action"]?.jsonPrimitive?.content)
      assertEquals(5_000L, SpeedTestManager.PROBE_TIMEOUT_MS)
      assertEquals("https://api.ipify.org", SpeedTestManager.API_IPIFY_URL)

      if (server.protocol == VpnProtocol.WIREGUARD) {
        val wgEndpoint = root["endpoints"]!!.jsonArray.first().jsonObject
        assertEquals("wireguard", wgEndpoint["type"]?.jsonPrimitive?.content)
        assertEquals("proxy", wgEndpoint["tag"]?.jsonPrimitive?.content)
        assertEquals("privKey", wgEndpoint["private_key"]?.jsonPrimitive?.content)
        val peer = wgEndpoint["peers"]!!.jsonArray.first().jsonObject
        assertEquals(server.host, peer["address"]?.jsonPrimitive?.content)
      } else {
        val proxyOutbound = root["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals(expectedTypes[server.protocol], proxyOutbound["type"]?.jsonPrimitive?.content)
        assertEquals("proxy", proxyOutbound["tag"]?.jsonPrimitive?.content)
        assertEquals(server.host, proxyOutbound["server"]?.jsonPrimitive?.content)
        if (server.protocol == VpnProtocol.VLESS) {
          val reality = proxyOutbound["tls"]?.jsonObject?.get("reality")?.jsonObject
          assertEquals("true", reality?.get("enabled")?.jsonPrimitive?.content)
        }
      }
    }
  }

  @Test
  fun speedTestManager_calculateMbps_computesThroughputCorrectly() {
    assertEquals(40.0, SpeedTestManager.calculateMbps(5_000_000L, 1_000L), 0.0001)
    assertEquals(20.0, SpeedTestManager.calculateMbps(10_000_000L, 4_000L), 0.0001)
    assertEquals(0.0, SpeedTestManager.calculateMbps(0L, 1_000L), 0.0001)
    assertEquals(0.0, SpeedTestManager.calculateMbps(5_000_000L, 0L), 0.0001)
    assertEquals(0.0, SpeedTestManager.calculateMbps(-10L, 1_000L), 0.0001)
  }

  @Test
  fun serverListUiState_visibleServers_sortsSpeedTestedDescendingThenByPing() {
    val raw = listOf(
      "trojan://p@pingfast.example.net:443#PingFast",
      "trojan://p@slowmbps.example.net:443#SlowMbps",
      "trojan://p@fastmbps.example.net:443#FastMbps",
      "trojan://p@pingslow.example.net:443#PingSlow",
    ).joinToString("\n")
    val parsed = ConfigParser.parseSubscription(raw)
    val servers = listOf(
      parsed[0].copy(isAvailable = true, pingMs = 25L, downloadMbps = null),
      parsed[1].copy(isAvailable = true, pingMs = 50L, downloadMbps = 12.4),
      parsed[2].copy(isAvailable = true, pingMs = 95L, downloadMbps = 68.7),
      parsed[3].copy(isAvailable = true, pingMs = 80L, downloadMbps = null),
    )

    val visible = ServerListUiState(allCheckedServers = servers).visibleServers
    assertEquals(
      listOf("fastmbps.example.net", "slowmbps.example.net", "pingfast.example.net", "pingslow.example.net"),
      visible.map { it.host },
    )
  }

  @Test
  fun singBoxConfigBuilder_bypassRuTraffic_addsOrOmitsRuDirectRules() {
    val server = ConfigParser.parseSubscription(
      "trojan://trPass@tr.example.net:443?security=tls&sni=tr.example.net#Trojan",
    ).first()

    val withRuBypass = Json.parseToJsonElement(
      SingBoxConfigBuilder.buildConfigJson(server, bypassRuTraffic = true)!!,
    ).jsonObject
    val dnsRulesEnabled = withRuBypass["dns"]!!.jsonObject["rules"]?.jsonArray
    assertNotNull(dnsRulesEnabled)
    val dnsRuSuffixes = dnsRulesEnabled!!.first().jsonObject["domain_suffix"]!!.jsonArray
      .map { it.jsonPrimitive.content }
    assertTrue(dnsRuSuffixes.contains(".ru"))
    assertTrue(dnsRuSuffixes.contains(".su"))
    assertTrue(dnsRuSuffixes.contains(".xn--p1ai"))
    assertEquals("direct-dns", dnsRulesEnabled.first().jsonObject["server"]?.jsonPrimitive?.content)

    val routeRulesEnabled = withRuBypass["route"]!!.jsonObject["rules"]!!.jsonArray
    val ruRouteRule = routeRulesEnabled.firstOrNull { rule ->
      rule.jsonObject["outbound"]?.jsonPrimitive?.content == "direct" &&
        rule.jsonObject["domain_suffix"] != null
    }
    assertNotNull(ruRouteRule)
    val routeRuSuffixes = ruRouteRule!!.jsonObject["domain_suffix"]!!.jsonArray
      .map { it.jsonPrimitive.content }
    assertTrue(routeRuSuffixes.contains(".ru"))
    assertTrue(routeRuSuffixes.contains(".su"))
    assertTrue(routeRuSuffixes.contains(".xn--p1ai"))

    val withoutRuBypass = Json.parseToJsonElement(
      SingBoxConfigBuilder.buildConfigJson(server, bypassRuTraffic = false)!!,
    ).jsonObject
    assertNull(withoutRuBypass["dns"]!!.jsonObject["rules"])
    val routeRulesDisabled = withoutRuBypass["route"]!!.jsonObject["rules"]!!.jsonArray
    assertTrue(routeRulesDisabled.none { it.jsonObject["domain_suffix"] != null })
  }

  @Test
  fun singBoxConfigBuilder_buildSpeedTestConfigJson_usesOnlyMixedInboundAndSupportsWireGuard() {
    val servers = ConfigParser.parseSubscription(
      listOf(
        "trojan://trPass@tr.example.net:443?security=tls&sni=tr.example.net#Trojan",
        "wireguard://privKey@wg.example.net:51820?publickey=peerPub&address=10.8.0.2/32#WG",
      ).joinToString("\n"),
    )

    for (server in servers) {
      val configText = SingBoxConfigBuilder.buildSpeedTestConfigJson(server, localProxyPort = 18085)
      assertNotNull(configText)
      val root = Json.parseToJsonElement(configText!!).jsonObject
      val inbounds = root["inbounds"]!!.jsonArray
      assertEquals(1, inbounds.size)
      val inbound = inbounds.first().jsonObject
      assertEquals("mixed", inbound["type"]?.jsonPrimitive?.content)
      assertEquals("18085", inbound["listen_port"]?.jsonPrimitive?.content)
      assertTrue(inbounds.none { it.jsonObject["type"]?.jsonPrimitive?.content == "tun" })

      if (server.protocol == VpnProtocol.WIREGUARD) {
        val endpoints = root["endpoints"]!!.jsonArray
        assertEquals("wireguard", endpoints.first().jsonObject["type"]?.jsonPrimitive?.content)
      } else {
        val outbounds = root["outbounds"]!!.jsonArray
        assertEquals("trojan", outbounds.first().jsonObject["type"]?.jsonPrimitive?.content)
      }
    }
  }

  @Test
  fun singBoxConfigBuilder_sanitizesRealityUtlsFlowAndWsEarlyData() {
    val raw = listOf(
      "vless://22222222-2222-2222-2222-222222222222@nl.example.net:443?security=reality&sni=www.microsoft.com&pbk=validPubKey&sid=INVALID_SID&fp=chrome_120&flow=xtls-rprx-vision-udp443#NL",
      "vless://22222222-2222-2222-2222-222222222222@de.example.net:443?security=tls&sni=de.example.net&type=ws&path=%2Fws%3Fed%3D2048&host=cdn.example.net&flow=xtls-rprx-vision#DE",
    ).joinToString("\n")
    val parsed = ConfigParser.parseSubscription(raw)

    val realityJson = Json.parseToJsonElement(SingBoxConfigBuilder.buildSpeedTestConfigJson(parsed[0], 18090)!!).jsonObject
    val realityOut = realityJson["outbounds"]!!.jsonArray.first().jsonObject
    assertEquals("tcp", realityOut["network"]?.jsonPrimitive?.content)
    assertEquals("xtls-rprx-vision", realityOut["flow"]?.jsonPrimitive?.content)
    val realityTls = realityOut["tls"]!!.jsonObject
    assertEquals("chrome", realityTls["utls"]!!.jsonObject["fingerprint"]?.jsonPrimitive?.content)
    assertNull(realityTls["reality"]!!.jsonObject["short_id"])
    assertNull(realityJson["route"]!!.jsonObject["auto_detect_interface"])
    assertNull(realityJson["route"]!!.jsonObject["rules"])

    val wsJson = Json.parseToJsonElement(SingBoxConfigBuilder.buildSpeedTestConfigJson(parsed[1], 18091)!!).jsonObject
    val wsOut = wsJson["outbounds"]!!.jsonArray.first().jsonObject
    assertNull(wsOut["network"])
    assertNull(wsOut["flow"])
    val wsTransport = wsOut["transport"]!!.jsonObject
    assertEquals("/ws", wsTransport["path"]?.jsonPrimitive?.content)
    assertEquals("2048", wsTransport["max_early_data"]?.jsonPrimitive?.content)
    assertEquals("Sec-WebSocket-Protocol", wsTransport["early_data_header_name"]?.jsonPrimitive?.content)
  }

  @Test
  fun configParser_andConfigBuilder_rejectBrokenRealityAndLegacySs() {
    val raw = listOf(
      "vless://22222222-2222-2222-2222-222222222222@1.2.3.4:443?security=reality&sni=www.microsoft.com&pbk=#MissingPbk",
      "vless://22222222-2222-2222-2222-222222222222@1.2.3.4:443?security=reality&sni=1.2.3.4&pbk=someKey#IpSniReality",
      "ss://${b64("rc4-md5:pass")}@ss.example.net:8388#LegacySS",
      "trojan://pass@ok.example.net:443?security=tls&sni=ok.example.net#ValidTrojan",
    ).joinToString("\n")
    val parsed = ConfigParser.parseSubscription(raw)
    // Missing pbk is dropped immediately during parseVless
    assertEquals(3, parsed.size)
    assertTrue(parsed.none { it.name == "MissingPbk" })
    assertEquals(false, SingBoxConfigBuilder.isConfigSupported(parsed[0]))
    assertEquals(false, SingBoxConfigBuilder.isConfigSupported(parsed[1]))
    assertEquals(true, SingBoxConfigBuilder.isConfigSupported(parsed[2]))
  }

  @Test
  fun singBoxConfigBuilder_buildBatchProbeConfigJson_routesEachInboundToMatchingOutbound() {
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@nl.example.net:443?security=tls&sni=nl.example.net#NL",
        "wireguard://privKey@ch.example.net:51820?publickey=peerPub&address=10.8.0.2/32#CH",
      ).joinToString("\n"),
    )
    val batchText = SingBoxConfigBuilder.buildBatchProbeConfigJson(
      listOf(parsed[0] to 18100, parsed[1] to 18101),
    )
    assertNotNull(batchText)
    val root = Json.parseToJsonElement(batchText!!).jsonObject
    val inbounds = root["inbounds"]!!.jsonArray
    assertEquals(2, inbounds.size)
    assertTrue(inbounds.none { it.jsonObject["type"]?.jsonPrimitive?.content == "tun" })
    val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray
    assertEquals(2, rules.size)
    assertEquals("in_0", rules[0].jsonObject["inbound"]!!.jsonArray.first().jsonPrimitive.content)
    assertEquals("srv_0", rules[0].jsonObject["outbound"]?.jsonPrimitive?.content)
    assertEquals("in_1", rules[1].jsonObject["inbound"]!!.jsonArray.first().jsonPrimitive.content)
    assertEquals("srv_1", rules[1].jsonObject["outbound"]?.jsonPrimitive?.content)
  }

  @Test
  fun configParser_dropsRuChineseAndNonRealityCloudflareNodes() {
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@msk.example.ru:443?security=tls&sni=msk.example.ru#%F0%9F%87%B7%F0%9F%87%BA%20Moscow%20Relay",
        "trojan://p2@hk.example.net:443?security=tls&sni=hk.example.net#%E9%A6%99%E6%B8%AF%E8%8A%82%E7%82%B9",
        "trojan://p3@104.21.10.5:443?security=tls&sni=cdn.example.net#CF%20Trojan",
        "vless://22222222-2222-2222-2222-222222222222@104.21.10.6:443?security=reality&sni=www.microsoft.com&pbk=pubKey&sid=abcd#DE%20Reality",
        "trojan://p4@de.example.net:443?security=tls&sni=de.example.net#%F0%9F%87%A9%F0%9F%87%AA%20Frankfurt",
      ).joinToString("\n"),
    )
    assertEquals(2, parsed.size)
    assertTrue(parsed.none { it.host == "msk.example.ru" })
    assertTrue(parsed.none { it.host == "hk.example.net" })
    assertTrue(parsed.none { it.host == "104.21.10.5" })
    assertTrue(parsed.any { it.host == "104.21.10.6" && it.isReality })
    assertTrue(parsed.any { it.host == "de.example.net" })
  }

  @Test
  fun serverListUiState_regionGroups_sortsByRussianNameAndPromotesVerifiedCountries() {
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@de1.example.net:443?security=tls&sni=de1.example.net#%F0%9F%87%A9%F0%9F%87%AA%20Frankfurt%201",
        "trojan://p2@de2.example.net:443?security=tls&sni=de2.example.net#%F0%9F%87%A9%F0%9F%87%AA%20Frankfurt%202",
        "trojan://p3@nl1.example.net:443?security=tls&sni=nl1.example.net#%F0%9F%87%B3%F0%9F%87%B1%20Amsterdam%201",
      ).joinToString("\n"),
    )
    val servers = listOf(
      parsed[0].copy(isAvailable = true, pingMs = 40L, verifyState = ServerVerifyState.TIMEOUT),
      parsed[1].copy(isAvailable = true, pingMs = 110L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 95L),
      parsed[2].copy(isAvailable = true, pingMs = 55L, verifyState = ServerVerifyState.UNCHECKED),
    )

    val state = ServerListUiState(allCheckedServers = servers)
    val groups = state.regionGroups
    assertEquals(2, groups.size)
    assertEquals("DE", groups[0].countryCode)
    assertEquals("Германия", groups[0].countryNameRu)
    assertTrue(groups[0].hasVerified)
    assertEquals("de2.example.net", groups[0].bestServer.host)
    assertEquals("NL", groups[1].countryCode)
    assertEquals("Нидерланды", groups[1].countryNameRu)

    // Russian name search filter works
    val filtered = state.copy(searchQuery = "герман").regionGroups
    assertEquals(listOf("DE"), filtered.map { it.countryCode })
  }

  @Test
  fun healthChecker_fastTcpPrefilter_streamsAllAliveAndKeepsUdpHysteria2() = runTest {
    val servers = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@dead.example.net:443?security=tls&sni=dead.example.net#Dead",
        "vless://22222222-2222-2222-2222-222222222222@reality.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&sid=abcd#Reality",
        "trojan://p3@tcp-only.example.net:443?security=tls&sni=tcp-only.example.net#TcpOnly",
        "hy2://pass@hy.example.net:8443?sni=hy.example.net#Hy2Udp",
      ).joinToString("\n"),
    )
    val observedTimeouts = mutableListOf<Int>()
    val liveEmissions = mutableListOf<List<String>>()
    val checker = ServerHealthChecker(
      tcpPrefilterProbe = { host, _, timeoutMs ->
        observedTimeouts += timeoutMs
        when (host) {
          "dead.example.net" -> null
          "reality.example.net" -> 45L
          "tcp-only.example.net" -> 80L
          else -> null
        }
      },
    )

    val result = checker.checkServers(servers) { progress, snapshot ->
      if (progress.isRunning && snapshot.isNotEmpty()) {
        liveEmissions += snapshot.map { it.host }
      }
    }

    assertTrue(observedTimeouts.all { it == ServerHealthChecker.DEFAULT_TCP_TIMEOUT_MS })
    assertEquals(1200, ServerHealthChecker.DEFAULT_TCP_TIMEOUT_MS)
    assertEquals(
      listOf("reality.example.net", "tcp-only.example.net", "hy.example.net"),
      result.map { it.host },
    )
    assertTrue(result.all { it.isAvailable == true && it.verifyState == ServerVerifyState.UNCHECKED })
    assertTrue("Expected TCP-alive servers to stream immediately", liveEmissions.isNotEmpty())
  }

  @Test
  fun serverListUiState_promotesVerifiedServersAndKeepsTimeoutVisible() {
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@timeout.example.net:443?security=tls&sni=timeout.example.net#TimeoutNode",
        "trojan://p2@unchecked.example.net:443?security=tls&sni=unchecked.example.net#UncheckedNode",
        "trojan://p3@verified.example.net:443?security=tls&sni=verified.example.net#VerifiedNode",
        "trojan://p4@verified-fast.example.net:443?security=tls&sni=verified-fast.example.net#VerifiedFast",
      ).joinToString("\n"),
    )
    val servers = listOf(
      parsed[0].copy(isAvailable = true, pingMs = 20L, verifyState = ServerVerifyState.TIMEOUT),
      parsed[1].copy(isAvailable = true, pingMs = 30L, verifyState = ServerVerifyState.UNCHECKED),
      parsed[2].copy(isAvailable = true, pingMs = 95L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 220L),
      parsed[3].copy(isAvailable = true, pingMs = 110L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 140L),
    )

    val state = ServerListUiState(allCheckedServers = servers)
    assertEquals(
      listOf("verified-fast.example.net", "verified.example.net", "unchecked.example.net", "timeout.example.net"),
      state.visibleServers.map { it.host },
    )
    assertEquals("verified-fast.example.net", state.bestForeignServer?.host)
    assertEquals(false, state.openVpnEnabled)
    assertEquals(false, SubscriptionPrefs().openVpnEnabled)
  }

  @Test
  fun serverRepository_includesFreshHourlyVpnKeysFeedsAndGitHubDiscovery() {
    assertEquals(15L, ServerRepository.TIMEOUT_SECONDS)
    assertEquals(1200, ServerRepository.MAX_CHECK_CANDIDATES)
    assertEquals(1200, ServerHealthChecker.MAX_TCP_CANDIDATES)
    val allUrls = ServerRepository.defaultFeeds.flatMap { it.urls }
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/verified_configs.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/verified_configs.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/all_configs.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/aviamastersgh/vpn-free-russia/main/ru_configs.txt"))
    assertTrue(allUrls.contains("https://raw.githack.com/aviamastersgh/vpn-free-russia/main/ru_configs.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/speed_tested.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/ping_tested.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/luxxuria/harvester@main/non_ru.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/flaafix/AetrisVPN-white-list-lite@main/AetrisVPN.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/Subzio/subzio@main/HYSTERIA2.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/Subzio/subzio@main/TROJAN.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/Subzio/subzio@main/WHITE_LIST_PROXY_COLLECTION.txt"))
    assertTrue(allUrls.contains("https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS_mobile.txt"))
    assertTrue(allUrls.contains("https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS_mobile.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/Vless-Reality-White-Lists-Rus-Mobile.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_SS%2BAll_RUS.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/Au1rxx/free-vpn-subscriptions/main/output/v2ray-base64.txt"))
    assertTrue(allUrls.contains("https://github.com/Au1rxx/free-vpn-subscriptions/raw/main/output/v2ray-base64.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/hysteria2.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt"))
    assertTrue(allUrls.contains("https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/trojan.txt"))
    assertEquals(17, ServerRepository.defaultFeeds.size)
    assertEquals(2, ServerRepository.optionalFeeds.size)
    assertTrue(ServerRepository.optionalFeeds.all { !it.enabledByDefault })
    assertTrue(
      ServerRepository.optionalFeeds.flatMap { it.urls }.containsAll(
        listOf(
          "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/v2ray/all_sub.txt",
          "https://raw.githubusercontent.com/kort0881/vpn-vless-configs-russia/main/githubmirror/clean/vless.txt",
        ),
      ),
    )
    ServerRepository.defaultFeeds.forEach { feed ->
      assertTrue(
        "Expected raw.githubusercontent.com first for ${feed.id}, got ${feed.urls.firstOrNull()}",
        feed.urls.first().startsWith("https://raw.githubusercontent.com/"),
      )
      assertTrue(
        "Expected cdn.jsdelivr.net fallback for ${feed.id}",
        feed.urls.any { it.startsWith("https://cdn.jsdelivr.net/gh/") },
      )
    }
    assertEquals(8, FastNodeProber.DEFAULT_PER_COUNTRY_LIMIT)
    assertEquals(
      "https://api.github.com/search/repositories?q=topic:vpn-keys+russia&sort=updated&order=desc&per_page=10",
      ServerRepository.GITHUB_TOPIC_SEARCH_URL,
    )
    assertEquals(24L * 60L * 60L * 1000L, ServerRepository.DISCOVERY_MAX_AGE_MS)
    val now = 1_750_000_000_000L
    assertTrue(ServerRepository.shouldRunGitHubDiscovery(null, now))
    assertEquals(false, ServerRepository.shouldRunGitHubDiscovery(now - 3_600_000L, now))
    assertTrue(ServerRepository.shouldRunGitHubDiscovery(now - ServerRepository.DISCOVERY_MAX_AGE_MS, now))

    val parsedRepos = ServerRepository.parseGitHubSearchRepos(
      """
      {
        "items": [
          {"full_name": "aviamastersgh/vpn-free-russia", "default_branch": "main"},
          {"full_name": "someone/fresh-vpn-keys", "default_branch": "master"},
          {"full_name": "another/vless-russia", "default_branch": "main"}
        ]
      }
      """.trimIndent(),
    )
    assertEquals(
      listOf("someone/fresh-vpn-keys" to "master", "another/vless-russia" to "main"),
      parsedRepos,
    )

    assertEquals(3_800L, TapTunnelVpnService.AUTO_HOP_PROBE_TIMEOUT_MS)
    assertEquals(60_000L, TapTunnelVpnService.WATCHDOG_INTERVAL_MS)
    assertEquals(2, TapTunnelVpnService.WATCHDOG_FAILURE_THRESHOLD)
    assertEquals(15, TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS)
    assertEquals(25, TapTunnelVpnService.AUTO_FASTEST_MAX_HOP_ATTEMPTS)
    assertEquals(15, ServerListViewModel.MAX_AUTO_HOP_ATTEMPTS)
    assertEquals(25, ServerListViewModel.AUTO_FASTEST_MAX_HOP_ATTEMPTS)
    assertEquals(15, AutoHopSelector.MAX_COUNTRY_HOP_NODES)
    assertEquals(25, AutoHopSelector.MAX_AUTO_FASTEST_HOP_ATTEMPTS)
    assertEquals("КАНАЛ ПРОВЕРЕН • ИНТЕРНЕТ РАБОТАЕТ", TunnelStateHolder.VERIFIED_STATUS_MESSAGE)
  }

  @Test
  fun healthChecker_findWorkingServersInBatches_scans40In4BatchesAndStopsAt5Countries() = runTest {
    val flags = listOf(
      "%F0%9F%87%A9%F0%9F%87%AA", // DE
      "%F0%9F%87%B3%F0%9F%87%B1", // NL
      "%F0%9F%87%BA%F0%9F%87%B8", // US
      "%F0%9F%87%AB%F0%9F%87%AE", // FI
      "%F0%9F%87%AF%F0%9F%87%B5", // JP
      "%F0%9F%87%B8%F0%9F%87%AC", // SG
    )
    val lines = (1..50).map { idx ->
      val flag = flags[(idx - 1) % flags.size]
      "trojan://p$idx@node$idx.example.net:443?security=tls&sni=node$idx.example.net#$flag%20Node$idx"
    }
    val servers = ConfigParser.parseSubscription(lines.joinToString("\n")).mapIndexed { idx, s ->
      s.copy(isAvailable = true, pingMs = (50 - idx) * 10L)
    }

    val checker = ServerHealthChecker()
    val batchSizesSeen = mutableListOf<Int>()
    val checkedHosts = mutableListOf<String>()

    val foundAllBatches = checker.findWorkingServersInBatches(
      servers = servers,
      batchSize = ServerHealthChecker.DEFAULT_PARALLEL_BATCH_SIZE,
      maxCandidates = ServerHealthChecker.MAX_PARALLEL_CANDIDATES,
      targetWorkingCount = ServerHealthChecker.DEFAULT_TARGET_WORKING,
      batchTimeoutMs = ServerHealthChecker.DEFAULT_BATCH_TIMEOUT_MS,
      batchProbe = { batch, remaining, timeoutMs, _ ->
        assertEquals(4_000L, timeoutMs)
        assertTrue(remaining in 1..5)
        batchSizesSeen += batch.size
        checkedHosts += batch.map { it.host }
        emptyMap()
      },
    )
    assertEquals(0, foundAllBatches.size)
    assertEquals(listOf(10, 10, 10, 10), batchSizesSeen)
    assertEquals(40, checkedHosts.size)

    // Batch 1 yields 3 working nodes in only 2 countries (DE, NL) -> must continue to batch 2 until 5 distinct countries are reached
    var round = 0
    val fastBatches = mutableListOf<Int>()
    val foundEarly = checker.findWorkingServersInBatches(
      servers = servers,
      batchProbe = { batch, _, _, onFound ->
        round++
        fastBatches += batch.size
        val hits = mutableMapOf<String, Long>()
        val picks = if (round == 1) {
          batch.filter { it.countryCode == "DE" || it.countryCode == "NL" }.take(3)
        } else {
          batch.filter { it.countryCode in setOf("US", "FI", "JP") }
        }
        for (srv in picks) {
          hits[srv.id] = 35L
          onFound(srv, 35L)
        }
        hits
      },
    )
    assertEquals(listOf(10, 10), fastBatches)
    assertEquals(5, foundEarly.map { it.countryCode }.distinct().size)

    val deHostsSeen = mutableListOf<String>()
    val foundDe = checker.findWorkingServersInBatches(
      servers = servers,
      countryCode = "DE",
      batchProbe = { batch, _, _, onFound ->
        deHostsSeen += batch.map { it.host }
        val first = batch.first()
        onFound(first, 55L)
        mapOf(first.id to 55L)
      },
    )
    assertTrue(deHostsSeen.isNotEmpty())
    assertTrue(deHostsSeen.all { h -> servers.first { it.host == h }.countryCode == "DE" })
    assertTrue(foundDe.all { it.countryCode == "DE" })

    assertEquals("в Германии", GeoIpResolver.countryInPhraseRu("DE"))
    assertEquals("в Нидерландах", GeoIpResolver.countryInPhraseRu("NL"))
    assertEquals("во Франции", GeoIpResolver.countryInPhraseRu("FR"))
    assertEquals(10, SpeedTestManager.PARALLEL_BATCH_SIZE)
    assertEquals(40, SpeedTestManager.MAX_PARALLEL_CANDIDATES)
    assertEquals(40, ServerHealthChecker.MAX_PARALLEL_CANDIDATES)
    assertEquals(4_000L, SpeedTestManager.BATCH_PROBE_TIMEOUT_MS)
    assertEquals(4_000L, ServerHealthChecker.DEFAULT_BATCH_TIMEOUT_MS)
    assertEquals(5, SpeedTestManager.TARGET_WORKING_SERVERS)
    assertEquals(5, ServerHealthChecker.DEFAULT_TARGET_WORKING)
  }

  @Test
  fun regionGroup_picksLowestPingNonTimeoutNodeAndIncludesManualLinks() {
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@de-timeout.example.net:443?security=tls&sni=de-timeout.example.net#%F0%9F%87%A9%F0%9F%87%AA%20DE%20Timeout",
        "trojan://p2@de-slow.example.net:443?security=tls&sni=de-slow.example.net#%F0%9F%87%A9%F0%9F%87%AA%20DE%20Slow",
        "trojan://p3@de-fast.example.net:443?security=tls&sni=de-fast.example.net#%F0%9F%87%A9%F0%9F%87%AA%20DE%20Fast",
      ).joinToString("\n"),
    )
    val manual = ConfigParser.parseSubscription(
      "vless://22222222-2222-2222-2222-222222222222@manual.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&sid=abcd#ManualNode",
      sourceLabel = "Вручную",
    ).first().copy(isAvailable = true)

    val servers = listOf(
      parsed[0].copy(isAvailable = true, pingMs = 15L, verifyState = ServerVerifyState.TIMEOUT),
      parsed[1].copy(isAvailable = true, pingMs = 120L, verifyState = ServerVerifyState.UNCHECKED),
      parsed[2].copy(isAvailable = true, pingMs = 35L, verifyState = ServerVerifyState.UNCHECKED),
      manual,
    )

    val state = ServerListUiState(allCheckedServers = servers)
    assertTrue(state.visibleServers.any { it.host == "manual.example.net" })
    val deGroup = state.regionGroups.first { it.countryCode == "DE" }
    assertEquals("de-fast.example.net", deGroup.bestServer.host)
  }

  @Test
  fun configParser_extractsTiagorrgJsonParsesXhttpAndGuardsSingBoxCore() {
    val jsonKeysPayload = """
      {
        "updated_at": "2026-01-01T00:00:00Z",
        "keys": [
          "vless://22222222-2222-2222-2222-222222222222@good-reality.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey123&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20GoodTcp",
          "vless://22222222-2222-2222-2222-222222222222@good-upgrade.example.net:443?security=tls&sni=good-upgrade.example.net&type=httpupgrade&path=%2Fup#%F0%9F%87%B3%F0%9F%87%B1%20GoodUpgrade",
          "vless://22222222-2222-2222-2222-222222222222@parsed-xhttp.example.net:443?security=reality&sni=cdn.example.net&pbk=pubKey123&sid=a1b2&fp=chrome&alpn=h2&mode=packet-up&host=x.cdn.net&path=%2Fxhttp&extra=%7B%22scMaxEachPostBytes%22%3A1000000%7D&type=xhttp#%F0%9F%87%AB%F0%9F%87%AE%20ParsedXhttp",
          "trojan://pass123@parsed-split.example.net:443?security=tls&sni=parsed-split.example.net&type=splithttp&mode=stream-one&host=split.example.net&path=%2Fsplit#%F0%9F%87%B8%F0%9F%87%AA%20ParsedSplitHttp",
          "vless://22222222-2222-2222-2222-222222222222@bad-kcp.example.net:443?security=none&type=kcp#BadKcp"
        ]
      }
    """.trimIndent()

    val parsed = ConfigParser.parseSubscription(jsonKeysPayload, sourceLabel = "Tiagorrg")
    assertEquals(4, parsed.size)
    assertTrue(parsed.any { it.host == "good-reality.example.net" && it.transport == "tcp" })
    val upgradeNode = parsed.first { it.host == "good-upgrade.example.net" }
    assertEquals("httpupgrade", upgradeNode.transport)

    val xhttpNode = parsed.first { it.host == "parsed-xhttp.example.net" }
    assertTrue(xhttpNode.isXhttp)
    assertEquals("xhttp", xhttpNode.transport)
    assertEquals("packet-up", xhttpNode.params["mode"])
    assertEquals("x.cdn.net", xhttpNode.params["host"])
    assertEquals("/xhttp", xhttpNode.params["path"])
    assertEquals("h2", xhttpNode.params["alpn"])
    assertEquals("chrome", xhttpNode.params["fp"])
    assertEquals("cdn.example.net", xhttpNode.params["sni"])
    assertEquals("pubKey123", xhttpNode.params["pbk"])
    assertEquals("a1b2", xhttpNode.params["sid"])
    assertEquals("{\"scMaxEachPostBytes\":1000000}", xhttpNode.params["extra"])
    assertTrue(xhttpNode.protocolBadge.contains("XHTTP"))

    val splitNode = parsed.first { it.host == "parsed-split.example.net" }
    assertTrue(splitNode.isXhttp)
    assertEquals("splithttp", splitNode.transport)
    assertEquals("stream-one", splitNode.params["mode"])

    // With IS_SING_BOX_LX = true (sing-box-lx 1.14.12-lx.65), xhttp/splithttp build strict xhttp transport configs
    assertTrue(SingBoxConfigBuilder.supportsXhttp)
    assertTrue(SingBoxConfigBuilder.isConfigSupported(xhttpNode))
    assertTrue(SingBoxConfigBuilder.isConfigSupported(splitNode))

    val xhttpConfig = Json.parseToJsonElement(SingBoxConfigBuilder.buildConfigJson(xhttpNode)!!).jsonObject
    val xhttpTransport = xhttpConfig["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
    assertEquals("xhttp", xhttpTransport["type"]?.jsonPrimitive?.content)
    assertEquals("packet-up", xhttpTransport["mode"]?.jsonPrimitive?.content)
    assertEquals("x.cdn.net", xhttpTransport["host"]?.jsonPrimitive?.content)
    assertEquals("/xhttp", xhttpTransport["path"]?.jsonPrimitive?.content)
    assertEquals("1000000", xhttpTransport["sc_max_each_post_bytes"]?.jsonPrimitive?.content)

    val splitConfig = Json.parseToJsonElement(SingBoxConfigBuilder.buildSpeedTestConfigJson(splitNode, 18099)!!).jsonObject
    val splitTransport = splitConfig["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
    assertEquals("xhttp", splitTransport["type"]?.jsonPrimitive?.content)
    assertEquals("stream-one", splitTransport["mode"]?.jsonPrimitive?.content)
    assertEquals("split.example.net", splitTransport["host"]?.jsonPrimitive?.content)
    assertEquals("/split", splitTransport["path"]?.jsonPrimitive?.content)

    assertTrue(parsed.none { it.host == "bad-kcp.example.net" })

    val upgradeJson = Json.parseToJsonElement(SingBoxConfigBuilder.buildSpeedTestConfigJson(upgradeNode, 18099)!!).jsonObject
    val transportObj = upgradeJson["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
    assertEquals("httpupgrade", transportObj["type"]?.jsonPrimitive?.content)
    assertEquals("/up", transportObj["path"]?.jsonPrimitive?.content)
  }

  @Test
  fun autoHopCandidatePicker_enforcesStrictCountryIsolationAndCrossCountryOnlyInAutoMode() {
    val vmessWsTlsJson = """
      {"v":"2","ps":"🇩🇪 DE VMess","add":"de-vmess.example.net","port":"443","id":"11111111-1111-1111-1111-111111111111","aid":"0","net":"ws","type":"none","host":"cdn.example.net","path":"/ws","tls":"tls","sni":"de-vmess.example.net"}
    """.trimIndent()
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "vless://22222222-2222-2222-2222-222222222222@us-dead.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&type=tcp#%F0%9F%87%BA%F0%9F%87%B8%20US1",
        "vless://22222222-2222-2222-2222-222222222222@us-next.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&type=tcp#%F0%9F%87%BA%F0%9F%87%B8%20US2",
        "vmess://${b64(vmessWsTlsJson)}",
        "hy2://hyPass@fr-verified.example.net:8443?sni=fr-verified.example.net#%F0%9F%87%AB%F0%9F%87%B7%20FR1",
      ).joinToString("\n"),
    )
    val servers = listOf(
      parsed[0].copy(isAvailable = true, pingMs = 20L, verifyState = ServerVerifyState.TIMEOUT),
      parsed[1].copy(isAvailable = true, pingMs = 95L, verifyState = ServerVerifyState.UNCHECKED),
      parsed[2].copy(isAvailable = true, pingMs = 10L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 12L),
      parsed[3].copy(isAvailable = true, pingMs = 15L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 30L),
    )

    // With strict country US, skips us-dead (TIMEOUT) and picks us-next even though de-vmess/fr-verified have lower ping
    val nextSameCountry = ServerListViewModel.pickNextAutoHopCandidate(
      servers = servers,
      preferredCountryCode = "US",
      excludedIds = setOf(servers[0].id),
    )
    assertEquals("us-next.example.net", nextSameCountry?.host)

    // Once all US nodes are excluded/timed out, NEVER falls back to Germany or cached France
    val exhaustedStrict = ServerListViewModel.pickNextAutoHopCandidate(
      servers = servers,
      preferredCountryCode = "US",
      excludedIds = setOf(servers[0].id, servers[1].id),
    )
    assertNull(exhaustedStrict)
    assertEquals(
      "В стране США сейчас нет рабочих узлов, выберите другую",
      AutoHopSelector.noWorkingNodesInCountryMessage("US"),
    )

    // Explicit isAutoFastest = false prevents jumping to other countries even if strictCountryCode is null
    val blockedWithoutAutoFastest = AutoHopSelector.pickNextCandidate(
      servers = servers,
      strictCountryCode = null,
      isAutoFastest = false,
      excludedIds = setOf(servers[0].id, servers[1].id),
    )
    assertNull(blockedWithoutAutoFastest)

    // In «Самый быстрый регион», skips VMESS • WS • TLS (even if verified/low ping!) and picks only Reality / Hysteria2
    val autoFastest = ServerListViewModel.pickNextAutoHopCandidate(
      servers = servers,
      preferredCountryCode = null,
      excludedIds = setOf(servers[0].id, servers[1].id),
    )
    assertEquals("fr-verified.example.net", autoFastest?.host)

    // Excluding by host:port (endpointKey) blocks duplicate endpoints in sessionFailedServerIds
    TunnelStateHolder.clearSessionFailedServers()
    TunnelStateHolder.recordSessionFailedServer(servers[3])
    val skippedByEndpoint = AutoHopSelector.pickNextCandidate(
      servers = listOf(servers[3].copy(id = "different_id_same_host_port"), servers[2]),
      strictCountryCode = null,
      excludedIds = TunnelStateHolder.getSessionFailedKeys(),
      isAutoFastest = true,
    )
    assertNull(skippedByEndpoint)
    TunnelStateHolder.clearSessionFailedServers()

    // "Следующий ↻" strictly cycles to currentIndex + 1 (up to 15 nodes within DE) and never jumps back to #1 or to FR/US
    val dePool = (1..18).map { i ->
      ConfigParser.parseSubscription(
        "trojan://p$i@de-$i.example.net:443?security=tls&sni=de-$i.example.net#%F0%9F%87%A9%F0%9F%87%AA%20DE$i",
      ).first().copy(isAvailable = true, pingMs = (i + 1) * 10L)
    } + listOf(servers[3], servers[1])
    val deStep = AutoHopSelector.pickNextStepInSelectedRegion(
      visibleServers = dePool,
      currentServer = dePool.first(),
      selectedCountryCode = "DE",
      isAutoFastest = false,
      maxCountryNodes = 15,
    )
    assertNotNull(deStep)
    assertEquals("DE", deStep!!.server.countryCode)
    assertEquals("de-2.example.net", deStep.server.host)
    assertEquals(1, deStep.nextIndex)
    assertTrue(deStep.skippedIds.contains(dePool.first().id))

    // If de-2 fails Auto-Hop while de-1 is still UNCHECKED, excludedIds ensures Auto-Hop continues forward to de-3 (never back to de-1!)
    val forwardCandidate = AutoHopSelector.pickNextCandidate(
      servers = dePool,
      strictCountryCode = "DE",
      excludedIds = deStep.skippedIds + deStep.server.id,
      isAutoFastest = false,
    )
    assertEquals("de-3.example.net", forwardCandidate?.host)

    // Even when de-1 timed out earlier, pressing Next from de-1 still steps to de-2 (not skipping indices)
    val dePoolWithTimeoutFirst = dePool.mapIndexed { idx, s ->
      if (idx == 0) s.copy(verifyState = ServerVerifyState.TIMEOUT) else s
    }
    val deStepAfterTimeout = AutoHopSelector.pickNextStepInSelectedRegion(
      visibleServers = dePoolWithTimeoutFirst,
      currentServer = dePoolWithTimeoutFirst.first(),
      selectedCountryCode = "DE",
      isAutoFastest = false,
      maxCountryNodes = 15,
    )
    assertEquals("de-2.example.net", deStepAfterTimeout?.server?.host)

    // 15th DE node wraps around to 1st DE node, never picking de-16..de-18 or FR/US
    val deWrapPicked = AutoHopSelector.pickNextServerInSelectedRegion(
      visibleServers = dePool,
      currentServer = dePool[14],
      selectedCountryCode = "DE",
      isAutoFastest = false,
      maxCountryNodes = 15,
    )
    assertEquals("de-1.example.net", deWrapPicked?.host)

    // Selected server numbering inside country remains stable (us-dead = #1, us-next = #2)
    val uiState = ServerListUiState(allCheckedServers = servers, selectedCountryCode = "US")
    assertEquals(2, uiState.selectedServerNumberInCountry(servers[1]))
  }

  @Test
  fun watchdogAndWidgetSnapshot_triggerAfterTwoFailuresAndFormatCleanly() {
    assertEquals(false, TapTunnelVpnService.shouldWatchdogTriggerAutoHop(0))
    assertEquals(false, TapTunnelVpnService.shouldWatchdogTriggerAutoHop(1))
    assertEquals(true, TapTunnelVpnService.shouldWatchdogTriggerAutoHop(2))
    assertEquals(true, TapTunnelVpnService.shouldWatchdogTriggerAutoHop(3))

    val fixedTimestamp = 1_700_000_000_000L
    val expectedClock = WidgetStateStore.formatClock(fixedTimestamp)

    val connectedSnap = WidgetStateStore.fromTunnelState(
      connectionState = VpnConnectionState.CONNECTED,
      isVerified = true,
      autoHopAttempt = 1,
      autoHopMaxAttempts = 15,
      flag = "🇩🇪",
      countryLabel = "Германия",
      exitIp = "185.220.101.4",
      timestampMillis = fixedTimestamp,
    )
    assertTrue(connectedSnap.isConnected)
    assertEquals("🇩🇪", connectedSnap.flag)
    assertEquals("Германия", connectedSnap.countryLabel)
    assertEquals("185.220.101.4", connectedSnap.statusSubtitle)
    assertEquals("● VPN • $expectedClock", connectedSnap.topStatusText)
    assertEquals("185.220.101.4", connectedSnap.ipDisplayText)
    assertEquals("🇩🇪 Германия", connectedSnap.regionDisplayText)

    val disconnectedSnap = WidgetStateStore.fromTunnelState(
      connectionState = VpnConnectionState.DISCONNECTED,
      isVerified = false,
      autoHopAttempt = 0,
      autoHopMaxAttempts = 15,
      flag = "🇳🇱",
      countryLabel = "Нидерланды",
      exitIp = null,
      timestampMillis = fixedTimestamp,
    )
    assertEquals(false, disconnectedSnap.isConnected)
    assertEquals("Отключено", disconnectedSnap.statusSubtitle)
    assertEquals("● Прямое • $expectedClock", disconnectedSnap.topStatusText)
    assertEquals("Отключено", disconnectedSnap.ipDisplayText)
    assertEquals("Прямое соединение", disconnectedSnap.regionDisplayText)
  }

  @Test
  fun configParserAndRepository_prioritizeRealityAndHysteria2AndHideOrDemoteWsTls() {
    val raw = listOf(
      // US has ws+tls, hy2, and reality -> ws+tls hidden because US has Reality; Reality first, then Hy2
      "vless://22222222-2222-2222-2222-222222222222@us-ws.example.net:443?security=tls&sni=us-ws.example.net&type=ws&path=%2Fws#%F0%9F%87%BA%F0%9F%87%B8%20US%20WS",
      "hy2://pass@us-hy2.example.net:8443?sni=us-hy2.example.net#%F0%9F%87%BA%F0%9F%87%B8%20US%20Hy2",
      "vless://22222222-2222-2222-2222-222222222222@us-reality.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey&type=tcp#%F0%9F%87%BA%F0%9F%87%B8%20US%20Reality",
      // JP has ws+tls, trojan tcp+tls, and hy2 (NO Reality) -> Hy2 first, Trojan second, ws+tls last
      "vless://22222222-2222-2222-2222-222222222222@jp-ws.example.net:443?security=tls&sni=jp-ws.example.net&type=ws&path=%2Fws#%F0%9F%87%AF%F0%9F%87%B5%20JP%20WS",
      "trojan://pass@jp-tr.example.net:443?security=tls&sni=jp-tr.example.net&type=tcp#%F0%9F%87%AF%F0%9F%87%B5%20JP%20Trojan",
      "hy2://pass@jp-hy2.example.net:8443?sni=jp-hy2.example.net#%F0%9F%87%AF%F0%9F%87%B5%20JP%20Hy2",
    ).joinToString("\n")

    val parsed = ConfigParser.parseSubscription(raw)
    assertTrue(parsed.none { it.host == "us-ws.example.net" })

    val usHosts = parsed.filter { it.countryCode == "US" }.map { it.host }
    assertEquals(listOf("us-reality.example.net", "us-hy2.example.net"), usHosts)

    val jpHosts = parsed.filter { it.countryCode == "JP" }.map { it.host }
    assertEquals(listOf("jp-hy2.example.net", "jp-tr.example.net", "jp-ws.example.net"), jpHosts)

    // Repository candidate selection prioritizes Reality & Hy2 above plain WS+TLS
    val repoPool = ServerRepository().selectPriorityShuffledCandidates(parsed, limit = 3)
    assertEquals(3, repoPool.size)
    assertEquals("us-reality.example.net", repoPool[0].host)
    assertTrue(repoPool[1].protocol == VpnProtocol.HYSTERIA2 && repoPool[2].protocol == VpnProtocol.HYSTERIA2)

    // RegionGroup picks JP Hy2 as bestServer even when JP WS+TLS has lower TCP ping
    val checked = parsed.map { server ->
      when (server.host) {
        "jp-ws.example.net" -> server.copy(isAvailable = true, pingMs = 18L)
        "jp-tr.example.net" -> server.copy(isAvailable = true, pingMs = 60L)
        else -> server.copy(isAvailable = true, pingMs = null)
      }
    }
    val jpGroup = ServerListUiState(allCheckedServers = checked).regionGroups.first { it.countryCode == "JP" }
    assertEquals("jp-hy2.example.net", jpGroup.bestServer.host)
    assertEquals("jp-ws.example.net", jpGroup.servers.last().host)
  }

  @Test
  fun serverListViewModel_shouldAutoRefresh_triggersWhenEmptyOrOlderThanSixHours() {
    val now = 1_750_000_000_000L
    val sixHoursMs = ServerListViewModel.AUTO_REFRESH_MAX_AGE_MS
    assertEquals(6L * 60L * 60L * 1000L, sixHoursMs)

    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 0, lastUpdatedMillis = now, nowMillis = now))
    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 15, lastUpdatedMillis = null, nowMillis = now))
    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 15, lastUpdatedMillis = 0L, nowMillis = now))
    assertEquals(
      false,
      ServerListViewModel.shouldAutoRefresh(
        serverCount = 15,
        lastUpdatedMillis = now - (sixHoursMs - 60_000L),
        nowMillis = now,
      ),
    )
    assertTrue(
      ServerListViewModel.shouldAutoRefresh(
        serverCount = 15,
        lastUpdatedMillis = now - sixHoursMs,
        nowMillis = now,
      ),
    )
  }

  @Test
  fun singBoxConfigBuilder_buildBatchSocksProbeConfigJson_usesSocksAndDisabledCache() {
    val servers = ConfigParser.parseSubscription(
      listOf(
        "vless://11111111-1111-1111-1111-111111111111@nl.example.net:443?security=reality&sni=www.microsoft.com&pbk=pk1&type=tcp#NL",
        "hy2://pw@de.example.net:8443?sni=de.example.net#DE",
      ).joinToString("\n"),
    )
    val jsonText = SingBoxConfigBuilder.buildBatchSocksProbeConfigJson(
      targets = listOf(servers[0] to 31001, servers[1] to 31002),
      debugLogging = true,
    )
    assertNotNull(jsonText)
    val root = Json.parseToJsonElement(jsonText!!).jsonObject
    assertEquals("false", root["experimental"]?.jsonObject?.get("cache_file")?.jsonObject?.get("enabled")?.jsonPrimitive?.content)
    assertEquals("info", root["log"]?.jsonObject?.get("level")?.jsonPrimitive?.content)
    val inbounds = root["inbounds"]!!.jsonArray
    assertEquals(2, inbounds.size)
    assertEquals("socks", inbounds[0].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("31001", inbounds[0].jsonObject["listen_port"]?.jsonPrimitive?.content)
    assertEquals("socks", inbounds[1].jsonObject["type"]?.jsonPrimitive?.content)
    assertEquals("31002", inbounds[1].jsonObject["listen_port"]?.jsonPrimitive?.content)
  }

  @Test
  fun healthChecker_deprioritizesLowPingNonManualInsteadOfDeleting() = runTest {
    val servers = ConfigParser.parseSubscription(
      listOf(
        "trojan://p1@relay.example.net:443#Relay",
        "trojan://p2@normal.example.net:443#Normal",
      ).joinToString("\n"),
      sourceLabel = "Feed",
    )
    val checker = ServerHealthChecker(
      maxConcurrency = 2,
      timeoutMs = 2000,
      probe = { host, _, _ -> if (host == "relay.example.net") 6L else 85L },
    )
    val alive = checker.checkServers(servers) { _, _ -> }
    assertEquals(2, alive.size)
    assertEquals("normal.example.net", alive[0].host)
    assertEquals("relay.example.net", alive[1].host)
    assertTrue(alive[1].isSuspiciousLowPing)
  }

  @Test
  fun nodeCooldownTracker_blocksAfterTwoFailuresAndResetsOnSuccessOrExpiry() {
    var clock = 1_000_000L
    val tracker = NodeCooldownTracker(
      persistence = InMemoryCooldownPersistence(),
      failureThreshold = 2,
      cooldownDurationMs = 45L * 60L * 1000L,
    )
    val key = "vless|1.2.3.4|443|uuid1"
    tracker.recordFailure(key, nowMillis = clock)
    assertEquals(false, tracker.isInCooldown(key, nowMillis = clock))
    assertEquals(1, tracker.sortPenalty(key, nowMillis = clock))

    tracker.recordFailure(key, nowMillis = clock)
    assertTrue(tracker.isInCooldown(key, nowMillis = clock))
    assertEquals(2, tracker.sortPenalty(key, nowMillis = clock))

    // Still cooled down at +44 min
    clock += 44L * 60L * 1000L
    assertTrue(tracker.isInCooldown(key, nowMillis = clock))

    // Expires at +45 min
    clock += 2L * 60L * 1000L
    assertEquals(false, tracker.isInCooldown(key, nowMillis = clock))

    // Reset on success
    tracker.recordFailure(key, nowMillis = clock)
    tracker.recordFailure(key, nowMillis = clock)
    assertTrue(tracker.isInCooldown(key, nowMillis = clock))
    tracker.recordSuccess(key)
    assertEquals(false, tracker.isInCooldown(key, nowMillis = clock))
    assertEquals(0, tracker.sortPenalty(key, nowMillis = clock))
  }

  @Test
  fun serverRepository_mergePerSourceCache_retainsPreviousFeedOnFailure() {
    val srvA = ConfigParser.parseSubscription("trojan://a@a.example.net:443#A").first()
    val srvB = ConfigParser.parseSubscription("trojan://b@b.example.net:443#B").first()
    val srvBNew = ConfigParser.parseSubscription("trojan://b2@b2.example.net:443#B2").first()

    val previous = mapOf(
      "feed_a" to CachedFeedEntry("feed_a", "Feed A", 100L, listOf(srvA)),
      "feed_b" to CachedFeedEntry("feed_b", "Feed B", 100L, listOf(srvB)),
    )
    val outcomes = listOf(
      FeedFetchOutcome("feed_a", "Feed A", emptyList(), "HTTP 502"),
      FeedFetchOutcome("feed_b", "Feed B", listOf(srvBNew), null),
    )

    val merged = ServerRepository.mergePerSourceCache(previous, outcomes, nowMillis = 200L)
    assertEquals(listOf("a.example.net"), merged["feed_a"]?.servers?.map { it.host })
    assertEquals(listOf("b2.example.net"), merged["feed_b"]?.servers?.map { it.host })
    assertEquals(100L, merged["feed_a"]?.updatedMillis)
    assertEquals(200L, merged["feed_b"]?.updatedMillis)
  }

  @Test
  fun tunnelStateHolder_truthfulStateAndLogsAndFastNodeProberGeoParsing() {
    val att = TunnelStateHolder.nextAttemptId()
    TunnelStateHolder.setVerifying("🇩🇪 DE", autoHopAttempt = 1, autoHopMaxAttempts = 10, attemptId = att)
    assertEquals(VpnConnectionState.CONNECTING, TunnelStateHolder.state.value.connectionState)
    assertEquals(false, TunnelStateHolder.state.value.isChannelVerified)
    assertEquals("Проверка узла…", TunnelStateHolder.state.value.phaseLabel)

    val unverifiedWidget = WidgetStateStore.fromTunnelState(
      connectionState = VpnConnectionState.CONNECTED,
      isVerified = false,
      autoHopAttempt = 1,
      autoHopMaxAttempts = 10,
      flag = "🇩🇪",
      countryLabel = "Германия",
      exitIp = null,
      phaseLabel = "Проверка узла…",
    )
    assertEquals(false, unverifiedWidget.isConnected)
    assertTrue(unverifiedWidget.isConnecting)
    assertEquals("Проверка…", unverifiedWidget.ipDisplayText)

    TunnelStateHolder.setChannelVerified(
      serverId = "srv1",
      pingMs = 77L,
      exitIp = "198.51.100.7",
      generation = att,
      countryCode = "NL",
    )
    assertEquals(VpnConnectionState.CONNECTED, TunnelStateHolder.state.value.connectionState)
    assertTrue(TunnelStateHolder.state.value.isChannelVerified)
    assertEquals("NL", TunnelStateHolder.state.value.resolvedCountryCode)

    assertEquals(800, TunnelStateHolder.MAX_LOGS)
    assertEquals(TunnelStateHolder.CATEGORY_CONNECTION_RESET, TunnelStateHolder.categorizeCoreError("unexpected end of stream"))
    assertEquals(TunnelStateHolder.CATEGORY_CONNECTION_RESET, TunnelStateHolder.categorizeCoreError("reality handshake failed: EOF"))
    assertEquals(TunnelStateHolder.CATEGORY_TLS_REALITY, TunnelStateHolder.categorizeCoreError("reality handshake failed"))
    assertEquals(TunnelStateHolder.CATEGORY_OUTBOUND_FAILURE, TunnelStateHolder.categorizeCoreError("SOCKS server general failure"))
    assertEquals(TunnelStateHolder.CATEGORY_HTTP_TIMEOUT, TunnelStateHolder.categorizeCoreError("InterruptedIOException: timeout"))
    assertEquals(TunnelStateHolder.CATEGORY_HTTP_TIMEOUT, TunnelStateHolder.categorizeCoreError("dial tcp i/o timeout"))
    assertEquals(TunnelStateHolder.CATEGORY_DNS, TunnelStateHolder.categorizeCoreError("dns lookup no such host"))
    assertEquals(TunnelStateHolder.CATEGORY_CONFIG, TunnelStateHolder.categorizeCoreError("checkConfig unknown field foo"))

    val traceGeo = FastNodeProber.parseCloudflareTrace("fl=123\nip=203.0.113.42\nloc=de\nts=1.0")
    assertEquals("203.0.113.42", traceGeo.exitIp)
    assertEquals("DE", traceGeo.countryCode)

    val ipApiGeo = FastNodeProber.parseIpApiJson("""{"status":"success","countryCode":"nl","query":"198.51.100.99"}""")
    assertEquals("198.51.100.99", ipApiGeo.exitIp)
    assertEquals("NL", ipApiGeo.countryCode)

    val ipInfoGeo = FastNodeProber.parseIpInfoJson("""{"ip":"198.51.100.55","country":"ch"}""")
    assertEquals("198.51.100.55", ipInfoGeo.exitIp)
    assertEquals("CH", ipInfoGeo.countryCode)

    assertEquals("Коста-Рика", GeoIpResolver.countryNameRu("CR"))
    assertEquals("Саудовская Аравия", GeoIpResolver.countryNameRu("SA"))
    assertEquals("Сальвадор", GeoIpResolver.countryNameRu("SV"))
    assertEquals("UN", GeoIpResolver.sanitizeCountryCode("Ю"))
    assertEquals("Другие регионы", GeoIpResolver.countryNameRu("Ю"))

    val mislabeled = ConfigParser.parseSubscription(
      rawContent = "vless://11111111-1111-1111-1111-111111111111@no.example.net:443?security=reality&pbk=KEY#Norway\n",
      sourceLabel = "test",
    ).first().copy(
      countryCode = "NO",
      countryFlag = "🇳🇴",
      isAvailable = true,
      verifyState = ServerVerifyState.VERIFIED,
      verifiedPingMs = 55L,
      resolvedCountryCode = "DE",
    )
    val regrouped = ServerListUiState(allCheckedServers = listOf(mislabeled)).regionGroups
    assertEquals(1, regrouped.size)
    assertEquals("DE", regrouped.first().countryCode)

    TunnelStateHolder.clearLogs()
    TunnelStateHolder.addLog("warn line", LogLevel.WARN, source = LogSource.SING_BOX, attemptId = att)
    assertEquals(LogSource.SING_BOX, TunnelStateHolder.logs.value.last().source)
    assertEquals(att, TunnelStateHolder.logs.value.last().attemptId)
  }

  @Test
  fun serverRepository_balancesCountryQuotasWhenSelectingCandidates() {
    val lines = buildString {
      repeat(100) { i ->
        appendLine("vless://11111111-1111-1111-1111-111111111111@de$i.example.net:443?security=reality&sni=www.microsoft.com&pbk=KEY&type=tcp#Germany-$i")
      }
      listOf(
        "DK" to "Denmark",
        "ES" to "Spain",
        "PL" to "Poland",
        "FR" to "France",
      ).forEach { (_, name) ->
        repeat(5) { i ->
          appendLine("vless://22222222-2222-2222-2222-222222222222@${name.lowercase()}$i.example.net:443?security=reality&sni=www.microsoft.com&pbk=KEY&type=tcp#$name-$i")
        }
      }
    }
    val parsed = ConfigParser.parseSubscription(lines, sourceLabel = "test")
    val selected = ServerRepository().selectPriorityShuffledCandidates(parsed, limit = 60)
    listOf("DK", "ES", "PL", "FR").forEach { cc ->
      assertEquals(5, selected.count { it.countryCode == cc })
    }
  }

  @Test
  fun stage1_watchdogReconnectAtomicGeoAndLibboxLogMapping() {
    val att = TunnelStateHolder.nextAttemptId()
    TunnelStateHolder.setChannelVerified(
      serverId = "old_nl",
      pingMs = 888L,
      exitIp = "50.7.95.10",
      generation = att,
      countryCode = "NL",
    )
    TunnelStateHolder.updateTraffic(sent = 1024L, received = 4096L, upPerSec = 100L, downPerSec = 500L)

    // Country change without matching IP must NOT keep the old country's IP
    TunnelStateHolder.updateExitGeo(exitIp = null, countryCode = "SE", attemptId = att)
    assertEquals("SE", TunnelStateHolder.state.value.resolvedCountryCode)
    assertEquals(null, TunnelStateHolder.state.value.exitIp)

    // Watchdog Auto-Hop immediately transitions to yellow "Переподключение..." and resets stale stats
    TunnelStateHolder.setReconnecting(
      regionCode = "🇸🇪 SE",
      autoHopAttempt = 1,
      autoHopMaxAttempts = 15,
      attemptId = att,
      targetCountryCode = "SE",
      targetRegionName = "Швеция",
      fromWatchdog = true,
    )
    val reconnecting = TunnelStateHolder.state.value
    assertEquals(VpnConnectionState.CONNECTING, reconnecting.connectionState)
    assertEquals(false, reconnecting.isChannelVerified)
    assertEquals("Переподключение...", reconnecting.phaseLabel)
    assertEquals(null, reconnecting.pingMs)
    assertEquals(null, reconnecting.connectedSinceMillis)
    assertEquals(0L, reconnecting.elapsedSeconds)
    assertEquals(0L, reconnecting.bytesSent)
    assertEquals(0L, reconnecting.bytesReceived)
    assertEquals(0L, reconnecting.uploadSpeedBytesPerSec)
    assertEquals(0L, reconnecting.downloadSpeedBytesPerSec)
    assertEquals(null, reconnecting.exitIp)
    assertEquals(null, reconnecting.resolvedCountryCode)
    assertEquals("SE", reconnecting.activeCountryCode)
    assertEquals("Швеция", reconnecting.activeRegionName)

    val widget = WidgetStateStore.fromTunnelState(
      connectionState = reconnecting.connectionState,
      isVerified = reconnecting.isChannelVerified,
      autoHopAttempt = reconnecting.autoHopAttempt,
      autoHopMaxAttempts = reconnecting.autoHopMaxAttempts,
      flag = reconnecting.activeCountryFlag,
      countryLabel = reconnecting.activeRegionName,
      exitIp = reconnecting.exitIp,
      phaseLabel = reconnecting.phaseLabel,
      resolvedCountryCode = reconnecting.resolvedCountryCode,
    )
    assertEquals(false, widget.isConnected)
    assertTrue(widget.isConnecting)
    assertTrue(widget.topStatusText.startsWith("● Переподключение •"))
    assertEquals("Переподключение...", widget.ipDisplayText)

    assertEquals(LogLevel.ERROR, com.example.vpn.LibboxLogSubscriber.mapLogLevel(0, "panic"))
    assertEquals(LogLevel.ERROR, com.example.vpn.LibboxLogSubscriber.mapLogLevel(2, "outbound error"))
    assertEquals(LogLevel.WARN, com.example.vpn.LibboxLogSubscriber.mapLogLevel(3, "tls warning"))
    assertEquals(LogLevel.INFO, com.example.vpn.LibboxLogSubscriber.mapLogLevel(4, "router started"))
    assertEquals(LogLevel.ERROR, com.example.vpn.LibboxLogSubscriber.mapLogLevel(4, "ERROR dial tcp failed"))
  }

  @Test
  fun stage2_rawFirstMirrorFallbackIntervalsSlowNodeRankingWinnerCacheAndAnalytics() {
    val now = 1_750_000_000_000L

    // Mirror classification & URL conversion
    assertEquals("raw", ServerRepository.classifyMirror("https://raw.githubusercontent.com/user/repo/main/a.txt"))
    assertEquals("jsDelivr", ServerRepository.classifyMirror("https://cdn.jsdelivr.net/gh/user/repo@main/a.txt"))
    assertEquals("gitlab", ServerRepository.classifyMirror("https://gitlab.com/user/repo/-/raw/main/a.txt"))
    assertEquals("ошибка", ServerRepository.classifyMirror(null))
    assertEquals(
      "https://raw.githubusercontent.com/user/repo/main/sub/list.txt",
      ServerRepository.toRawGitHubUrl("https://cdn.jsdelivr.net/gh/user/repo@main/sub/list.txt"),
    )

    // Refresh interval selector (1h / 2h / 6h / Manual)
    assertEquals(false, ServerListViewModel.shouldAutoRefresh(serverCount = 10, lastUpdatedMillis = now - 30 * 60_000L, nowMillis = now, intervalHours = 1))
    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 10, lastUpdatedMillis = now - 60 * 60_000L, nowMillis = now, intervalHours = 1))
    assertEquals(false, ServerListViewModel.shouldAutoRefresh(serverCount = 10, lastUpdatedMillis = now - 90 * 60_000L, nowMillis = now, intervalHours = 2))
    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 10, lastUpdatedMillis = now - 120 * 60_000L, nowMillis = now, intervalHours = 2))
    assertEquals(false, ServerListViewModel.shouldAutoRefresh(serverCount = 10, lastUpdatedMillis = now - 48 * 3_600_000L, nowMillis = now, intervalHours = 0))
    assertTrue(ServerListViewModel.shouldAutoRefresh(serverCount = 0, lastUpdatedMillis = now, nowMillis = now, intervalHours = 0))

    // Slow node (< 80 KB/s) deprioritized behind fast nodes, yet kept as fallback
    val parsed = ConfigParser.parseSubscription(
      listOf(
        "vless://11111111-1111-1111-1111-111111111111@slow.example.net:443?security=reality&sni=www.microsoft.com&pbk=pk1&type=tcp#DE%20Slow",
        "vless://22222222-2222-2222-2222-222222222222@fast.example.net:443?security=reality&sni=www.microsoft.com&pbk=pk2&type=tcp#DE%20Fast",
      ).joinToString("\n"),
    )
    val slow = parsed[0].copy(isAvailable = true, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 90L, downloadKbps = 40L)
    val fast = parsed[1].copy(isAvailable = true, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 180L, downloadKbps = 240L)
    assertTrue(slow.isSlowSpeed)
    assertEquals(false, fast.isSlowSpeed)
    assertEquals("240 КБ/с", fast.formattedSpeed)
    val state = ServerListUiState(allCheckedServers = listOf(slow, fast))
    assertEquals("fast.example.net", state.visibleServers.first().host)
    assertEquals("slow.example.net", state.visibleServers.last().host)
    assertEquals("fast.example.net", state.regionGroups.first().bestServer.host)
    assertEquals("fast.example.net", AutoHopSelector.pickNextCandidate(listOf(slow, fast), "DE", emptySet())?.host)
    assertEquals("slow.example.net", AutoHopSelector.pickNextCandidate(listOf(slow), "DE", emptySet())?.host)

    // Country winner cache freshness checks TTL (15 min) and network type (WIFI vs CELLULAR)
    val entry = com.example.servers.model.CountryWinnerCacheEntry(
      countryCode = "SE",
      server = fast,
      latencyMs = 151L,
      speedKbps = 240L,
      checkedAtMillis = now - 5 * 60_000L,
      networkType = "WIFI",
    )
    assertTrue(com.example.servers.data.SubscriptionPreferencesRepository.isCountryWinnerFresh(entry, "WIFI", now))
    assertEquals(false, com.example.servers.data.SubscriptionPreferencesRepository.isCountryWinnerFresh(entry, "CELLULAR", now))
    assertEquals(
      false,
      com.example.servers.data.SubscriptionPreferencesRepository.isCountryWinnerFresh(
        entry.copy(checkedAtMillis = now - 16 * 60_000L),
        "WIFI",
        now,
      ),
    )

    // Source analytics merge preserves cumulative success/failure counters
    val initialAnalytics = mapOf(
      "aviamasters_verified" to com.example.servers.model.SourceAnalyticsEntry(
        feedId = "aviamasters_verified",
        label = "AviaMastersGH Verified",
        lastMirror = "raw",
        lastKeyCount = 20,
        lastSuccessMillis = now - 10_000L,
        verifySuccessCount = 5,
        verifyFailureCount = 2,
      ),
    )
    val merged = ServerRepository.updateSourceAnalytics(
      previous = initialAnalytics,
      outcomes = listOf(
        FeedFetchOutcome(
          feedId = "aviamasters_verified",
          label = "AviaMastersGH Verified",
          servers = listOf(fast),
          error = null,
          resolvedUrl = "https://cdn.jsdelivr.net/gh/aviamastersgh/vpn-free-russia@main/verified_configs.txt",
          mirrorUsed = "jsDelivr",
        ),
      ),
      nowMillis = now,
    )
    val updated = merged["aviamasters_verified"]!!
    assertEquals("jsDelivr", updated.lastMirror)
    assertEquals(1, updated.lastKeyCount)
    assertEquals(now, updated.lastSuccessMillis)
    assertEquals(5, updated.verifySuccessCount)
    assertEquals(2, updated.verifyFailureCount)
  }

  @Test
  fun stage3_widgetConnectedWithoutIpAndPrimaryVsOtherRegions() {
    val fixedTimestamp = 1_750_000_000_000L
    val connectedNoIp = WidgetStateStore.fromTunnelState(
      connectionState = VpnConnectionState.CONNECTED,
      isVerified = true,
      autoHopAttempt = 0,
      autoHopMaxAttempts = 15,
      flag = "🇯🇵",
      countryLabel = "Япония",
      exitIp = null,
      timestampMillis = fixedTimestamp,
    )
    assertTrue(connectedNoIp.isConnected)
    assertEquals("IP скрыт", connectedNoIp.ipDisplayText)
    assertEquals("🇯🇵 Япония", connectedNoIp.regionDisplayText)

    val disconnectedDirect = WidgetStateStore.fromTunnelState(
      connectionState = VpnConnectionState.DISCONNECTED,
      isVerified = false,
      autoHopAttempt = 0,
      autoHopMaxAttempts = 15,
      flag = "🇳🇱",
      countryLabel = "Нидерланды",
      exitIp = "1.2.3.4",
      directIp = "95.10.20.30",
      directCountryCode = "RU",
      directCountryLabel = "Россия",
      timestampMillis = fixedTimestamp,
    )
    assertEquals("95.10.20.30", disconnectedDirect.ipDisplayText)
    assertEquals("🇷🇺 Россия", disconnectedDirect.regionDisplayText)

    val mainstream = listOf("DE", "JP", "NL", "US", "FI", "SE", "FR", "GB")
    val exotic = listOf("CP", "VI", "IO", "TM", "ZW", "SV", "SC", "UN")
    mainstream.forEach { assertTrue("Expected primary: $it", GeoIpResolver.isPrimaryVpnCountry(it)) }
    exotic.forEach { assertEquals("Expected other: $it", false, GeoIpResolver.isPrimaryVpnCountry(it)) }

    val servers = (mainstream.take(3) + exotic).mapIndexed { idx, cc ->
      VpnServer(
        id = "srv_$cc",
        name = "Node $cc",
        countryCode = cc,
        countryFlag = GeoIpResolver.flagEmoji(cc),
        protocol = VpnProtocol.VLESS,
        transport = "tcp",
        security = "reality",
        host = "node-$idx.example.net",
        port = 443,
        rawConfig = "vless://11111111-1111-1111-1111-111111111111@node-$idx.example.net:443",
        pingMs = 100L + idx,
        isAvailable = true,
      )
    }
    val uiState = ServerListUiState(allCheckedServers = servers)
    assertEquals(setOf("DE", "JP", "NL"), uiState.primaryRegionGroups.map { it.countryCode }.toSet())
    assertEquals(exotic.toSet(), uiState.otherRegionGroups.map { it.countryCode }.toSet())
  }

  @Test
  fun au1rxxBase64AndMatinGhanbari_decodeCleanlyWithUrlSafePaddingAndComments() {
    val subscriptionBody = listOf(
      "# Au1rxx verified subscription",
      "vless://11111111-1111-1111-1111-111111111111@de-au1rxx.example.net:443?security=reality&sni=www.microsoft.com&pbk=pubKey#%F0%9F%87%A9%F0%9F%87%AA%20DE%2BAu1rxx",
      "hy2://pw123@nl-matin.example.net:443?sni=nl-matin.example.net#%F0%9F%87%B3%F0%9F%87%B1%20NL%20Hy2",
      "trojan://trPass@fi-matin.example.net:443?security=tls&sni=fi-matin.example.net#%F0%9F%87%AB%F0%9F%87%AE%20FI%20Trojan",
    ).joinToString("\n")
    // URL-safe base64 without '=' padding + leading comment + line wrapping
    val urlSafeNoPad = Base64.getUrlEncoder()
      .withoutPadding()
      .encodeToString(subscriptionBody.toByteArray(Charsets.UTF_8))
      .chunked(64)
      .joinToString("\n")
    val wrappedSubscription = "#profile-title: Au1rxx\n#profile-update-interval: 6\n\n$urlSafeNoPad"

    val parsed = ConfigParser.parseSubscription(
      rawContent = wrappedSubscription,
      sourceLabel = "Au1rxx Verified (Base64)",
    )
    assertEquals(3, parsed.size)
    assertEquals("DE+Au1rxx", parsed[0].name.removePrefix("🇩🇪 ").trim())
    assertEquals(VpnProtocol.HYSTERIA2, parsed[1].protocol)
    assertEquals(VpnProtocol.TROJAN, parsed[2].protocol)

    // VMess XHTTP preserves host, path, mode, pbk, sid, alpn, fp, extra
    val vmessXhttpJson = """
      {"v":"2","ps":"🇯🇵 JP XHTTP","add":"jp-xhttp.example.net","port":"443","id":"22222222-2222-2222-2222-222222222222","aid":"0","net":"xhttp","mode":"auto","host":"cdn.jp.net","path":"/xh","tls":"tls","sni":"jp-xhttp.example.net","alpn":"h2","fp":"firefox"}
    """.trimIndent()
    val parsedVmess = ConfigParser.parseSubscription("vmess://${b64(vmessXhttpJson)}", sourceLabel = "MatinGhanbari VLESS")
    assertEquals(1, parsedVmess.size)
    assertTrue(parsedVmess[0].isXhttp)
    assertEquals("auto", parsedVmess[0].params["mode"])
    assertEquals("cdn.jp.net", parsedVmess[0].params["host"])
    assertEquals("/xh", parsedVmess[0].params["path"])
    assertEquals("h2", parsedVmess[0].params["alpn"])
    assertEquals("firefox", parsedVmess[0].params["fp"])
    assertTrue(parsedVmess[0].protocolBadge.contains("XHTTP"))

    // Whitelist nodes are NOT flagged as suspiciously low ping (<18ms), carry WL badge,
    // and AutoFastest still picks confirmed verified foreign nodes ahead of whitelist nodes.
    val wlParsed = ConfigParser.parseSubscription(
      "vless://33333333-3333-3333-3333-333333333333@wl-edge.example.net:443?security=reality&sni=yandex.ru&pbk=pubKey#%F0%9F%87%A9%F0%9F%87%AA%20WL%20Node",
      sourceLabel = "Igareck White Lists Mobile",
      isWhitelistSource = true,
    ).single().copy(isAvailable = true, pingMs = 8L, verifyState = ServerVerifyState.VERIFIED, verifiedPingMs = 9L)
    assertTrue(wlParsed.isWhitelistSource)
    assertFalse(wlParsed.isSuspiciousLowPing)
    assertTrue(wlParsed.protocolBadge.contains("WL"))

    val foreignVerified = parsed[0].copy(
      isAvailable = true,
      pingMs = 65L,
      verifyState = ServerVerifyState.VERIFIED,
      verifiedPingMs = 95L,
    )
    val autoPick = AutoHopSelector.pickNextCandidate(
      servers = listOf(wlParsed, foreignVerified),
      strictCountryCode = null,
      excludedIds = emptySet(),
      isAutoFastest = true,
    )
    assertEquals("de-au1rxx.example.net", autoPick?.host)

    // Verify source priority order and deferred XHTTP analytics tracking
    val repo = ServerRepository()
    val aviaVerified = foreignVerified.copy(sourceLabel = "AviaMastersGH Verified")
    val luxSpeed = foreignVerified.copy(sourceLabel = "Luxxuria Speed Tested")
    val matinHy2 = parsed[1].copy(sourceLabel = "MatinGhanbari Hysteria2")
    val matinTrojan = parsed[2].copy(sourceLabel = "MatinGhanbari Trojan")
    val igareckGeneral = foreignVerified.copy(sourceLabel = "Igareck SS+All RUS")
    assertEquals(0, repo.feedPriorityRank(foreignVerified))
    assertTrue(repo.feedPriorityRank(foreignVerified) < repo.feedPriorityRank(aviaVerified))
    assertTrue(repo.feedPriorityRank(aviaVerified) < repo.feedPriorityRank(luxSpeed))
    assertTrue(repo.feedPriorityRank(luxSpeed) < repo.feedPriorityRank(matinHy2))
    assertTrue(repo.feedPriorityRank(matinHy2) < repo.feedPriorityRank(matinTrojan))
    assertTrue(repo.feedPriorityRank(matinTrojan) < repo.feedPriorityRank(wlParsed))
    assertTrue(repo.feedPriorityRank(wlParsed) < repo.feedPriorityRank(igareckGeneral))

    val analytics = ServerRepository.updateSourceAnalytics(
      previous = emptyMap(),
      outcomes = listOf(
        FeedFetchOutcome(
          feedId = "matin_vless",
          label = "MatinGhanbari VLESS",
          servers = listOf(foreignVerified),
          error = null,
          resolvedUrl = "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt",
          mirrorUsed = "raw",
          categoryTag = FeedCategory.GENERAL.tag,
          deferredXhttpCount = 14,
        ),
      ),
      nowMillis = 1_750_000_000_000L,
    )
    val matinEntry = analytics["matin_vless"]!!
    assertEquals(14, matinEntry.deferredXhttpCount)
    assertEquals("general", matinEntry.categoryTag)
    val uiState = ServerListUiState(sourceAnalytics = analytics.values.toList())
    assertEquals(14, uiState.deferredXhttpTotal)
  }

  @Test
  fun singBoxLx_xhttpExtraFieldsAlpnRealityMlkemFingerprintAndRecordFragment() {
    val fullExtra = """
      {
        "headers": {"User-Agent": "CustomUA/1.0", "X-Test": "ok"},
        "noGRPCHeader": true,
        "xPaddingBytes": "100-1000",
        "scMaxEachPostBytes": 1000000,
        "scMinPostsIntervalMs": "30-50",
        "xmux": {
          "maxConcurrency": "16-32",
          "hMaxReusableSecs": "1800-3000",
          "hKeepAlivePeriod": 45
        },
        "downloadSettings": {"address": "ignored.example.net", "port": 443}
      }
    """.trimIndent().replace("\n", "")
    val encodedExtra = java.net.URLEncoder.encode(fullExtra, "UTF-8").replace("+", "%20")
    val xhttpTlsH3 = ConfigParser.parseSubscription(
      "vless://22222222-2222-2222-2222-222222222222@xhttp-h3.example.net:443?security=tls&sni=xhttp-h3.example.net&alpn=h3%2Chttp%2F1.1&fp=edge&type=xhttp&host=edge.cdn.net&path=%2Fapi&extra=$encodedExtra#%F0%9F%87%A9%F0%9F%87%AA%20XHTTP%20H3",
    ).single()

    val xhttpRoot = Json.parseToJsonElement(SingBoxConfigBuilder.buildConfigJson(xhttpTlsH3)!!).jsonObject
    val xhttpOutbound = xhttpRoot["outbounds"]!!.jsonArray.first().jsonObject
    val xhttpTransport = xhttpOutbound["transport"]!!.jsonObject
    assertEquals("xhttp", xhttpTransport["type"]?.jsonPrimitive?.content)
    assertEquals("auto", xhttpTransport["mode"]?.jsonPrimitive?.content)
    assertEquals("edge.cdn.net", xhttpTransport["host"]?.jsonPrimitive?.content)
    assertEquals("/api", xhttpTransport["path"]?.jsonPrimitive?.content)
    assertEquals("true", xhttpTransport["no_grpc_header"]?.jsonPrimitive?.content)
    assertEquals("100-1000", xhttpTransport["x_padding_bytes"]?.jsonPrimitive?.content)
    assertEquals("1000000", xhttpTransport["sc_max_each_post_bytes"]?.jsonPrimitive?.content)
    assertEquals("30-50", xhttpTransport["sc_min_posts_interval_ms"]?.jsonPrimitive?.content)
    assertEquals("CustomUA/1.0", xhttpTransport["headers"]!!.jsonObject["User-Agent"]?.jsonPrimitive?.content)
    assertFalse("downloadSettings" in xhttpTransport)
    assertFalse("download_settings" in xhttpTransport)

    val xmux = xhttpTransport["xmux"]!!.jsonObject
    assertEquals("16-32", xmux["max_concurrency"]?.jsonPrimitive?.content)
    assertEquals("1800-3000", xmux["h_max_reusable_secs"]?.jsonPrimitive?.content)
    assertEquals("45", xmux["h_keep_alive_period"]?.jsonPrimitive?.content)

    val tlsH3 = xhttpOutbound["tls"]!!.jsonObject
    val alpnArray = tlsH3["alpn"]!!.jsonArray.map { it.jsonPrimitive.content }
    assertEquals(listOf("h3", "http/1.1"), alpnArray)
    // Non-REALITY TLS keeps requested uTLS fp & never sets record_fragment for REALITY setting
    assertEquals("edge", tlsH3["utls"]!!.jsonObject["fingerprint"]?.jsonPrimitive?.content)
    assertFalse("record_fragment" in tlsH3)

    // Zero sc_max_each_post_bytes must be dropped so sing-box-lx never panics
    val zeroRangeExtra = java.net.URLEncoder.encode("""{"scMaxEachPostBytes":"0-0"}""", "UTF-8")
    val zeroXhttp = ConfigParser.parseSubscription(
      "vless://22222222-2222-2222-2222-222222222222@zero-xhttp.example.net:443?security=tls&sni=zero-xhttp.example.net&type=xhttp&extra=$zeroRangeExtra#%F0%9F%87%AB%F0%9F%87%AE%20Zero",
    ).single()
    val zeroTransport = Json.parseToJsonElement(SingBoxConfigBuilder.buildSpeedTestConfigJson(zeroXhttp, 18080)!!)
      .jsonObject["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
    assertFalse("sc_max_each_post_bytes" in zeroTransport)

    // REALITY uTLS MLKEM768 fix: edge/ios/android/360/qq/empty map to "chrome" unless legacy enabled
    listOf("edge", "ios", "android", "360", "qq", "").forEach { badFp ->
      val fpParam = if (badFp.isNotEmpty()) "&fp=$badFp" else ""
      val node = ConfigParser.parseSubscription(
        "vless://22222222-2222-2222-2222-222222222222@r.example.net:443?security=reality&sni=www.apple.com&pbk=pubKey$fpParam&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20R",
      ).single()
      val tlsDefault = Json.parseToJsonElement(SingBoxConfigBuilder.buildConfigJson(node)!!)
        .jsonObject["outbounds"]!!.jsonArray.first().jsonObject["tls"]!!.jsonObject
      assertEquals("chrome", tlsDefault["utls"]!!.jsonObject["fingerprint"]?.jsonPrimitive?.content)
      assertFalse("record_fragment" in tlsDefault)

      val tlsFragmented = Json.parseToJsonElement(
        SingBoxConfigBuilder.buildConfigJson(node, realityRecordFragment = true)!!,
      ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["tls"]!!.jsonObject
      assertEquals("true", tlsFragmented["record_fragment"]?.jsonPrimitive?.content)
    }

    // Firefox stays firefox, and legacy opt-in preserves ios
    val iosNode = ConfigParser.parseSubscription(
      "vless://22222222-2222-2222-2222-222222222222@r-ios.example.net:443?security=reality&sni=www.apple.com&pbk=pubKey&fp=ios&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20R",
    ).single()
    val iosLegacyTls = Json.parseToJsonElement(
      SingBoxConfigBuilder.buildConfigJson(iosNode, keepLegacyRealityFingerprint = true)!!,
    ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["tls"]!!.jsonObject
    assertEquals("ios", iosLegacyTls["utls"]!!.jsonObject["fingerprint"]?.jsonPrimitive?.content)

    assertTrue(com.example.vpn.TapTunnelVpnService.isRealityHandshakeDrop("SOCKS server general failure | tls: EOF"))
    assertFalse(com.example.vpn.TapTunnelVpnService.isRealityHandshakeDrop("SocketTimeoutException: connect timed out"))
  }
}
