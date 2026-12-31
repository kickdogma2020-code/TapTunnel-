package com.example.servers.data

import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder

/**
 * Pure Kotlin Auto-Hop and "Next node" selection helper.
 *
 * Strictly enforces country isolation: when not in «Самый быстрый регион» mode, candidates
 * are picked **exclusively** from the chosen country (up to 15 nodes), never falling back
 * to other countries (e.g. `IO` or a cached `FR` node).
 */
object AutoHopSelector {

  const val MAX_COUNTRY_HOP_NODES = 15

  fun normalizeCountryCode(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }

  fun pickNextCandidate(
    servers: List<VpnServer>,
    strictCountryCode: String?,
    excludedIds: Set<String>,
    isAutoFastest: Boolean = normalizeCountryCode(strictCountryCode) == null,
  ): VpnServer? {
    val strictCountry = normalizeCountryCode(strictCountryCode)
    if (!isAutoFastest && strictCountry == null) return null

    val cleanPool = servers.filter { server ->
      server.id !in excludedIds &&
        !server.isRuRelay &&
        !server.countryCode.equals("RU", ignoreCase = true) &&
        server.verifyState != ServerVerifyState.TIMEOUT &&
        SingBoxConfigBuilder.isConfigSupported(server) &&
        (isAutoFastest || server.countryCode.equals(strictCountry, ignoreCase = true))
    }
    if (cleanPool.isEmpty()) return null

    val comparator = compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
      .thenByDescending { it.isReality }
      .thenByDescending { it.protocol == VpnProtocol.HYSTERIA2 }
      .thenBy { ConfigParser.isPlainWsTls(it) }
      .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE }

    return cleanPool.sortedWith(comparator).firstOrNull()
  }

  /**
   * Cycles up to [maxCountryNodes] (default `15`) strictly within the selected country when
   * [isAutoFastest] is `false`. Cross-country switching is allowed **only** when [isAutoFastest] is `true`.
   */
  fun pickNextServerInSelectedRegion(
    visibleServers: List<VpnServer>,
    currentServer: VpnServer?,
    selectedCountryCode: String?,
    isAutoFastest: Boolean,
    maxCountryNodes: Int = MAX_COUNTRY_HOP_NODES,
  ): VpnServer? {
    val supported = visibleServers.filter {
      SingBoxConfigBuilder.isConfigSupported(it) &&
        !it.isRuRelay &&
        !it.countryCode.equals("RU", ignoreCase = true)
    }
    if (supported.isEmpty()) return null

    if (isAutoFastest) {
      val pool = supported.filter { it.verifyState != ServerVerifyState.TIMEOUT }.ifEmpty { supported }
      if (pool.size <= 1) return pool.firstOrNull()?.takeIf { it.id != currentServer?.id }
      val currentIdx = pool.indexOfFirst { it.id == currentServer?.id }
      return if (currentIdx >= 0) pool[(currentIdx + 1) % pool.size] else pool.first()
    }

    val targetCountry = normalizeCountryCode(selectedCountryCode)
      ?: normalizeCountryCode(currentServer?.countryCode)
      ?: currentServer?.countryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
      ?: return null

    val sameCountry = supported.filter { it.countryCode.equals(targetCountry, ignoreCase = true) }
    if (sameCountry.isEmpty()) return null

    val nonTimeout = sameCountry.filter { it.verifyState != ServerVerifyState.TIMEOUT }
    val cappedPool = (if (nonTimeout.isNotEmpty()) nonTimeout else sameCountry)
      .take(maxCountryNodes.coerceAtLeast(1))

    if (cappedPool.size <= 1) {
      return cappedPool.firstOrNull()?.takeIf { it.id != currentServer?.id }
    }
    val currentIdx = cappedPool.indexOfFirst { it.id == currentServer?.id }
    return if (currentIdx >= 0) {
      cappedPool[(currentIdx + 1) % cappedPool.size]
    } else {
      cappedPool.first()
    }
  }

  fun noWorkingNodesInCountryMessage(countryCode: String): String {
    val countryName = GeoIpResolver.countryNameRu(countryCode)
    return "В стране $countryName сейчас нет рабочих узлов, выберите другую"
  }
}
