package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.model.VpnConnectionState
import com.example.servers.data.GeoIpResolver
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.servers.ui.ServerListScreen
import com.example.servers.ui.ServerListViewModel
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.splittunnel.SplitTunnelingScreen
import com.example.splittunnel.SplitTunnelingViewModel
import com.example.ui.MainViewModel
import com.example.ui.navigation.ConfigRoute
import com.example.ui.navigation.HomeRoute
import com.example.ui.navigation.LogsRoute
import com.example.ui.navigation.RegionsRoute
import com.example.ui.navigation.SplitTunnelingRoute
import com.example.ui.screens.ConfigScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LogsScreen
import com.example.ui.theme.TapTunnelTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      TapTunnelTheme {
        TapTunnelApp()
      }
    }
  }
}

private data class NavTab(
  val route: Any,
  val labelRes: Int,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
  val testTag: String,
)

@Composable
fun TapTunnelApp(
  viewModel: MainViewModel = viewModel(),
  serverListViewModel: ServerListViewModel = viewModel(),
  splitTunnelViewModel: SplitTunnelingViewModel = viewModel(),
) {
  val context = LocalContext.current
  val navController = rememberNavController()
  val backStackEntry by navController.currentBackStackEntryAsState()
  val currentDestination = backStackEntry?.destination

  val tunnelState by viewModel.tunnelState.collectAsStateWithLifecycle()
  val settings by viewModel.settings.collectAsStateWithLifecycle()
  val logs by viewModel.logs.collectAsStateWithLifecycle()
  val serverListState by serverListViewModel.uiState.collectAsStateWithLifecycle()
  val splitTunnelState by splitTunnelViewModel.uiState.collectAsStateWithLifecycle()

  val snackbarHostState = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  var pendingSingBoxServer by remember { mutableStateOf<VpnServer?>(null) }

  val vpnConsentLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult(),
  ) { result ->
    val targetServer = pendingSingBoxServer
    pendingSingBoxServer = null
    if (result.resultCode == Activity.RESULT_OK) {
      if (targetServer != null) {
        viewModel.startSingBoxService(
          server = targetServer,
          bypassRuTraffic = splitTunnelState.settings.bypassRuTraffic,
        )
      } else {
        viewModel.startVpnService()
      }
    } else {
      scope.launch {
        snackbarHostState.showSnackbar("Разрешение на создание VPN отклонено")
      }
    }
  }

  val launchSingBoxConnect: (VpnServer) -> Unit = { server ->
    if (!SingBoxConfigBuilder.supportsSingBox(server.protocol)) {
      scope.launch {
        snackbarHostState.showSnackbar(
          "OpenVPN не запускается через ядро sing-box. Скопируйте .ovpn конфиг в карточке сервера.",
        )
      }
    } else {
      val consentIntent = viewModel.connectSingBoxOrPrepare(
        server = server,
        bypassRuTraffic = splitTunnelState.settings.bypassRuTraffic,
      )
      if (consentIntent != null) {
        pendingSingBoxServer = server
        vpnConsentLauncher.launch(consentIntent)
      }
    }
  }

  val notificationPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { _ ->
    val targetServer = pendingSingBoxServer
    if (targetServer != null) {
      pendingSingBoxServer = null
      launchSingBoxConnect(targetServer)
    }
  }

  val requestConnectWithNotifications: (VpnServer) -> Unit = { server ->
    val needsNotificationPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED

    if (needsNotificationPerm) {
      pendingSingBoxServer = server
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      launchSingBoxConnect(server)
    }
  }

  val connectOrFindVerifiedForRegion: (countryCode: String?, explicitServer: VpnServer?, forceReconnect: Boolean) -> Unit =
    { countryCode, explicitServer, forceReconnect ->
      val isVpnRunning = tunnelState.connectionState == VpnConnectionState.CONNECTED ||
        tunnelState.connectionState == VpnConnectionState.CONNECTING
      val normalizedCountry = countryCode?.trim()?.uppercase()?.takeIf { it.isNotBlank() && it != "UN" }

      val verifiedCandidate: VpnServer? = when {
        explicitServer != null && explicitServer.verifyState == ServerVerifyState.VERIFIED -> explicitServer
        normalizedCountry != null -> serverListState.visibleServers.firstOrNull {
          it.countryCode.equals(normalizedCountry, ignoreCase = true) &&
            it.verifyState == ServerVerifyState.VERIFIED &&
            SingBoxConfigBuilder.supportsSingBox(it.protocol)
        }
        else -> serverListState.bestForeignServer?.takeIf {
          it.verifyState == ServerVerifyState.VERIFIED &&
            SingBoxConfigBuilder.supportsSingBox(it.protocol)
        }
      }

      if (verifiedCandidate != null) {
        serverListViewModel.selectServer(verifiedCandidate)
        if (isVpnRunning && forceReconnect) {
          viewModel.stopVpnService()
        }
        requestConnectWithNotifications(verifiedCandidate)
      } else if (serverListState.visibleServers.isEmpty()) {
        scope.launch {
          snackbarHostState.showSnackbar("Сначала обновите список серверов")
        }
      } else {
        // Never open tun0 to a TIMEOUT or unverified node — find a working node in parallel first
        if (isVpnRunning) {
          viewModel.stopVpnService()
        }
        val searchHint = if (normalizedCountry != null) {
          "Подбор рабочего узла ${GeoIpResolver.countryInPhraseRu(normalizedCountry)}…"
        } else {
          "Быстрый подбор рабочего сервера…"
        }
        scope.launch {
          snackbarHostState.showSnackbar(searchHint)
        }
        serverListViewModel.verifyTop15Servers(
          stopAtVerifiedCount = 3,
          countryCode = normalizedCountry,
          onFirstVerified = { workingServer ->
            requestConnectWithNotifications(workingServer)
          },
          onNotFound = { errorMsg ->
            scope.launch {
              snackbarHostState.showSnackbar(errorMsg)
            }
          },
        )
      }
    }

  val executeConnectOrDisconnect: () -> Unit = {
    val state = tunnelState.connectionState
    if (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) {
      pendingSingBoxServer = null
      serverListViewModel.cancelVerifyTop15()
      viewModel.stopVpnService()
    } else if (serverListState.isVerifyingTop15) {
      serverListViewModel.cancelVerifyTop15()
    } else if (serverListState.visibleServers.isEmpty()) {
      scope.launch {
        snackbarHostState.showSnackbar("Сначала откройте «Регионы» и обновите список серверов")
      }
    } else if (serverListState.isAutoFastestSelected) {
      connectOrFindVerifiedForRegion(null, null, false)
    } else {
      val selected = serverListState.selectedServer?.takeIf {
        !it.isRuRelay && !it.countryCode.equals("RU", ignoreCase = true)
      }
      val targetCountry = selected?.countryCode
      connectOrFindVerifiedForRegion(
        targetCountry,
        selected?.takeIf { it.verifyState == ServerVerifyState.VERIFIED },
        false,
      )
    }
  }

  val handleSingleTapToggle: () -> Unit = {
    executeConnectOrDisconnect()
  }

  val tabs = remember {
    listOf(
      NavTab(HomeRoute, R.string.nav_home, Icons.Rounded.Shield, Icons.Outlined.Shield, "nav_home"),
      NavTab(RegionsRoute, R.string.nav_regions, Icons.Rounded.Public, Icons.Outlined.Public, "nav_regions"),
      NavTab(LogsRoute, R.string.nav_logs, Icons.Rounded.Terminal, Icons.Outlined.Terminal, "nav_logs"),
      NavTab(ConfigRoute, R.string.nav_config, Icons.Rounded.Tune, Icons.Outlined.Tune, "nav_config"),
    )
  }

  val navigateToTab: (Any) -> Unit = { route ->
    navController.navigate(route) {
      popUpTo(navController.graph.findStartDestination().id) {
        saveState = true
      }
      launchSingleTop = true
      restoreState = true
    }
  }

  val isSubScreen = currentDestination?.hasRoute(SplitTunnelingRoute::class) == true
  val splitSummary = buildString {
    append(splitTunnelState.settings.mode.shortLabel)
    append(": ")
    append(splitTunnelState.settings.selectedPackages.size)
    append(" прил. • ")
    append(if (splitTunnelState.settings.bypassRuTraffic) "РФ напрямую" else "весь трафик в VPN")
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useNavRail = maxWidth >= 600.dp

    Scaffold(
      modifier = Modifier.fillMaxSize(),
      containerColor = MaterialTheme.colorScheme.background,
      contentWindowInsets = WindowInsets.safeDrawing,
      snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
      bottomBar = {
        if (!useNavRail && !isSubScreen) {
          androidx.compose.foundation.layout.Column {
            androidx.compose.material3.HorizontalDivider(
              thickness = 1.dp,
              color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            NavigationBar(
              containerColor = MaterialTheme.colorScheme.surface,
              tonalElevation = 0.dp,
            ) {
              tabs.forEach { tab ->
                val selected = currentDestination?.hasRoute(tab.route::class) == true
                NavigationBarItem(
                  selected = selected,
                  onClick = { navigateToTab(tab.route) },
                  icon = {
                    Icon(
                      imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                      contentDescription = stringResource(tab.labelRes),
                    )
                  },
                  label = { Text(stringResource(tab.labelRes)) },
                  modifier = Modifier.testTag(tab.testTag),
                )
              }
            }
          }
        }
      },
    ) { innerPadding ->
      Row(
        modifier = Modifier
          .fillMaxSize()
          .padding(innerPadding),
      ) {
        if (useNavRail && !isSubScreen) {
          NavigationRail(
            containerColor = MaterialTheme.colorScheme.surface,
          ) {
            tabs.forEach { tab ->
              val selected = currentDestination?.hasRoute(tab.route::class) == true
              NavigationRailItem(
                selected = selected,
                onClick = { navigateToTab(tab.route) },
                icon = {
                  Icon(
                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                    contentDescription = stringResource(tab.labelRes),
                  )
                },
                label = { Text(stringResource(tab.labelRes)) },
                modifier = Modifier.testTag(tab.testTag),
              )
            }
          }
        }

        NavHost(
          navController = navController,
          startDestination = HomeRoute,
          modifier = Modifier.fillMaxSize(),
        ) {
          composable<HomeRoute> {
            HomeScreen(
              tunnelState = tunnelState,
              settings = settings,
              onSingleTapToggle = handleSingleTapToggle,
              onOpenRegions = { navigateToTab(RegionsRoute) },
              onOpenConfig = { navigateToTab(ConfigRoute) },
              selectedServer = serverListState.selectedServer,
              onOpenSplitTunneling = { navController.navigate(SplitTunnelingRoute) },
              splitTunnelBadge = splitSummary,
              isVerifyingTop15 = serverListState.isVerifyingTop15,
              verifyStatusMessage = serverListState.verifyStatusMessage,
              onFindWorkingServers = {
                navigateToTab(RegionsRoute)
                if (serverListState.visibleServers.isNotEmpty() && !serverListState.isVerifyingTop15) {
                  serverListViewModel.verifyTop15Servers()
                } else if (serverListState.visibleServers.isEmpty() && !serverListState.isFetching) {
                  serverListViewModel.refreshAndCheckServers()
                }
              },
            )
          }
          composable<RegionsRoute> {
            val isVpnActive = tunnelState.connectionState == VpnConnectionState.CONNECTED ||
              tunnelState.connectionState == VpnConnectionState.CONNECTING
            ServerListScreen(
              uiState = serverListState,
              isVpnActive = isVpnActive,
              onRefreshClick = serverListViewModel::refreshAndCheckServers,
              onSelectFilter = serverListViewModel::selectFilter,
              onSearchQueryChange = serverListViewModel::updateSearchQuery,
              onSelectServer = serverListViewModel::selectServer,
              onSelectRegionGroup = { group ->
                serverListViewModel.selectRegionGroup(group)
                navigateToTab(HomeRoute)
                connectOrFindVerifiedForRegion(
                  group.countryCode,
                  group.servers.firstOrNull { it.verifyState == ServerVerifyState.VERIFIED },
                  true,
                )
              },
              onSelectAutoFastest = {
                serverListViewModel.selectAutoFastestRegion()
                navigateToTab(HomeRoute)
                connectOrFindVerifiedForRegion(null, null, true)
              },
              onApplyRegion = {
                navigateToTab(HomeRoute)
                if (serverListState.isAutoFastestSelected) {
                  connectOrFindVerifiedForRegion(null, null, true)
                } else {
                  val sel = serverListState.selectedServer
                  connectOrFindVerifiedForRegion(
                    sel?.countryCode,
                    sel?.takeIf { it.verifyState == ServerVerifyState.VERIFIED },
                    true,
                  )
                }
              },
              onConnectServer = { server ->
                serverListViewModel.selectServer(server)
                navigateToTab(HomeRoute)
                if (SingBoxConfigBuilder.supportsSingBox(server.protocol)) {
                  connectOrFindVerifiedForRegion(
                    server.countryCode,
                    server.takeIf { it.verifyState == ServerVerifyState.VERIFIED },
                    true,
                  )
                } else {
                  scope.launch {
                    snackbarHostState.showSnackbar(
                      "OpenVPN: скопируйте .ovpn конфиг в списке узлов.",
                    )
                  }
                }
              },
              onAddSubscriptionUrl = serverListViewModel::addCustomSubscriptionUrl,
              onRemoveSubscriptionUrl = serverListViewModel::removeCustomSubscriptionUrl,
              onToggleOpenVpn = serverListViewModel::setOpenVpnEnabled,
              onBuildConfigPreview = serverListViewModel::buildConfigPreview,
              onShowMessage = { msg ->
                scope.launch { snackbarHostState.showSnackbar(msg) }
              },
              onVerifyTop15 = { serverListViewModel.verifyTop15Servers() },
              onRunSpeedTest = serverListViewModel::runTop10SpeedTest,
            )
          }
          composable<LogsRoute> {
            LogsScreen(
              logs = logs,
              onClearLogs = viewModel::clearLogs,
              onShowMessage = { msg ->
                scope.launch { snackbarHostState.showSnackbar(msg) }
              },
            )
          }
          composable<ConfigRoute> {
            ConfigScreen(
              settings = settings,
              onSaveSettings = viewModel::saveSettings,
              onResetSettings = viewModel::resetSettings,
              onShowMessage = { msg ->
                scope.launch { snackbarHostState.showSnackbar(msg) }
              },
              splitTunnelSummary = splitSummary,
              onOpenSplitTunneling = { navController.navigate(SplitTunnelingRoute) },
              customSubscriptionUrls = serverListState.customSubscriptionUrls,
              openVpnEnabled = serverListState.openVpnEnabled,
              onAddSubscriptionUrl = serverListViewModel::addCustomSubscriptionUrl,
              onRemoveSubscriptionUrl = serverListViewModel::removeCustomSubscriptionUrl,
              onToggleOpenVpn = serverListViewModel::setOpenVpnEnabled,
            )
          }
          composable<SplitTunnelingRoute> {
            SplitTunnelingScreen(
              uiState = splitTunnelState,
              onBack = { navController.popBackStack() },
              onModeChange = splitTunnelViewModel::setMode,
              onBypassRuToggle = splitTunnelViewModel::setBypassRuTraffic,
              onTogglePackage = splitTunnelViewModel::togglePackage,
              onSearchQueryChange = splitTunnelViewModel::updateSearchQuery,
              onToggleShowSystemApps = splitTunnelViewModel::setShowSystemApps,
              onSelectRuDefaults = splitTunnelViewModel::selectRecommendedRuApps,
              onClearAll = splitTunnelViewModel::clearSelectedApps,
            )
          }
        }
      }
    }
  }
}
