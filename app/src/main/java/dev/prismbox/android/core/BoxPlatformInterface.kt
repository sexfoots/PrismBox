package dev.prismbox.android.core

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.system.OsConstants
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface as JavaNetInterface

class BoxPlatformInterface(
    private val context: Context,
    private val isVpnMode: Boolean,
    private val protectSocket: (Int) -> Boolean,
    private val openTunDevice: (TunOptions) -> Int
) : PlatformInterface {

    private val connectivity: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var registeredMyInterface: String = ""

    private val localDnsBridge = object : LocalDNSTransport {
        override fun raw(): Boolean = false

        override fun exchange(ctx: ExchangeContext?, message: ByteArray?) {
            ctx?.errorCode(2) // SERVFAIL when raw=false
        }

        override fun lookup(ctx: ExchangeContext?, network: String?, domain: String?) {
            if (ctx == null || domain.isNullOrBlank()) return
            try {
                val all = InetAddress.getAllByName(domain.trimEnd('.'))
                val filtered = all.mapNotNull { addr ->
                    when (network) {
                        "ip4" -> (addr as? Inet4Address)?.hostAddress
                        "ip6" -> (addr as? Inet6Address)?.hostAddress
                        else -> addr.hostAddress
                    }
                }
                if (filtered.isEmpty()) {
                    ctx.errorCode(3) // NXDOMAIN
                } else {
                    ctx.success(filtered.joinToString("\n"))
                }
            } catch (_: Exception) {
                ctx.errnoCode(OsConstants.EHOSTUNREACH)
            }
        }
    }

    override fun localDNSTransport(): LocalDNSTransport = localDnsBridge

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = isVpnMode

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!isVpnMode) return
        val ok = protectSocket(fd)
        if (!ok) {
            CoreController.appendAppLog("WARN", "protect(fd=$fd) 返回 false，已尝试兼容放行")
        }
    }

    override fun openTun(options: TunOptions?): Int {
        requireNotNull(options) { "TunOptions 为空" }
        return openTunDevice(options)
    }

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions?): BridgeSession? = null

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {}

    override fun openShellSession(
        user: PlatformUser?,
        workingDir: String?,
        env: StringIterator?,
        command: String?,
        cols: Int,
        rows: Int
    ): ShellSession? = null

    override fun lookupUser(name: String?): PlatformUser? = null

    override fun lookupSFTPServer(): String = ""

    override fun readSystemSSHHostKey(): String = ""

    override fun tailscaleHostname(): String = Build.MODEL.orEmpty().ifBlank { "PrismBox-Android" }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() {}

    override fun registerMyInterface(name: String?) {
        registeredMyInterface = name.orEmpty()
    }

    override fun readWIFIState(): WIFIState? = null

    override fun sendNotification(notification: Notification?) {
        if (notification != null) {
            CoreController.appendAppLog("INFO", "[内核通知] ${notification.title}: ${notification.body}")
        }
    }

    override fun cancelNotification(identifier: String?, typeId: Int) {}

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener == null) return
        val cm = connectivity
        if (cm == null) {
            notifyFallbackInterface(listener)
            return
        }

        // Initial immediate snapshot so emulators without dynamic callback events bind immediately
        val active = cm.activeNetwork
        if (active != null) {
            dispatchNetworkUpdate(cm, active, listener)
        } else {
            notifyFallbackInterface(listener)
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                dispatchNetworkUpdate(cm, network, listener)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                dispatchNetworkUpdate(cm, network, listener)
            }

            override fun onLost(network: Network) {
                val fallbackNet = cm.activeNetwork
                if (fallbackNet != null && fallbackNet != network) {
                    dispatchNetworkUpdate(cm, fallbackNet, listener)
                } else {
                    notifyFallbackInterface(listener)
                }
            }
        }
        defaultNetworkCallback = callback
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                cm.registerNetworkCallback(request, callback)
            }
        }.onFailure {
            notifyFallbackInterface(listener)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        val cb = defaultNetworkCallback ?: return
        defaultNetworkCallback = null
        runCatching { connectivity?.unregisterNetworkCallback(cb) }
    }

    private fun dispatchNetworkUpdate(
        cm: ConnectivityManager,
        network: Network,
        listener: InterfaceUpdateListener
    ) {
        runCatching {
            val linkProps = cm.getLinkProperties(network)
            val caps = cm.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                notifyFallbackInterface(listener)
                return
            }
            val ifName = linkProps?.interfaceName.orEmpty()
            if (ifName.isBlank() || ifName == registeredMyInterface || ifName.startsWith("tun")) {
                notifyFallbackInterface(listener)
                return
            }
            val netIf = runCatching { JavaNetInterface.getByName(ifName) }.getOrNull()
            val ifIndex = netIf?.index ?: 0
            val isExpensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            val isConstrained = false
            listener.updateDefaultInterface(ifName, ifIndex, isExpensive, isConstrained)
        }.onFailure {
            notifyFallbackInterface(listener)
        }
    }

    private fun notifyFallbackInterface(listener: InterfaceUpdateListener) {
        runCatching {
            val candidates = JavaNetInterface.getNetworkInterfaces()?.toList().orEmpty()
            val best = candidates.firstOrNull { nif ->
                nif.isUp &&
                    !nif.isLoopback &&
                    nif.name != registeredMyInterface &&
                    !nif.name.startsWith("tun") &&
                    !nif.name.startsWith("lo") &&
                    nif.interfaceAddresses.any { it.address is Inet4Address }
            }
            if (best != null) {
                listener.updateDefaultInterface(best.name, best.index, false, false)
            } else {
                listener.updateDefaultInterface("", -1, false, false)
            }
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val list = mutableListOf<NetworkInterface>()
        runCatching {
            val activeDns = connectivity?.activeNetwork
                ?.let { connectivity.getLinkProperties(it)?.dnsServers }
                ?.mapNotNull { it.hostAddress }
                .orEmpty()

            val sysIfs = JavaNetInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (nif in sysIfs) {
                val boxIf = NetworkInterface().apply {
                    name = nif.name
                    index = nif.index
                    mtu = runCatching { nif.mtu }.getOrDefault(1500).takeIf { it > 0 } ?: 1500
                    type = when {
                        nif.name.startsWith("wlan") || nif.name.startsWith("wifi") -> Libbox.InterfaceTypeWIFI
                        nif.name.startsWith("eth") -> Libbox.InterfaceTypeEthernet
                        nif.name.startsWith("rmnet") || nif.name.startsWith("ccmni") -> Libbox.InterfaceTypeCellular
                        else -> Libbox.InterfaceTypeOther
                    }
                    var flagsVal = 0
                    if (runCatching { nif.isUp }.getOrDefault(false)) flagsVal = flagsVal or 1 // IFF_UP
                    if (runCatching { nif.isLoopback }.getOrDefault(false)) flagsVal = flagsVal or 8 // IFF_LOOPBACK
                    if (runCatching { nif.supportsMulticast() }.getOrDefault(false)) flagsVal = flagsVal or 16
                    flags = flagsVal
                    metered = false
                    val cidrs = nif.interfaceAddresses.mapNotNull { it.toCidrString() }
                    addresses = ListStringIterator(cidrs)
                    dnsServer = ListStringIterator(activeDns)
                }
                list += boxIf
            }
        }
        return object : NetworkInterfaceIterator {
            private var cursor = 0
            override fun hasNext(): Boolean = cursor < list.size
            override fun next(): NetworkInterface = list[cursor++]
        }
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String?,
        sourcePort: Int,
        destinationAddress: String?,
        destinationPort: Int
    ): ConnectionOwner {
        val owner = ConnectionOwner()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !sourceAddress.isNullOrBlank() &&
            !destinationAddress.isNullOrBlank()
        ) {
            runCatching {
                val cm = connectivity ?: return owner
                val src = InetSocketAddress(InetAddress.getByName(sourceAddress), sourcePort)
                val dst = InetSocketAddress(InetAddress.getByName(destinationAddress), destinationPort)
                val uid = cm.getConnectionOwnerUid(ipProtocol, src, dst)
                if (uid > 0) {
                    owner.userId = uid
                    val pkgs = context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
                    owner.userName = pkgs.firstOrNull().orEmpty()
                    owner.setAndroidPackageNames(ListStringIterator(pkgs))
                }
            }
        }
        return owner
    }

    private fun InterfaceAddress.toCidrString(): String? {
        val host = address?.hostAddress?.substringBefore('%') ?: return null
        val prefix = networkPrefixLength.toInt().let { p ->
            if (p > 0) p else if (address is Inet4Address) 32 else 128
        }
        return "$host/$prefix"
    }
}

class ListStringIterator(private val items: List<String>) : StringIterator {
    private var idx = 0
    override fun len(): Int = items.size
    override fun hasNext(): Boolean = idx < items.size
    override fun next(): String = items[idx++]
}
