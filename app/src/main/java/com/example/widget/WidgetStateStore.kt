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
  val directIp: String = "",
  val directCountryCode: String = "",
  val directCountryLabel: String = "",
  val statusSubtitle: String = "Отключено",
  val topStatusText: String = "● Прямое",
  val ipDisplayText: String = "Отключено",
  val regionDisplayText: String = "Прямое соединение",
  val updatedAtMillis: Long = 0L,
)

object WidgetStateStore {
  private const val PREFS_NAME = "taptunnel_widget_prefs"
  private const val KEY_IS_CONNECTED = "is_connected"
  private const val KEY_IS_CONNECTING = "is_connecting"
  private const val KEY_IS_VERIFIED = "is_verified"
  private const val KEY_FLAG = "flag"
  private const val KEY_COUNTRY_LABEL = "country_label"
  private const val KEY_EXIT_IP = "exit_ip"
  private const val KEY_DIRECT_IP = "direct_ip"
  private const val KEY_DIRECT_COUNTRY_CODE = "direct_country_code"
  private const val KEY_DIRECT_COUNTRY_LABEL = "direct_country_label"
  private const val KEY_STATUS_SUBTITLE = "status_subtitle"
  private const val KEY_TOP_STATUS = "top_status_text"
  private const val KEY_IP_DISPLAY = "ip_display_text"
  private const val KEY_REGION_DISPLAY = "region_display_text"
  private const val KEY_UPDATED_AT = "updated_at_millis"
  private const val DIRECT_IP_MAX_AGE_MS = 10L * 60L * 1000L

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
      .putLong(KEY_UPDATED_AT, snapshot.updatedAtMillis.takeIf { it > 0L } ?: System.currentTimeMillis())
      .apply()
  }

  fun saveDirectGeo(
    context: Context,
    directIp: String,
    directCountryCode: String,
    directCountryLabel: String,
    timestampMillis: Long = System.currentTimeMillis(),
  ) {
    context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_DIRECT_IP, directIp.trim())
      .putString(KEY_DIRECT_COUNTRY_CODE, directCountryCode.trim().uppercase())
      .putString(KEY_DIRECT_COUNTRY_LABEL, directCountryLabel.trim())
      .putLong(KEY_UPDATED_AT, timestampMillis)
      .apply()
  }

  fun clearDirectGeo(context: Context) {
    context.applicationContext
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .remove(KEY_DIRECT_IP)
      .remove(KEY_DIRECT_COUNTRY_CODE)
      .remove(KEY_DIRECT_COUNTRY_LABEL)
      .apply()
  }

  fun load(context: Context, nowMillis: Long = System.currentTimeMillis()): WidgetStateSnapshot {
    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val flag = prefs.getString(KEY_FLAG, "⚡").orEmpty().ifBlank { "⚡" }
    val countryLabel = prefs.getString(KEY_COUNTRY_LABEL, "Самый быстрый").orEmpty().ifBlank { "Самый быстрый" }
    val isConnected = prefs.getBoolean(KEY_IS_CONNECTED, false)
    val isConnecting = prefs.getBoolean(KEY_IS_CONNECTING, false)
    val isVerified = prefs.getBoolean(KEY_IS_VERIFIED, false)
    val exitIp = prefs.getString(KEY_EXIT_IP, "").orEmpty()
    val updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L)
    val directFresh = updatedAt > 0L && (nowMillis - updatedAt) <= DIRECT_IP_MAX_AGE_MS
    val directIp = if (directFresh) prefs.getString(KEY_DIRECT_IP, "").orEmpty() else ""
    val directCode = if (directFresh) prefs.getString(KEY_DIRECT_COUNTRY_CODE, "").orEmpty() else ""
    val directLabel = if (directFresh) prefs.getString(KEY_DIRECT_COUNTRY_LABEL, "").orEmpty() else ""

    val savedIpDisplay = prefs.getString(KEY_IP_DISPLAY, "").orEmpty()
    val savedTopStatus = prefs.getString(KEY_TOP_STATUS, "").orEmpty()
    val persistedPhaseLabel = if (isConnecting &&
      (savedIpDisplay.startsWith("Переподключ") || savedTopStatus.contains("Переподключ"))
    ) {
      "Переподключение..."
    } else {
      ""
    }

    val freshTopStatus = formatTopStatus(
      connected = isConnected,
      connecting = isConnecting,
      isError = false,
      timeText = formatClock(nowMillis),
      phaseLabel = persistedPhaseLabel,
    )
    val defaultIpDisplay = formatIpDisplay(
      connected = isConnected,
      connecting = isConnecting,
      isError = false,
      cleanExitIp = exitIp,
      cleanDirectIp = directIp,
      phaseLabel = persistedPhaseLabel,
    )
    val defaultRegion = when {
      isConnected || isConnecting -> "$flag $countryLabel"
      directLabel.isNotBlank() -> "${codeToFlagSafe(directCode)} $directLabel"
      else -> "Прямое соединение"
    }
    return WidgetStateSnapshot(
      isConnected = isConnected,
      isConnecting = isConnecting,
      isVerified = isVerified,
      flag = flag,
      countryLabel = countryLabel,
      exitIp = exitIp,
      directIp = directIp,
      directCountryCode = directCode,
      directCountryLabel = directLabel,
      statusSubtitle = if (isConnected || isConnecting) {
        prefs.getString(KEY_STATUS_SUBTITLE, "Отключено").orEmpty().ifBlank { "Отключено" }
      } else {
        directIp.ifBlank { "Отключено" }
      },
      topStatusText = freshTopStatus,
      ipDisplayText = if (isConnecting) {
        savedIpDisplay.ifBlank { defaultIpDisplay }
      } else {
        defaultIpDisplay
      },
      regionDisplayText = if (isConnected || isConnecting) {
        prefs.getString(KEY_REGION_DISPLAY, defaultRegion).orEmpty().ifBlank { defaultRegion }
      } else {
        defaultRegion
      },
      updatedAtMillis = updatedAt,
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
    directIp: String? = null,
    directCountryCode: String? = null,
    directCountryLabel: String? = null,
  ): WidgetStateSnapshot {
    val connected = connectionState == VpnConnectionState.CONNECTED && isVerified
    val connecting = connectionState == VpnConnectionState.CONNECTING ||
      connectionState == VpnConnectionState.DISCONNECTING ||
      (connectionState == VpnConnectionState.CONNECTED && !isVerified)
    val isError = connectionState == VpnConnectionState.ERROR
    val cleanExitIp = if (connected || connecting) exitIp?.trim().orEmpty() else ""
    val cleanDirectIp = directIp?.trim().orEmpty()
    val cleanDirectCode = directCountryCode?.trim()?.uppercase().orEmpty()
    val cleanDirectLabel = directCountryLabel?.trim().orEmpty()
    val safeFlag = flag.ifBlank { "⚡" }
    val safeLabel = countryLabel.ifBlank { "Самый быстрый" }
    val phaseText = phaseLabel.trim().ifBlank { "Проверка узла…" }
    val subtitle = when {
      connected && cleanExitIp.isNotEmpty() -> {
        val codeSuffix = resolvedCountryCode?.trim()?.uppercase()?.takeIf { it.length == 2 }?.let { " $it" }.orEmpty()
        "$cleanExitIp$codeSuffix"
      }
      connected -> "Интернет работает"
      connecting && autoHopAttempt > 0 -> "$phaseText ($autoHopAttempt/$autoHopMaxAttempts)"
      connecting -> phaseText
      isError -> "Ошибка канала"
      cleanDirectIp.isNotEmpty() -> cleanDirectIp
      else -> "Отключено"
    }
    val timeText = formatClock(timestampMillis)
    val topStatus = formatTopStatus(
      connected = connected,
      connecting = connecting,
      isError = isError,
      timeText = timeText,
      phaseLabel = phaseLabel,
    )
    val ipDisplay = formatIpDisplay(
      connected = connected,
      connecting = connecting,
      isError = isError,
      cleanExitIp = cleanExitIp,
      cleanDirectIp = cleanDirectIp,
      phaseLabel = phaseLabel,
    )
    val regionText = when {
      connected -> "$safeFlag $safeLabel"
      connecting && phaseLabel.startsWith("Поиск") && safeLabel.contains("быстрый", ignoreCase = true) ->
        "🌐 Поиск по всем странам"
      connecting -> "$safeFlag $safeLabel"
      cleanDirectLabel.isNotBlank() -> "${codeToFlagSafe(cleanDirectCode)} $cleanDirectLabel"
      else -> "Прямое соединение"
    }
    return WidgetStateSnapshot(
      isConnected = connected,
      isConnecting = connecting,
      isVerified = isVerified,
      flag = safeFlag,
      countryLabel = safeLabel,
      exitIp = cleanExitIp,
      directIp = cleanDirectIp,
      directCountryCode = cleanDirectCode,
      directCountryLabel = cleanDirectLabel,
      statusSubtitle = subtitle,
      topStatusText = topStatus,
      ipDisplayText = ipDisplay,
      regionDisplayText = regionText,
      updatedAtMillis = timestampMillis,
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
    phaseLabel: String = "",
  ): String = when {
    connected -> "● VPN • $timeText"
    connecting && phaseLabel.startsWith("Переподключение") -> "● Переподключение • $timeText"
    connecting -> "● Поиск • $timeText"
    isError -> "● Ошибка • $timeText"
    else -> "● Прямое • $timeText"
  }

  private fun formatIpDisplay(
    connected: Boolean,
    connecting: Boolean,
    isError: Boolean,
    cleanExitIp: String,
    cleanDirectIp: String = "",
    phaseLabel: String = "",
  ): String = when {
    connected && cleanExitIp.isNotEmpty() -> cleanExitIp
    connected -> "IP скрыт"
    connecting && phaseLabel.startsWith("Переподключение") -> "Переподключение..."
    connecting && phaseLabel.startsWith("Поиск") -> "Поиск…"
    connecting && phaseLabel.startsWith("Проверка") -> "Проверка…"
    connecting -> "Подключение…"
    isError -> "Ошибка"
    cleanDirectIp.isNotEmpty() -> cleanDirectIp
    else -> "Отключено"
  }

  private fun codeToFlagSafe(countryCode: String): String {
    val upper = countryCode.trim().uppercase()
    if (upper.length != 2 || !upper.all { it in 'A'..'Z' }) return "🌐"
    val first = Character.codePointAt(upper, 0) - 0x41 + 0x1F1E6
    val second = Character.codePointAt(upper, 1) - 0x41 + 0x1F1E6
    return String(Character.toChars(first)) + String(Character.toChars(second))
  }
}
