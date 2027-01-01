package com.example.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import com.example.model.LogLevel
import com.example.model.LogSource
import com.example.model.TunnelSettings
import com.example.servers.vpn.SingBoxConfigBuilder
import com.example.splittunnel.SplitTunnelMode
import com.example.splittunnel.SplitTunnelSettings
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.Collections

/**
 * Bridges Android [VpnService] and [ConnectivityManager] to the `sing-box` 1.14
 * `libbox` Go runtime (`PlatformInterface` + `CommandServerHandler`).
 */
class SingBoxPlatformAdapter(
  private val vpnService: VpnService,
  private val onTunOpened: (ParcelFileDescriptor) -> Unit,
  private val onServiceStopRequested: () -> Unit,
  private val onServiceReloadRequested: () -> Unit,
  private val onSelfBypassProvider: () -> Boolean,
  private val onSplitTunnelSettingsProvider: () -> SplitTunnelSettings = { SplitTunnelSettings() },
  private val configuredDnsProvider: () -> String = { TunnelSettings.DEFAULT_DNS_SERVER },
  private val configuredMtuProvider: () -> Int = { SingBoxConfigBuilder.DEFAULT_TUN_MTU },
  private val attemptIdProvider: () -> Long = { TunnelStateHolder.currentAttemptId },
  private val onBeforeTunOpen: () -> Unit = {},
) : PlatformInterface, CommandServerHandler {

  companion object {
    // Linux interface flag bitmasks (note: IFF_MULTICAST is 0x1000 on Linux/Android, not 0x8000)
    private const val IFF_UP = 0x1
    private const val IFF_BROADCAST = 0x2
    private const val IFF_LOOPBACK = 0x8
    private const val IFF_POINTOPOINT = 0x10
    private const val IFF_RUNNING = 0x40
    private const val IFF_MULTICAST = 0x1000
    private const val DEFAULT_TUN_NAME = "tun0"
  }

  private val connectivityManager: ConnectivityManager =
    vpnService.applicationContext.getSystemService(ConnectivityManager::class.java)

  private val networkMonitorLock = Any()
  private val trackedNonVpnNetworks = LinkedHashMap<Network, NetworkCapabilities>()
  private var lastDispatchedIfName: String? = null
  private var lastDispatchedIfIndex: Int = -1
  private var lastDispatchedExpensive: Boolean = false
  private var lastDispatchedConstrained: Boolean = false

  @Volatile
  private var monitorActive: Boolean = false

  @Volatile
  private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

  @Volatile
  private var myInterfaceName: String? = null

  private val loggedProtectSuccess = java.util.concurrent.atomic.AtomicBoolean(false)
  private val tunEstablishLock = Any()

  // =========================================================================
  // PlatformInterface
  // =========================================================================

  override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

  override fun autoDetectInterfaceControl(fd: Int) {
    val currentAttemptId = attemptIdProvider()
    if (fd < 0) {
      TunnelStateHolder.addLog(
        "Внимание: некорректный fd=$fd для protect()",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = currentAttemptId,
      )
      return
    }
    val protected = vpnService.protect(fd)
    if (protected) {
      if (loggedProtectSuccess.compareAndSet(false, true)) {
        TunnelStateHolder.addLog(
          "Защита сокетов sing-box активна (protect($fd) = true)",
          LogLevel.INFO,
          source = LogSource.APP,
          attemptId = currentAttemptId,
        )
      }
    } else {
      TunnelStateHolder.addLog(
        "Внимание: VpnService.protect($fd) вернул false",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = currentAttemptId,
      )
    }
  }

  override fun openTun(options: TunOptions): Int {
    if (VpnService.prepare(vpnService) != null) {
      throw SecurityException("Требуется системное разрешение VPN")
    }
    val currentAttemptId = attemptIdProvider()

    val requestedMtu = if (options.mtu in SingBoxConfigBuilder.MIN_TUN_MTU..SingBoxConfigBuilder.MAX_TUN_MTU) {
      options.mtu
    } else {
      configuredMtuProvider().coerceIn(SingBoxConfigBuilder.MIN_TUN_MTU, SingBoxConfigBuilder.MAX_TUN_MTU)
    }

    val builder = vpnService.Builder()
      .setSession("TapTunnel")
      .setMtu(requestedMtu)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      builder.setMetered(false)
    }

    var hasInet4Address = false
    val inet4Addresses = options.inet4Address
    while (inet4Addresses.hasNext()) {
      val prefix = inet4Addresses.next()
      builder.addAddress(prefix.address(), prefix.prefix())
      hasInet4Address = true
    }
    if (!hasInet4Address) {
      builder.addAddress(SingBoxConfigBuilder.DEFAULT_TUN_IPV4_ADDRESS, SingBoxConfigBuilder.DEFAULT_TUN_IPV4_PREFIX)
    }

    var hasInet6Address = false
    val inet6Addresses = options.inet6Address
    while (inet6Addresses.hasNext()) {
      val prefix = inet6Addresses.next()
      builder.addAddress(prefix.address(), prefix.prefix())
      hasInet6Address = true
    }
    if (!hasInet6Address) {
      builder.addAddress(SingBoxConfigBuilder.DEFAULT_TUN_IPV6_ADDRESS, SingBoxConfigBuilder.DEFAULT_TUN_IPV6_PREFIX)
    }

    var hasInet4Route = false
    var hasInet6Route = false
    if (options.autoRoute) {
      val inet4Routes = options.inet4RouteAddress
      while (inet4Routes.hasNext()) {
        val prefix = inet4Routes.next()
        builder.addRoute(prefix.address(), prefix.prefix())
        hasInet4Route = true
      }

      val inet6Routes = options.inet6RouteAddress
      while (inet6Routes.hasNext()) {
        val prefix = inet6Routes.next()
        builder.addRoute(prefix.address(), prefix.prefix())
        hasInet6Route = true
      }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val excluded4 = options.inet4RouteExcludeAddress
        while (excluded4.hasNext()) {
          val prefix = excluded4.next()
          val addr = prefix.address()
          val pfx = prefix.prefix()
          // Guard against accidentally excluding the default route (including non-canonical ::0)
          if (pfx > 0) {
            runCatching {
              builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), pfx))
            }
          }
        }
        val excluded6 = options.inet6RouteExcludeAddress
        while (excluded6.hasNext()) {
          val prefix = excluded6.next()
          val addr = prefix.address()
          val pfx = prefix.prefix()
          if (pfx > 0) {
            runCatching {
              builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), pfx))
            }
          }
        }
      }
    }
    // Always guarantee full IPv4 and IPv6 capture through tun0 to prevent operator IPv6 leaks
    if (!hasInet4Route) {
      builder.addRoute("0.0.0.0", 0)
    }
    if (!hasInet6Route) {
      builder.addRoute("::", 0)
    }

    val dnsAdded = mutableListOf<String>()
    val requiredTunDns = listOf(
      SingBoxConfigBuilder.DEFAULT_TUN_IPV4_DNS,
      SingBoxConfigBuilder.DEFAULT_TUN_IPV6_DNS,
    )
    for (dns in requiredTunDns) {
      runCatching {
        builder.addDnsServer(dns)
        dnsAdded += dns
      }
    }

    val splitSettings = onSplitTunnelSettingsProvider()
    val selfPackage = vpnService.packageName
    var hasIncludePackage = false

    if (splitSettings.mode == SplitTunnelMode.ONLY_SELECTED && splitSettings.selectedPackages.isNotEmpty()) {
      var skippedCount = 0
      var addedCount = 0
      for (pkg in splitSettings.selectedPackages) {
        if (pkg.isNotBlank() && pkg != selfPackage) {
          runCatching {
            builder.addAllowedApplication(pkg)
            hasIncludePackage = true
            addedCount++
          }.onFailure {
            skippedCount++
          }
        }
      }
      if (!hasIncludePackage) {
        throw IllegalStateException(
          "В режиме «Только выбранные» ни одно приложение из списка недоступно на устройстве (пропущено: $skippedCount)",
        )
      }
      val skipSuffix = if (skippedCount > 0) ", пропущено: $skippedCount" else ""
      TunnelStateHolder.addLog(
        "Split Tunneling (Allow): VPN только для $addedCount прил.$skipSuffix",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = currentAttemptId,
      )
    }

    if (!hasIncludePackage) {
      val includePackages = options.includePackage
      while (includePackages.hasNext()) {
        val pkg = includePackages.next()
        if (pkg.isNotBlank() && pkg != selfPackage) {
          runCatching {
            builder.addAllowedApplication(pkg)
            hasIncludePackage = true
          }
        }
      }
    }

    if (!hasIncludePackage) {
      val disallowed = linkedSetOf<String>()
      val excludePackages = options.excludePackage
      while (excludePackages.hasNext()) {
        val pkg = excludePackages.next()
        if (pkg.isNotBlank()) disallowed.add(pkg)
      }
      if (splitSettings.mode == SplitTunnelMode.BYPASS_SELECTED) {
        disallowed.addAll(splitSettings.selectedPackages)
      }
      val selfBypassEnabled = onSelfBypassProvider()
      if (selfBypassEnabled) {
        disallowed.add(selfPackage)
      }

      var appliedCount = 0
      var skippedCount = 0
      for (pkg in disallowed) {
        runCatching {
          builder.addDisallowedApplication(pkg)
          appliedCount++
        }.onFailure {
          skippedCount++
        }
      }
      val selfSuffix = if (selfBypassEnabled) "включая TapTunnel" else "TapTunnel не исключён"
      val skipSuffix = if (skippedCount > 0) ", не найдено: $skippedCount" else ""
      TunnelStateHolder.addLog(
        "Split Tunneling (Bypass): исключено $appliedCount прил. ($selfSuffix$skipSuffix)",
        LogLevel.INFO,
        source = LogSource.APP,
        attemptId = currentAttemptId,
      )
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && options.isHTTPProxyEnabled) {
      val proxyHost = options.httpProxyServer
      val proxyPort = options.httpProxyServerPort
      if (proxyHost.isNotBlank() && proxyPort in 1..65535) {
        val bypass = mutableListOf<String>()
        val bypassIter = options.httpProxyBypassDomain
        while (bypassIter.hasNext()) {
          bypass.add(bypassIter.next())
        }
        builder.setHttpProxy(ProxyInfo.buildDirectProxy(proxyHost, proxyPort, bypass))
      }
    }

    val pfd = synchronized(tunEstablishLock) {
      runCatching { onBeforeTunOpen() }
      val established = builder.establish()
        ?: throw IllegalStateException("Не удалось создать TUN-интерфейс (VpnService.Builder.establish вернул null)")
      onTunOpened(established)
      established
    }

    TunnelStateHolder.addLog(
      "TUN-интерфейс открыт (fd=${pfd.fd}, MTU=$requestedMtu, маршруты=0.0.0.0/0,::/0, DNS=${dnsAdded.joinToString()})",
      LogLevel.INFO,
      source = LogSource.APP,
      attemptId = currentAttemptId,
    )
    return pfd.fd
  }

  override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
    synchronized(networkMonitorLock) {
      trackedNonVpnNetworks.clear()
      lastDispatchedIfName = null
      lastDispatchedIfIndex = -1
      lastDispatchedExpensive = false
      lastDispatchedConstrained = false
      monitorActive = true

      seedExistingNonVpnNetworksLocked()
      dispatchBestNetworkLocked(listener, force = true)
    }

    val request = NetworkRequest.Builder()
      .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
      .build()

    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        synchronized(networkMonitorLock) {
          if (!monitorActive) return
          trackedNonVpnNetworks[network] = caps
          dispatchBestNetworkLocked(listener, force = false)
        }
      }

      override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
          synchronized(networkMonitorLock) {
            trackedNonVpnNetworks.remove(network)
          }
          return
        }
        synchronized(networkMonitorLock) {
          if (!monitorActive) return
          trackedNonVpnNetworks[network] = networkCapabilities
          dispatchBestNetworkLocked(listener, force = false)
        }
      }

      override fun onLost(network: Network) {
        synchronized(networkMonitorLock) {
          if (!monitorActive) return
          trackedNonVpnNetworks.remove(network)
          dispatchBestNetworkLocked(listener, force = false)
        }
      }
    }

    defaultNetworkCallback = callback
    runCatching {
      connectivityManager.registerNetworkCallback(request, callback)
    }.onFailure {
      TunnelStateHolder.addLog(
        "Мониторинг сети недоступен: ${it.message}",
        LogLevel.WARN,
        source = LogSource.APP,
        attemptId = attemptIdProvider(),
      )
    }
  }

  override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
    val callback = synchronized(networkMonitorLock) {
      monitorActive = false
      trackedNonVpnNetworks.clear()
      lastDispatchedIfName = null
      lastDispatchedIfIndex = -1
      lastDispatchedExpensive = false
      lastDispatchedConstrained = false
      val cb = defaultNetworkCallback
      defaultNetworkCallback = null
      cb
    }
    callback?.let {
      runCatching { connectivityManager.unregisterNetworkCallback(it) }
    }
  }

  @Suppress("DEPRECATION")
  private fun seedExistingNonVpnNetworksLocked() {
    val networks = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
    for (network in networks) {
      val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
      if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
      trackedNonVpnNetworks[network] = caps
    }
  }

  private fun scoreNetworkCapabilities(caps: NetworkCapabilities): Int {
    var score = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 100 else 0
    score += when {
      caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 40
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 30
      caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
      else -> 10
    }
    return score
  }

  private fun selectBestNonVpnNetworkLocked(): Pair<Network, NetworkCapabilities>? {
    var best: Pair<Network, NetworkCapabilities>? = null
    var bestScore = Int.MIN_VALUE
    for ((network, caps) in trackedNonVpnNetworks) {
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      val score = scoreNetworkCapabilities(caps)
      if (score > bestScore) {
        bestScore = score
        best = network to caps
      }
    }
    return best
  }

  private fun dispatchBestNetworkLocked(listener: InterfaceUpdateListener, force: Boolean) {
    val best = selectBestNonVpnNetworkLocked()
    if (best == null) {
      if (force || lastDispatchedIfName != "") {
        lastDispatchedIfName = ""
        lastDispatchedIfIndex = -1
        lastDispatchedExpensive = false
        lastDispatchedConstrained = false
        listener.updateDefaultInterface("", -1, false, false)
      }
      return
    }
    val (network, caps) = best
    val linkProps = connectivityManager.getLinkProperties(network) ?: return
    val ifName = linkProps.interfaceName ?: return
    if (ifName == DEFAULT_TUN_NAME || ifName == myInterfaceName) return
    val ifIndex = runCatching { JavaNetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
    val isExpensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    val isConstrained = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)

    if (!force &&
      ifName == lastDispatchedIfName &&
      ifIndex == lastDispatchedIfIndex &&
      isExpensive == lastDispatchedExpensive &&
      isConstrained == lastDispatchedConstrained
    ) {
      return
    }
    lastDispatchedIfName = ifName
    lastDispatchedIfIndex = ifIndex
    lastDispatchedExpensive = isExpensive
    lastDispatchedConstrained = isConstrained
    listener.updateDefaultInterface(ifName, ifIndex, isExpensive, isConstrained)
  }

  @Suppress("DEPRECATION")
  private fun findActiveNonVpnNetwork(): Triple<Network, NetworkCapabilities, android.net.LinkProperties>? {
    val currentActive = connectivityManager.activeNetwork
    if (currentActive != null) {
      val caps = connectivityManager.getNetworkCapabilities(currentActive)
      val link = connectivityManager.getLinkProperties(currentActive)
      if (caps != null && link != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
        return Triple(currentActive, caps, link)
      }
    }

    val trackedBest = synchronized(networkMonitorLock) {
      selectBestNonVpnNetworkLocked()
    }
    if (trackedBest != null) {
      val link = connectivityManager.getLinkProperties(trackedBest.first)
      if (link != null) {
        return Triple(trackedBest.first, trackedBest.second, link)
      }
    }

    val all = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
    var bestEntry: Triple<Network, NetworkCapabilities, android.net.LinkProperties>? = null
    var bestScore = Int.MIN_VALUE
    for (network in all) {
      val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
      if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
      val link = connectivityManager.getLinkProperties(network) ?: continue
      val score = scoreNetworkCapabilities(caps)
      if (score > bestScore) {
        bestScore = score
        bestEntry = Triple(network, caps, link)
      }
    }
    return bestEntry
  }

  override fun getInterfaces(): NetworkInterfaceIterator {
    val list = mutableListOf<LibboxNetworkInterface>()
    val allInterfaces = runCatching {
      Collections.list(JavaNetworkInterface.getNetworkInterfaces())
    }.getOrDefault(emptyList())

    val activePhysical = findActiveNonVpnNetwork()
    val activeCaps = activePhysical?.second
    val activeLink = activePhysical?.third
    val activeIfName = activeLink?.interfaceName
    val currentTunName = myInterfaceName

    for (nif in allInterfaces) {
      if (nif.isLoopback || !nif.isUp) continue
      if (nif.name == DEFAULT_TUN_NAME || (currentTunName != null && nif.name == currentTunName)) continue
      val addresses = nif.interfaceAddresses.mapNotNull { ia ->
        val hostAddr = ia.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
        "$hostAddr/${ia.networkPrefixLength}"
      }
      if (addresses.isEmpty()) continue

      val mapped = LibboxNetworkInterface().apply {
        index = nif.index
        name = nif.name
        mtu = runCatching { nif.mtu }.getOrDefault(1500)
        flags = buildInterfaceFlags(nif)
        this.addresses = ListStringIterator(addresses)
        val isActiveIf = activeIfName != null && nif.name == activeIfName
        type = when {
          isActiveIf && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ->
            Libbox.InterfaceTypeWIFI
          isActiveIf && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ->
            Libbox.InterfaceTypeCellular
          isActiveIf && activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true ->
            Libbox.InterfaceTypeEthernet
          else -> Libbox.InterfaceTypeOther
        }
        metered = isActiveIf && activeCaps != null &&
          !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        if (isActiveIf && activeLink != null) {
          val dnsList = activeLink.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
          if (dnsList.isNotEmpty()) {
            dnsServer = ListStringIterator(dnsList)
          }
        }
      }
      list.add(mapped)
    }

    return ListNetworkInterfaceIterator(list)
  }

  private fun buildInterfaceFlags(nif: JavaNetworkInterface): Int {
    var flags = 0
    val isUp = runCatching { nif.isUp }.getOrDefault(false)
    val isLoopback = runCatching { nif.isLoopback }.getOrDefault(false)
    val isP2p = runCatching { nif.isPointToPoint }.getOrDefault(false)
    if (isUp) {
      flags = flags or IFF_UP or IFF_RUNNING
    }
    if (isLoopback) {
      flags = flags or IFF_LOOPBACK
    }
    if (isP2p) {
      flags = flags or IFF_POINTOPOINT
    } else if (isUp && !isLoopback) {
      flags = flags or IFF_BROADCAST
    }
    if (runCatching { nif.supportsMulticast() }.getOrDefault(false)) {
      flags = flags or IFF_MULTICAST
    }
    return flags
  }

  override fun findConnectionOwner(
    ipProtocol: Int,
    sourceAddress: String,
    sourcePort: Int,
    destinationAddress: String,
    destinationPort: Int,
  ): ConnectionOwner {
    val owner = ConnectionOwner()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val proto = when (ipProtocol) {
        OsConstants.IPPROTO_TCP -> OsConstants.IPPROTO_TCP
        OsConstants.IPPROTO_UDP -> OsConstants.IPPROTO_UDP
        else -> ipProtocol
      }
      val uid = runCatching {
        connectivityManager.getConnectionOwnerUid(
          proto,
          InetSocketAddress(sourceAddress, sourcePort),
          InetSocketAddress(destinationAddress, destinationPort),
        )
      }.getOrDefault(-1)
      if (uid > 0) {
        owner.userId = uid
        val pkgs = vpnService.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        if (pkgs.isNotEmpty()) {
          owner.setAndroidPackageNames(ListStringIterator(pkgs))
          owner.userName = pkgs.first()
        }
      }
    }
    return owner
  }

  override fun clearDNSCache() = Unit

  override fun includeAllNetworks(): Boolean = false

  override fun localDNSTransport(): LocalDNSTransport? = null

  override fun readWIFIState(): WIFIState? = null

  override fun registerMyInterface(name: String) {
    myInterfaceName = name.takeIf { it.isNotBlank() }
    TunnelStateHolder.addLog(
      "TUN-интерфейс зарегистрирован: $name",
      LogLevel.INFO,
      source = LogSource.SING_BOX,
      attemptId = attemptIdProvider(),
    )
  }

  override fun sendNotification(notification: Notification) {
    val title = notification.title.orEmpty()
    val body = notification.body.orEmpty()
    if (title.isNotBlank() || body.isNotBlank()) {
      TunnelStateHolder.addLog(
        "$title: $body".trim(':', ' '),
        LogLevel.INFO,
        source = LogSource.SING_BOX,
        attemptId = attemptIdProvider(),
      )
    }
  }

  override fun cancelNotification(identifier: String, id: Int) = Unit

  override fun startNeighborMonitor(listener: NeighborUpdateListener) = Unit

  override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit

  override fun tailscaleHostname(): String = ""

  override fun underAppStore(): Boolean = false

  override fun underNetworkExtension(): Boolean = false

  override fun usePlatformBridge(): Boolean = false

  override fun createBridge(options: BridgeOptions): BridgeSession {
    throw UnsupportedOperationException("Platform bridge is not used")
  }

  override fun usePlatformShell(): Boolean = false

  override fun checkPlatformShell() {
    throw UnsupportedOperationException("Platform shell is not enabled")
  }

  override fun lookupSFTPServer(): String {
    throw UnsupportedOperationException("Platform SFTP is not enabled")
  }

  override fun lookupUser(name: String): PlatformUser {
    throw UnsupportedOperationException("Platform user lookup is not enabled")
  }

  override fun openShellSession(
    user: PlatformUser,
    shell: String,
    env: StringIterator,
    workDir: String,
    cols: Int,
    rows: Int,
  ): ShellSession {
    throw UnsupportedOperationException("Platform shell is not enabled")
  }

  override fun readSystemSSHHostKey(): String {
    throw UnsupportedOperationException("Platform SSH host key is not enabled")
  }

  // =========================================================================
  // CommandServerHandler
  // =========================================================================

  override fun serviceReload() {
    onServiceReloadRequested()
  }

  override fun serviceStop() {
    onServiceStopRequested()
  }

  override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
    available = false
    enabled = false
  }

  override fun setSystemProxyEnabled(isEnabled: Boolean) = Unit

  override fun writeDebugMessage(message: String?) {
    if (!message.isNullOrBlank()) {
      val trimmed = message.trim()
      val level = when {
        trimmed.contains("ERROR", ignoreCase = true) ||
          trimmed.contains("FATAL", ignoreCase = true) -> LogLevel.ERROR
        trimmed.contains("WARN", ignoreCase = true) -> LogLevel.WARN
        else -> LogLevel.INFO
      }
      TunnelStateHolder.addLog(
        message = trimmed,
        level = level,
        source = LogSource.SING_BOX,
        attemptId = attemptIdProvider(),
        category = TunnelStateHolder.categorizeCoreError(trimmed),
      )
    }
  }

  override fun connectSSHAgent(): Int {
    throw UnsupportedOperationException("SSH agent is not used")
  }

  override fun triggerNativeCrash() {
    throw UnsupportedOperationException("Native crash trigger disabled")
  }

  private class ListStringIterator(private val items: List<String>) : StringIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun len(): Int = items.size
    override fun next(): String = items[index++]
  }

  private class ListNetworkInterfaceIterator(
    private val items: List<LibboxNetworkInterface>,
  ) : NetworkInterfaceIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun next(): LibboxNetworkInterface = items[index++]
  }
}
