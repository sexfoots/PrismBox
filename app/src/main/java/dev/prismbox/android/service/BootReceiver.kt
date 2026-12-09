package dev.prismbox.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import dev.prismbox.android.PrismBoxApp
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.model.ServiceMode

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val store = runCatching { PrismBoxApp.instance.repository.store.value }.getOrNull() ?: return
        if (!store.settings.autoStartOnBoot || store.nodes.isEmpty()) return

        if (store.settings.serviceMode == ServiceMode.PROXY_ONLY || VpnService.prepare(context) == null) {
            CoreController.startCoreService(context)
        }
    }
}
