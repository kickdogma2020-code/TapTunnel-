package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.KnownRegions
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.ui.components.Formatters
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
  onOpenConfig: () -> Unit,
  modifier: Modifier = Modifier,
  selectedServer: VpnServer? = null,
  onNextServer: (() -> Unit)? = null,
  hasServersToSwitch: Boolean = false,
  onOpenSplitTunneling: (() -> Unit)? = null,
  splitTunnelBadge: String? = null,
) {
  val selectedRegion = KnownRegions.findByCode(settings.selectedRegionCode)
  val isSelectedVerified = selectedServer?.verifyState == ServerVerifyState.VERIFIED
  val displayFlag = selectedServer?.countryFlag ?: selectedRegion.flagEmoji
  val displayLabel = selectedServer?.name ?: selectedRegion.label
  val displaySubtitle = if (selectedServer != null) {
    val tail = when {
      selectedServer.verifyState == ServerVerifyState.VERIFIED && selectedServer.verifiedPingMs != null ->
        "✓ Проверен (${selectedServer.verifiedPingMs} мс)"
      selectedServer.verifyState == ServerVerifyState.TIMEOUT -> "Таймаут"
      selectedServer.pingMs != null -> "TCP: ${selectedServer.pingMs} мс"
      else -> "${selectedServer.host}:${selectedServer.port}"
    }
    "${selectedServer.protocolBadge} • $tail"
  } else {
    selectedRegion.subtitle
  }

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.background),
  ) {
    Image(
      painter = painterResource(id = R.drawable.img_vpn_backdrop_1797282188697),
      contentDescription = null,
      contentScale = ContentScale.Crop,
      modifier = Modifier
        .fillMaxWidth()
        .height(280.dp)
        .align(Alignment.BottomCenter)
        .alpha(0.32f),
    )
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(300.dp)
        .align(Alignment.BottomCenter)
        .background(
          Brush.verticalGradient(
            colors = listOf(
              MaterialTheme.colorScheme.background,
              MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
              MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
            ),
          ),
        ),
    )

    BoxWithConstraints(
      modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 16.dp),
      contentAlignment = Alignment.TopCenter,
    ) {
      val isWide = maxWidth >= 640.dp
      if (isWide) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 960.dp),
          horizontalArrangement = Arrangement.spacedBy(24.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            StatusHeader(tunnelState = tunnelState)
            Spacer(modifier = Modifier.height(16.dp))
            SingleTapPowerButton(
              connectionState = tunnelState.connectionState,
              onSingleTap = onSingleTapToggle,
            )
          }
          Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(14.dp),
          ) {
            AnimatedVisibility(visible = tunnelState.errorMessage != null) {
              ErrorBanner(
                message = tunnelState.errorMessage.orEmpty(),
                onOpenConfig = onOpenConfig,
              )
            }
            RegionSelectorCard(
              regionFlag = displayFlag,
              regionLabel = displayLabel,
              regionSubtitle = displaySubtitle,
              isVerified = isSelectedVerified,
              showNextButton = hasServersToSwitch && onNextServer != null,
              onNextClick = { onNextServer?.invoke() },
              onClick = onOpenRegions,
            )
            LiveTelemetrySection(tunnelState = tunnelState, mtu = settings.mtu)
            ProxyPortsBar(tunnelState = tunnelState, onOpenConfig = onOpenConfig)
            if (onOpenSplitTunneling != null) {
              SplitTunnelShortcutBar(
                badge = splitTunnelBadge.orEmpty(),
                onClick = onOpenSplitTunneling,
              )
            }
          }
        }
      } else {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 520.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          StatusHeader(tunnelState = tunnelState)
          Spacer(modifier = Modifier.height(14.dp))

          SingleTapPowerButton(
            connectionState = tunnelState.connectionState,
            onSingleTap = onSingleTapToggle,
          )

          Spacer(modifier = Modifier.height(16.dp))

          AnimatedVisibility(visible = tunnelState.errorMessage != null) {
            ErrorBanner(
              message = tunnelState.errorMessage.orEmpty(),
              onOpenConfig = onOpenConfig,
              modifier = Modifier.padding(bottom = 12.dp),
            )
          }

          RegionSelectorCard(
            regionFlag = displayFlag,
            regionLabel = displayLabel,
            regionSubtitle = displaySubtitle,
            isVerified = isSelectedVerified,
            showNextButton = hasServersToSwitch && onNextServer != null,
            onNextClick = { onNextServer?.invoke() },
            onClick = onOpenRegions,
          )

          Spacer(modifier = Modifier.height(14.dp))
          LiveTelemetrySection(tunnelState = tunnelState, mtu = settings.mtu)
          Spacer(modifier = Modifier.height(14.dp))
          ProxyPortsBar(tunnelState = tunnelState, onOpenConfig = onOpenConfig)
          if (onOpenSplitTunneling != null) {
            Spacer(modifier = Modifier.height(10.dp))
            SplitTunnelShortcutBar(
              badge = splitTunnelBadge.orEmpty(),
              onClick = onOpenSplitTunneling,
            )
          }
          Spacer(modifier = Modifier.height(16.dp))
        }
      }
    }
  }
}

@Composable
private fun StatusHeader(tunnelState: TunnelUiState) {
  val isAutoHopping = (tunnelState.connectionState == VpnConnectionState.CONNECTED ||
    tunnelState.connectionState == VpnConnectionState.CONNECTING) &&
    !tunnelState.isChannelVerified &&
    tunnelState.autoHopAttempt > 0

  val statusColor by animateColorAsState(
    targetValue = when {
      tunnelState.connectionState == VpnConnectionState.CONNECTED && tunnelState.isChannelVerified -> EmeraldSignal
      isAutoHopping -> AmberPulse
      tunnelState.connectionState == VpnConnectionState.CONNECTED -> EmeraldSignal
      tunnelState.connectionState == VpnConnectionState.CONNECTING -> AmberPulse
      tunnelState.connectionState == VpnConnectionState.DISCONNECTING -> AmberPulse
      tunnelState.connectionState == VpnConnectionState.ERROR -> CoralAlert
      else -> ElectricCyan
    },
    animationSpec = tween(250),
    label = "status_color",
  )

  val statusText = when {
    tunnelState.connectionState == VpnConnectionState.CONNECTED && tunnelState.isChannelVerified ->
      "КАНАЛ ПРОВЕРЕН"
    isAutoHopping ->
      "ПОДБОР КАНАЛА ${tunnelState.autoHopAttempt}/${tunnelState.autoHopMaxAttempts}"
    tunnelState.connectionState == VpnConnectionState.DISCONNECTED ->
      stringResource(R.string.status_disconnected)
    tunnelState.connectionState == VpnConnectionState.CONNECTING ->
      stringResource(R.string.status_connecting)
    tunnelState.connectionState == VpnConnectionState.CONNECTED ->
      stringResource(R.string.status_connected)
    tunnelState.connectionState == VpnConnectionState.DISCONNECTING ->
      stringResource(R.string.status_disconnecting)
    else -> stringResource(R.string.status_error)
  }

  val messageColor = when {
    tunnelState.connectionState == VpnConnectionState.CONNECTED && tunnelState.isChannelVerified -> EmeraldSignal
    isAutoHopping -> AmberPulse
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }

  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
      ) {
        Icon(
          imageVector = Icons.Rounded.Shield,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier
            .padding(6.dp)
            .size(16.dp),
        )
      }
      Text(
        text = stringResource(R.string.app_name),
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.onBackground,
      )
    }

    Spacer(modifier = Modifier.height(10.dp))

    Surface(
      modifier = Modifier.testTag("vpn_status_pill"),
      shape = CircleShape,
      color = statusColor.copy(alpha = 0.12f),
      border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Box(
          modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(statusColor),
        )
        Text(
          text = statusText.uppercase(),
          style = MaterialTheme.typography.labelLarge,
          color = statusColor,
        )
      }
    }

    Spacer(modifier = Modifier.height(6.dp))
    Text(
      text = tunnelState.statusMessage,
      style = if (tunnelState.isChannelVerified) {
        MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
      } else {
        MaterialTheme.typography.bodyMedium
      },
      color = messageColor,
      textAlign = TextAlign.Center,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.testTag("vpn_status_message"),
    )
    if (tunnelState.isChannelVerified && !tunnelState.exitIp.isNullOrBlank()) {
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = "Внешний IP: ${tunnelState.exitIp}",
        style = MaterialTheme.typography.labelSmall,
        color = EmeraldSignal.copy(alpha = 0.9f),
        textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
private fun SingleTapPowerButton(
  connectionState: VpnConnectionState,
  onSingleTap: () -> Unit,
) {
  val haptic = LocalHapticFeedback.current
  val isConnecting = connectionState == VpnConnectionState.CONNECTING ||
    connectionState == VpnConnectionState.DISCONNECTING
  val isConnected = connectionState == VpnConnectionState.CONNECTED

  val accentColor by animateColorAsState(
    targetValue = when (connectionState) {
      VpnConnectionState.CONNECTED -> EmeraldSignal
      VpnConnectionState.CONNECTING, VpnConnectionState.DISCONNECTING -> AmberPulse
      VpnConnectionState.ERROR -> CoralAlert
      VpnConnectionState.DISCONNECTED -> ElectricCyan
    },
    animationSpec = spring(),
    label = "accent_color",
  )

  val buttonScale by animateFloatAsState(
    targetValue = when {
      isConnected -> 1.04f
      isConnecting -> 0.98f
      else -> 1.0f
    },
    animationSpec = spring(),
    label = "button_scale",
  )

  val infiniteTransition = rememberInfiniteTransition(label = "ring_pulse")
  val pulseProgress by infiniteTransition.animateFloat(
    initialValue = 0.88f,
    targetValue = 1.04f,
    animationSpec = infiniteRepeatable(
      animation = tween(
        durationMillis = if (isConnecting) 750 else if (isConnected) 1400 else 2200,
        easing = FastOutSlowInEasing,
      ),
      repeatMode = RepeatMode.Reverse,
    ),
    label = "pulse_progress",
  )
  val rippleRadiusFraction by infiniteTransition.animateFloat(
    initialValue = 0.72f,
    targetValue = 1.0f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 1600, easing = LinearEasing),
      repeatMode = RepeatMode.Restart,
    ),
    label = "ripple_radius",
  )
  val sweepRotation by infiniteTransition.animateFloat(
    initialValue = 0f,
    targetValue = 360f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = 1800, easing = LinearEasing),
      repeatMode = RepeatMode.Restart,
    ),
    label = "sweep_rotation",
  )

  val actionLabel = when (connectionState) {
    VpnConnectionState.CONNECTED -> stringResource(R.string.tap_to_disconnect)
    VpnConnectionState.CONNECTING -> stringResource(R.string.tap_to_cancel)
    VpnConnectionState.DISCONNECTING -> stringResource(R.string.status_disconnecting)
    VpnConnectionState.DISCONNECTED,
    VpnConnectionState.ERROR -> stringResource(R.string.tap_to_connect)
  }

  val innerBadgeText = when (connectionState) {
    VpnConnectionState.CONNECTED -> "АКТИВЕН"
    VpnConnectionState.CONNECTING -> "ПОДКЛЮЧЕНИЕ"
    VpnConnectionState.DISCONNECTING -> "ОТКЛЮЧЕНИЕ"
    VpnConnectionState.ERROR -> "ПОВТОР"
    VpnConnectionState.DISCONNECTED -> "СТАРТ"
  }

  val centerIcon = if (isConnected) Icons.Rounded.VerifiedUser else Icons.Rounded.PowerSettingsNew

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(
      modifier = Modifier.size(228.dp),
      contentAlignment = Alignment.Center,
    ) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val baseRadius = (size.minDimension / 2f) * 0.90f
        val outerRadius = baseRadius * if (isConnecting || isConnected) pulseProgress * 0.96f else 0.92f

        // Ambient luxury radial aura
        drawCircle(
          brush = Brush.radialGradient(
            colors = listOf(
              accentColor.copy(alpha = if (isConnected) 0.24f else if (isConnecting) 0.18f else 0.11f),
              Color.Transparent,
            ),
            center = center,
            radius = size.minDimension / 2f,
          ),
          radius = size.minDimension / 2f,
          center = center,
        )

        // Expanding emerald halo when connected
        if (isConnected) {
          val expandingAlpha = ((1f - rippleRadiusFraction) / 0.28f).coerceIn(0f, 1f) * 0.38f
          drawCircle(
            color = accentColor.copy(alpha = expandingAlpha),
            radius = (size.minDimension / 2f) * rippleRadiusFraction,
            center = center,
            style = Stroke(width = 2.dp.toPx()),
          )
        }

        // Metallic outer ring
        drawCircle(
          color = accentColor.copy(alpha = if (isConnected) 0.14f else if (isConnecting) 0.11f else 0.06f),
          radius = outerRadius,
          center = center,
        )
        drawCircle(
          brush = Brush.linearGradient(
            colors = listOf(
              accentColor.copy(alpha = if (isConnected) 0.65f else 0.35f),
              accentColor.copy(alpha = 0.08f),
              accentColor.copy(alpha = if (isConnected) 0.50f else 0.25f),
            ),
          ),
          radius = outerRadius,
          center = center,
          style = Stroke(width = 1.5.dp.toPx()),
        )

        // Dual counter-rotating radar arcs while connecting/disconnecting
        if (isConnecting) {
          val arcRadius = size.minDimension * 0.43f
          val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
          val arcTopLeft = Offset(center.x - arcRadius, center.y - arcRadius)
          drawArc(
            color = accentColor,
            startAngle = sweepRotation,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round),
          )
          drawArc(
            color = accentColor.copy(alpha = 0.45f),
            startAngle = -sweepRotation + 180f,
            sweepAngle = 70f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
          )
        }
      }

      // Single-tap primary circular button (no swipe gesture anywhere)
      Surface(
        modifier = Modifier
          .size(164.dp)
          .scale(buttonScale)
          .minimumInteractiveComponentSize()
          .testTag("vpn_toggle_button")
          .semantics {
            contentDescription = actionLabel
          }
          .clip(CircleShape)
          .clickable(
            enabled = connectionState != VpnConnectionState.DISCONNECTING,
            role = Role.Button,
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.LongPress)
              onSingleTap()
            },
          ),
        shape = CircleShape,
        color = Color.Transparent,
        border = BorderStroke(
          width = 2.5.dp,
          brush = Brush.verticalGradient(
            colors = listOf(
              accentColor.copy(alpha = 0.95f),
              accentColor.copy(alpha = 0.40f),
            ),
          ),
        ),
        shadowElevation = if (isConnected) 20.dp else 10.dp,
      ) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .background(
              Brush.radialGradient(
                colors = listOf(
                  accentColor.copy(alpha = if (isConnected) 0.28f else if (isConnecting) 0.20f else 0.13f),
                  MaterialTheme.colorScheme.surface,
                ),
              ),
            ),
          contentAlignment = Alignment.Center,
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
          ) {
            Icon(
              imageVector = centerIcon,
              contentDescription = null,
              tint = accentColor,
              modifier = Modifier.size(52.dp),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
              text = innerBadgeText,
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
              color = accentColor,
            )
          }
        }
      }
    }

    Spacer(modifier = Modifier.height(8.dp))
    Text(
      text = actionLabel,
      style = MaterialTheme.typography.labelLarge,
      color = accentColor,
      textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(4.dp))
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      Icon(
        imageVector = Icons.Rounded.TouchApp,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(14.dp),
      )
      Text(
        text = stringResource(R.string.one_tap_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
private fun RegionSelectorCard(
  regionFlag: String,
  regionLabel: String,
  regionSubtitle: String,
  isVerified: Boolean = false,
  showNextButton: Boolean = false,
  onNextClick: () -> Unit = {},
  onClick: () -> Unit,
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .testTag("region_selector_card")
      .clip(MaterialTheme.shapes.large)
      .clickable(onClick = onClick),
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ),
    border = BorderStroke(
      1.dp,
      if (isVerified) EmeraldSignal.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
    ),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = regionFlag,
            style = MaterialTheme.typography.titleLarge,
          )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.label_region),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = regionLabel,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = regionSubtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isVerified) EmeraldSignal else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (showNextButton) {
          Surface(
            modifier = Modifier
              .minimumInteractiveComponentSize()
              .clip(RoundedCornerShape(12.dp))
              .clickable(onClick = onNextClick)
              .testTag("next_server_button"),
            shape = RoundedCornerShape(12.dp),
            color = EmeraldSignal.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, EmeraldSignal.copy(alpha = 0.45f)),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
              Text(
                text = "Следующий",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = EmeraldSignal,
              )
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = "Переключиться на следующий узел",
                tint = EmeraldSignal,
                modifier = Modifier.size(15.dp),
              )
            }
          }
        }

        Surface(
          modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .testTag("choose_region_button"),
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = stringResource(R.string.label_change),
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.primary,
            )
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(16.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun LiveTelemetrySection(
  tunnelState: TunnelUiState,
  mtu: Int,
) {
  val isActivated = tunnelState.connectionState == VpnConnectionState.CONNECTED ||
    tunnelState.connectionState == VpnConnectionState.CONNECTING

  Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    AnimatedVisibility(
      visible = isActivated,
      enter = fadeIn(tween(250)) + expandVertically(),
      exit = fadeOut(tween(200)) + shrinkVertically(),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .testTag("live_stats_section"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Box(
              modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(
                  if (tunnelState.connectionState == VpnConnectionState.CONNECTED) {
                    EmeraldSignal
                  } else {
                    AmberPulse
                  },
                ),
            )
            Text(
              text = stringResource(R.string.stats_live_header),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.onBackground,
            )
          }
          Text(
            text = if (tunnelState.socksProxyPort > 0) "127.0.0.1:${tunnelState.socksProxyPort}" else "sing-box",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }

        val pingColor = when (val ping = tunnelState.pingMs) {
          null -> MaterialTheme.colorScheme.onSurfaceVariant
          in 0..79 -> EmeraldSignal
          in 80..180 -> AmberPulse
          else -> CoralAlert
        }
        val pingValue = when {
          tunnelState.pingMs != null -> "${tunnelState.pingMs} мс"
          tunnelState.connectionState == VpnConnectionState.CONNECTED -> stringResource(R.string.ping_measuring)
          else -> stringResource(R.string.ping_standby)
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          TelemetryTile(
            icon = Icons.Rounded.ArrowDownward,
            iconTint = EmeraldSignal,
            label = stringResource(R.string.label_download),
            value = Formatters.formatSpeed(tunnelState.downloadSpeedBytesPerSec),
            subValue = Formatters.formatBytes(tunnelState.bytesReceived),
            modifier = Modifier
              .weight(1f)
              .testTag("stat_download_tile"),
          )
          TelemetryTile(
            icon = Icons.Rounded.ArrowUpward,
            iconTint = ElectricCyan,
            label = stringResource(R.string.label_upload),
            value = Formatters.formatSpeed(tunnelState.uploadSpeedBytesPerSec),
            subValue = Formatters.formatBytes(tunnelState.bytesSent),
            modifier = Modifier
              .weight(1f)
              .testTag("stat_upload_tile"),
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          TelemetryTile(
            icon = Icons.Rounded.Schedule,
            iconTint = MaterialTheme.colorScheme.primary,
            label = stringResource(R.string.label_session_time),
            value = Formatters.formatDuration(tunnelState.elapsedSeconds),
            subValue = "TUN MTU $mtu",
            modifier = Modifier
              .weight(1f)
              .testTag("stat_duration_tile"),
          )
          TelemetryTile(
            icon = Icons.Rounded.NetworkCheck,
            iconTint = pingColor,
            label = stringResource(R.string.label_ping),
            value = pingValue,
            valueColor = if (tunnelState.pingMs != null) pingColor else MaterialTheme.colorScheme.onSurface,
            subValue = if (tunnelState.httpProxyPort > 0) "HTTP :${tunnelState.httpProxyPort}" else "sing-box RTT",
            modifier = Modifier
              .weight(1f)
              .testTag("stat_ping_tile"),
          )
        }
      }
    }

    AnimatedVisibility(
      visible = !isActivated,
      enter = fadeIn(tween(200)),
      exit = fadeOut(tween(150)),
    ) {
      Surface(
        modifier = Modifier
          .fillMaxWidth()
          .testTag("stats_standby_card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.Speed,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = stringResource(R.string.stats_standby_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

@Composable
private fun TelemetryTile(
  icon: ImageVector,
  iconTint: Color,
  label: String,
  value: String,
  subValue: String,
  modifier: Modifier = Modifier,
  valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  Card(
    modifier = modifier,
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surface,
    ),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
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
        style = MaterialTheme.typography.labelLarge.copy(
          fontFamily = MaterialTheme.typography.labelMedium.fontFamily,
        ),
        color = valueColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subValue,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun ProxyPortsBar(
  tunnelState: TunnelUiState,
  onOpenConfig: () -> Unit,
) {
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .testTag("open_config_bar")
      .clip(MaterialTheme.shapes.medium)
      .clickable(onClick = onOpenConfig),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Tune,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(18.dp),
        )
        Column {
          Text(
            text = stringResource(R.string.config_title),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "SOCKS5: ${if (tunnelState.socksProxyPort > 0) tunnelState.socksProxyPort else "авто"} • HTTP: ${if (tunnelState.httpProxyPort > 0) tunnelState.httpProxyPort else "авто"}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun SplitTunnelShortcutBar(
  badge: String,
  onClick: () -> Unit,
) {
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .minimumInteractiveComponentSize()
      .testTag("home_open_split_tunnel_bar")
      .clip(MaterialTheme.shapes.medium)
      .clickable(onClick = onClick),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.weight(1f),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.AltRoute,
          contentDescription = null,
          tint = EmeraldSignal,
          modifier = Modifier.size(18.dp),
        )
        Column {
          Text(
            text = "Раздельное туннелирование",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
          )
          if (badge.isNotBlank()) {
            Text(
              text = badge,
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun ErrorBanner(
  message: String,
  onOpenConfig: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("error_banner"),
    shape = MaterialTheme.shapes.medium,
    color = CoralAlert.copy(alpha = 0.14f),
    border = BorderStroke(1.dp, CoralAlert.copy(alpha = 0.45f)),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.ErrorOutline,
          contentDescription = null,
          tint = CoralAlert,
        )
        Text(
          text = message,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
      Surface(
        modifier = Modifier
          .minimumInteractiveComponentSize()
          .clip(RoundedCornerShape(10.dp))
          .clickable(onClick = onOpenConfig)
          .testTag("error_open_config_button"),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.Tune,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text = "Открыть Параметры",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }
    }
  }
}
