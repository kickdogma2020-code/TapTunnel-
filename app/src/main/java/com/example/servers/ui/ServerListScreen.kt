package com.example.servers.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SettingsInputComponent
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.servers.model.ProtocolFilter
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.ChampagneAccent
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerListScreen(
  uiState: ServerListUiState,
  onRefreshClick: () -> Unit,
  onSelectFilter: (ProtocolFilter) -> Unit,
  onSearchQueryChange: (String) -> Unit,
  onSelectServer: (VpnServer) -> Unit,
  onConnectServer: (VpnServer) -> Unit,
  onAddSubscriptionUrl: (String) -> String?,
  onRemoveSubscriptionUrl: (String) -> Unit,
  onToggleOpenVpn: (Boolean) -> Unit,
  onBuildConfigPreview: (VpnServer) -> String,
  onShowMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
  onVerifyTop15: () -> Unit = {},
  onRunSpeedTest: () -> Unit = {},
) {
  var showSourcesDialog by remember { mutableStateOf(false) }
  var previewServer by remember { mutableStateOf<VpnServer?>(null) }

  val visibleServers = uiState.visibleServers
  val isBusy = uiState.isFetching || uiState.healthProgress.isRunning

  if (showSourcesDialog) {
    SubscriptionSourcesDialog(
      customUrls = uiState.customSubscriptionUrls,
      openVpnEnabled = uiState.openVpnEnabled,
      onAddUrl = onAddSubscriptionUrl,
      onRemoveUrl = onRemoveSubscriptionUrl,
      onToggleOpenVpn = onToggleOpenVpn,
      onDismiss = { showSourcesDialog = false },
    )
  }

  previewServer?.let { server ->
    ConfigPreviewDialog(
      server = server,
      configText = onBuildConfigPreview(server),
      onCopied = onShowMessage,
      onDismiss = { previewServer = null },
    )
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
        .widthIn(max = 760.dp)
        .padding(horizontal = 18.dp),
    ) {
      Spacer(modifier = Modifier.height(14.dp))

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Серверы",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
          )
          Text(
            text = "VLESS/Reality • VMess • Trojan • SS • Hy2 • WG • OVPN",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        IconButton(
          onClick = { showSourcesDialog = true },
          modifier = Modifier.testTag("manage_sources_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.SettingsInputComponent,
            contentDescription = "Источники подписок",
            tint = MaterialTheme.colorScheme.primary,
          )
        }
      }

      Spacer(modifier = Modifier.height(12.dp))

      // Refresh & Live TCP ping progress panel
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Button(
              onClick = onRefreshClick,
              modifier = Modifier.testTag("refresh_servers_button"),
              shape = RoundedCornerShape(12.dp),
              colors = ButtonDefaults.buttonColors(
                containerColor = if (isBusy) CoralAlert.copy(alpha = 0.2f) else MaterialTheme.colorScheme.primary,
                contentColor = if (isBusy) CoralAlert else MaterialTheme.colorScheme.onPrimary,
              ),
            ) {
              if (uiState.isFetching) {
                CircularProgressIndicator(
                  modifier = Modifier.size(16.dp),
                  strokeWidth = 2.dp,
                  color = CoralAlert,
                )
              } else {
                Icon(
                  imageVector = if (isBusy) Icons.Rounded.Stop else Icons.Rounded.Refresh,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(if (isBusy) "Остановить" else "Обновить списки")
            }

            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = uiState.fetchStatusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }

          AnimatedVisibility(visible = isBusy && uiState.healthProgress.total > 0) {
            val fraction = (uiState.healthProgress.checked.toFloat() / uiState.healthProgress.total.coerceAtLeast(1))
              .coerceIn(0f, 1f)
            LinearProgressIndicator(
              progress = { fraction },
              modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .testTag("ping_progress_bar"),
              color = EmeraldSignal,
              trackColor = MaterialTheme.colorScheme.surface,
            )
          }

          AnimatedVisibility(visible = uiState.errorMessage != null) {
            Text(
              text = uiState.errorMessage.orEmpty(),
              style = MaterialTheme.typography.labelSmall,
              color = CoralAlert,
            )
          }

          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = onVerifyTop15,
              enabled = !isBusy && (visibleServers.isNotEmpty() || uiState.isVerifyingTop15),
              modifier = Modifier.testTag("verify_top15_button"),
              shape = RoundedCornerShape(10.dp),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
              border = BorderStroke(
                1.dp,
                if (uiState.isVerifyingTop15) CoralAlert.copy(alpha = 0.6f)
                else EmeraldSignal.copy(alpha = 0.55f),
              ),
            ) {
              if (uiState.isVerifyingTop15) {
                CircularProgressIndicator(
                  modifier = Modifier.size(14.dp),
                  strokeWidth = 2.dp,
                  color = CoralAlert,
                )
              } else {
                Icon(
                  imageVector = Icons.Rounded.Verified,
                  contentDescription = null,
                  tint = EmeraldSignal,
                  modifier = Modifier.size(16.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = if (uiState.isVerifyingTop15) "Стоп проверку" else "Найти 100% рабочие (Топ-15)",
                color = if (uiState.isVerifyingTop15) CoralAlert else EmeraldSignal,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
              )
            }

            OutlinedButton(
              onClick = onRunSpeedTest,
              enabled = !isBusy && (visibleServers.isNotEmpty() || uiState.isSpeedTesting),
              modifier = Modifier.testTag("speed_test_top10_button"),
              shape = RoundedCornerShape(10.dp),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
              border = BorderStroke(
                1.dp,
                if (uiState.isSpeedTesting) CoralAlert.copy(alpha = 0.6f)
                else ElectricCyan.copy(alpha = 0.5f),
              ),
            ) {
              if (uiState.isSpeedTesting) {
                CircularProgressIndicator(
                  modifier = Modifier.size(14.dp),
                  strokeWidth = 2.dp,
                  color = CoralAlert,
                )
              } else {
                Icon(
                  imageVector = Icons.Rounded.Speed,
                  contentDescription = null,
                  tint = ElectricCyan,
                  modifier = Modifier.size(16.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = if (uiState.isSpeedTesting) "Стоп тест" else "Тест скорости (Топ-10)",
                color = if (uiState.isSpeedTesting) CoralAlert else ElectricCyan,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
              )
            }
          }

          AnimatedVisibility(visible = uiState.verifyStatusMessage.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text = uiState.verifyStatusMessage,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
              if (uiState.isVerifyingTop15 && uiState.verifyTotal > 0) {
                LinearProgressIndicator(
                  progress = {
                    (uiState.verifyChecked.toFloat() / uiState.verifyTotal.coerceAtLeast(1))
                      .coerceIn(0f, 1f)
                  },
                  modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .testTag("verify_progress_bar"),
                  color = EmeraldSignal,
                  trackColor = MaterialTheme.colorScheme.surface,
                )
              }
            }
          }

          AnimatedVisibility(visible = uiState.speedTestStatusMessage.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text = uiState.speedTestStatusMessage,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
              if (uiState.isSpeedTesting && uiState.speedTestTotal > 0) {
                LinearProgressIndicator(
                  progress = {
                    (uiState.speedTestChecked.toFloat() / uiState.speedTestTotal.coerceAtLeast(1))
                      .coerceIn(0f, 1f)
                  },
                  modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape)
                    .testTag("speed_test_progress_bar"),
                  color = ElectricCyan,
                  trackColor = MaterialTheme.colorScheme.surface,
                )
              }
            }
          }
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      OutlinedTextField(
        value = uiState.searchQuery,
        onValueChange = onSearchQueryChange,
        modifier = Modifier
          .fillMaxWidth()
          .testTag("server_search_input"),
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        leadingIcon = {
          Icon(imageVector = Icons.Rounded.Search, contentDescription = null)
        },
        placeholder = {
          Text("Поиск страны, хоста или протокола…")
        },
      )

      Spacer(modifier = Modifier.height(8.dp))

      LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        items(ProtocolFilter.entries) { filter ->
          val selected = uiState.selectedFilter == filter
          FilterChip(
            selected = selected,
            onClick = { onSelectFilter(filter) },
            label = { Text(filter.label) },
            modifier = Modifier.testTag("filter_chip_${filter.name.lowercase()}"),
          )
        }
      }

      Spacer(modifier = Modifier.height(8.dp))

      if (visibleServers.isEmpty()) {
        EmptyServersState(
          isBusy = isBusy,
          hasChecked = uiState.healthProgress.total > 0 || uiState.lastUpdatedMillis != null,
          onRefreshClick = onRefreshClick,
          modifier = Modifier.weight(1f),
        )
      } else {
        LazyColumn(
          modifier = Modifier
            .weight(1f)
            .testTag("servers_lazy_column"),
          contentPadding = PaddingValues(bottom = 16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          items(visibleServers, key = { it.id }) { server ->
            val isSelected = uiState.selectedServer?.id == server.id
            ServerCard(
              server = server,
              isSelected = isSelected,
              onSelect = { onSelectServer(server) },
              onConnect = { onConnectServer(server) },
              onPreviewConfig = { previewServer = server },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ServerCard(
  server: VpnServer,
  isSelected: Boolean,
  onSelect: () -> Unit,
  onConnect: () -> Unit,
  onPreviewConfig: () -> Unit,
) {
  val pingMs = server.pingMs
  val pingColor = when {
    pingMs == null -> MaterialTheme.colorScheme.onSurfaceVariant
    pingMs < 100L -> EmeraldSignal
    pingMs <= 250L -> AmberPulse
    else -> CoralAlert
  }
  val protoColor = when (server.protocol) {
    VpnProtocol.VLESS -> ElectricCyan
    VpnProtocol.HYSTERIA2 -> ChampagneAccent
    VpnProtocol.TROJAN -> EmeraldSignal
    VpnProtocol.VMESS -> Color(0xFF90CAF9)
    VpnProtocol.SHADOWSOCKS -> Color(0xFFC5A3FF)
    VpnProtocol.WIREGUARD -> Color(0xFF64DFDF)
    VpnProtocol.OPENVPN -> AmberPulse
  }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .testTag("server_card_${server.id}")
      .clip(MaterialTheme.shapes.medium)
      .clickable(onClick = onSelect),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(
      containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.50f)
      } else {
        MaterialTheme.colorScheme.surfaceContainer
      },
    ),
    border = BorderStroke(
      width = if (isSelected) 1.5.dp else 1.dp,
      color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
    ),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        // Country flag + ISO code circle
        Box(
          modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = server.countryFlag,
            style = MaterialTheme.typography.titleLarge,
          )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              text = server.name,
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (isSelected) {
              Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = "Выбрано",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
              )
            }
          }
          Text(
            text = "${server.countryCode} • ${server.host}:${server.port}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Spacer(modifier = Modifier.height(4.dp))
          Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(
              shape = RoundedCornerShape(6.dp),
              color = protoColor.copy(alpha = 0.14f),
              border = BorderStroke(1.dp, protoColor.copy(alpha = 0.35f)),
            ) {
              Text(
                text = server.protocolBadge,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = protoColor,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
              )
            }
            if (server.isRuRelay || server.countryCode.equals("RU", ignoreCase = true)) {
              Surface(
                shape = RoundedCornerShape(6.dp),
                color = CoralAlert.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, CoralAlert.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("server_ru_relay_badge_${server.id}"),
              ) {
                Text(
                  text = "РФ / Релей",
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = CoralAlert,
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
              }
            }
          }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Verification status, TCP ping & real download speed badges
        Column(
          horizontalAlignment = Alignment.End,
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          when (server.verifyState) {
            ServerVerifyState.VERIFIED -> {
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = EmeraldSignal.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, EmeraldSignal.copy(alpha = 0.55f)),
                modifier = Modifier.testTag("server_verified_badge_${server.id}"),
              ) {
                Text(
                  text = "✓ Проверен (${server.verifiedPingMs ?: pingMs ?: 0} мс)",
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = EmeraldSignal,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
              }
            }
            ServerVerifyState.CHECKING -> {
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = ElectricCyan.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("server_checking_badge_${server.id}"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = ElectricCyan,
                  )
                  Text(
                    text = "Проверка…",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = ElectricCyan,
                  )
                }
              }
            }
            ServerVerifyState.TIMEOUT -> {
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("server_timeout_badge_${server.id}"),
              ) {
                Text(
                  text = "Таймаут",
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
              }
            }
            ServerVerifyState.UNCHECKED -> {
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = pingColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, pingColor.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("server_ping_badge_${server.id}"),
              ) {
                Text(
                  text = when {
                    pingMs != null -> "TCP: $pingMs мс"
                    server.protocol == VpnProtocol.HYSTERIA2 -> "UDP • Hy2"
                    server.protocol == VpnProtocol.WIREGUARD -> "UDP • WG"
                    else -> "—"
                  },
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = pingColor,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
              }
            }
          }

          if (server.verifyState != ServerVerifyState.UNCHECKED && pingMs != null) {
            Text(
              text = "TCP: $pingMs мс",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          when {
            server.isSpeedTesting -> {
              Surface(
                shape = RoundedCornerShape(8.dp),
                color = ElectricCyan.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.4f)),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = ElectricCyan,
                  )
                  Text(
                    text = "Тест…",
                    style = MaterialTheme.typography.labelSmall,
                    color = ElectricCyan,
                  )
                }
              }
            }
            server.downloadMbps != null -> {
              val mbps = server.downloadMbps
              val speedColor = when {
                mbps >= 20.0 -> EmeraldSignal
                mbps >= 5.0 -> AmberPulse
                else -> CoralAlert
              }
              Surface(
                shape = RoundedCornerShape(8.dp),
                color = speedColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, speedColor.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("server_speed_badge_${server.id}"),
              ) {
                Text(
                  text = String.format(Locale.US, "%.1f Мбит/с", mbps),
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                  color = speedColor,
                  modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
              }
            }
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onPreviewConfig)
            .testTag("server_config_button_${server.id}"),
          shape = RoundedCornerShape(10.dp),
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Code,
              contentDescription = "Показать конфиг",
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = if (server.protocol == VpnProtocol.OPENVPN) ".ovpn" else "JSON",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        Spacer(modifier = Modifier.weight(1f))

        Button(
          onClick = onConnect,
          modifier = Modifier.testTag("connect_server_button_${server.id}"),
          shape = RoundedCornerShape(10.dp),
          contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.PowerSettingsNew,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text("Подключить")
        }
      }
    }
  }
}

@Composable
private fun EmptyServersState(
  isBusy: Boolean,
  hasChecked: Boolean,
  onRefreshClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier
      .fillMaxWidth()
      .padding(24.dp),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.Lan,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
        modifier = Modifier.size(52.dp),
      )
      Text(
        text = when {
          isBusy -> "Выполняется загрузка и проверка TCP-доступа…"
          hasChecked -> "Под выбранный фильтр нет доступных серверов"
          else -> "Список серверов пока пуст"
        },
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
      )
      Text(
        text = if (hasChecked) {
          "Попробуйте выбрать «Все» или обновить списки подписок."
        } else {
          "Нажмите «Обновить списки», чтобы автоматически загрузить и пропинговать рабочие узлы."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      if (!isBusy) {
        Button(
          onClick = onRefreshClick,
          shape = MaterialTheme.shapes.medium,
        ) {
          Icon(
            imageVector = Icons.Rounded.Refresh,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text("Обновить списки")
        }
      }
    }
  }
}
