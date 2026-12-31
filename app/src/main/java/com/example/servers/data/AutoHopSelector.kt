package com.example.servers.data

import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder

/**
 * Pure Kotlin Auto-Hop candidate selection helper.
 *
 * Strictly enforces country isolation: when [strictCountryCode] is specified, candidates
 * are picked **exclusively** from that country (never falling back to other countries).
 * Cross-country switching is allowed **only** when [strictCountryCode] is `null`
 * (the «Самый быстрый регион» mode).
 */
object AutoHopSelector {

  fun normalizeCountryCode(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }

  fun pickNextCandidate(
    servers: List<VpnServer>,
    strictCountryCode: String?,
    excludedIds: Set<String>,
  ): VpnServer? {
    val strictCountry = normalizeCountryCode(strictCountryCode)
    val cleanPool = servers.filter { server ->
      server.id !in excludedIds &&
        !server.isRuRelay &&
        !server.countryCode.equals("RU", ignoreCase = true) &&
        server.verifyState != ServerVerifyState.TIMEOUT &&
        SingBoxConfigBuilder.isConfigSupported(server) &&
        (strictCountry == null || server.countryCode.equals(strictCountry, ignoreCase = true))
    }
    if (cleanPool.isEmpty()) return null

    val comparator = compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
      .thenByDescending { it.isReality }
      .thenByDescending { it.protocol == VpnProtocol.HYSTERIA2 }
      .thenBy { ConfigParser.isPlainWsTls(it) }
      .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE }

    return cleanPool.sortedWith(comparator).firstOrNull()
  }

  fun noWorkingNodesInCountryMessage(countryCode: String): String {
    val countryName = GeoIpResolver.countryNameRu(countryCode)
    return "В стране $countryName сейчас нет рабочих узлов, выберите другую"
  }
}
