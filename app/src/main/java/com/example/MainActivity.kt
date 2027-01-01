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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.model.KnownRegions
import com.example.model.VpnConnectionState
import com.example.servers.data.AutoHopSelector
import com.example.servers.data.GeoIpResolver
import com.example.servers.data.NodeCooldownStore
import com.example.servers.model.ServerVerifyState
import com.example.servers.model.VpnServer
import com.example.servers.ui.RegionPickerBottomSheet
import com.example.servers.ui.ServerListViewModel
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.splittunnel.SplitTunnelingScreen
import com.example.splittunnel.SplitTunnelingViewModel
import com.example.ui.MainViewModel
import com.example.ui.navigation.ConfigRoute
import com.example.ui.navigation.ConnectionSettingsRoute
import com.example.ui.navigation.HomeRoute
import com.example.ui.navigation.LogsRoute
import com.example.ui.navigation.SplitTunnelingRoute
import com.example.ui.navigation.SubscriptionsSettingsRoute
import com.example.ui.screens.ConfigScreen
import com.example.ui.screens.ConnectionSettingsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LogsScreen
import com.example.ui.screens.StatsBottomSheet
import com.example.ui.screens.SubscriptionsSettingsScreen
import com.example.ui.theme.TapTunnelTheme
import com.example.vpn.ConnectionController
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
    NodeCooldownStore.init(applicationContext)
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
  var showRegionSheet by remember { mutableStateOf(false) }
  var showStatsSheet by remember { mutableStateOf(false) }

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
        val hopLimit = if (targetIsAutoFastest) {
          TapTunnelVpnService.AUTO_FASTEST_MAX_HOP_ATTEMPTS
        } else {
          TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS
        }
        viewModel.startSingBoxService(
          server = targetServer,
          bypassRuTraffic = latestBypassRu,
          hopAttempt = 1,
          hopMaxAttempts = hopLimit,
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
          "OpenVPN не запускается через ядро sing-box. Выберите VLESS/VMess/Trojan/SS/Hy2 узел.",
        )
      }
    } else {
      val hopLimit = if (isAutoFastest) {
        TapTunnelVpnService.AUTO_FASTEST_MAX_HOP_ATTEMPTS
      } else {
        TapTunnelVpnService.DEFAULT_MAX_AUTO_HOP_ATTEMPTS
      }
      ConnectionController.connectServerDirect(
        context = context,
        server = server,
        settings = settings,
        bypassRuTraffic = latestBypassRu,
        strictCountryCode = strictCountry,
        isAutoFastest = isAutoFastest,
        excludedServerIds = excludedIds,
        attemptIdOverride = generation,
        attemptIndex = 1,
        totalCandidates = hopLimit,
        onVpnConsentRequired = { srv, attemptId, strict, auto, excluded, consentIntent ->
          pendingSingBoxServer = srv
          pendingHopGeneration = attemptId
          pendingStrictCountryCode = strict
          pendingIsAutoFastest = auto
          pendingExcludedIds = excluded
          vpnConsentLauncher.launch(consentIntent)
        },
      )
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
    val manualExcluded = if (preserveManualExclusions) {
      serverListViewModel.getManualExcludedHopIds()
    } else {
      emptyList()
    }
    val excludedIds = (manualExcluded + TunnelStateHolder.getSessionFailedKeys()).distinct()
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

  val fastVerifyAndConnect: (List<VpnServer>, String?, Boolean) -> Unit = { candidates, preferredCountryCode, isAutoFastest ->
    val lockedCountry = if (isAutoFastest) null else preferredCountryCode
    val cachedWinners = serverListViewModel.getFreshCachedWinners(lockedCountry)
    ConnectionController.connectWithFastProbe(
      context = context,
      candidates = candidates,
      settings = settings,
      bypassRuTraffic = latestBypassRu,
      strictCountryCode = lockedCountry,
      isAutoFastest = isAutoFastest,
      excludedServerIds = TunnelStateHolder.getSessionFailedKeys().toList(),
      cachedWinners = cachedWinners,
      onVpnConsentRequired = { srv, attemptId, strict, auto, excluded, consentIntent ->
        pendingSingBoxServer = srv
        pendingHopGeneration = attemptId
        pendingStrictCountryCode = strict
        pendingIsAutoFastest = auto
        pendingExcludedIds = excluded
        vpnConsentLauncher.launch(consentIntent)
      },
      onWinnerSelected = { winner, latencyMs ->
        scope.launch {
          serverListViewModel.markServerVerified(winner.id, latencyMs)
          if (!isAutoFastest) {
            serverListViewModel.selectServer(winner)
          }
        }
      },
      onNodeFailed = { failed ->
        scope.launch {
          serverListViewModel.markServerTimeout(failed.id)
        }
      },
      onNoAliveNodes = { msg ->
        scope.launch {
          snackbarHostState.showSnackbar(msg)
        }
      },
    )
  }

  val executeConnectOrDisconnect: () -> Unit = {
    val state = tunnelState.connectionState
    if (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING) {
      pendingSingBoxServer = null
      pendingHopGeneration = 0L
      serverListViewModel.cancelAutoHop()
      serverListViewModel.cancelVerifyTop15()
      ConnectionController.disconnect(context)
    } else {
      val isAuto = serverListState.isAutoFastestSelected
      val strictCountry = if (isAuto) null else (serverListState.selectedCountryCode ?: serverListState.selectedServer?.countryCode)
      val candidates = serverListState.visibleServers
        .filter { strictCountry == null || it.countryCode.equals(strictCountry, ignoreCase = true) }
      if (candidates.isNotEmpty()) {
        fastVerifyAndConnect(candidates, strictCountry, isAuto)
      } else if (settings.customConfigJson.trim().startsWith("{")) {
        pendingSingBoxServer = null
        pendingHopGeneration = 0L
        serverListViewModel.cancelAutoHop()
        val consentIntent = viewModel.onSingleTapPowerButton()
        if (consentIntent != null) {
          vpnConsentLauncher.launch(consentIntent)
        }
      } else {
        showRegionSheet = true
        if (!serverListState.isFetching) {
          serverListViewModel.refreshAndCheckServers()
        }
        scope.launch {
          snackbarHostState.showSnackbar("Загружаем список узлов, выберите регион…")
        }
      }
    }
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

  val isOnHome = currentDestination == null || currentDestination.hasRoute(HomeRoute::class)
  val splitSummary = buildString {
    append(splitTunnelState.settings.mode.shortLabel)
    append(": ")
    append(splitTunnelState.settings.selectedPackages.size)
    append(" прил. • ")
    append(if (splitTunnelState.settings.bypassRuTraffic) "РФ напрямую" else "весь трафик в VPN")
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets(0, 0, 0, 0),
    snackbarHost = {
      SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
          .navigationBarsPadding()
          .padding(bottom = if (isOnHome) 88.dp else 12.dp),
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
    ) {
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
            onSingleTapToggle = executeConnectOrDisconnect,
            onOpenRegions = { showRegionSheet = true },
            onOpenStats = { showStatsSheet = true },
            onOpenSettings = { navController.navigate(ConfigRoute) },
            selectedServer = serverListState.selectedServer,
            selectedServerNumber = serverListState.selectedServerNumberInCountry(serverListState.selectedServer),
            isAutoFastestSelected = serverListState.isAutoFastestSelected,
            selectedCountryCode = serverListState.selectedCountryCode,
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
          )
        }

        composable<ConfigRoute> {
          ConfigScreen(
            settings = settings,
            splitTunnelSummary = splitSummary,
            subscriptionsCount = serverListState.customSubscriptionUrls.size,
            manualLinksCount = serverListState.manualLinks.size,
            availableServersCount = serverListState.visibleServers.size,
            logsCount = logs.size,
            onBack = { navController.popBackStack() },
            onOpenSplitTunneling = { navController.navigate(SplitTunnelingRoute) },
            onOpenSubscriptions = { navController.navigate(SubscriptionsSettingsRoute) },
            onOpenConnectionSettings = { navController.navigate(ConnectionSettingsRoute) },
            onOpenLogs = { navController.navigate(LogsRoute) },
          )
        }

        composable<SubscriptionsSettingsRoute> {
          SubscriptionsSettingsScreen(
            customSubscriptionUrls = serverListState.customSubscriptionUrls,
            manualLinks = serverListState.manualLinks,
            availableServersCount = serverListState.visibleServers.size,
            isRefreshing = serverListState.isFetching || serverListState.healthProgress.isRunning,
            onBack = { navController.popBackStack() },
            onRefreshNow = serverListViewModel::refreshAndCheckServers,
            onAddSubscriptionUrl = serverListViewModel::addCustomSubscriptionUrl,
            onRemoveSubscriptionUrl = serverListViewModel::removeCustomSubscriptionUrl,
            onAddManualLink = serverListViewModel::addManualServerLink,
            onRemoveManualLink = serverListViewModel::removeManualServerLink,
            onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
            onImportTxtContent = serverListViewModel::importServersFromFile,
            onClearCache = serverListViewModel::clearFeedCache,
            refreshInterval = serverListState.refreshInterval,
            sourceAnalytics = serverListState.sourceAnalytics,
            onSelectRefreshInterval = serverListViewModel::setRefreshInterval,
            enabledOptionalFeedIds = serverListState.enabledOptionalFeedIds,
            onToggleOptionalFeed = serverListViewModel::setOptionalFeedEnabled,
          )
        }

        composable<ConnectionSettingsRoute> {
          ConnectionSettingsScreen(
            settings = settings,
            tunnelState = tunnelState,
            onBack = { navController.popBackStack() },
            onSaveSettings = viewModel::saveSettings,
            onResetSettings = viewModel::resetSettings,
            onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
          )
        }

        composable<LogsRoute> {
          LogsScreen(
            logs = logs,
            onClearLogs = viewModel::clearLogs,
            onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
            onBack = { navController.popBackStack() },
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

      if (showRegionSheet) {
        RegionPickerBottomSheet(
          uiState = serverListState,
          onDismiss = { showRegionSheet = false },
          onSelectAutoFastest = {
            showRegionSheet = false
            fastVerifyAndConnect(serverListState.visibleServers, null, true)
          },
          onSelectManualKeys = {
            val best = serverListViewModel.selectManualKeysRegion()
            showRegionSheet = false
            if (best != null && SingBoxConfigBuilder.supportsSingBox(best.protocol)) {
              fastVerifyAndConnect(listOf(best), best.countryCode, false)
            } else {
              scope.launch {
                snackbarHostState.showSnackbar("В ручных/импортированных ключах нет поддерживаемых узлов")
              }
            }
          },
          onSelectRegionGroup = { group ->
            showRegionSheet = false
            fastVerifyAndConnect(group.servers, group.countryCode, false)
          },
          onSelectServer = { server ->
            showRegionSheet = false
            if (SingBoxConfigBuilder.supportsSingBox(server.protocol)) {
              fastVerifyAndConnect(listOf(server), server.effectiveCountryCode, false)
            } else {
              scope.launch {
                snackbarHostState.showSnackbar("Этот узел использует OpenVPN и не поддерживается ядром sing-box")
              }
            }
          },
          onCheckCountries = { serverListViewModel.checkCountries() },
        )
      }

      if (showStatsSheet) {
        val isTunnelLive = tunnelState.connectionState == VpnConnectionState.CONNECTED ||
          tunnelState.connectionState == VpnConnectionState.CONNECTING ||
          tunnelState.connectionState == VpnConnectionState.DISCONNECTING
        val activeServer = serverListState.selectedServer
        val regionDisplay = when {
          isTunnelLive && !tunnelState.resolvedCountryCode.isNullOrBlank() -> {
            val code = tunnelState.resolvedCountryCode!!
            val flag = tunnelState.resolvedCountryFlag ?: KnownRegions.findByCode(code).flagEmoji
            "$flag ${GeoIpResolver.countryNameRu(code)}"
          }
          isTunnelLive && !tunnelState.activeCountryCode.isNullOrBlank() -> {
            val code = tunnelState.activeCountryCode!!
            val flag = tunnelState.activeCountryFlag.ifBlank { KnownRegions.findByCode(code).flagEmoji }
            "$flag ${GeoIpResolver.countryNameRu(code)}"
          }
          isTunnelLive && tunnelState.activeRegionName.isNotBlank() -> {
            val flag = tunnelState.activeCountryFlag.ifBlank { "🌐" }
            "$flag ${tunnelState.activeRegionName}"
          }
          serverListState.isAutoFastestSelected && activeServer == null -> "🌐 Самый быстрый регион"
          activeServer != null -> "${activeServer.effectiveCountryFlag} ${GeoIpResolver.countryNameRu(activeServer.effectiveCountryCode)}"
          serverListState.selectedCountryCode != null -> {
            val code = serverListState.selectedCountryCode!!
            "${KnownRegions.findByCode(code).flagEmoji} ${GeoIpResolver.countryNameRu(code)}"
          }
          else -> "🌐 Самый быстрый регион"
        }
        StatsBottomSheet(
          tunnelState = tunnelState,
          settings = settings,
          regionDisplay = regionDisplay,
          onDismiss = { showStatsSheet = false },
        )
      }
    }
  }
}
