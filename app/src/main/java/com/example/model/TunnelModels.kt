package com.example.model

enum class VpnConnectionState {
  DISCONNECTED,
  CONNECTING,
  CONNECTED,
  DISCONNECTING,
  ERROR,
}

enum class LogLevel {
  INFO,
  WARN,
  ERROR,
}

enum class LogSource(val label: String) {
  APP("APP"),
  SING_BOX("sing-box"),
}

data class DiagnosticLogEntry(
  val id: Long,
  val timestampMillis: Long,
  val level: LogLevel,
  val message: String,
  val source: LogSource = LogSource.APP,
  val attemptId: Long? = null,
  val category: String? = null,
)

data class RegionOption(
  val code: String,
  val label: String,
  val subtitle: String,
  val flagEmoji: String,
)

data class TunnelSettings(
  val selectedRegionCode: String = "",
  val customConfigJson: String = "",
  val splitTunnelBypassSelf: Boolean = true,
  val mtu: Int = DEFAULT_MTU,
  val dnsServer: String = DEFAULT_DNS_SERVER,
  val tunStack: String = DEFAULT_TUN_STACK,
  val debugLoggingEnabled: Boolean = false,
  val keepLegacyRealityFingerprint: Boolean = false,
  val realityRecordFragment: Boolean = false,
) {
  companion object {
    const val DEFAULT_MTU = 1400
    const val MIN_MTU = 1280
    const val MAX_MTU = 1500
    const val DEFAULT_DNS_SERVER = "1.1.1.1"
    const val DEFAULT_TUN_STACK = "mixed"
  }
}

data class SearchProgressState(
  val targetRegionName: String = "",
  val targetCountryCode: String? = null,
  val checkedCount: Int = 0,
  val totalCount: Int = 0,
  val attemptIndex: Int = 0,
  val attemptTotal: Int = 0,
)

data class TunnelUiState(
  val connectionState: VpnConnectionState = VpnConnectionState.DISCONNECTED,
  val attemptId: Long = 0L,
  val phaseLabel: String = "",
  val connectedSinceMillis: Long? = null,
  val elapsedSeconds: Long = 0L,
  val activeRegionCode: String = "",
  val socksProxyPort: Int = 0,
  val httpProxyPort: Int = 0,
  val bytesSent: Long = 0L,
  val bytesReceived: Long = 0L,
  val uploadSpeedBytesPerSec: Long = 0L,
  val downloadSpeedBytesPerSec: Long = 0L,
  val pingMs: Long? = null,
  val availableRegionCodes: List<String> = emptyList(),
  val isChannelVerified: Boolean = false,
  val autoHopAttempt: Int = 0,
  val autoHopMaxAttempts: Int = 8,
  val probeChecked: Int = 0,
  val probeTotal: Int = 0,
  val searchProgress: SearchProgressState = SearchProgressState(),
  val exitIp: String? = null,
  val resolvedCountryCode: String? = null,
  val resolvedCountryFlag: String? = null,
  val activeCountryCode: String? = null,
  val activeCountryFlag: String = "",
  val activeRegionName: String = "",
  val probingLabel: String = "",
  val errorMessage: String? = null,
  val statusMessage: String = "Готов к подключению одним касанием",
)

data class AutoHopTimeoutEvent(
  val serverId: String,
  val attempt: Int,
  val maxAttempts: Int,
  val generation: Long,
  val strictCountryCode: String? = null,
)

data class AutoHopSwitchedEvent(
  val server: com.example.servers.model.VpnServer,
  val attempt: Int,
  val maxAttempts: Int,
  val generation: Long,
  val fromWatchdog: Boolean = false,
)

data class ChannelVerifiedEvent(
  val serverId: String,
  val pingMs: Long,
  val exitIp: String?,
  val generation: Long,
)

object KnownRegions {
  val defaults: List<RegionOption> = listOf(
    RegionOption("", "Оптимальный узел", "Автоматический выбор зарубежного сервера", "⚡"),
    RegionOption("DE", "Германия", "Франкфурт", "🇩🇪"),
    RegionOption("NL", "Нидерланды", "Амстердам", "🇳🇱"),
    RegionOption("FI", "Финляндия", "Хельсинки", "🇫🇮"),
    RegionOption("SE", "Швеция", "Стокгольм", "🇸🇪"),
    RegionOption("CH", "Швейцария", "Цюрих", "🇨🇭"),
    RegionOption("GB", "Великобритания", "Лондон / Манчестер", "🇬🇧"),
    RegionOption("FR", "Франция", "Париж", "🇫🇷"),
    RegionOption("US", "США", "Северная Америка", "🇺🇸"),
    RegionOption("CA", "Канада", "Торонто", "🇨🇦"),
    RegionOption("JP", "Япония", "Токио", "🇯🇵"),
    RegionOption("SG", "Сингапур", "Азиатско-Тихоокеанский регион", "🇸🇬"),
  )

  fun findByCode(code: String): RegionOption {
    val normalized = code.trim().uppercase()
    if (normalized.isEmpty()) return defaults.first()
    return defaults.firstOrNull { it.code == normalized }
      ?: RegionOption(
        code = normalized,
        label = normalized,
        subtitle = "Узел sing-box",
        flagEmoji = countryCodeToFlag(normalized),
      )
  }

  private fun countryCodeToFlag(countryCode: String): String {
    if (countryCode.length != 2 || !countryCode.all { it in 'A'..'Z' }) return "🌐"
    val first = Character.codePointAt(countryCode, 0) - 0x41 + 0x1F1E6
    val second = Character.codePointAt(countryCode, 1) - 0x41 + 0x1F1E6
    return String(Character.toChars(first)) + String(Character.toChars(second))
  }
}
