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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Public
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.servers.data.GeoIpResolver
import com.example.servers.model.ProtocolFilter
import com.example.servers.model.RegionGroup
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnProtocol
import com.example.servers.model.VpnServer
import com.example.ui.theme.AmberPulse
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
  isVpnActive: Boolean = false,
  onSelectRegionGroup: (RegionGroup) -> Unit = { onSelectServer(it.bestServer) },
  onSelectAutoFastest: () -> Unit = {},
  onApplyRegion: () -> Unit = {},
  onVerifyTop15: () -> Unit = {},
  onRunSpeedTest: () -> Unit = {},
) {
  var showSourcesDialog by remember { mutableStateOf(false) }
  var previewServer by remember { mutableStateOf<VpnServer?>(null) }
  var expandedCountries by remember { mutableStateOf(setOf<String>()) }

  val regionGroups = uiState.regionGroups
  val visibleServers = uiState.visibleServers
  val isBusy = uiState.isFetching || uiState.healthProgress.isRunning
  val isAnyTaskRunning = isBusy || uiState.isVerifyingTop15 || uiState.isSpeedTesting
  val canApply = visibleServers.isNotEmpty() || uiState.selectedServer != null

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

  val statusSummary = when {
    uiState.isVerifyingTop15 && uiState.verifyStatusMessage.isNotBlank() -> uiState.verifyStatusMessage
    uiState.isSpeedTesting && uiState.speedTestStatusMessage.isNotBlank() -> uiState.speedTestStatusMessage
    isBusy -> uiState.fetchStatusMessage
    uiState.verifyStatusMessage.isNotBlank() -> uiState.verifyStatusMessage
    uiState.speedTestStatusMessage.isNotBlank() -> uiState.speedTestStatusMessage
    else -> uiState.fetchStatusMessage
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
        .padding(horizontal = 16.dp),
    ) {
      Spacer(modifier = Modifier.height(12.dp))

      // Top bar: «Выбор региона», sources icon, and «Применить»
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = "Выбор региона",
          style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onBackground,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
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
        Button(
          onClick = onApplyRegion,
          enabled = canApply,
          shape = RoundedCornerShape(12.dp),
          contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
          modifier = Modifier.testTag("apply_region_button"),
        ) {
          Text(
            text = "Применить",
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
          )
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      // Compact status & action bar
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = statusSummary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )

          AnimatedVisibility(visible = isVpnActive) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(AmberPulse.copy(alpha = 0.12f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = AmberPulse,
                modifier = Modifier.size(16.dp),
              )
              Text(
                text = "Отключите VPN, чтобы обновить или проверить серверы",
                style = MaterialTheme.typography.labelSmall,
                color = AmberPulse,
                modifier = Modifier.weight(1f),
              )
            }
          }

          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Button(
              onClick = onRefreshClick,
              enabled = !isVpnActive || isBusy,
              modifier = Modifier.testTag("refresh_servers_button"),
              shape = RoundedCornerShape(10.dp),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
              colors = ButtonDefaults.buttonColors(
                containerColor = if (isBusy) CoralAlert.copy(alpha = 0.2f) else MaterialTheme.colorScheme.primary,
                contentColor = if (isBusy) CoralAlert else MaterialTheme.colorScheme.onPrimary,
              ),
            ) {
              if (uiState.isFetching) {
                CircularProgressIndicator(
                  modifier = Modifier.size(14.dp),
                  strokeWidth = 2.dp,
                  color = CoralAlert,
                )
              } else {
                Icon(
                  imageVector = if (isBusy) Icons.Rounded.Stop else Icons.Rounded.Refresh,
                  contentDescription = null,
                  modifier = Modifier.size(16.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = if (isBusy) "Стоп" else "Обновить списки",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
              )
            }

            OutlinedButton(
              onClick = onVerifyTop15,
              enabled = uiState.isVerifyingTop15 || (!isVpnActive && !isBusy && visibleServers.isNotEmpty()),
              modifier = Modifier.testTag("verify_top15_button"),
              shape = RoundedCornerShape(10.dp),
              contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
              border = BorderStroke(
                1.dp,
                when {
                  uiState.isVerifyingTop15 -> CoralAlert.copy(alpha = 0.6f)
                  !isVpnActive && !isBusy && visibleServers.isNotEmpty() -> EmeraldSignal.copy(alpha = 0.55f)
                  else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                },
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
                  tint = if (!isVpnActive && !isBusy && visibleServers.isNotEmpty()) {
                    EmeraldSignal
                  } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                  },
                  modifier = Modifier.size(16.dp),
                )
              }
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = if (uiState.isVerifyingTop15) "Стоп" else "Найти рабочие (Топ-15)",
                color = when {
                  uiState.isVerifyingTop15 -> CoralAlert
                  !isVpnActive && !isBusy && visibleServers.isNotEmpty() -> EmeraldSignal
                  else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                },
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
              )
            }

            if (uiState.isSpeedTesting || visibleServers.any { it.verifyState == ServerVerifyState.VERIFIED }) {
              OutlinedButton(
                onClick = onRunSpeedTest,
                enabled = uiState.isSpeedTesting || (!isVpnActive && !isBusy && visibleServers.isNotEmpty()),
                modifier = Modifier.testTag("speed_test_top10_button"),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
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
                  text = if (uiState.isSpeedTesting) "Стоп" else "Тест скорости",
                  color = if (uiState.isSpeedTesting) CoralAlert else ElectricCyan,
                  style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                )
              }
            }
          }

          AnimatedVisibility(visible = isAnyTaskRunning) {
            val progressFraction = when {
              isBusy && uiState.healthProgress.total > 0 ->
                (uiState.healthProgress.checked.toFloat() / uiState.healthProgress.total.coerceAtLeast(1)).coerceIn(0f, 1f)
              uiState.isVerifyingTop15 && uiState.verifyTotal > 0 ->
                (uiState.verifyChecked.toFloat() / uiState.verifyTotal.coerceAtLeast(1)).coerceIn(0f, 1f)
              uiState.isSpeedTesting && uiState.speedTestTotal > 0 ->
                (uiState.speedTestChecked.toFloat() / uiState.speedTestTotal.coerceAtLeast(1)).coerceIn(0f, 1f)
              else -> null
            }
            if (progressFraction != null) {
              LinearProgressIndicator(
                progress = { progressFraction },
                modifier = Modifier
                  .fillMaxWidth()
                  .height(5.dp)
                  .clip(CircleShape)
                  .testTag("ping_progress_bar"),
                color = if (uiState.isSpeedTesting) ElectricCyan else EmeraldSignal,
                trackColor = MaterialTheme.colorScheme.surface,
              )
            } else {
              LinearProgressIndicator(
                modifier = Modifier
                  .fillMaxWidth()
                  .height(5.dp)
                  .clip(CircleShape)
                  .testTag("ping_progress_bar"),
                color = EmeraldSignal,
                trackColor = MaterialTheme.colorScheme.surface,
              )
            }
          }

          AnimatedVisibility(visible = uiState.errorMessage != null) {
            Text(
              text = uiState.errorMessage.orEmpty(),
              style = MaterialTheme.typography.labelSmall,
              color = CoralAlert,
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      // Search input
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
          Text("Поиск страны или кода…")
        },
      )

      Spacer(modifier = Modifier.height(10.dp))

      LazyColumn(
        modifier = Modifier
          .weight(1f)
          .testTag("servers_lazy_column"),
        contentPadding = PaddingValues(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        // First item: «Самый быстрый регион» (Psiphon style)
        item(key = "auto_fastest") {
          AutoFastestRegionRow(
            bestServer = uiState.bestForeignServer,
            isSelected = uiState.isAutoFastestSelected,
            onClick = onSelectAutoFastest,
          )
        }

        if (regionGroups.isEmpty()) {
          item(key = "empty_state") {
            EmptyServersState(
              isBusy = isBusy,
              isVpnActive = isVpnActive,
              hasChecked = uiState.healthProgress.total > 0 || uiState.lastUpdatedMillis != null,
              onRefreshClick = onRefreshClick,
              modifier = Modifier.padding(top = 24.dp),
            )
          }
        } else {
          items(regionGroups, key = { it.countryCode }) { group ->
            val isExpanded = group.countryCode in expandedCountries
            val isCountrySelected = !uiState.isAutoFastestSelected &&
              uiState.selectedServer?.countryCode.equals(group.countryCode, ignoreCase = true)

            RegionGroupCard(
              group = group,
              isSelected = isCountrySelected,
              selectedServerId = if (!uiState.isAutoFastestSelected) uiState.selectedServer?.id else null,
              isExpanded = isExpanded,
              onSelectGroup = { onSelectRegionGroup(group) },
              onToggleExpand = {
                expandedCountries = if (isExpanded) {
                  expandedCountries - group.countryCode
                } else {
                  expandedCountries + group.countryCode
                }
              },
              onSelectSubServer = onSelectServer,
              onPreviewConfig = { previewServer = it },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun AutoFastestRegionRow(
  bestServer: VpnServer?,
  isSelected: Boolean,
  onClick: () -> Unit,
) {
  val subtitle = when {
    bestServer == null -> "Автовыбор лучшего зарубежного узла"
    bestServer.verifyState == ServerVerifyState.VERIFIED -> {
      val ping = bestServer.verifiedPingMs ?: bestServer.pingMs
      val country = GeoIpResolver.countryNameRu(bestServer.countryCode)
      if (ping != null) "✓ $ping мс • $country" else "✓ Проверен • $country"
    }
    else -> {
      val ping = bestServer.pingMs
      val country = GeoIpResolver.countryNameRu(bestServer.countryCode)
      if (ping != null) "$ping мс • $country" else country
    }
  }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("auto_fastest_region_row")
      .clip(MaterialTheme.shapes.medium)
      .clickable(onClick = onClick),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(
      containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f)
      } else {
        MaterialTheme.colorScheme.surfaceContainer
      },
    ),
    border = BorderStroke(
      width = if (isSelected) 1.5.dp else 1.dp,
      color = if (isSelected) {
        MaterialTheme.colorScheme.primary
      } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)
      },
    ),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Box(
        modifier = Modifier
          .size(38.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Public,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
      }

      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "Самый быстрый регион",
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = subtitle,
          style = MaterialTheme.typography.labelSmall,
          color = if (bestServer?.verifyState == ServerVerifyState.VERIFIED) {
            EmeraldSignal
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      if (isSelected) {
        Icon(
          imageVector = Icons.Rounded.CheckCircle,
          contentDescription = "Выбран самый быстрый регион",
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
      }
    }
  }
}

@Composable
private fun RegionGroupCard(
  group: RegionGroup,
  isSelected: Boolean,
  selectedServerId: String?,
  isExpanded: Boolean,
  onSelectGroup: () -> Unit,
  onToggleExpand: () -> Unit,
  onSelectSubServer: (VpnServer) -> Unit,
  onPreviewConfig: (VpnServer) -> Unit,
) {
  val bestLatency = group.bestLatencyMs

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("region_group_${group.countryCode}"),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(
      containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
      } else {
        MaterialTheme.colorScheme.surfaceContainer
      },
    ),
    border = BorderStroke(
      width = if (isSelected) 1.5.dp else 1.dp,
      color = if (isSelected) {
        MaterialTheme.colorScheme.primary
      } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)
      },
    ),
  ) {
    Column(modifier = Modifier.fillMaxWidth()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clickable(onClick = onSelectGroup)
          .padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = group.countryFlag,
            style = MaterialTheme.typography.titleMedium,
          )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = group.countryNameRu,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${group.countryCode} • ${group.servers.size} ${pluralizeNodes(group.servers.size)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
          )
        }

        // Compact right latency / verified badge
        if (group.hasVerified) {
          val verifiedMs = group.bestServer.verifiedPingMs ?: bestLatency
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = EmeraldSignal.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, EmeraldSignal.copy(alpha = 0.48f)),
          ) {
            Text(
              text = if (verifiedMs != null) "✓ $verifiedMs мс" else "✓ ОК",
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
              color = EmeraldSignal,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        } else if (bestLatency != null) {
          Text(
            text = "$bestLatency мс",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = when {
              bestLatency < 100L -> EmeraldSignal
              bestLatency <= 250L -> AmberPulse
              else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
          )
        }

        if (isSelected) {
          Spacer(modifier = Modifier.width(6.dp))
          Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = "Выбран регион ${group.countryNameRu}",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
        }

        IconButton(
          onClick = onToggleExpand,
          modifier = Modifier.testTag("expand_region_${group.countryCode}"),
        ) {
          Icon(
            imageVector = if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = if (isExpanded) "Свернуть список узлов" else "Показать узлы региона",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      AnimatedVisibility(visible = isExpanded) {
        Column(modifier = Modifier.fillMaxWidth()) {
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
          group.servers.forEachIndexed { index, server ->
            val isSubSelected = selectedServerId == server.id
            SubServerRow(
              label = "${group.countryNameRu} #${index + 1}",
              server = server,
              isSelected = isSubSelected,
              onSelect = { onSelectSubServer(server) },
              onPreviewConfig = { onPreviewConfig(server) },
            )
            if (index < group.servers.lastIndex) {
              HorizontalDivider(
                modifier = Modifier.padding(horizontal = 14.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.14f),
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SubServerRow(
  label: String,
  server: VpnServer,
  isSelected: Boolean,
  onSelect: () -> Unit,
  onPreviewConfig: () -> Unit,
) {
  val latencyText = when {
    server.verifiedPingMs != null -> "${server.verifiedPingMs} мс"
    server.pingMs != null -> "${server.pingMs} мс"
    server.protocol == VpnProtocol.HYSTERIA2 -> "UDP"
    server.protocol == VpnProtocol.WIREGUARD -> "UDP"
    else -> "—"
  }
  val speedSuffix = server.downloadMbps?.let {
    " • " + String.format(Locale.US, "%.1f Мбит/с", it)
  }.orEmpty()

  val statusColor = when (server.verifyState) {
    ServerVerifyState.VERIFIED -> EmeraldSignal
    ServerVerifyState.CHECKING -> ElectricCyan
    ServerVerifyState.TIMEOUT -> MaterialTheme.colorScheme.onSurfaceVariant
    ServerVerifyState.UNCHECKED -> MaterialTheme.colorScheme.onSurfaceVariant
  }
  val statusText = when (server.verifyState) {
    ServerVerifyState.VERIFIED -> "Проверен"
    ServerVerifyState.CHECKING -> "Проверка…"
    ServerVerifyState.TIMEOUT -> "Таймаут"
    ServerVerifyState.UNCHECKED -> "TCP"
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .background(
        if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        else MaterialTheme.colorScheme.surfaceContainer,
      )
      .clickable(onClick = onSelect)
      .testTag("server_card_${server.id}")
      .padding(start = 20.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = "$label (${server.protocolBadge} • $latencyText$speedSuffix)",
        style = MaterialTheme.typography.bodySmall.copy(
          fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
        ),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = "${server.host}:${server.port}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    Surface(
      shape = RoundedCornerShape(6.dp),
      color = statusColor.copy(alpha = 0.12f),
    ) {
      Text(
        text = statusText,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
        color = statusColor,
        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
      )
    }

    if (isSelected) {
      Spacer(modifier = Modifier.width(6.dp))
      Icon(
        imageVector = Icons.Rounded.CheckCircle,
        contentDescription = "Выбран узел",
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(18.dp),
      )
    }

    IconButton(
      onClick = onPreviewConfig,
      modifier = Modifier.testTag("server_config_button_${server.id}"),
    ) {
      Icon(
        imageVector = Icons.Rounded.Code,
        contentDescription = "Показать конфиг",
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun EmptyServersState(
  isBusy: Boolean,
  isVpnActive: Boolean,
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
        modifier = Modifier.size(48.dp),
      )
      Text(
        text = when {
          isBusy -> "Загрузка и проверка серверов…"
          hasChecked -> "Под выбранный поиск нет доступных стран"
          else -> "Список регионов пока пуст"
        },
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
      )
      Text(
        text = if (hasChecked) {
          "Очистите строку поиска или обновите списки подписок."
        } else {
          "Нажмите «Обновить списки», чтобы загрузить зарубежные серверы и сгруппировать их по странам."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      if (!isBusy && !isVpnActive) {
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

private fun pluralizeNodes(count: Int): String {
  val mod100 = count % 100
  val mod10 = count % 10
  return when {
    mod100 in 11..14 -> "узлов"
    mod10 == 1 -> "узел"
    mod10 in 2..4 -> "узла"
    else -> "узлов"
  }
}
