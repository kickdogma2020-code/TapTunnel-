package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.model.VpnConnectionState
import com.example.servers.data.FastNodeProber
import com.example.servers.data.GeoIpResolver
import com.example.vpn.ConnectionController
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TapTunnelWidgetProvider : AppWidgetProvider() {

  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    for (widgetId in appWidgetIds) {
      updateSingleWidget(context, appWidgetManager, widgetId)
    }
    refreshDirectGeoAsyncIfNeeded(context)
  }

  override fun onReceive(context: Context, intent: Intent) {
    super.onReceive(context, intent)
    when (intent.action) {
      ACTION_WIDGET_TOGGLE -> handleToggleAction(context)
      ACTION_WIDGET_REFRESH -> {
        updateAllWidgets(context)
        refreshDirectGeoAsyncIfNeeded(context, force = true)
      }
      AppWidgetManager.ACTION_APPWIDGET_UPDATE -> {
        updateAllWidgets(context)
        refreshDirectGeoAsyncIfNeeded(context)
      }
    }
  }

  private fun handleToggleAction(context: Context) {
    val liveState = TunnelStateHolder.state.value.connectionState
    val stored = WidgetStateStore.load(context)
    val isCurrentlyActive = liveState == VpnConnectionState.CONNECTED ||
      liveState == VpnConnectionState.CONNECTING ||
      (liveState == VpnConnectionState.DISCONNECTED && (stored.isConnected || stored.isConnecting))

    if (isCurrentlyActive) {
      ConnectionController.disconnect(context)
      refreshDirectGeoAsyncIfNeeded(context, force = true)
      return
    }

    val prepareIntent = runCatching { VpnService.prepare(context) }.getOrNull()
    if (prepareIntent != null) {
      val launchIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(MainActivity.EXTRA_AUTO_START_VPN, true)
      }
      context.startActivity(launchIntent)
    } else {
      ContextCompat.startForegroundService(context, TapTunnelVpnService.toggleFromSystemIntent(context))
    }
  }

  companion object {
    const val ACTION_WIDGET_TOGGLE = "com.example.widget.ACTION_WIDGET_TOGGLE"
    const val ACTION_WIDGET_REFRESH = "com.example.widget.ACTION_WIDGET_REFRESH"

    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastDirectFetchAttemptMs: Long = 0L
    private const val DIRECT_FETCH_THROTTLE_MS = 30_000L

    fun updateAllWidgets(context: Context) {
      val appWidgetManager = AppWidgetManager.getInstance(context) ?: return
      val component = ComponentName(context, TapTunnelWidgetProvider::class.java)
      val widgetIds = runCatching { appWidgetManager.getAppWidgetIds(component) }.getOrNull() ?: return
      if (widgetIds.isEmpty()) return
      for (widgetId in widgetIds) {
        updateSingleWidget(context, appWidgetManager, widgetId)
      }
    }

    fun refreshDirectGeoAsyncIfNeeded(context: Context, force: Boolean = false) {
      val liveState = TunnelStateHolder.state.value.connectionState
      if (liveState == VpnConnectionState.CONNECTED || liveState == VpnConnectionState.CONNECTING) {
        return
      }
      val now = System.currentTimeMillis()
      if (!force && (now - lastDirectFetchAttemptMs) < DIRECT_FETCH_THROTTLE_MS) {
        return
      }
      lastDirectFetchAttemptMs = now
      val appCtx = context.applicationContext
      widgetScope.launch {
        val currentLive = TunnelStateHolder.state.value.connectionState
        if (currentLive == VpnConnectionState.CONNECTED || currentLive == VpnConnectionState.CONNECTING) {
          return@launch
        }
        val geo = runCatching { FastNodeProber.fetchDirectGeo(timeoutMs = 3_500L) }.getOrNull()
        val afterLive = TunnelStateHolder.state.value.connectionState
        if (afterLive == VpnConnectionState.CONNECTED || afterLive == VpnConnectionState.CONNECTING) {
          return@launch
        }
        if (geo != null && !geo.exitIp.isNullOrBlank()) {
          val code = geo.countryCode?.trim()?.uppercase().orEmpty()
          val label = if (code.length == 2) GeoIpResolver.countryNameRu(code) else ""
          WidgetStateStore.saveDirectGeo(
            context = appCtx,
            directIp = geo.exitIp,
            directCountryCode = code,
            directCountryLabel = label,
          )
        } else {
          WidgetStateStore.clearDirectGeo(appCtx)
        }
        updateAllWidgets(appCtx)
      }
    }

    private fun updateSingleWidget(
      context: Context,
      appWidgetManager: AppWidgetManager,
      widgetId: Int,
    ) {
      val snapshot = resolveSnapshot(context)
      val views = RemoteViews(context.packageName, R.layout.widget_taptunnel)
      val isActive = snapshot.isConnected || snapshot.isConnecting

      views.setTextViewText(R.id.widget_status_line, snapshot.topStatusText)
      views.setTextColor(
        R.id.widget_status_line,
        when {
          snapshot.isConnected -> Color.parseColor("#FF86EFAC")
          snapshot.isConnecting -> Color.parseColor("#FFFACC15")
          else -> Color.parseColor("#FFFACC15")
        },
      )

      val isReconnecting = snapshot.isConnecting && (
        snapshot.ipDisplayText.startsWith("Переподключ") ||
          snapshot.topStatusText.contains("Переподключ")
        )
      views.setTextViewText(R.id.widget_ip_line, snapshot.ipDisplayText)
      views.setTextColor(
        R.id.widget_ip_line,
        if (isReconnecting) Color.parseColor("#FFFACC15") else Color.parseColor("#FFFFFFFF"),
      )

      views.setTextViewText(R.id.widget_country_line, snapshot.regionDisplayText)
      views.setTextColor(R.id.widget_country_line, Color.parseColor("#FFE5E7EB"))

      views.setImageViewResource(R.id.widget_toggle_button, R.drawable.ic_widget_power)
      views.setInt(
        R.id.widget_toggle_button,
        "setBackgroundResource",
        if (isActive) R.drawable.widget_btn_stop else R.drawable.widget_btn_start,
      )
      views.setInt(
        R.id.widget_toggle_button,
        "setColorFilter",
        Color.parseColor("#FFFFFFFF"),
      )
      views.setContentDescription(
        R.id.widget_toggle_button,
        context.getString(if (isActive) R.string.widget_stop else R.string.widget_start),
      )

      val openAppIntent = PendingIntent.getActivity(
        context,
        2001,
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
      views.setOnClickPendingIntent(R.id.widget_root, openAppIntent)

      val toggleIntent = PendingIntent.getBroadcast(
        context,
        2002,
        Intent(context, TapTunnelWidgetProvider::class.java).apply {
          action = ACTION_WIDGET_TOGGLE
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
      views.setOnClickPendingIntent(R.id.widget_toggle_button, toggleIntent)

      appWidgetManager.updateAppWidget(widgetId, views)
    }

    internal fun resolveSnapshot(context: Context): WidgetStateSnapshot {
      val stored = WidgetStateStore.load(context)
      val live = TunnelStateHolder.state.value
      val now = System.currentTimeMillis()
      val isLiveActive = live.connectionState == VpnConnectionState.CONNECTED ||
        live.connectionState == VpnConnectionState.CONNECTING ||
        live.connectionState == VpnConnectionState.DISCONNECTING
      val useLive = isLiveActive ||
        live.connectionState == VpnConnectionState.ERROR ||
        TunnelStateHolder.getCandidatePool().isNotEmpty()
      return if (useLive) {
        val searchCode = live.activeCountryCode ?: live.searchProgress.targetCountryCode
        val activeFlag = when {
          isLiveActive && !live.resolvedCountryFlag.isNullOrBlank() -> live.resolvedCountryFlag
          isLiveActive && live.activeCountryFlag.isNotBlank() -> live.activeCountryFlag
          isLiveActive && live.phaseLabel.startsWith("Поиск") && searchCode.isNullOrBlank() -> "🌐"
          isLiveActive && !searchCode.isNullOrBlank() -> GeoIpResolver.flagEmoji(searchCode)
          else -> live.activeCountryFlag.ifBlank { stored.flag }
        }
        val activeCountryLabel = when {
          isLiveActive && !live.resolvedCountryCode.isNullOrBlank() ->
            GeoIpResolver.countryNameRu(live.resolvedCountryCode)
          isLiveActive && !searchCode.isNullOrBlank() ->
            GeoIpResolver.countryNameRu(searchCode)
          isLiveActive && live.activeRegionName.isNotBlank() ->
            live.activeRegionName
          isLiveActive && live.phaseLabel.startsWith("Поиск") ->
            "Самый быстрый"
          else -> live.activeRegionName.ifBlank { stored.countryLabel }
        }
        WidgetStateStore.fromTunnelState(
          connectionState = live.connectionState,
          isVerified = live.isChannelVerified,
          autoHopAttempt = live.autoHopAttempt,
          autoHopMaxAttempts = live.autoHopMaxAttempts,
          flag = activeFlag,
          countryLabel = activeCountryLabel,
          exitIp = live.exitIp,
          timestampMillis = now,
          phaseLabel = live.phaseLabel,
          resolvedCountryCode = live.resolvedCountryCode,
          directIp = stored.directIp,
          directCountryCode = stored.directCountryCode,
          directCountryLabel = stored.directCountryLabel,
        )
      } else {
        stored
      }
    }
  }
}
