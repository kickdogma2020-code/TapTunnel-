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
) : PlatformInterface, CommandServerHandler {

  private val connectivityManager: ConnectivityManager =
    vpnService.applicationContext.getSystemService(ConnectivityManager::class.java)

  private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
  private var activeNetworkListener: InterfaceUpdateListener? = null

  private val loggedProtectSuccess = java.util.concurrent.atomic.AtomicBoolean(false)

  // =========================================================================
  // PlatformInterface
  // =========================================================================

  override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

  override fun autoDetectInterfaceControl(fd: Int) {
    if (fd < 0) {
      TunnelStateHolder.addLog("Внимание: некорректный fd=$fd для protect()", LogLevel.WARN)
      return
    }
    val protected = vpnService.protect(fd)
    if (protected) {
      if (loggedProtectSuccess.compareAndSet(false, true)) {
        TunnelStateHolder.addLog("Защита сокетов sing-box активна (protect($fd) = true)", LogLevel.INFO)
      }
    } else {
      TunnelStateHolder.addLog("Внимание: VpnService.protect($fd) вернул false", LogLevel.WARN)
    }
  }

  override fun openTun(options: TunOptions): Int {
    if (VpnService.prepare(vpnService) != null) {
      throw SecurityException("Требуется системное разрешение VPN")
    }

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
          // Guard against accidentally excluding the default route
          if (addr != "0.0.0.0" || pfx > 0) {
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
          if (addr != "::" || pfx > 0) {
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
    var hasInet6Dns = false
    val dnsServers = options.dnsServerAddress
    while (dnsServers.hasNext()) {
      val dns = dnsServers.next().trim()
      if (dns.isNotBlank()) {
        runCatching {
          builder.addDnsServer(dns)
          dnsAdded += dns
          if (dns.contains(':')) hasInet6Dns = true
        }
      }
    }
    val preferredDns = configuredDnsProvider().trim().ifBlank { TunnelSettings.DEFAULT_DNS_SERVER }
    if (dnsAdded.isEmpty()) {
      runCatching {
        builder.addDnsServer(preferredDns)
        dnsAdded += preferredDns
        if (preferredDns.contains(':')) hasInet6Dns = true
      }
      if (preferredDns != "1.1.1.1") {
        runCatching {
          builder.addDnsServer("1.1.1.1")
          dnsAdded += "1.1.1.1"
        }
      }
    }
    if (!hasInet6Dns) {
      runCatching {
        builder.addDnsServer(SingBoxConfigBuilder.DEFAULT_TUN_IPV6_DNS)
        dnsAdded += SingBoxConfigBuilder.DEFAULT_TUN_IPV6_DNS
      }
    }

    val splitSettings = onSplitTunnelSettingsProvider()
    val selfPackage = vpnService.packageName
    var hasIncludePackage = false

    if (splitSettings.mode == SplitTunnelMode.ONLY_SELECTED && splitSettings.selectedPackages.isNotEmpty()) {
      for (pkg in splitSettings.selectedPackages) {
        if (pkg.isNotBlank() && pkg != selfPackage) {
          runCatching {
            builder.addAllowedApplication(pkg)
            hasIncludePackage = true
          }
        }
      }
      if (hasIncludePackage) {
        TunnelStateHolder.addLog(
          "Split Tunneling (Allow): VPN только для ${splitSettings.selectedPackages.count { it != selfPackage }} прил.",
          LogLevel.INFO,
        )
      }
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
      // Always exclude TapTunnel itself when self-bypass is enabled to prevent TUN socket loops
      if (onSelfBypassProvider()) {
        disallowed.add(selfPackage)
      }

      var appliedCount = 0
      for (pkg in disallowed) {
        runCatching {
          builder.addDisallowedApplication(pkg)
          appliedCount++
        }
      }
      TunnelStateHolder.addLog(
        "Split Tunneling (Bypass): исключено $appliedCount прил. (включая TapTunnel)",
        LogLevel.INFO,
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

    val pfd = builder.establish()
      ?: throw IllegalStateException("Не удалось создать TUN-интерфейс (VpnService.Builder.establish вернул null)")

    TunnelStateHolder.addLog(
      "tun0 открыт (fd=${pfd.fd}, MTU=$requestedMtu, маршруты=0.0.0.0/0,::/0, DNS=${dnsAdded.joinToString()})",
      LogLevel.INFO,
    )
    onTunOpened(pfd)
    return pfd.fd
  }

  override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
    activeNetworkListener = listener

    val activeNetwork = connectivityManager.activeNetwork
    if (activeNetwork != null) {
      dispatchNetworkUpdate(activeNetwork, listener)
    }

    val request = NetworkRequest.Builder()
      .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
      .build()

    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        dispatchNetworkUpdate(network, listener)
      }

      override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        dispatchNetworkUpdate(network, listener)
      }

      override fun onLost(network: Network) {
        val current = connectivityManager.activeNetwork
        if (current != null && current != network) {
          dispatchNetworkUpdate(current, listener)
        } else {
          listener.updateDefaultInterface("", -1, false, false)
        }
      }
    }

    defaultNetworkCallback = callback
    runCatching {
      connectivityManager.registerNetworkCallback(request, callback)
    }.onFailure {
      TunnelStateHolder.addLog("Мониторинг сети недоступен: ${it.message}", LogLevel.WARN)
    }
  }

  override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
    defaultNetworkCallback?.let { callback ->
      runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }
    defaultNetworkCallback = null
    activeNetworkListener = null
  }

  private fun dispatchNetworkUpdate(network: Network, listener: InterfaceUpdateListener) {
    val linkProps = connectivityManager.getLinkProperties(network) ?: return
    val ifName = linkProps.interfaceName ?: return
    val ifIndex = runCatching { JavaNetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
    val caps = connectivityManager.getNetworkCapabilities(network)
    val isExpensive = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    val isConstrained = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    } else {
      false
    }
    listener.updateDefaultInterface(ifName, ifIndex, isExpensive, isConstrained)
  }

  override fun getInterfaces(): NetworkInterfaceIterator {
    val list = mutableListOf<LibboxNetworkInterface>()
    val allInterfaces = runCatching {
      Collections.list(JavaNetworkInterface.getNetworkInterfaces())
    }.getOrDefault(emptyList())

    val activeNetwork = connectivityManager.activeNetwork
    val activeCaps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
    val activeLink = activeNetwork?.let { connectivityManager.getLinkProperties(it) }
    val activeIfName = activeLink?.interfaceName

    for (nif in allInterfaces) {
      if (nif.isLoopback || !nif.isUp) continue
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
        val isActiveIf = nif.name == activeIfName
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
        if (isActiveIf) {
          val dnsList = activeLink.dnsServers.mapNotNull { it.hostAddress }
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
    if (runCatching { nif.isUp }.getOrDefault(false)) flags = flags or 1
    if (runCatching { nif.isLoopback }.getOrDefault(false)) flags = flags or 8
    if (runCatching { nif.isPointToPoint }.getOrDefault(false)) flags = flags or 16
    if (runCatching { nif.supportsMulticast() }.getOrDefault(false)) flags = flags or 32768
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
    TunnelStateHolder.addLog("TUN-интерфейс зарегистрирован: $name", LogLevel.INFO)
  }

  override fun sendNotification(notification: Notification) {
    val title = notification.title.orEmpty()
    val body = notification.body.orEmpty()
    if (title.isNotBlank() || body.isNotBlank()) {
      TunnelStateHolder.addLog("$title: $body".trim(':', ' '), LogLevel.INFO)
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
      val level = when {
        message.contains("ERROR", ignoreCase = true) ||
          message.contains("FATAL", ignoreCase = true) -> LogLevel.ERROR
        message.contains("WARN", ignoreCase = true) -> LogLevel.WARN
        else -> LogLevel.INFO
      }
      TunnelStateHolder.addLog(message, level)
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
