package com.example.ui.components

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Formatters {

  fun formatDuration(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    val hours = safe / 3600L
    val minutes = (safe % 3600L) / 60L
    val seconds = safe % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
  }

  fun formatBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
      b < 1024L -> "$b Б"
      b < 1024L * 1024L -> String.format(Locale.US, "%.1f КБ", b / 1024.0)
      b < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f МБ", b / (1024.0 * 1024.0))
      else -> String.format(Locale.US, "%.2f ГБ", b / (1024.0 * 1024.0 * 1024.0))
    }
  }

  fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/с"

  fun formatLogTime(timestampMillis: Long): String {
    val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)
    return formatter.format(Date(timestampMillis))
  }
}
