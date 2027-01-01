package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.KnownRegions
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.servers.data.GeoIpResolver
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.ui.theme.AmberPulse
import com.example.ui.theme.CoralAlert
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.EmeraldSignal

@Composable
fun HomeScreen(
  tunnelState: TunnelUiState,
  settings: TunnelSettings,
  onSingleTapToggle: () -> Unit,
  onOpenRegions: () -> Unit,
  onOpenStats: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
  selectedServer: VpnServer? = null,
  selectedServerNumber: Int = 1,
  isAutoFastestSelected: Boolean = true,
  selectedCountryCode: String? = null,
  onNextServer: (() -> Unit)? = null,
  hasServersToSwitch: Boolean = false,
) {
  val isConnecting = tunnelState.connectionState == VpnConnectionState.CONNECTING ||
    (tunnelState.connectionState == VpnConnectionState.CONNECTED && !tunnelState.isChannelVerified)
  val isDisconnecting = tunnelState.connectionState == VpnConnectionState.DISCONNECTING
  val isConnected = tunnelState.connectionState == VpnConnectionState.CONNECTED && tunnelState.isChannelVerified
  val isActive = tunnelState.connectionState == VpnConnectionState.CONNECTED ||
    tunnelState.connectionState == VpnConnectionState.CONNECTING

  val search = tunnelState.searchProgress
  val isReconnecting = isConnecting && tunnelState.phaseLabel.startsWith("Переподключение")
  val isSearchingAllCountries = isConnecting &&
    tunnelState.phaseLabel.startsWith("Поиск") &&
    search.targetCountryCode.isNullOrBlank() &&
    tunnelState.activeCountryCode.isNullOrBlank()
  val activeProbeCountryCode = (tunnelState.activeCountryCode ?: search.targetCountryCode)
    ?.takeIf { it.isNotBlank() }

  val resolvedCountryCode = when {
    isConnected && !tunnelState.resolvedCountryCode.isNullOrBlank() -> tunnelState.resolvedCountryCode
    isConnected && !tunnelState.activeCountryCode.isNullOrBlank() -> tunnelState.activeCountryCode
    isConnected && selectedServer != null -> selectedServer.effectiveCountryCode
    isConnecting && isSearchingAllCountries -> null
    isConnecting && activeProbeCountryCode != null -> activeProbeCountryCode
    !isAutoFastestSelected -> selectedCountryCode?.takeIf { it.isNotBlank() } ?: selectedServer?.effectiveCountryCode
    else -> null
  }
  val selectedRegion = KnownRegions.findByCode(resolvedCountryCode ?: settings.selectedRegionCode)

  val regionFlag = when {
    isConnected && !tunnelState.resolvedCountryFlag.isNullOrBlank() -> tunnelState.resolvedCountryFlag
    isConnected && tunnelState.activeCountryFlag.isNotBlank() -> tunnelState.activeCountryFlag
    isConnected && selectedServer != null -> selectedServer.effectiveCountryFlag
    isSearchingAllCountries -> "🌐"
    isConnecting && tunnelState.activeCountryFlag.isNotBlank() -> tunnelState.activeCountryFlag
    isConnecting && activeProbeCountryCode != null -> GeoIpResolver.flagEmoji(activeProbeCountryCode)
    isAutoFastestSelected && !isConnected -> "🌐"
    selectedServer != null && !isAutoFastestSelected -> selectedServer.effectiveCountryFlag
    resolvedCountryCode != null -> GeoIpResolver.flagEmoji(resolvedCountryCode)
    else -> selectedRegion.flagEmoji
  }

  val hasActualActiveCountry = isConnected || (
    isConnecting && !isSearchingAllCountries && (
      activeProbeCountryCode != null ||
        (tunnelState.activeRegionName.isNotBlank() &&
          !tunnelState.activeRegionName.contains("Самый быстрый", ignoreCase = true))
      )
    )

  val regionTitle = when {
    isConnected && !tunnelState.resolvedCountryCode.isNullOrBlank() ->
      GeoIpResolver.countryNameRu(tunnelState.resolvedCountryCode)
    isConnected && !tunnelState.activeCountryCode.isNullOrBlank() ->
      GeoIpResolver.countryNameRu(tunnelState.activeCountryCode)
    isConnected && tunnelState.activeRegionName.isNotBlank() &&
      !tunnelState.activeRegionName.contains("Самый быстрый", ignoreCase = true) ->
      tunnelState.activeRegionName
    isConnected && selectedServer != null ->
      GeoIpResolver.countryNameRu(selectedServer.effectiveCountryCode)
    isSearchingAllCountries -> "Поиск по всем странам…"
    isConnecting && activeProbeCountryCode != null -> GeoIpResolver.countryNameRu(activeProbeCountryCode)
    isConnecting && tunnelState.activeRegionName.isNotBlank() -> tunnelState.activeRegionName
    isAutoFastestSelected && !isConnected -> "Самый быстрый регион"
    selectedServer != null && !isAutoFastestSelected -> GeoIpResolver.countryNameRu(selectedServer.effectiveCountryCode)
    resolvedCountryCode != null -> GeoIpResolver.countryNameRu(resolvedCountryCode)
    else -> "Самый быстрый регион"
  }

  val regionPingMs = when {
    isConnecting -> null
    isConnected -> tunnelState.pingMs
    !isAutoFastestSelected -> selectedServer?.verifiedPingMs ?: selectedServer?.pingMs
    else -> null
  }

  val capsuleText = buildString {
    append(regionFlag)
    append(" ")
    append(regionTitle)
    if (isAutoFastestSelected && hasActualActiveCountry &&
      !regionTitle.contains("Самый быстрый", ignoreCase = true)
    ) {
      append(" (Авто)")
    }
    if (selectedServer != null && !isAutoFastestSelected && !isActive && selectedServerNumber > 1) {
      append(" #$selectedServerNumber")
    }
    if (regionPingMs != null) {
      append(" • ")
      append(regionPingMs)
      append(" мс")
    }
  }

  val headlineText = when {
    isDisconnecting -> "Отключение..."
    isReconnecting -> "Переподключение..."
    isConnecting -> tunnelState.phaseLabel.ifBlank { "Подключение..." }
    isConnected -> "Вы подключены"
    else -> "Запустите соединение"
  }

  val subtitleText = when {
    !tunnelState.errorMessage.isNullOrBlank() -> tunnelState.errorMessage
    isConnected && !tunnelState.exitIp.isNullOrBlank() -> {
      val geoSuffix = (tunnelState.resolvedCountryCode ?: tunnelState.activeCountryCode)?.let { " ($it)" }.orEmpty()
      val pingSuffix = tunnelState.pingMs?.let { " • $it мс" }.orEmpty()
      "Выход: ${tunnelState.exitIp}$geoSuffix$pingSuffix"
    }
    isConnected -> "Канал проверен • Интернет работает"
    isReconnecting -> {
      val attemptIdx = tunnelState.autoHopAttempt
      val attemptTot = tunnelState.autoHopMaxAttempts
      val targetInPhrase = activeProbeCountryCode?.let { GeoIpResolver.countryInPhraseRu(it) }
      when {
        attemptIdx > 0 && targetInPhrase != null ->
          "Переподключение $targetInPhrase ($attemptIdx/$attemptTot)…"
        attemptIdx > 0 ->
          "Переподключение ($attemptIdx/$attemptTot)…"
        else -> "Подбор резервного узла…"
      }
    }
    isConnecting -> {
      val attemptIdx = if (search.attemptIndex > 0) search.attemptIndex else tunnelState.autoHopAttempt
      val attemptTot = if (search.attemptTotal > 0) search.attemptTotal else tunnelState.autoHopMaxAttempts
      val checked = if (search.totalCount > 0) search.checkedCount else tunnelState.probeChecked
      val total = if (search.totalCount > 0) search.totalCount else tunnelState.probeTotal
      val targetInPhrase = activeProbeCountryCode?.let { GeoIpResolver.countryInPhraseRu(it) }
      when {
        total > 0 && tunnelState.phaseLabel.startsWith("Поиск") ->
          if (targetInPhrase != null) {
            "Проверено $checked/$total $targetInPhrase…"
          } else {
            "Поиск по всем странам… проверено $checked/$total"
          }
        attemptIdx > 0 && targetInPhrase != null ->
          "Проверка узла $targetInPhrase ($attemptIdx/$attemptTot)…"
        attemptIdx > 0 ->
          "Проверка узла ($attemptIdx/$attemptTot)…"
        else -> tunnelState.statusMessage.ifBlank { "Подключение к быстрому каналу…" }
      }
    }
    isDisconnecting -> "Закрытие туннеля…"
    else -> "Нажмите на сферу для подключения"
  }

  val subtitleColor = when {
    !tunnelState.errorMessage.isNullOrBlank() -> CoralAlert
    isConnected -> EmeraldSignal.copy(alpha = 0.9f)
    isReconnecting -> AmberPulse.copy(alpha = 0.92f)
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }

  val isSelectedVerified = selectedServer?.verifyState == ServerVerifyState.VERIFIED

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background)
      .statusBarsPadding()
      .navigationBarsPadding(),
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(horizontal = 20.dp, vertical = 14.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      // Top: minimalist TapTunnel brand mark on the left
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
      ) {
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = MaterialTheme.colorScheme.surfaceContainerHigh,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        ) {
          Icon(
            imageVector = Icons.Rounded.Shield,
            contentDescription = null,
            tint = if (isConnected) EmeraldSignal else ElectricCyan,
            modifier = Modifier
              .padding(7.dp)
              .size(18.dp),
          )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
          text = stringResource(R.string.app_name),
          style = MaterialTheme.typography.titleLarge.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp,
          ),
          color = MaterialTheme.colorScheme.onBackground,
        )
      }

      // Center: Large animated sphere + region capsule + bold state headline + IP/status
      Column(
        modifier = Modifier
          .weight(1f)
          .fillMaxWidth()
          .widthIn(max = 520.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        ConnectionSphere(
          connectionState = tunnelState.connectionState,
          isChannelVerified = tunnelState.isChannelVerified,
          isAutoHopping = isConnecting,
          onToggle = onSingleTapToggle,
        )

        Spacer(modifier = Modifier.height(24.dp))

        // Clickable region pill -> opens RegionPickerBottomSheet
        Surface(
          modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(onClick = onOpenRegions)
            .testTag("region_selector_card"),
          shape = CircleShape,
          color = MaterialTheme.colorScheme.surfaceContainer,
          border = BorderStroke(
            width = 1.dp,
            color = when {
              isConnected || isSelectedVerified -> EmeraldSignal.copy(alpha = 0.45f)
              isConnecting -> AmberPulse.copy(alpha = 0.4f)
              else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)
            },
          ),
        ) {
          Row(
            modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              text = capsuleText,
              style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
              ),
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Icon(
              imageVector = Icons.Rounded.KeyboardArrowDown,
              contentDescription = "Выбрать регион",
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(18.dp),
            )
          }
        }

        Spacer(modifier = Modifier.height(18.dp))

        Text(
          text = headlineText,
          style = MaterialTheme.typography.headlineMedium.copy(
            fontSize = 28.sp,
            lineHeight = 34.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.5).sp,
          ),
          color = MaterialTheme.colorScheme.onBackground,
          textAlign = TextAlign.Center,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.testTag("vpn_status_pill"),
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
          text = subtitleText,
          style = MaterialTheme.typography.bodyMedium.copy(
            fontSize = 13.sp,
            lineHeight = 18.sp,
          ),
          color = subtitleColor,
          textAlign = TextAlign.Center,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier
            .padding(horizontal = 16.dp)
            .testTag("vpn_status_message"),
        )
      }

      // Bottom: compact centered actions (control lives strictly on the central sphere)
      BottomControlPill(
        canSwitchNext = hasServersToSwitch && onNextServer != null,
        onNextServer = { onNextServer?.invoke() },
        onOpenStats = onOpenStats,
        onOpenSettings = onOpenSettings,
        modifier = Modifier
          .widthIn(max = 420.dp)
          .padding(bottom = 8.dp),
      )
    }
  }
}

@Composable
private fun ConnectionSphere(
  connectionState: VpnConnectionState,
  isChannelVerified: Boolean,
  isAutoHopping: Boolean,
  onToggle: () -> Unit,
) {
  val haptic = LocalHapticFeedback.current
  val isConnecting = connectionState == VpnConnectionState.CONNECTING ||
    connectionState == VpnConnectionState.DISCONNECTING ||
    isAutoHopping
  val isConnected = connectionState == VpnConnectionState.CONNECTED && !isConnecting

  val accentColor by animateColorAsState(
    targetValue = when {
      isConnected -> EmeraldSignal
      isConnecting -> AmberPulse
      connectionState == VpnConnectionState.ERROR -> CoralAlert
      else -> ElectricCyan
    },
    animationSpec = spring(),
    label = "sphere_accent",
  )

  val sphereScale by animateFloatAsState(
    targetValue = when {
      isConnected -> 1.03f
      isConnecting -> 0.98f
      else -> 1.0f
    },
    animationSpec = spring(),
    label = "sphere_scale",
  )

  val infiniteTransition = rememberInfiniteTransition(label = "sphere_anim")
  val pulseScale by infiniteTransition.animateFloat(
    initialValue = 0.88f,
    targetValue = 1.04f,
    animationSpec = infiniteRepeatable(
      animation = tween(
        durationMillis = if (isConnecting) 850 else 1800,
        easing = FastOutSlowInEasing,
      ),
      repeatMode = RepeatMode.Reverse,
    ),
    label = "pulse_scale",
  )
  val haloFraction by infiniteTransition.animateFloat(
    initialValue = 0.72f,
    targetValue = 1.0f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 2000, easing = LinearEasing),
      repeatMode = RepeatMode.Restart,
    ),
    label = "halo_fraction",
  )
  val orbitAngle by infiniteTransition.animateFloat(
    initialValue = 0f,
    targetValue = 360f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 1600, easing = LinearEasing),
      repeatMode = RepeatMode.Restart,
    ),
    label = "orbit_angle",
  )

  val actionLabel = when {
    isConnected -> stringResource(R.string.tap_to_disconnect)
    isConnecting -> stringResource(R.string.tap_to_cancel)
    else -> stringResource(R.string.tap_to_connect)
  }

  Box(
    modifier = Modifier.size(228.dp),
    contentAlignment = Alignment.Center,
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val center = Offset(size.width / 2f, size.height / 2f)
      val maxRadius = size.minDimension / 2f
      val orbRadius = maxRadius * 0.78f * if (isConnecting) pulseScale else 0.94f

      // Soft ambient outer glow
      drawCircle(
        brush = Brush.radialGradient(
          colors = listOf(
            accentColor.copy(
              alpha = when {
                isConnected -> 0.30f
                isConnecting -> 0.24f
                else -> 0.12f
              },
            ),
            accentColor.copy(alpha = 0.04f),
            Color.Transparent,
          ),
          center = center,
          radius = maxRadius,
        ),
        radius = maxRadius,
        center = center,
      )

      // Calm breathing halo when connected
      if (isConnected) {
        val haloAlpha = ((1f - haloFraction) / 0.28f).coerceIn(0f, 1f) * 0.35f
        drawCircle(
          color = accentColor.copy(alpha = haloAlpha),
          radius = maxRadius * haloFraction,
          center = center,
          style = Stroke(width = 1.8.dp.toPx()),
        )
      }

      // Outer gradient ring
      drawCircle(
        brush = Brush.linearGradient(
          colors = listOf(
            accentColor.copy(alpha = if (isConnected || isConnecting) 0.55f else 0.24f),
            accentColor.copy(alpha = 0.06f),
            accentColor.copy(alpha = if (isConnected || isConnecting) 0.40f else 0.18f),
          ),
        ),
        radius = orbRadius + 8.dp.toPx(),
        center = center,
        style = Stroke(width = 1.4.dp.toPx()),
      )

      // Rotating soft arc while probing/connecting
      if (isConnecting) {
        val arcRadius = maxRadius * 0.87f
        val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
        val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
        drawArc(
          color = accentColor,
          startAngle = orbitAngle,
          sweepAngle = 95f,
          useCenter = false,
          topLeft = arcTopLeft,
          size = arcSize,
          style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
        )
      }
    }

    Surface(
      modifier = Modifier
        .size(164.dp)
        .scale(sphereScale)
        .minimumInteractiveComponentSize()
        .testTag("vpn_toggle_button")
        .semantics { contentDescription = actionLabel }
        .clip(CircleShape)
        .clickable(
          enabled = connectionState != VpnConnectionState.DISCONNECTING,
          role = Role.Button,
          onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onToggle()
          },
        ),
      shape = CircleShape,
      color = Color.Transparent,
      border = BorderStroke(
        width = 1.5.dp,
        brush = Brush.verticalGradient(
          colors = listOf(
            accentColor.copy(alpha = if (isConnected || isConnecting) 0.85f else 0.45f),
            accentColor.copy(alpha = 0.18f),
          ),
        ),
      ),
      shadowElevation = if (isConnected) 22.dp else 10.dp,
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(
            Brush.radialGradient(
              colors = listOf(
                accentColor.copy(
                  alpha = when {
                    isConnected -> 0.34f
                    isConnecting -> 0.24f
                    else -> 0.14f
                  },
                ),
                MaterialTheme.colorScheme.surface,
              ),
              center = Offset(120f, 100f),
            ),
          ),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = if (isConnected && isChannelVerified) {
            Icons.Rounded.VerifiedUser
          } else {
            Icons.Rounded.PowerSettingsNew
          },
          contentDescription = null,
          tint = accentColor,
          modifier = Modifier.size(56.dp),
        )
      }
    }
  }
}

@Composable
private fun BottomControlPill(
  canSwitchNext: Boolean,
  onNextServer: () -> Unit,
  onOpenStats: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(28.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
    tonalElevation = 2.dp,
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 6.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      BottomActionChip(
        icon = Icons.Rounded.Refresh,
        label = "Дальше",
        contentDescription = "Следующий узел",
        enabled = canSwitchNext,
        onClick = onNextServer,
        modifier = Modifier
          .weight(1f)
          .testTag("next_server_button"),
      )
      BottomActionChip(
        icon = Icons.Rounded.BarChart,
        label = "Статистика",
        contentDescription = "Статистика",
        enabled = true,
        onClick = onOpenStats,
        modifier = Modifier
          .weight(1f)
          .testTag("stats_sheet_button"),
      )
      BottomActionChip(
        icon = Icons.Rounded.Settings,
        label = "Настройки",
        contentDescription = "Настройки",
        enabled = true,
        onClick = onOpenSettings,
        modifier = Modifier
          .weight(1f)
          .testTag("settings_button"),
      )
    }
  }
}

@Composable
private fun BottomActionChip(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  label: String,
  contentDescription: String,
  enabled: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val contentTint = if (enabled) {
    MaterialTheme.colorScheme.onSurface
  } else {
    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
  }
  Surface(
    modifier = modifier
      .minimumInteractiveComponentSize()
      .clip(RoundedCornerShape(22.dp))
      .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    shape = RoundedCornerShape(22.dp),
    color = Color.Transparent,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 4.dp, vertical = 8.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = contentTint,
        modifier = Modifier.size(20.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.copy(
          fontWeight = FontWeight.Medium,
          fontSize = 11.sp,
          lineHeight = 13.sp,
        ),
        color = contentTint,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
      )
    }
  }
}
