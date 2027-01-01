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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import com.example.model.LogLevel
import com.example.model.VpnConnectionState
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
import com.example.vpn.TapTunnelVpnService
import com.example.vpn.TunnelStateHolder
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  companion object {
    const val EXTRA_AUTO_START_VPN = "extra_auto_start_vpn"
  }

  private var autoStartSignal by mutableStateOf(false)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    autoStartSignal = intent?.getBooleanExtra(EXTRA_AUTO_START_VPN, false) == true
    enableEdgeToEdge()
    setContent {
      TapTunnelTheme {
        TapTunnelApp(
          autoStartRequested = autoStartSignal,
          onAutoStartHandled = { autoStartSignal = false },
        )
      }
    }
  }

  override fun onNewIntent(intent: android.content.Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (intent.getBooleanExtra(EXTRA_AUTO_START_VPN, false)) {
      autoStartSignal = true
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
  autoStartRequested: Boolean = false,
  onAutoStartHandled: () -> Unit = {},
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
  var pendingHopGeneration by remember { mutableLongStateOf(0L) }
  var pendingStrictCountryCode by remember { mutableStateOf<String?>(null) }
  var pendingIsAutoFastest by remember { mutableStateOf(true) }
  var pendingExcludedIds by remember { mutableStateOf<List<String>>(emptyList()) }
  val latestBypassRu by rememberUpdatedState(splitTunnelState.settings.bypassRuTraffic)

  LaunchedEffect(Unit) {
    launch {
      TunnelStateHolder.channelVerifiedEvents.collect { event ->
        serverListViewModel.markServerVerified(event.serverId, event.pingMs)
      }
    }
    launch {
      TunnelStateHolder.autoHopTimeoutEvents.collect { event ->
        serverListViewModel.markServerTimeout(event.serverId)
      }
    }
    launch {
      TunnelStateHolder.autoHopSwitchedEvents.collect { event ->
        serverListViewModel.handleAutoHopSwitched(event.server)
      }
    }
  }

  LaunchedEffect(tunnelState.errorMessage) {
    val err = tunnelState.errorMessage
    if (!err.isNullOrBlank()) {
      snackbarHostState.showSnackbar(err)
    }
  }

  val vpnConsentLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult(),
  ) { result ->
    val targetServer = pendingSingBoxServer
    val targetGeneration = pendingHopGeneration
    val targetStrictCountry = pendingStrictCountryCode
    val targetIsAutoFastest = pendingIsAutoFastest
    val targetExcludedIds = pendingExcludedIds
    pendingSingBoxServer = null
    pendingHopGeneration = 0L
    pendingStrictCountryCode = null
    pendingIsAutoFastest = true
    pendingExcludedIds = emptyList()
    if (result.resultCode == Activity.RESULT_OK) {
      if (targetServer != null) {
        viewModel.startSingBoxService(
          server = targetServer,
          bypassRuTraffic = latestBypassRu,
          hopAttempt = 1,
          hopMaxAttempts = TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
          hopGeneration = targetGeneration,
          strictCountryCode = targetStrictCountry,
          isAutoFastest = targetIsAutoFastest,
          excludedServerIds = targetExcludedIds,
        )
      } else {
        viewModel.startVpnService()
      }
    } else {
      serverListViewModel.cancelAutoHop()
      scope.launch {
        snackbarHostState.showSnackbar("Разрешение на создание VPN отклонено")
      }
    }
  }

  val launchSingBoxConnect: (VpnServer, Long, String?, Boolean, List<String>) -> Unit = { server, generation, strictCountry, isAutoFastest, excludedIds ->
    if (!SingBoxConfigBuilder.supportsSingBox(server.protocol)) {
      serverListViewModel.cancelAutoHop()
      scope.launch {
        snackbarHostState.showSnackbar(
          "OpenVPN не запускается через ядро sing-box. Скопируйте .ovpn конфиг в карточке сервера.",
        )
      }
    } else {
      val consentIntent = viewModel.connectSingBoxOrPrepare(
        server = server,
        bypassRuTraffic = latestBypassRu,
        hopAttempt = 1,
        hopMaxAttempts = TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS,
        hopGeneration = generation,
        strictCountryCode = strictCountry,
        isAutoFastest = isAutoFastest,
        excludedServerIds = excludedIds,
      )
      if (consentIntent != null) {
        pendingSingBoxServer = server
        pendingHopGeneration = generation
        pendingStrictCountryCode = strictCountry
        pendingIsAutoFastest = isAutoFastest
        pendingExcludedIds = excludedIds
        vpnConsentLauncher.launch(consentIntent)
      }
    }
  }

  val notificationPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { _ ->
    val targetServer = pendingSingBoxServer
    val targetGen = pendingHopGeneration
    val targetStrictCountry = pendingStrictCountryCode
    val targetIsAutoFastest = pendingIsAutoFastest
    val targetExcludedIds = pendingExcludedIds
    if (targetServer != null) {
      pendingSingBoxServer = null
      pendingHopGeneration = 0L
      pendingStrictCountryCode = null
      pendingIsAutoFastest = true
      pendingExcludedIds = emptyList()
      launchSingBoxConnect(targetServer, targetGen, targetStrictCountry, targetIsAutoFastest, targetExcludedIds)
    }
  }

  val requestConnectWithNotifications: (VpnServer, String?, Boolean, Boolean) -> Unit = { server, preferredCountryCode, isAutoFastest, preserveManualExclusions ->
    val lockedCountry = if (isAutoFastest) null else preferredCountryCode
    val generation = serverListViewModel.beginAutoHopSession(
      server = server,
      preferredCountryCode = lockedCountry,
      preserveManualExclusions = preserveManualExclusions,
    )
    val excludedIds = if (preserveManualExclusions) {
      serverListViewModel.getManualExcludedHopIds()
    } else {
      emptyList()
    }
    val needsNotificationPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED

    if (needsNotificationPerm) {
      pendingSingBoxServer = server
      pendingHopGeneration = generation
      pendingStrictCountryCode = lockedCountry
      pendingIsAutoFastest = isAutoFastest
      pendingExcludedIds = excludedIds
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      launchSingBoxConnect(server, generation, lockedCountry, isAutoFastest, excludedIds)
    }
  }

  val connectImmediately: (VpnServer, String?, Boolean) -> Unit = { server, preferredCountryCode, isAutoFastest ->
    requestConnectWithNotifications(server, preferredCountryCode, isAutoFastest, false)
  }

  val executeConnectOrDisconnect: () -> Unit = {
    val state = tunnelState.connectionState
    if (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) {
      pendingSingBoxServer = null
      pendingHopGeneration = 0L
      serverListViewModel.cancelAutoHop()
      serverListViewModel.cancelVerifyTop15()
      viewModel.stopVpnService()
    } else {
      val selected = serverListState.selectedServer?.takeIf {
        !it.isRuRelay &&
          !it.countryCode.equals("RU", ignoreCase = true) &&
          SingBoxConfigBuilder.supportsSingBox(it.protocol)
      }
      val targetServer = when {
        serverListState.isAutoFastestSelected -> serverListState.bestForeignServer ?: selected
        selected != null -> selected
        else -> serverListState.bestForeignServer
      }

      if (targetServer != null) {
        val isAuto = serverListState.isAutoFastestSelected
        val preferredCountry = if (isAuto) null else (serverListState.selectedCountryCode ?: targetServer.countryCode)
        connectImmediately(targetServer, preferredCountry, isAuto)
      } else if (settings.customConfigJson.trim().startsWith("{")) {
        pendingSingBoxServer = null
        pendingHopGeneration = 0L
        serverListViewModel.cancelAutoHop()
        val consentIntent = viewModel.onSingleTapPowerButton()
        if (consentIntent != null) {
          vpnConsentLauncher.launch(consentIntent)
        }
      } else {
        scope.launch {
          snackbarHostState.showSnackbar("Сначала откройте «Серверы» и обновите список узлов")
        }
      }
    }
  }

  val handleSingleTapToggle: () -> Unit = {
    executeConnectOrDisconnect()
  }

  LaunchedEffect(autoStartRequested, serverListState.selectedServer, serverListState.bestForeignServer) {
    if (autoStartRequested &&
      tunnelState.connectionState != VpnConnectionState.CONNECTED &&
      tunnelState.connectionState != VpnConnectionState.CONNECTING
    ) {
      onAutoStartHandled()
      executeConnectOrDisconnect()
    }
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
              val activeCountry = serverListState.selectedCountryCode ?: serverListState.selectedServer?.countryCode
              val canSwitchNext = if (serverListState.isAutoFastestSelected) {
                serverListState.visibleServers.size > 1
              } else {
                !activeCountry.isNullOrBlank() && serverListState.visibleServers.count {
                  it.countryCode.equals(activeCountry, ignoreCase = true)
                } > 1
              }
              HomeScreen(
              tunnelState = tunnelState,
              settings = settings,
              onSingleTapToggle = handleSingleTapToggle,
              onOpenRegions = { navigateToTab(RegionsRoute) },
              onOpenConfig = { navigateToTab(ConfigRoute) },
              selectedServer = serverListState.selectedServer,
              selectedServerNumber = serverListState.selectedServerNumberInCountry(serverListState.selectedServer),
              isAutoFastestSelected = serverListState.isAutoFastestSelected,
              hasServersToSwitch = canSwitchNext,
              onNextServer = {
                val latestState = serverListViewModel.uiState.value
                val next = serverListViewModel.selectNextServer()
                if (next != null && SingBoxConfigBuilder.supportsSingBox(next.protocol)) {
                  val isAuto = latestState.isAutoFastestSelected
                  val preferredCountry = if (isAuto) null else (latestState.selectedCountryCode ?: next.countryCode)
                  requestConnectWithNotifications(next, preferredCountry, isAuto, true)
                } else {
                  scope.launch {
                    snackbarHostState.showSnackbar("В выбранном регионе больше нет доступных узлов")
                  }
                }
              },
              onOpenSplitTunneling = { navController.navigate(SplitTunnelingRoute) },
              splitTunnelBadge = splitSummary,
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
                val chosen = serverListViewModel.selectRegionGroup(group)
                navigateToTab(HomeRoute)
                if (SingBoxConfigBuilder.supportsSingBox(chosen.protocol)) {
                  connectImmediately(chosen, group.countryCode, false)
                } else {
                  scope.launch {
                    snackbarHostState.showSnackbar("OpenVPN: скопируйте .ovpn конфиг в списке узлов.")
                  }
                }
              },
              onSelectAutoFastest = {
                val best = serverListViewModel.selectAutoFastestRegion()
                navigateToTab(HomeRoute)
                if (best != null && SingBoxConfigBuilder.supportsSingBox(best.protocol)) {
                  connectImmediately(best, null, true)
                } else {
                  scope.launch {
                    snackbarHostState.showSnackbar("Сначала обновите список серверов")
                  }
                }
              },
              onApplyRegion = {
                val latestState = serverListViewModel.uiState.value
                val target = if (latestState.isAutoFastestSelected) {
                  latestState.bestForeignServer
                } else {
                  latestState.selectedServer ?: latestState.bestForeignServer
                }
                navigateToTab(HomeRoute)
                if (target != null && SingBoxConfigBuilder.supportsSingBox(target.protocol)) {
                  val isAuto = latestState.isAutoFastestSelected
                  val preferredCountry = if (isAuto) null else (latestState.selectedCountryCode ?: target.countryCode)
                  connectImmediately(target, preferredCountry, isAuto)
                } else {
                  scope.launch {
                    snackbarHostState.showSnackbar("Сначала обновите список серверов")
                  }
                }
              },
              onConnectServer = { server ->
                serverListViewModel.selectServer(server)
                navigateToTab(HomeRoute)
                if (SingBoxConfigBuilder.supportsSingBox(server.protocol)) {
                  connectImmediately(server, server.countryCode, false)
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
              tunnelState = tunnelState,
              splitTunnelSummary = splitSummary,
              onOpenSplitTunneling = { navController.navigate(SplitTunnelingRoute) },
              customSubscriptionUrls = serverListState.customSubscriptionUrls,
              manualLinks = serverListState.manualLinks,
              openVpnEnabled = serverListState.openVpnEnabled,
              onAddSubscriptionUrl = serverListViewModel::addCustomSubscriptionUrl,
              onRemoveSubscriptionUrl = serverListViewModel::removeCustomSubscriptionUrl,
              onAddManualLink = serverListViewModel::addManualServerLink,
              onRemoveManualLink = serverListViewModel::removeManualServerLink,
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
