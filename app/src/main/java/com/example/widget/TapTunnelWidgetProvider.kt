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
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder

class TapTunnelWidgetProvider : AppWidgetProvider() {

  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    for (widgetId in appWidgetIds) {
      updateSingleWidget(context, appWidgetManager, widgetId)
    }
  }

  override fun onReceive(context: Context, intent: Intent) {
    super.onReceive(context, intent)
    when (intent.action) {
      ACTION_WIDGET_TOGGLE -> handleToggleAction(context)
      AppWidgetManager.ACTION_APPWIDGET_UPDATE -> updateAllWidgets(context)
    }
  }

  private fun handleToggleAction(context: Context) {
    val liveState = TunnelStateHolder.state.value.connectionState
    val stored = WidgetStateStore.load(context)
    val isCurrentlyActive = liveState == VpnConnectionState.CONNECTED ||
      liveState == VpnConnectionState.CONNECTING ||
      (liveState == VpnConnectionState.DISCONNECTED && (stored.isConnected || stored.isConnecting))

    if (isCurrentlyActive) {
      context.startService(TapTunnelVpnService.disconnectIntent(context))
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

    fun updateAllWidgets(context: Context) {
      val appWidgetManager = AppWidgetManager.getInstance(context) ?: return
      val component = ComponentName(context, TapTunnelWidgetProvider::class.java)
      val widgetIds = runCatching { appWidgetManager.getAppWidgetIds(component) }.getOrNull() ?: return
      if (widgetIds.isEmpty()) return
      for (widgetId in widgetIds) {
        updateSingleWidget(context, appWidgetManager, widgetId)
      }
    }

    private fun updateSingleWidget(
      context: Context,
      appWidgetManager: AppWidgetManager,
      widgetId: Int,
    ) {
      val snapshot = resolveSnapshot(context)
      val views = RemoteViews(context.packageName, R.layout.widget_taptunnel)

      val dotRes = when {
        snapshot.isConnected -> R.drawable.widget_dot_green
        snapshot.isConnecting -> R.drawable.widget_dot_amber
        else -> R.drawable.widget_dot_gray
      }
      views.setImageViewResource(R.id.widget_status_dot, dotRes)
      views.setTextViewText(R.id.widget_status_line, snapshot.topStatusText)
      views.setTextColor(
        R.id.widget_status_line,
        when {
          snapshot.isConnected -> Color.parseColor("#FFE8FBF3")
          snapshot.isConnecting -> Color.parseColor("#FFFFD166")
          else -> Color.parseColor("#FFF4F7FB")
        },
      )
      views.setTextViewText(R.id.widget_country_line, snapshot.regionDisplayText)

      val isActive = snapshot.isConnected || snapshot.isConnecting
      views.setImageViewResource(R.id.widget_toggle_button, R.drawable.ic_widget_power)
      views.setInt(
        R.id.widget_toggle_button,
        "setBackgroundResource",
        if (isActive) R.drawable.widget_btn_stop else R.drawable.widget_btn_start,
      )
      views.setInt(
        R.id.widget_toggle_button,
        "setColorFilter",
        if (isActive) Color.parseColor("#FFFF5C6C") else Color.parseColor("#FF38BDF8"),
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
      val useLive = live.connectionState != VpnConnectionState.DISCONNECTED ||
        TunnelStateHolder.getCandidatePool().isNotEmpty()
      return if (useLive) {
        WidgetStateStore.fromTunnelState(
          connectionState = live.connectionState,
          isVerified = live.isChannelVerified,
          autoHopAttempt = live.autoHopAttempt,
          autoHopMaxAttempts = live.autoHopMaxAttempts,
          flag = TunnelStateHolder.activeFlag.ifBlank { stored.flag },
          countryLabel = TunnelStateHolder.activeCountryNameRu.ifBlank { stored.countryLabel },
          exitIp = live.exitIp,
        )
      } else {
        stored
      }
    }
  }
}
