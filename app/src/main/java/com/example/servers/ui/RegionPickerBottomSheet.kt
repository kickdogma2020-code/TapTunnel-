package com.example.servers.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.servers.model.CountryCheckStatus
import com.example.servers.model.RegionGroup
import com.example.servers.model.ServerListUiState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegionPickerBottomSheet(
  uiState: ServerListUiState,
  onDismiss: () -> Unit,
  onSelectAutoFastest: () -> Unit,
  onSelectManualKeys: () -> Unit,
  onSelectRegionGroup: (RegionGroup) -> Unit,
  onSelectServer: (VpnServer) -> Unit,
  onCheckCountries: () -> Unit = {},
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var expandedCountryCode by remember { mutableStateOf<String?>(null) }
  var otherExpanded by remember { mutableStateOf(false) }

  val isAutoRefreshing = uiState.isFetching || uiState.healthProgress.isRunning
  val isCheckingCountries = uiState.isCheckingCountries
  val regionGroups = uiState.regionGroups
  val primaryGroups = uiState.primaryRegionGroups
  val otherGroups = uiState.otherRegionGroups
  val bestFastestPing = uiState.bestForeignServer?.let { it.verifiedPingMs ?: it.pingMs }
  val manualServers = uiState.allCheckedServers.filter { it.sourceLabel == "Вручную" }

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
        .heightIn(max = 560.dp),
    ) {
      if (isAutoRefreshing || isCheckingCountries) {
        val checked = if (isCheckingCountries) uiState.countryCheckChecked else uiState.healthProgress.checked
        val total = if (isCheckingCountries) uiState.countryCheckTotal else uiState.healthProgress.total
        if (total > 0) {
          LinearProgressIndicator(
            progress = { (checked.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
            modifier = Modifier
              .fillMaxWidth()
              .height(2.dp)
              .testTag("region_sheet_progress"),
            color = if (isCheckingCountries) EmeraldSignal else ElectricCyan,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
          )
        } else {
          LinearProgressIndicator(
            modifier = Modifier
              .fillMaxWidth()
              .height(2.dp)
              .testTag("region_sheet_progress"),
            color = if (isCheckingCountries) EmeraldSignal else ElectricCyan,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
          )
        }
      }

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Выбор региона",
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (regionGroups.isNotEmpty()) {
            val subtitleText = when {
              isCheckingCountries && uiState.countryCheckTotal > 0 ->
                "Проверка стран: ${uiState.countryCheckChecked}/${uiState.countryCheckTotal}"
              otherGroups.isNotEmpty() ->
                "${primaryGroups.size} стран (+${otherGroups.size} в Прочих)"
              else -> "${primaryGroups.size} стран"
            }
            Text(
              text = subtitleText,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
        if (primaryGroups.isNotEmpty()) {
          Spacer(modifier = Modifier.width(8.dp))
          Surface(
            modifier = Modifier
              .minimumInteractiveComponentSize()
              .clip(RoundedCornerShape(999.dp))
              .clickable(onClick = onCheckCountries)
              .testTag("check_countries_button"),
            shape = RoundedCornerShape(999.dp),
            color = if (isCheckingCountries) {
              EmeraldSignal.copy(alpha = 0.16f)
            } else {
              MaterialTheme.colorScheme.surfaceContainerHigh
            },
            border = BorderStroke(
              1.dp,
              if (isCheckingCountries) EmeraldSignal.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            ),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              if (isCheckingCountries) {
                CircularProgressIndicator(
                  modifier = Modifier.size(13.dp),
                  strokeWidth = 2.dp,
                  color = EmeraldSignal,
                )
                Text(
                  text = "Стоп",
                  style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                  color = EmeraldSignal,
                  maxLines = 1,
                  softWrap = false,
                )
              } else {
                Icon(
                  imageVector = Icons.Rounded.Refresh,
                  contentDescription = null,
                  tint = ElectricCyan,
                  modifier = Modifier.size(15.dp),
                )
                Text(
                  text = "Проверить страны",
                  style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  softWrap = false,
                )
              }
            }
          }
        }
      }

      LazyColumn(
        modifier = Modifier
          .fillMaxWidth()
          .testTag("region_picker_list"),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        item(key = "fastest_region") {
          RegionRowSurface(
            flag = "🌐",
            title = "Самый быстрый регион",
            pingMs = bestFastestPing,
            speedText = uiState.bestForeignServer?.formattedSpeed,
            isSlowSpeed = uiState.bestForeignServer?.isSlowSpeed == true,
            isVerifiedPing = uiState.bestForeignServer?.verifyState == ServerVerifyState.VERIFIED,
            isSelected = uiState.isAutoFastestSelected,
            isExpanded = false,
            showExpandArrow = false,
            onToggleExpand = {},
            onClick = {
              onDismiss()
              onSelectAutoFastest()
            },
            modifier = Modifier.testTag("region_auto_fastest_item"),
          )
        }

        if (uiState.manualLinks.isNotEmpty() || manualServers.isNotEmpty()) {
          item(key = "manual_keys_region") {
            val isManualSelected = !uiState.isAutoFastestSelected &&
              uiState.selectedServer?.sourceLabel == "Вручную"
            val bestManual = manualServers.firstOrNull { it.verifyState == ServerVerifyState.VERIFIED } ?: manualServers.firstOrNull()
            val manualPing = bestManual?.let { it.verifiedPingMs ?: it.pingMs }
            val manualCount = maxOf(uiState.manualLinks.size, manualServers.size)
            RegionRowSurface(
              flag = "🔑",
              title = "Мои ключи / Импорт ($manualCount узлов)",
              pingMs = manualPing,
              isVerifiedPing = bestManual?.verifyState == ServerVerifyState.VERIFIED,
              isSelected = isManualSelected,
              isExpanded = false,
              showExpandArrow = false,
              onToggleExpand = {},
              onClick = {
                onDismiss()
                onSelectManualKeys()
              },
              modifier = Modifier.testTag("region_manual_keys_item"),
            )
          }
          item(key = "manual_divider") {
            HorizontalDivider(
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
              color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
            )
          }
        }

        item(key = "fastest_divider") {
          HorizontalDivider(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
          )
        }

        if (regionGroups.isEmpty()) {
          item(key = "empty_regions") {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 28.dp),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = if (isAutoRefreshing) {
                  "Фоновая загрузка и отбор рабочих серверов…"
                } else {
                  "Серверы скоро появятся — проверьте интернет-соединение"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        } else {
          items(
            items = primaryGroups,
            key = { it.countryCode },
          ) { group ->
            val isSelected = !uiState.isAutoFastestSelected &&
              (uiState.selectedCountryCode?.equals(group.countryCode, ignoreCase = true) == true ||
                (uiState.selectedCountryCode.isNullOrBlank() &&
                  uiState.selectedServer?.effectiveCountryCode.equals(group.countryCode, ignoreCase = true)))
            val isExpanded = expandedCountryCode == group.countryCode
            val best = group.bestServer

            Column(modifier = Modifier.fillMaxWidth()) {
              RegionRowSurface(
                flag = group.countryFlag,
                title = group.countryNameRu,
                pingMs = group.bestLatencyMs,
                speedText = best.formattedSpeed,
                isSlowSpeed = best.isSlowSpeed,
                isVerifiedPing = best.verifyState == ServerVerifyState.VERIFIED || group.checkStatus == CountryCheckStatus.ALIVE,
                checkStatus = group.checkStatus,
                isDead = group.isDead,
                isSelected = isSelected,
                isExpanded = isExpanded,
                showExpandArrow = group.servers.size > 1,
                onToggleExpand = {
                  expandedCountryCode = if (isExpanded) null else group.countryCode
                },
                onClick = {
                  onDismiss()
                  onSelectRegionGroup(group)
                },
                modifier = Modifier.testTag("region_country_${group.countryCode}"),
              )

              AnimatedVisibility(visible = isExpanded) {
                Column(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 8.dp, top = 2.dp, bottom = 6.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  group.servers.take(15).forEachIndexed { idx, server ->
                    val isNodeSelected = !uiState.isAutoFastestSelected &&
                      uiState.selectedServer?.id == server.id
                    SubServerRow(
                      index = idx + 1,
                      server = server,
                      isSelected = isNodeSelected,
                      onClick = {
                        onDismiss()
                        onSelectServer(server)
                      },
                    )
                  }
                }
              }
            }
          }

          if (otherGroups.isNotEmpty()) {
            item(key = "other_divider") {
              HorizontalDivider(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
              )
            }
            item(key = "other_section_header") {
              val otherServerCount = otherGroups.sumOf { it.servers.size }
              val hasSelectedInOther = !uiState.isAutoFastestSelected && otherGroups.any { group ->
                uiState.selectedCountryCode?.equals(group.countryCode, ignoreCase = true) == true ||
                  uiState.selectedServer?.effectiveCountryCode.equals(group.countryCode, ignoreCase = true)
              }
              RegionRowSurface(
                flag = "🗺️",
                title = "Прочие",
                pingMs = null,
                isVerifiedPing = false,
                isSelected = hasSelectedInOther && !otherExpanded,
                isExpanded = otherExpanded,
                showExpandArrow = true,
                trailingHint = "${otherGroups.size} • $otherServerCount узл.",
                onToggleExpand = { otherExpanded = !otherExpanded },
                onClick = { otherExpanded = !otherExpanded },
                modifier = Modifier.testTag("region_other_section"),
              )
            }
            if (otherExpanded) {
              items(
                items = otherGroups,
                key = { "other_${it.countryCode}" },
              ) { group ->
                val isSelected = !uiState.isAutoFastestSelected &&
                  (uiState.selectedCountryCode?.equals(group.countryCode, ignoreCase = true) == true ||
                    (uiState.selectedCountryCode.isNullOrBlank() &&
                      uiState.selectedServer?.effectiveCountryCode.equals(group.countryCode, ignoreCase = true)))
                val isExpanded = expandedCountryCode == group.countryCode
                val best = group.bestServer

                Column(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp),
                ) {
                  RegionRowSurface(
                    flag = group.countryFlag,
                    title = group.countryNameRu,
                    pingMs = group.bestLatencyMs,
                    speedText = best.formattedSpeed,
                    isSlowSpeed = best.isSlowSpeed,
                    isVerifiedPing = best.verifyState == ServerVerifyState.VERIFIED || group.checkStatus == CountryCheckStatus.ALIVE,
                    checkStatus = group.checkStatus,
                    isDead = group.isDead,
                    isSelected = isSelected,
                    isExpanded = isExpanded,
                    showExpandArrow = group.servers.size > 1,
                    onToggleExpand = {
                      expandedCountryCode = if (isExpanded) null else group.countryCode
                    },
                    onClick = {
                      onDismiss()
                      onSelectRegionGroup(group)
                    },
                    modifier = Modifier.testTag("region_country_${group.countryCode}"),
                  )

                  AnimatedVisibility(visible = isExpanded) {
                    Column(
                      modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 8.dp, top = 2.dp, bottom = 6.dp),
                      verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                      group.servers.take(15).forEachIndexed { idx, server ->
                        val isNodeSelected = !uiState.isAutoFastestSelected &&
                          uiState.selectedServer?.id == server.id
                        SubServerRow(
                          index = idx + 1,
                          server = server,
                          isSelected = isNodeSelected,
                          onClick = {
                            onDismiss()
                            onSelectServer(server)
                          },
                        )
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun RegionRowSurface(
  flag: String,
  title: String,
  pingMs: Long?,
  isVerifiedPing: Boolean,
  isSelected: Boolean,
  isExpanded: Boolean,
  showExpandArrow: Boolean,
  onToggleExpand: () -> Unit,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  speedText: String? = null,
  isSlowSpeed: Boolean = false,
  checkStatus: CountryCheckStatus = CountryCheckStatus.UNCHECKED,
  isDead: Boolean = false,
  trailingHint: String? = null,
) {
  Surface(
    modifier = modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .clip(RoundedCornerShape(14.dp))
      .clickable(onClick = onClick),
    shape = RoundedCornerShape(14.dp),
    color = if (isSelected) {
      MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
      Color.Transparent
    },
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = if (showExpandArrow) 2.dp else 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier = Modifier
          .size(34.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
      ) {
        Text(text = flag, fontSize = 18.sp)
      }

      Spacer(modifier = Modifier.width(12.dp))

      Text(
        text = title,
        style = MaterialTheme.typography.bodyLarge.copy(
          fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
        ),
        color = if (isDead) {
          MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
        } else {
          MaterialTheme.colorScheme.onSurface
        },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )

      when {
        checkStatus == CountryCheckStatus.CHECKING -> {
          Spacer(modifier = Modifier.width(8.dp))
          CircularProgressIndicator(
            modifier = Modifier.size(12.dp),
            strokeWidth = 1.8.dp,
            color = ElectricCyan,
          )
          Spacer(modifier = Modifier.width(4.dp))
          Text(
            text = "проверка…",
            style = MaterialTheme.typography.labelSmall,
            color = ElectricCyan,
            maxLines = 1,
            softWrap = false,
          )
        }
        isDead || checkStatus == CountryCheckStatus.DEAD -> {
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = "нет рабочих",
            style = MaterialTheme.typography.labelSmall,
            color = CoralAlert.copy(alpha = 0.8f),
            maxLines = 1,
            softWrap = false,
          )
        }
        pingMs != null && isVerifiedPing -> {
          val badgeColor = if (isSlowSpeed) AmberPulse else EmeraldSignal
          val metricText = if (!speedText.isNullOrBlank()) {
            "✓ $pingMs мс • $speedText"
          } else {
            "✓ $pingMs мс"
          }
          Spacer(modifier = Modifier.width(8.dp))
          Surface(
            shape = RoundedCornerShape(999.dp),
            color = badgeColor.copy(alpha = 0.14f),
          ) {
            Text(
              text = metricText,
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
              color = badgeColor,
              maxLines = 1,
              softWrap = false,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
          }
        }
        pingMs != null -> {
          val metricText = if (!speedText.isNullOrBlank()) {
            "$pingMs мс • $speedText"
          } else {
            "$pingMs мс"
          }
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = metricText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
          )
        }
        !trailingHint.isNullOrBlank() -> {
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = trailingHint,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
          )
        }
      }

      if (isSelected) {
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
          imageVector = Icons.Rounded.Check,
          contentDescription = "Выбрано",
          tint = EmeraldSignal,
          modifier = Modifier.size(18.dp),
        )
      }

      if (showExpandArrow) {
        IconButton(onClick = onToggleExpand) {
          Icon(
            imageVector = if (isExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
            contentDescription = if (isExpanded) "Свернуть узлы" else "Показать узлы",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun SubServerRow(
  index: Int,
  server: VpnServer,
  isSelected: Boolean,
  onClick: () -> Unit,
) {
  val pingText = when {
    server.verifyState == ServerVerifyState.VERIFIED && server.verifiedPingMs != null -> {
      val speedPart = server.formattedSpeed?.let { " • $it" }.orEmpty()
      "✓ ${server.verifiedPingMs} мс$speedPart"
    }
    server.verifyState == ServerVerifyState.TIMEOUT -> "Таймаут"
    server.pingMs != null -> {
      val speedPart = server.formattedSpeed?.let { " • $it" }.orEmpty()
      "${server.pingMs} мс$speedPart"
    }
    else -> server.formattedSpeed ?: "—"
  }
  val pingColor = when {
    server.verifyState == ServerVerifyState.VERIFIED && server.isSlowSpeed -> AmberPulse
    server.verifyState == ServerVerifyState.VERIFIED -> EmeraldSignal
    server.verifyState == ServerVerifyState.TIMEOUT -> CoralAlert
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }

  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .clip(RoundedCornerShape(10.dp))
      .clickable(onClick = onClick),
    shape = RoundedCornerShape(10.dp),
    color = if (isSelected) ElectricCyan.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceContainer,
    border = if (isSelected) BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.45f)) else null,
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = "#$index",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = server.name,
          style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = server.protocolBadge,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Text(
        text = pingText,
        style = MaterialTheme.typography.labelSmall,
        color = pingColor,
      )
      if (isSelected) {
        Icon(
          imageVector = Icons.Rounded.Check,
          contentDescription = "Активный узел",
          tint = ElectricCyan,
          modifier = Modifier.size(16.dp),
        )
      }
    }
  }
}
