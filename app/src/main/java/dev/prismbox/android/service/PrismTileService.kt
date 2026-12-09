package dev.prismbox.android.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.prismbox.android.MainActivity
import dev.prismbox.android.PrismBoxApp
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.core.CoreRunState
import dev.prismbox.android.model.ServiceMode

class PrismTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi()
    }

    override fun onClick() {
        super.onClick()
        val state = CoreController.telemetry.value.runState
        if (state == CoreRunState.RUNNING || state == CoreRunState.STARTING) {
            CoreController.stopCoreService(this)
            qsTile?.apply {
                this.state = Tile.STATE_INACTIVE
                updateTile()
            }
            return
        }

        val settings = PrismBoxApp.instance.repository.store.value.settings
        if (settings.serviceMode == ServiceMode.VPN_TUN && VpnService.prepare(this) != null) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivityAndCollapseCompat(intent)
            return
        }

        CoreController.startCoreService(this)
        qsTile?.apply {
            this.state = Tile.STATE_ACTIVE
            updateTile()
        }
    }

    private fun syncTileUi() {
        val tile = qsTile ?: return
        val telemetry = CoreController.telemetry.value
        val running = telemetry.runState == CoreRunState.RUNNING || telemetry.runState == CoreRunState.STARTING
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) telemetry.activeNodeName.ifBlank { "已连接" } else "未连接"
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun startActivityAndCollapseCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = android.app.PendingIntent.getActivity(
                this,
                10,
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestTileSync(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    requestListeningState(
                        context.applicationContext,
                        ComponentName(context.applicationContext, PrismTileService::class.java)
                    )
                }
            }
        }
    }
}
