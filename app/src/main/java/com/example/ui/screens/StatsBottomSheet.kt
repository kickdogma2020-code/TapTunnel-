package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.ui.components.Formatters
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsBottomSheet(
  tunnelState: TunnelUiState,
  settings: TunnelSettings,
  regionDisplay: String,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val isConnected = tunnelState.connectionState == VpnConnectionState.CONNECTED && tunnelState.isChannelVerified
  val isConnecting = tunnelState.connectionState == VpnConnectionState.CONNECTING ||
    (tunnelState.connectionState == VpnConnectionState.CONNECTED && !tunnelState.isChannelVerified)

  val statusColor = when {
    isConnected -> EmeraldSignal
    isConnecting -> AmberPulse
    tunnelState.connectionState == VpnConnectionState.ERROR -> CoralAlert
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }
  val statusLabel = when {
    isConnected -> "Канал проверен"
    isConnecting -> tunnelState.phaseLabel.ifBlank { "Проверка узла…" }
    tunnelState.connectionState == VpnConnectionState.ERROR -> "Ошибка"
    else -> "Отключено"
  }

  val pingColor = when (val ping = tunnelState.pingMs) {
    null -> MaterialTheme.colorScheme.onSurfaceVariant
    in 0..79 -> EmeraldSignal
    in 80..180 -> AmberPulse
    else -> CoralAlert
  }
  val pingText = tunnelState.pingMs?.let { "$it мс" } ?: "—"

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = MaterialTheme.colorScheme.surface,
    contentColor = MaterialTheme.colorScheme.onSurface,
    tonalElevation = 0.dp,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .padding(horizontal = 20.dp)
        .padding(bottom = 24.dp)
        .testTag("stats_bottom_sheet"),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Статистика",
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = buildString {
              append(regionDisplay)
              val shownCode = tunnelState.resolvedCountryCode?.takeIf { it.isNotBlank() }
                ?: if (isConnecting) tunnelState.activeCountryCode?.takeIf { it.isNotBlank() } else null
              shownCode?.let {
                append(" (")
                append(it)
                append(")")
              }
              tunnelState.exitIp?.takeIf { it.isNotBlank() }?.let {
                append(" • ")
                append(it)
              }
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Surface(
          shape = CircleShape,
          color = statusColor.copy(alpha = 0.14f),
          border = BorderStroke(1.dp, statusColor.copy(alpha = 0.4f)),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Box(
              modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(statusColor),
            )
            Text(
              text = statusLabel,
              style = MaterialTheme.typography.labelSmall,
              color = statusColor,
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        StatMetricCard(
          icon = Icons.Rounded.Schedule,
          iconTint = ElectricCyan,
          label = "Время сессии",
          value = Formatters.formatDuration(tunnelState.elapsedSeconds),
          subtitle = "MTU ${settings.mtu} • ${settings.tunStack}",
          modifier = Modifier
            .weight(1f)
            .testTag("stat_duration_tile"),
        )
        StatMetricCard(
          icon = Icons.Rounded.NetworkCheck,
          iconTint = pingColor,
          label = "Пинг (HTTP 204)",
          value = pingText,
          valueColor = if (tunnelState.pingMs != null) pingColor else MaterialTheme.colorScheme.onSurface,
          subtitle = "sing-box RTT",
          modifier = Modifier
            .weight(1f)
            .testTag("stat_ping_tile"),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        StatMetricCard(
          icon = Icons.Rounded.ArrowDownward,
          iconTint = EmeraldSignal,
          label = "Загрузка",
          value = Formatters.formatSpeed(tunnelState.downloadSpeedBytesPerSec),
          subtitle = "Получено: ${Formatters.formatBytes(tunnelState.bytesReceived)}",
          modifier = Modifier
            .weight(1f)
            .testTag("stat_download_tile"),
        )
        StatMetricCard(
          icon = Icons.Rounded.ArrowUpward,
          iconTint = ElectricCyan,
          label = "Отдача",
          value = Formatters.formatSpeed(tunnelState.uploadSpeedBytesPerSec),
          subtitle = "Отправлено: ${Formatters.formatBytes(tunnelState.bytesSent)}",
          modifier = Modifier
            .weight(1f)
            .testTag("stat_upload_tile"),
        )
      }

      Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
      ) {
        val totalBytes = tunnelState.bytesReceived + tunnelState.bytesSent
        val socksText = if (tunnelState.socksProxyPort > 0) tunnelState.socksProxyPort.toString() else "авто"
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "Общий трафик: ${Formatters.formatBytes(totalBytes)}",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "SOCKS5 :$socksText",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      Spacer(modifier = Modifier.height(4.dp))
    }
  }
}

@Composable
private fun StatMetricCard(
  icon: ImageVector,
  iconTint: Color,
  label: String,
  value: String,
  subtitle: String,
  modifier: Modifier = Modifier,
  valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = iconTint,
          modifier = Modifier.size(16.dp),
        )
        Text(
          text = label,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Text(
        text = value,
        style = MaterialTheme.typography.titleMedium.copy(
          fontFamily = MaterialTheme.typography.labelMedium.fontFamily,
          fontWeight = FontWeight.Bold,
        ),
        color = valueColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}
