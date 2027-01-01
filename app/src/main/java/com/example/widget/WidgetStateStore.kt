package com.example.widget

import android.content.Context
import com.example.model.VpnConnectionState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WidgetStateSnapshot(
  val isConnected: Boolean = false,
  val isConnecting: Boolean = false,
  val isVerified: Boolean = false,
  val flag: String = "⚡",
  val countryLabel: String = "Самый быстрый",
  val exitIp: String = "",
  val statusSubtitle: String = "Отключено",
  val topStatusText: String = "• Выкл",
  val ipDisplayText: String = "Отключено",
  val regionDisplayText: String = "⚡ Самый быстрый",
)

object WidgetStateStore {
  private const val PREFS_NAME = "taptunnel_widget_prefs"
  private const val KEY_IS_CONNECTED = "is_connected"
  private const val KEY_IS_CONNECTING = "is_connecting"
  private const val KEY_IS_VERIFIED = "is_verified"
  private const val KEY_FLAG = "flag"
  private const val KEY_COUNTRY_LABEL = "country_label"
  private const val KEY_EXIT_IP = "exit_ip"
  private const val KEY_STATUS_SUBTITLE = "status_subtitle"
  private const val KEY_TOP_STATUS = "top_status_text"
  private const val KEY_IP_DISPLAY = "ip_display_text"
  private const val KEY_REGION_DISPLAY = "region_display_text"

  fun save(context: Context, snapshot: WidgetStateSnapshot) {
    context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_IS_CONNECTED, snapshot.isConnected)
      .putBoolean(KEY_IS_CONNECTING, snapshot.isConnecting)
      .putBoolean(KEY_IS_VERIFIED, snapshot.isVerified)
      .putString(KEY_FLAG, snapshot.flag)
      .putString(KEY_COUNTRY_LABEL, snapshot.countryLabel)
      .putString(KEY_EXIT_IP, snapshot.exitIp)
      .putString(KEY_STATUS_SUBTITLE, snapshot.statusSubtitle)
      .putString(KEY_TOP_STATUS, snapshot.topStatusText)
      .putString(KEY_IP_DISPLAY, snapshot.ipDisplayText)
      .putString(KEY_REGION_DISPLAY, snapshot.regionDisplayText)
      .apply()
  }

  fun load(context: Context): WidgetStateSnapshot {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val flag = prefs.getString(KEY_FLAG, "⚡").orEmpty().ifBlank { "⚡" }
    val countryLabel = prefs.getString(KEY_COUNTRY_LABEL, "Самый быстрый").orEmpty().ifBlank { "Самый быстрый" }
    val isConnected = prefs.getBoolean(KEY_IS_CONNECTED, false)
    val isConnecting = prefs.getBoolean(KEY_IS_CONNECTING, false)
    val exitIp = prefs.getString(KEY_EXIT_IP, "").orEmpty()
    val defaultTopStatus = formatTopStatus(
      connected = isConnected,
      connecting = isConnecting,
      isError = false,
      timeText = formatClock(System.currentTimeMillis()),
    )
    val defaultIpDisplay = formatIpDisplay(
      connected = isConnected,
      connecting = isConnecting,
      isError = false,
      cleanIp = exitIp,
    )
    return WidgetStateSnapshot(
      isConnected = isConnected,
      isConnecting = isConnecting,
      isVerified = prefs.getBoolean(KEY_IS_VERIFIED, false),
      flag = flag,
      countryLabel = countryLabel,
      exitIp = exitIp,
      statusSubtitle = prefs.getString(KEY_STATUS_SUBTITLE, "Отключено").orEmpty().ifBlank { "Отключено" },
      topStatusText = prefs.getString(KEY_TOP_STATUS, defaultTopStatus).orEmpty().ifBlank { defaultTopStatus },
      ipDisplayText = prefs.getString(KEY_IP_DISPLAY, defaultIpDisplay).orEmpty().ifBlank { defaultIpDisplay },
      regionDisplayText = prefs.getString(KEY_REGION_DISPLAY, "$flag $countryLabel").orEmpty().ifBlank { "$flag $countryLabel" },
    )
  }

  fun fromTunnelState(
    connectionState: VpnConnectionState,
    isVerified: Boolean,
    autoHopAttempt: Int,
    autoHopMaxAttempts: Int,
    flag: String,
    countryLabel: String,
    exitIp: String?,
    timestampMillis: Long = System.currentTimeMillis(),
    phaseLabel: String = "",
    resolvedCountryCode: String? = null,
  ): WidgetStateSnapshot {
    val connected = connectionState == VpnConnectionState.CONNECTED && isVerified
    val connecting = connectionState == VpnConnectionState.CONNECTING ||
      connectionState == VpnConnectionState.DISCONNECTING ||
      (connectionState == VpnConnectionState.CONNECTED && !isVerified)
    val isError = connectionState == VpnConnectionState.ERROR
    val cleanIp = exitIp?.trim().orEmpty()
    val safeFlag = flag.ifBlank { "⚡" }
    val safeLabel = countryLabel.ifBlank { "Самый быстрый" }
    val phaseText = phaseLabel.trim().ifBlank { "Проверка узла…" }
    val subtitle = when {
      connected && cleanIp.isNotEmpty() -> {
        val codeSuffix = resolvedCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }?.let { " $it" }.orEmpty()
        "$cleanIp$codeSuffix"
      }
      connected -> "Интернет работает"
      connecting && autoHopAttempt > 0 -> "$phaseText ($autoHopAttempt/$autoHopMaxAttempts)"
      connecting -> phaseText
      isError -> "Ошибка канала"
      else -> "Отключено"
    }
    val timeText = formatClock(timestampMillis)
    val topStatus = formatTopStatus(
      connected = connected,
      connecting = connecting,
      isError = isError,
      timeText = timeText,
    )
    val ipDisplay = formatIpDisplay(
      connected = connected,
      connecting = connecting,
      isError = isError,
      cleanIp = cleanIp,
      phaseLabel = phaseLabel,
    )
    return WidgetStateSnapshot(
      isConnected = connected,
      isConnecting = connecting,
      isVerified = isVerified,
      flag = safeFlag,
      countryLabel = safeLabel,
      exitIp = cleanIp,
      statusSubtitle = subtitle,
      topStatusText = topStatus,
      ipDisplayText = ipDisplay,
      regionDisplayText = "$safeFlag $safeLabel",
    )
  }

  internal fun formatClock(timestampMillis: Long): String {
    val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
    return formatter.format(Date(timestampMillis))
  }

  private fun formatTopStatus(
    connected: Boolean,
    connecting: Boolean,
    isError: Boolean,
    timeText: String,
  ): String = when {
    connected -> "• VPN • $timeText"
    connecting -> "• Поиск • $timeText"
    isError -> "• Ошибка • $timeText"
    else -> "• Выкл • $timeText"
  }

  private fun formatIpDisplay(
    connected: Boolean,
    connecting: Boolean,
    isError: Boolean,
    cleanIp: String,
    phaseLabel: String = "",
  ): String = when {
    connected && cleanIp.isNotEmpty() -> cleanIp
    connected -> "Подключено"
    connecting && phaseLabel.startsWith("Поиск") -> "Поиск…"
    connecting && phaseLabel.startsWith("Проверка") -> "Проверка…"
    connecting -> "Подкл…"
    isError -> "Ошибка"
    else -> "Отключено"
  }
}
