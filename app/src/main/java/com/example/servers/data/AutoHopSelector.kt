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
 * Strictly enforces country isolation: when not in «Самый быстрый регион» mode, candidates
 * are picked **exclusively** from the chosen country (up to 15 nodes), never falling back
 * to other countries (e.g. `IO` or a cached `FR` node).
 */
object AutoHopSelector {

  const val MAX_COUNTRY_HOP_NODES = 15

  fun normalizeCountryCode(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }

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
    compareByDescending<VpnServer> { it.verifyState == ServerVerifyState.VERIFIED }
      .thenBy {
        if (it.verifyState == ServerVerifyState.VERIFIED) it.verifiedPingMs ?: Long.MAX_VALUE
        else Long.MAX_VALUE
      }
      .thenBy { protocolRank(it) }
      .thenBy { it.pingMs ?: Long.MAX_VALUE }
      .thenBy { it.id }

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
   * Cycles strictly to `currentIndex + 1` (up to [maxCountryNodes], default `15`) within the
   * selected country when [isAutoFastest] is `false`. Cross-country switching is allowed **only**
   * when [isAutoFastest] is `true`.
   *
   * Also returns [ManualStepSelection.skippedIds] containing earlier nodes (`0 until nextIndex`)
   * so Auto-Hop starting from the selected node advances forward instead of jumping back to `#1`.
   */
  fun pickNextStepInSelectedRegion(
    visibleServers: List<VpnServer>,
    currentServer: VpnServer?,
    selectedCountryCode: String?,
    isAutoFastest: Boolean,
    maxCountryNodes: Int = MAX_COUNTRY_HOP_NODES,
  ): ManualStepSelection? {
    val supported = visibleServers.filter {
      SingBoxConfigBuilder.isConfigSupported(it) &&
        !it.isRuRelay &&
        !it.countryCode.equals("RU", ignoreCase = true)
    }
    if (supported.isEmpty()) return null

    if (isAutoFastest) {
      val currentIdx = supported.indexOfFirst { it.id == currentServer?.id }
      if (supported.size <= 1) {
        val single = supported.firstOrNull()?.takeIf { it.id != currentServer?.id } ?: return null
        return ManualStepSelection(server = single, nextIndex = 0, skippedIds = emptySet())
      }
      val nextIdx = if (currentIdx >= 0) (currentIdx + 1) % supported.size else 0
      val picked = supported[nextIdx]
      val skipped = if (nextIdx > 0) {
        supported.subList(0, nextIdx).map { it.id }.toSet()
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
      cappedPool.subList(0, nextIdx).map { it.id }.toSet()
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
  ): VpnServer? = pickNextStepInSelectedRegion(
    visibleServers = visibleServers,
    currentServer = currentServer,
    selectedCountryCode = selectedCountryCode,
    isAutoFastest = isAutoFastest,
    maxCountryNodes = maxCountryNodes,
  )?.server

  fun noWorkingNodesInCountryMessage(countryCode: String): String {
    val countryName = GeoIpResolver.countryNameRu(countryCode)
    return "В стране $countryName сейчас нет рабочих узлов, выберите другую"
  }
}
