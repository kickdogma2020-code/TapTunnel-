package com.example.widget

import android.content.Context
import com.example.model.VpnConnectionState

data class WidgetStateSnapshot(
  val isConnected: Boolean = false,
  val isConnecting: Boolean = false,
  val isVerified: Boolean = false,
  val flag: String = "⚡",
  val countryLabel: String = "Самый быстрый",
  val exitIp: String = "",
  val statusSubtitle: String = "Отключено",
  val topStatusText: String = "Выкл",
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
  ): WidgetStateSnapshot {
    val connected = connectionState == VpnConnectionState.CONNECTED
    val connecting = connectionState == VpnConnectionState.CONNECTING ||
      connectionState == VpnConnectionState.DISCONNECTING
    val cleanIp = exitIp?.trim().orEmpty()
    val safeFlag = flag.ifBlank { "⚡" }
    val safeLabel = countryLabel.ifBlank { "Самый быстрый" }
    val subtitle = when {
      connected && cleanIp.isNotEmpty() -> cleanIp
      connected && isVerified -> "Интернет работает"
      connected && autoHopAttempt > 0 -> "Подбор $autoHopAttempt/$autoHopMaxAttempts"
      connected -> "Защищено"
      connecting && autoHopAttempt > 0 -> "Подбор $autoHopAttempt/$autoHopMaxAttempts"
      connecting -> "Подключение…"
      connectionState == VpnConnectionState.ERROR -> "Ошибка канала"
      else -> "Отключено"
    }
    val topStatus = formatTopStatus(
      connected = connected,
      connecting = connecting,
      isError = connectionState == VpnConnectionState.ERROR,
      cleanIp = cleanIp,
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
      regionDisplayText = "$safeFlag $safeLabel",
    )
  }

  private fun formatTopStatus(
    connected: Boolean,
    connecting: Boolean,
    isError: Boolean,
    cleanIp: String,
  ): String = when {
    connected && cleanIp.isNotEmpty() -> "VPN $cleanIp"
    connected -> "VPN"
    connecting -> "Подкл…"
    isError -> "Ошибка"
    else -> "Выкл"
  }
}
