package com.example.servers.data

import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.servers.vpn.SingBoxConfigBuilder

data class ManualStepSelection(
  val server: VpnServer,
  val nextIndex: Int,
  val skippedIds: Set<String>,
)

/**
 * Pure Kotlin Auto-Hop and "Next node" selection helper.
 *
 * - Strictly enforces country isolation: when not in «Самый быстрый регион» mode, candidates
 *   are picked **exclusively** from the chosen country (up to 15 nodes), never falling back
 *   to other countries.
 * - In «Самый быстрый регион» mode (`isAutoFastest = true`), expands up to 25 attempts and
 *   strictly restricts candidates to **VLESS • REALITY** and **Hysteria2** (excluding VMESS/WS/TLS).
 * - Deduplicates against [excludedIds] using both `server.id` and `server.endpointKey` (`host:port`).
 */
object AutoHopSelector {

  const val MAX_COUNTRY_HOP_NODES = 15
  const val MAX_AUTO_FASTEST_HOP_ATTEMPTS = 25

  fun normalizeCountryCode(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }

  fun isAutoFastestPreferredProtocol(server: VpnServer): Boolean =
    server.isReality || server.protocol == VpnProtocol.HYSTERIA2

  private fun isExcluded(server: VpnServer, excludedKeys: Set<String>): Boolean =
    server.id in excludedKeys ||
      (server.uniqueConnectionKey.isNotBlank() && server.uniqueConnectionKey in excludedKeys) ||
      (server.endpointKey.isNotBlank() && server.endpointKey in excludedKeys)

  private fun protocolRank(server: VpnServer): Int = when {
    server.isReality -> 0
    server.protocol == VpnProtocol.HYSTERIA2 -> 1
    ConfigParser.isPlainWsTls(server) -> 5
    server.protocol == VpnProtocol.TROJAN -> 2
    server.protocol == VpnProtocol.VLESS -> 3
    else -> 4
  }

  /**
   * Stable country-level ordering matching [com.example.servers.model.ServerListUiState.regionGroups].
   * Keeps #1, #2, #3... numbering deterministic even when nodes transition to [ServerVerifyState.TIMEOUT].
   */
  val countryStableComparator: Comparator<VpnServer> =
    compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
      .thenBy { it.isConfirmedRuExit }
      .thenBy { it.isSlowSpeed }
      .thenBy {
        if (it.verifyState == ServerVerifyState.VERIFIED) it.verifiedPingMs ?: Long.MAX_VALUE
        else Long.MAX_VALUE
      }
      .thenByDescending { it.effectiveSpeedKbps ?: -1L }
      .thenBy { it.isSuspiciousLowPing }
      .thenBy { protocolRank(it) }
      .thenBy { it.pingMs ?: Long.MAX_VALUE }
      .thenBy { it.id }

  fun pickNextCandidate(
    servers: List<VpnServer>,
    strictCountryCode: String?,
    excludedIds: Set<String>,
    isAutoFastest: Boolean = normalizeCountryCode(strictCountryCode) == null,
    cooldownPenalty: (VpnServer) -> Int = { NodeCooldownStore.instance().sortPenalty(it.uniqueConnectionKey) },
  ): VpnServer? {
    val strictCountry = normalizeCountryCode(strictCountryCode)
    if (!isAutoFastest && strictCountry == null) return null

    val cleanPool = servers.filter { server ->
      !isExcluded(server, excludedIds) &&
        !server.isRuRelay &&
        !server.countryCode.equals("RU", ignoreCase = true) &&
        server.verifyState != ServerVerifyState.TIMEOUT &&
        SingBoxConfigBuilder.isConfigSupported(server) &&
        (!isAutoFastest || isAutoFastestPreferredProtocol(server)) &&
        (isAutoFastest || server.effectiveCountryCode.equals(strictCountry, ignoreCase = true) ||
          server.countryCode.equals(strictCountry, ignoreCase = true))
    }
    if (cleanPool.isEmpty()) return null

    val comparator = compareBy<VpnServer> { cooldownPenalty(it) }
      .thenBy { isAutoFastest && it.isConfirmedRuExit }
      .thenByDescending { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit && !it.isWhitelistSource }
      .thenByDescending { it.verifyState == ServerVerifyState.VERIFIED && !it.isConfirmedRuExit }
      .thenBy { isAutoFastest && it.isWhitelistSource }
      .thenBy { it.isSlowSpeed }
      .thenBy { it.isSuspiciousLowPing }
      .thenByDescending { it.isReality }
      .thenByDescending { it.protocol == VpnProtocol.HYSTERIA2 }
      .thenBy { ConfigParser.isPlainWsTls(it) }
      .thenBy { it.verifiedPingMs ?: it.pingMs ?: Long.MAX_VALUE }
      .thenByDescending { it.effectiveSpeedKbps ?: -1L }

    return cleanPool.sortedWith(comparator).firstOrNull()
  }

  /**
   * Cycles strictly to `currentIndex + 1` (up to [maxCountryNodes] = `15` within the selected country,
   * or up to [maxAutoFastestNodes] = `25` Reality/Hysteria2 nodes in «Самый быстрый регион»).
   * Always skips any node whose `id` or `host:port` ([VpnServer.endpointKey]) is in [sessionFailedIds].
   */
  fun pickNextStepInSelectedRegion(
    visibleServers: List<VpnServer>,
    currentServer: VpnServer?,
    selectedCountryCode: String?,
    isAutoFastest: Boolean,
    maxCountryNodes: Int = MAX_COUNTRY_HOP_NODES,
    sessionFailedIds: Set<String> = emptySet(),
    maxAutoFastestNodes: Int = MAX_AUTO_FASTEST_HOP_ATTEMPTS,
  ): ManualStepSelection? {
    val supported = visibleServers.filter {
      SingBoxConfigBuilder.isConfigSupported(it) &&
        !it.isRuRelay &&
        !it.countryCode.equals("RU", ignoreCase = true) &&
        !isExcluded(it, sessionFailedIds)
    }
    if (supported.isEmpty()) return null

    if (isAutoFastest) {
      val autoPool = supported
        .filter { isAutoFastestPreferredProtocol(it) }
        .take(maxAutoFastestNodes.coerceAtLeast(1))
      if (autoPool.isEmpty()) return null
      val currentIdx = autoPool.indexOfFirst { it.id == currentServer?.id }
      if (autoPool.size <= 1) {
        val single = autoPool.firstOrNull()?.takeIf { it.id != currentServer?.id } ?: return null
        return ManualStepSelection(server = single, nextIndex = 0, skippedIds = emptySet())
      }
      val nextIdx = if (currentIdx >= 0) (currentIdx + 1) % autoPool.size else 0
      val picked = autoPool[nextIdx]
      val skipped = if (nextIdx > 0) {
        autoPool.subList(0, nextIdx).flatMap { listOfNotNull(it.id, it.uniqueConnectionKey.ifBlank { null }, it.endpointKey.ifBlank { null }) }.toSet()
      } else {
        emptySet()
      }
      return ManualStepSelection(server = picked, nextIndex = nextIdx, skippedIds = skipped)
    }

    val targetCountry = normalizeCountryCode(selectedCountryCode)
      ?: normalizeCountryCode(currentServer?.countryCode)
      ?: currentServer?.countryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
      ?: return null

    val cappedPool = supported
      .filter { it.countryCode.equals(targetCountry, ignoreCase = true) }
      .sortedWith(countryStableComparator)
      .take(maxCountryNodes.coerceAtLeast(1))

    if (cappedPool.isEmpty()) return null
    if (cappedPool.size <= 1) {
      val single = cappedPool.firstOrNull()?.takeIf { it.id != currentServer?.id } ?: return null
      return ManualStepSelection(server = single, nextIndex = 0, skippedIds = emptySet())
    }

    val currentIdx = cappedPool.indexOfFirst { it.id == currentServer?.id }
    val nextIdx = if (currentIdx >= 0) (currentIdx + 1) % cappedPool.size else 0
    val picked = cappedPool[nextIdx]
    val skipped = if (nextIdx > 0) {
      cappedPool.subList(0, nextIdx).flatMap { listOfNotNull(it.id, it.uniqueConnectionKey.ifBlank { null }, it.endpointKey.ifBlank { null }) }.toSet()
    } else {
      emptySet()
    }
    return ManualStepSelection(server = picked, nextIndex = nextIdx, skippedIds = skipped)
  }

  fun pickNextServerInSelectedRegion(
    visibleServers: List<VpnServer>,
    currentServer: VpnServer?,
    selectedCountryCode: String?,
    isAutoFastest: Boolean,
    maxCountryNodes: Int = MAX_COUNTRY_HOP_NODES,
    sessionFailedIds: Set<String> = emptySet(),
  ): VpnServer? = pickNextStepInSelectedRegion(
    visibleServers = visibleServers,
    currentServer = currentServer,
    selectedCountryCode = selectedCountryCode,
    isAutoFastest = isAutoFastest,
    maxCountryNodes = maxCountryNodes,
    sessionFailedIds = sessionFailedIds,
  )?.server

  fun noWorkingNodesInCountryMessage(countryCode: String): String {
    val countryName = GeoIpResolver.countryNameRu(countryCode)
    return "В стране $countryName сейчас нет рабочих узлов, выберите другую"
  }
}
