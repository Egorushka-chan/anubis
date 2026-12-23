package sgnv.anubis.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = AppSettings.prefs(context)
        if (prefs.getBoolean(AppSettings.KEY_BACKGROUND_MONITORING, false)) {
            VpnMonitorService.start(context)
        }
        if (!prefs.getBoolean(AppSettings.KEY_FREEZE_ON_BOOT, false)) return
        val app = context.applicationContext as AnubisApp
        val pending = goAsync()
        app.scope.launch {
            try {
                withTimeoutOrNull(8_000) {
                    app.shizukuManager.status.first { it == ShizukuStatus.READY }
                    app.orchestrator.reconcile(boot = true)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
