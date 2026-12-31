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
      .apply()
  }

  fun load(context: Context): WidgetStateSnapshot {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return WidgetStateSnapshot(
      isConnected = prefs.getBoolean(KEY_IS_CONNECTED, false),
      isConnecting = prefs.getBoolean(KEY_IS_CONNECTING, false),
      isVerified = prefs.getBoolean(KEY_IS_VERIFIED, false),
      flag = prefs.getString(KEY_FLAG, "⚡").orEmpty().ifBlank { "⚡" },
      countryLabel = prefs.getString(KEY_COUNTRY_LABEL, "Самый быстрый").orEmpty().ifBlank { "Самый быстрый" },
      exitIp = prefs.getString(KEY_EXIT_IP, "").orEmpty(),
      statusSubtitle = prefs.getString(KEY_STATUS_SUBTITLE, "Отключено").orEmpty().ifBlank { "Отключено" },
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
    return WidgetStateSnapshot(
      isConnected = connected,
      isConnecting = connecting,
      isVerified = isVerified,
      flag = flag.ifBlank { "⚡" },
      countryLabel = countryLabel.ifBlank { "Самый быстрый" },
      exitIp = cleanIp,
      statusSubtitle = subtitle,
    )
  }
}
