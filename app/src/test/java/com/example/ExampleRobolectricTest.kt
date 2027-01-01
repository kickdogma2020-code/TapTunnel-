package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.model.SearchProgressState
import com.example.model.TunnelSettings
import com.example.model.TunnelUiState
import com.example.model.VpnConnectionState
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.StatsBottomSheet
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
  fun `disconnected state shows sphere, region pill, headline, and single-tap connect button`() {
    var tappedCount = 0
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(connectionState = VpnConnectionState.DISCONNECTED),
          settings = TunnelSettings(),
          onSingleTapToggle = { tappedCount++ },
          onOpenRegions = {},
          onOpenStats = {},
          onOpenSettings = {},
        )
      }
    }

    composeTestRule.onNodeWithTag("vpn_toggle_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("region_selector_card").assertIsDisplayed()
    composeTestRule.onNodeWithText("Запустите соединение").assertIsDisplayed()
    composeTestRule.onNodeWithTag("next_server_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stats_sheet_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("settings_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("bottom_connect_button").assertDoesNotExist()

    composeTestRule.onNodeWithTag("vpn_toggle_button").performClick()
    assertEquals(1, tappedCount)
  }

  @Test
  fun `connecting state displays connecting headline and country search status`() {
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(
            connectionState = VpnConnectionState.CONNECTING,
            autoHopAttempt = 2,
            autoHopMaxAttempts = 15,
            searchProgress = SearchProgressState(
              targetRegionName = "США",
              targetCountryCode = "US",
              attemptIndex = 2,
              attemptTotal = 15,
            ),
          ),
          settings = TunnelSettings(),
          onSingleTapToggle = {},
          onOpenRegions = {},
          onOpenStats = {},
          onOpenSettings = {},
          isAutoFastestSelected = false,
          selectedCountryCode = "US",
        )
      }
    }

    composeTestRule.onNodeWithText("Подключение...").assertIsDisplayed()
    composeTestRule.onNodeWithText("Проверка узла в США (2/15)…").assertIsDisplayed()
    composeTestRule.onNodeWithTag("bottom_connect_button").assertDoesNotExist()
  }

  @Test
  fun `auto fastest search shows searching all countries without stale region ping`() {
    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = TunnelUiState(
            connectionState = VpnConnectionState.CONNECTING,
            phaseLabel = "Поиск по всем странам…",
            searchProgress = SearchProgressState(
              targetRegionName = "Все страны",
              targetCountryCode = null,
              checkedCount = 25,
              totalCount = 120,
            ),
          ),
          settings = TunnelSettings(),
          onSingleTapToggle = {},
          onOpenRegions = {},
          onOpenStats = {},
          onOpenSettings = {},
          isAutoFastestSelected = true,
        )
      }
    }

    composeTestRule.onNodeWithText("Поиск по всем странам… проверено 25/120").assertIsDisplayed()
  }

  @Test
  fun `connected state shows headline with exit IP and stats bottom sheet shows live telemetry`() {
    val connectedState = TunnelUiState(
      connectionState = VpnConnectionState.CONNECTED,
      isChannelVerified = true,
      elapsedSeconds = 125L,
      downloadSpeedBytesPerSec = 2048L,
      uploadSpeedBytesPerSec = 1024L,
      bytesReceived = 1048576L,
      bytesSent = 524288L,
      pingMs = 38L,
      exitIp = "139.177.179.124",
      socksProxyPort = 10808,
    )

    composeTestRule.setContent {
      TapTunnelTheme {
        HomeScreen(
          tunnelState = connectedState,
          settings = TunnelSettings(),
          onSingleTapToggle = {},
          onOpenRegions = {},
          onOpenStats = {},
          onOpenSettings = {},
        )
        StatsBottomSheet(
          tunnelState = connectedState,
          settings = TunnelSettings(),
          regionDisplay = "🇩🇪 Германия",
          onDismiss = {},
        )
      }
    }

    composeTestRule.onNodeWithText("Вы подключены").assertIsDisplayed()
    composeTestRule.onNodeWithText("Выход: 139.177.179.124 • 38 мс").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stats_bottom_sheet").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_download_tile").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_upload_tile").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_duration_tile").assertIsDisplayed()
    composeTestRule.onNodeWithTag("stat_ping_tile").assertIsDisplayed()

    composeTestRule.onNodeWithText("2.0 КБ/с").assertIsDisplayed()
    composeTestRule.onNodeWithText("1.0 КБ/с").assertIsDisplayed()
    composeTestRule.onNodeWithText("00:02:05").assertIsDisplayed()
    composeTestRule.onNodeWithText("38 мс").assertIsDisplayed()
  }
}
