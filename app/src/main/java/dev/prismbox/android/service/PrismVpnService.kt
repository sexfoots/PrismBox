package dev.prismbox.android.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.prismbox.android.MainActivity
import dev.prismbox.android.PrismBoxApp
import dev.prismbox.android.R
import dev.prismbox.android.core.BoxPlatformInterface
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.util.FormatUtils
import io.nekohasekai.libbox.TunOptions
import java.net.InetAddress

class PrismVpnService : VpnService() {

    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null

    private var lastNotificationUpdateMs: Long = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CoreController.ACTION_STOP -> {
                stopVpnCleanly()
                return START_NOT_STICKY
            }
        }

        promoteToForeground("正在建立加密隧道…", "连接初始化中")

        val platform = BoxPlatformInterface(
            context = this,
            isVpnMode = true,
            protectSocket = { fd -> protect(fd) },
            openTunDevice = { options -> establishTunFd(options) }
        )

        CoreController.launchKernelInService(
            context = this,
            serviceMode = ServiceMode.VPN_TUN,
            platformInterface = platform,
            onStatusNotificationUpdate = { up, down, nodeName ->
                val now = System.currentTimeMillis()
                if (now - lastNotificationUpdateMs >= 1500L) {
                    lastNotificationUpdateMs = now
                    val speedText = "↑ ${FormatUtils.formatSpeed(up)}  ·  ↓ ${FormatUtils.formatSpeed(down)}"
                    updateNotification(nodeName.ifBlank { "PrismBox VPN 运行中" }, speedText)
                }
            },
            onFatalStop = {
                stopVpnCleanly()
            }
        )

        return START_STICKY
    }

    private fun establishTunFd(options: TunOptions): Int {
        runCatching { tunPfd?.close() }
        tunPfd = null

        val primaryAttempt = runCatching { buildAndEstablish(options, fallbackMinimal = false) }.getOrNull()
        val pfd = primaryAttempt ?: run {
            CoreController.appendAppLog("WARN", "标准 TUN 路由建立受阻，启用模拟器安全降级 TUN 重试")
            buildAndEstablish(options, fallbackMinimal = true)
        } ?: throw IllegalStateException("系统拒绝建立虚拟网卡 (VpnService.establish 返回 null)")

        tunPfd = pfd
        return pfd.fd
    }

    private fun buildAndEstablish(options: TunOptions, fallbackMinimal: Boolean): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("PrismBox")
            .setMtu(if (fallbackMinimal) 1400 else options.mtu.takeIf { it in 1280..9000 } ?: 1400)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (fallbackMinimal) {
            builder.addAddress("172.19.0.1", 30)
            builder.addRoute("0.0.0.0", 0)
            builder.addDnsServer("1.1.1.1")
            runCatching { builder.addDisallowedApplication(packageName) }
            return builder.establish()
        }

        var hasIpv4 = false
        val inet4Iter = options.inet4Address
        while (inet4Iter != null && inet4Iter.hasNext()) {
            val prefix = inet4Iter.next() ?: continue
            builder.addAddress(prefix.address(), prefix.prefix())
            hasIpv4 = true
        }
        if (!hasIpv4) {
            builder.addAddress("172.19.0.1", 30)
        }

        val inet6Iter = options.inet6Address
        var hasIpv6 = false
        while (inet6Iter != null && inet6Iter.hasNext()) {
            val prefix = inet6Iter.next() ?: continue
            runCatching {
                builder.addAddress(prefix.address(), prefix.prefix())
                hasIpv6 = true
            }
        }

        if (options.autoRoute) {
            var addedDns = false
            val dnsIter = runCatching { options.dnsServerAddress }.getOrNull()
            while (dnsIter != null && dnsIter.hasNext()) {
                val dns = dnsIter.next()
                if (!dns.isNullOrBlank()) {
                    runCatching {
                        builder.addDnsServer(dns)
                        addedDns = true
                    }
                }
            }
            if (!addedDns) {
                builder.addDnsServer("172.19.0.2")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                var addedV4Route = false
                val r4 = options.inet4RouteAddress
                while (r4 != null && r4.hasNext()) {
                    val p = r4.next() ?: continue
                    builder.addRoute(p.address(), p.prefix())
                    addedV4Route = true
                }
                if (!addedV4Route) {
                    builder.addRoute("0.0.0.0", 0)
                }

                val ex4 = options.inet4RouteExcludeAddress
                while (ex4 != null && ex4.hasNext()) {
                    val p = ex4.next() ?: continue
                    runCatching {
                        builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                    }
                }

                if (hasIpv6) {
                    var addedV6Route = false
                    val r6 = options.inet6RouteAddress
                    while (r6 != null && r6.hasNext()) {
                        val p = r6.next() ?: continue
                        runCatching {
                            builder.addRoute(p.address(), p.prefix())
                            addedV6Route = true
                        }
                    }
                    if (!addedV6Route) {
                        runCatching { builder.addRoute("::", 0) }
                    }
                    val ex6 = options.inet6RouteExcludeAddress
                    while (ex6 != null && ex6.hasNext()) {
                        val p = ex6.next() ?: continue
                        runCatching {
                            builder.excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                        }
                    }
                }
            } else {
                // Pre-Android 13 (common on Android 9 / 12 emulators): use pre-split RouteRange from libbox
                var addedRange4 = false
                val rr4 = options.inet4RouteRange
                while (rr4 != null && rr4.hasNext()) {
                    val p = rr4.next() ?: continue
                    runCatching {
                        builder.addRoute(p.address(), p.prefix())
                        addedRange4 = true
                    }
                }
                if (!addedRange4) {
                    builder.addRoute("0.0.0.0", 0)
                }

                if (hasIpv6) {
                    var addedRange6 = false
                    val rr6 = options.inet6RouteRange
                    while (rr6 != null && rr6.hasNext()) {
                        val p = rr6.next() ?: continue
                        runCatching {
                            builder.addRoute(p.address(), p.prefix())
                            addedRange6 = true
                        }
                    }
                    if (!addedRange6) {
                        runCatching { builder.addRoute("::", 0) }
                    }
                }
            }
        }

        // Per-App Proxy filtering
        val includePkgs = mutableListOf<String>()
        val incIter = options.includePackage
        while (incIter != null && incIter.hasNext()) {
            val pkg = incIter.next()
            if (!pkg.isNullOrBlank() && pkg != packageName) includePkgs += pkg
        }

        if (includePkgs.isNotEmpty()) {
            for (pkg in includePkgs) {
                runCatching { builder.addAllowedApplication(pkg) }
            }
        } else {
            val excluded = LinkedHashSet<String>()
            excluded += packageName
            val excIter = options.excludePackage
            while (excIter != null && excIter.hasNext()) {
                val pkg = excIter.next()
                if (!pkg.isNullOrBlank()) excluded += pkg
            }
            for (pkg in excluded) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            options.isHTTPProxyEnabled &&
            options.httpProxyServerPort in 1..65535 &&
            !options.httpProxyServer.isNullOrBlank()
        ) {
            runCatching {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(options.httpProxyServer, options.httpProxyServerPort)
                )
            }
        }

        return builder.establish()
    }

    override fun onRevoke() {
        CoreController.appendAppLog("WARN", "系统回收了 VPN 授权，正在安全关闭")
        stopVpnCleanly()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnCleanly()
        super.onDestroy()
    }

    private fun stopVpnCleanly() {
        CoreController.shutdownKernelInternal()
        runCatching { tunPfd?.close() }
        tunPfd = null
        PrismTileService.requestTileSync(this)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun promoteToForeground(title: String, content: String) {
        val notification = buildNotification(title, content)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, PrismBoxApp.NOTIFICATION_ID_CORE, notification, fgsType)
    }

    private fun updateNotification(title: String, content: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(PrismBoxApp.NOTIFICATION_ID_CORE, buildNotification(title, content))
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PrismVpnService::class.java).apply { action = CoreController.ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, PrismBoxApp.CHANNEL_ID_CORE)
            .setSmallIcon(R.drawable.ic_qs_shield)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "断开连接", stopIntent)
            .build()
    }
}
