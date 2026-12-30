package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.TapTunnelTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `app name matches TapTunnel`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("TapTunnel", appName)
  }

  @Test
  fun `disconnected state shows single-tap connect button and standby hint`() {
    var tappedCount = 0
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(connectionState = VpnConnectionState.DISCONNECTED),
          settings = TunnelSettings(),
          onSingleTapToggle = { tappedCount++ },
          onOpenRegions = {},
          onOpenConfig = {},
        )
      }
    }

    composeTestRule.onNodeWithTag("vpn_toggle_button").assertIsDisplayed()
    composeTestRule.onNodeWithText("СТАРТ").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stats_standby_card").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithTag("vpn_toggle_button").performScrollTo().performClick()
    assertEquals(1, tappedCount)
  }

  @Test
  fun `connecting state displays connecting badge`() {
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(connectionState = VpnConnectionState.CONNECTING),
          settings = TunnelSettings(),
          onSingleTapToggle = {},
          onOpenRegions = {},
          onOpenConfig = {},
        )
      }
    }

    composeTestRule.onNodeWithText("ПОДКЛЮЧЕНИЕ").assertIsDisplayed()
    composeTestRule.onNodeWithTag("live_stats_section").performScrollTo().assertIsDisplayed()
  }

  @Test
  fun `connected state reveals real-time download upload duration and ping stats`() {
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(
            connectionState = VpnConnectionState.CONNECTED,
            elapsedSeconds = 125L,
            downloadSpeedBytesPerSec = 2048L,
            uploadSpeedBytesPerSec = 1024L,
            bytesReceived = 1048576L,
            bytesSent = 524288L,
            pingMs = 38L,
            socksProxyPort = 10808,
          ),
          settings = TunnelSettings(),
          onSingleTapToggle = {},
          onOpenRegions = {},
          onOpenConfig = {},
        )
      }
    }

    composeTestRule.onNodeWithText("АКТИВЕН").assertIsDisplayed()
    composeTestRule.onNodeWithTag("vpn_status_pill").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_download_tile").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_upload_tile").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_duration_tile").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_ping_tile").performScrollTo().assertIsDisplayed()

    composeTestRule.onNodeWithText("2.0 КБ/с").assertIsDisplayed()
    composeTestRule.onNodeWithText("1.0 КБ/с").assertIsDisplayed()
    composeTestRule.onNodeWithText("00:02:05").assertIsDisplayed()
    composeTestRule.onNodeWithText("38 мс").assertIsDisplayed()
  }
}
