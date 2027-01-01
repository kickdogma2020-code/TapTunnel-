package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import com.example.BuildConfig
import com.example.model.TunnelSettings
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal

@Composable
fun ConfigScreen(
  settings: TunnelSettings,
  splitTunnelSummary: String,
  subscriptionsCount: Int,
  manualLinksCount: Int,
  availableServersCount: Int,
  logsCount: Int,
  onBack: () -> Unit,
  onOpenSplitTunneling: () -> Unit,
  onOpenSubscriptions: () -> Unit,
  onOpenConnectionSettings: () -> Unit,
  onOpenLogs: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val subscriptionsSummary = buildString {
    append("Узлов: $availableServersCount")
    if (subscriptionsCount > 0) append(" • Свои URL: $subscriptionsCount")
    if (manualLinksCount > 0) append(" • Ключи: $manualLinksCount")
  }
  val connectionSummary = "DNS ${settings.dnsServer} • MTU ${settings.mtu} • ${settings.tunStack}"
  val logsSummary = if (logsCount > 0) {
    "Логи sing-box и tun0 • $logsCount записей"
  } else {
    "Логи ядра sing-box (libbox) и tun0"
  }

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background),
    contentAlignment = Alignment.TopCenter,
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 680.dp)
        .statusBarsPadding()
        .navigationBarsPadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.testTag("settings_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Назад",
            tint = MaterialTheme.colorScheme.onBackground,
          )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
          text = "Настройки",
          style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onBackground,
        )
      }

      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
      ) {
        Column(modifier = Modifier.fillMaxWidth()) {
          SettingsMenuRow(
            icon = Icons.AutoMirrored.Rounded.AltRoute,
            iconTint = EmeraldSignal,
            title = "Раздельное туннелирование",
            subtitle = splitTunnelSummary,
            testTag = "settings_split_tunneling_row",
            onClick = onOpenSplitTunneling,
          )
          SettingsDivider()
          SettingsMenuRow(
            icon = Icons.Rounded.Link,
            iconTint = ElectricCyan,
            title = "Подписки и ключи",
            subtitle = subscriptionsSummary,
            testTag = "settings_subscriptions_row",
            onClick = onOpenSubscriptions,
          )
          SettingsDivider()
          SettingsMenuRow(
            icon = Icons.Rounded.Tune,
            iconTint = MaterialTheme.colorScheme.primary,
            title = "Параметры соединения",
            subtitle = connectionSummary,
            testTag = "settings_connection_row",
            onClick = onOpenConnectionSettings,
          )
          SettingsDivider()
          SettingsMenuRow(
            icon = Icons.Rounded.Terminal,
            iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
            title = "Диагностика",
            subtitle = logsSummary,
            testTag = "settings_logs_row",
            onClick = onOpenLogs,
          )
        }
      }

      val coreLabel = if (BuildConfig.IS_SING_BOX_LX) {
        "TapTunnel • Ядро sing-box-lx (libbox 1.14.12-lx.65 • XHTTP + REALITY MLKEM768)"
      } else {
        "TapTunnel • Ядро sing-box (libbox 1.14.10)"
      }
      Text(
        text = coreLabel,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 6.dp),
      )
    }
  }
}

@Composable
private fun SettingsMenuRow(
  icon: ImageVector,
  iconTint: Color,
  title: String,
  subtitle: String,
  testTag: String,
  onClick: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(horizontal = 18.dp, vertical = 16.dp)
      .testTag(testTag),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      modifier = Modifier
        .size(40.dp)
        .clip(RoundedCornerShape(12.dp))
        .background(iconTint.copy(alpha = 0.14f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = iconTint,
        modifier = Modifier.size(21.dp),
      )
    }

    Spacer(modifier = Modifier.width(14.dp))

    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    Spacer(modifier = Modifier.width(8.dp))

    Icon(
      imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun SettingsDivider() {
  HorizontalDivider(
    modifier = Modifier.padding(start = 72.dp, end = 18.dp),
    thickness = 1.dp,
    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
  )
}
