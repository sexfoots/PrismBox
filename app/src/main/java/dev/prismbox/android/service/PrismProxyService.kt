package dev.prismbox.android.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.prismbox.android.MainActivity
import dev.prismbox.android.PrismBoxApp
import dev.prismbox.android.R
import dev.prismbox.android.core.BoxPlatformInterface
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.util.FormatUtils

class PrismProxyService : Service() {

    private var lastNotifyMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CoreController.ACTION_STOP) {
            stopProxyCleanly()
            return START_NOT_STICKY
        }

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            PrismBoxApp.NOTIFICATION_ID_CORE,
            buildNotification("PrismBox 纯代理端口模式", "正在监听 Mixed 代理端口…"),
            fgsType
        )

        val platform = BoxPlatformInterface(
            context = this,
            isVpnMode = false,
            protectSocket = { true },
            openTunDevice = { throw UnsupportedOperationException("Proxy-Only 模式不创建虚拟网卡") }
        )

        CoreController.launchKernelInService(
            context = this,
            serviceMode = ServiceMode.PROXY_ONLY,
            platformInterface = platform,
            onStatusNotificationUpdate = { up, down, nodeName ->
                val now = System.currentTimeMillis()
                if (now - lastNotifyMs >= 1500L) {
                    lastNotifyMs = now
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        PrismBoxApp.NOTIFICATION_ID_CORE,
                        buildNotification(
                            "[纯代理] $nodeName",
                            "↑ ${FormatUtils.formatSpeed(up)}  ·  ↓ ${FormatUtils.formatSpeed(down)}"
                        )
                    )
                }
            },
            onFatalStop = {
                stopProxyCleanly()
            }
        )

        return START_STICKY
    }

    override fun onDestroy() {
        stopProxyCleanly()
        super.onDestroy()
    }

    private fun stopProxyCleanly() {
        CoreController.shutdownKernelInternal()
        PrismTileService.requestTileSync(this)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, PrismProxyService::class.java).apply { action = CoreController.ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, PrismBoxApp.CHANNEL_ID_CORE)
            .setSmallIcon(R.drawable.ic_qs_shield)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止监听", stopIntent)
            .build()
    }
}
