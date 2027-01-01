package com.example.widget

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.model.VpnConnectionState
import com.example.vpn.ConnectionController
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder

class TapTunnelTileService : TileService() {

  override fun onTileAdded() {
    super.onTileAdded()
    refreshTile()
  }

  override fun onStartListening() {
    super.onStartListening()
    refreshTile()
  }

  override fun onClick() {
    super.onClick()
    val liveState = TunnelStateHolder.state.value.connectionState
    val stored = WidgetStateStore.load(applicationContext)
    val isCurrentlyActive = liveState == VpnConnectionState.CONNECTED ||
      liveState == VpnConnectionState.CONNECTING ||
      (liveState == VpnConnectionState.DISCONNECTED && (stored.isConnected || stored.isConnecting))

    if (isCurrentlyActive) {
      ConnectionController.disconnect(applicationContext)
      refreshTile()
      return
    }

    val prepareIntent = runCatching { VpnService.prepare(applicationContext) }.getOrNull()
    if (prepareIntent != null) {
      val launchIntent = Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(MainActivity.EXTRA_AUTO_START_VPN, true)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val pendingIntent = PendingIntent.getActivity(
          this,
          2003,
          launchIntent,
          PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        startActivityAndCollapse(pendingIntent)
      } else {
        @Suppress("DEPRECATION")
        startActivityAndCollapse(launchIntent)
      }
    } else {
      ContextCompat.startForegroundService(
        applicationContext,
        TapTunnelVpnService.toggleFromSystemIntent(applicationContext),
      )
      refreshTile()
    }
  }

  private fun refreshTile() {
    val tile = qsTile ?: return
    val snapshot = TapTunnelWidgetProvider.resolveSnapshot(applicationContext)
    val isActive = snapshot.isConnected || snapshot.isConnecting

    tile.state = if (isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    tile.icon = Icon.createWithResource(this, R.drawable.ic_vpn_shield_notif)
    tile.label = if (isActive && snapshot.countryLabel.isNotBlank()) {
      "${snapshot.flag} ${snapshot.countryLabel}"
    } else {
      getString(R.string.tile_label)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      tile.subtitle = snapshot.statusSubtitle
    }
    runCatching { tile.updateTile() }
  }

  companion object {
    fun requestTileRefresh(context: Context) {
      runCatching {
        requestListeningState(
          context.applicationContext,
          ComponentName(context.applicationContext, TapTunnelTileService::class.java),
        )
      }
    }
  }
}
