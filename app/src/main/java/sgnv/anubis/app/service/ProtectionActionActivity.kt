package sgnv.anubis.app.service

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import sgnv.anubis.app.vpn.VpnClientType
import kotlinx.coroutines.withContext
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.shizuku.ShizukuStatus
import sgnv.anubis.app.shizuku.shizukuUnavailableMessageRes
import sgnv.anubis.app.vpn.VpnSnapshot

typealias FreezeConfirmation = suspend (List<String>) -> Boolean

fun Context.freezeConfirmation(): FreezeConfirmation = { packages ->
    val names = packages.joinToString("\n") { pkg ->
        runCatching { packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString() }
            .getOrDefault(pkg)
    }
    confirmAction("Не удалось заморозить приложения", "$names\n\nПри подключении VPN они останутся доступны.", "Продолжить")
}

private suspend fun Context.confirmAction(title: String, message: String, positive: String): Boolean =
    withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        val dialog = AlertDialog.Builder(this@confirmAction)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { _, _ -> answer.complete(true) }
            .setNegativeButton("Отмена") { _, _ -> answer.complete(false) }
            .setOnDismissListener { answer.complete(false) }
            .create()
        try {
            dialog.show()
            answer.await()
        } finally {
            dialog.dismiss()
        }
    }

/** User-initiated widget and notification actions. No exported broadcast trampoline. */
class ProtectionActionActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        lifecycleScope.launch {
            val app = application as AnubisApp
            val dialog = AlertDialog.Builder(this@ProtectionActionActivity)
                .setMessage("Проверяю VPN…")
                .setNegativeButton("Отмена") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .create()
            val progress = launch {
                app.orchestrator.progressText.filterNotNull().collect { text ->
                    dialog.setMessage(text)
                    if (!dialog.isShowing && !isFinishing) dialog.show()
                    StealthWidgetProvider.updateAllWidgets(
                        app, text, StealthWidgetProvider.workingColor(app)
                    )
                }
            }
            try {
                execute()
            } finally {
                progress.cancel()
                dialog.dismiss()
                StealthWidgetProvider.updateAllWidgets(this@ProtectionActionActivity)
                StealthTileService.refresh(this@ProtectionActionActivity)
                finish()
            }
        }
    }

    private suspend fun execute() {
        val app = application as AnubisApp
        val manager = app.vpnClientManager
        val network = manager.refreshVpnState() ?: return
        val action = intent.action
        val toggle = action == StealthWidgetProvider.ACTION_TOGGLE
        if (!toggle && (intent.data?.lastPathSegment != (network.handle ?: 0L).toString() ||
                app.orchestrator.paused.value)) return
        val status = app.shizukuManager.awaitInitialStatus()
        if (status != ShizukuStatus.READY) {
            app.alerts.accessChanged(status)
            if ((!toggle && action != ProtectionAlerts.STOP) || !network.active) {
                shizukuUnavailableMessageRes(status)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                return
            }
            if (!confirmAction("Shizuku недоступен",
                    "После отключения VPN открытые приложения могут продолжить работу без VPN.", "Отключить VPN")) return
        }
        when {
            action == ProtectionAlerts.RETRY -> app.orchestrator.reconcile()
            toggle && !network.active -> app.orchestrator.enable(AppSettings.loadSelectedVpnClient(this), freezeConfirmation())
            network.active && (toggle || action == ProtectionAlerts.STOP) -> {
                manager.detectActiveVpnClient()
                val pkg = manager.activeVpnPackage.value
                val client = AppSettings.loadSelectedVpnClient(this, pkg)
                if ((!toggle || status != ShizukuStatus.READY) && pkg == null && client.knownType != VpnClientType.KARING) {
                    Toast.makeText(this, "Отключите VPN в приложении клиента", Toast.LENGTH_LONG).show()
                    return
                }
                app.orchestrator.disable(client, pkg, network.handle)
            }
        }
        app.orchestrator.lastError.value?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
    }

    companion object {
        fun toggleIntent(context: Context) =
            Intent(context, ProtectionActionActivity::class.java).setAction(StealthWidgetProvider.ACTION_TOGGLE)

        fun actionIntent(context: Context, action: String, network: VpnSnapshot?): Intent {
            val intent = toggleIntent(context).setAction(action)
            // Distinct PendingIntents: an old notification must never inherit a newer network.
            if (network != null) intent.data = android.net.Uri.parse("anubis-action://vpn/${network.handle ?: 0L}")
            return intent
        }

        fun pending(context: Context, action: String, network: VpnSnapshot? = null): PendingIntent =
            PendingIntent.getActivity(context, 0, actionIntent(context, action, network), PendingIntent.FLAG_IMMUTABLE)
    }
}
