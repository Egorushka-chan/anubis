package sgnv.anubis.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import sgnv.anubis.app.AnubisApp
import sgnv.anubis.app.R
import sgnv.anubis.app.shizuku.ShizukuStatus
import sgnv.anubis.app.shizuku.shizukuUnavailableMessageRes
import sgnv.anubis.app.ui.MainActivity
import sgnv.anubis.app.util.AppLogger
import sgnv.anubis.app.vpn.VpnSnapshot

class ProtectionAlerts(private val app: AnubisApp) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    init {
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, "Ошибки защиты", NotificationManager.IMPORTANCE_HIGH
        ))
    }

    fun enabled() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun notification(title: String, text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), flags))

    private fun post(id: Int, alert: NotificationCompat.Builder) {
        if (!enabled()) return
        try {
            manager.notify(id, alert.build())
        } catch (e: SecurityException) {
            AppLogger.e("ProtectionAlerts", "Notifications disabled", e)
        }
    }

    fun accessChanged(status: ShizukuStatus) {
        val message = shizukuUnavailableMessageRes(status)
        if (message == null) {
            manager.cancel(ACCESS)
            return
        }
        val open = if (status == ShizukuStatus.NOT_RUNNING) {
            app.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        } else null
        val action = PendingIntent.getActivity(app, 1, open ?: Intent(app, MainActivity::class.java), flags)
        val alert = notification(
            if (status == ShizukuStatus.NOT_RUNNING) "Shizuku отключён" else app.getString(message),
            "Anubis не может замораживать и размораживать приложения. Проверьте доступ к Shizuku."
        ).setOngoing(true).addAction(0, if (open != null) "Открыть Shizuku" else "Открыть Anubis", action)
        if (open != null) {
            val reconnect = PendingIntent.getActivity(app, 2, Intent(app, MainActivity::class.java), flags)
            alert.addAction(0, "Проверить связь", reconnect)
        }
        post(ACCESS, alert)
    }

    fun promptReturn() = post(RETURN, notification(
        "VPN подключён", "Вернитесь в Anubis, чтобы открыть приложение."
    ).setAutoCancel(true))

    fun clearReturn() = manager.cancel(RETURN)

    fun clearFailures() = manager.cancel(FAILURES)

    fun report(network: VpnSnapshot, failures: List<String>) {
        if (failures.isEmpty() || app.orchestrator.paused.value ||
            network != app.vpnClientManager.snapshot.value) {
            clearFailures()
            return
        }
        val alert = notification("Не все правила применены", failures.joinToString(", ", limit = 6))
        if (network.active) {
            alert.addAction(0, "Отключить VPN", ProtectionActionActivity.pending(app, STOP, network))
        }
        alert.addAction(0, "Повторить заморозку", ProtectionActionActivity.pending(app, RETRY, network))
        post(FAILURES, alert)
    }

    companion object {
        const val STOP = "sgnv.anubis.app.STOP_CURRENT_VPN"
        const val RETRY = "sgnv.anubis.app.RETRY_FREEZE"
        const val CHANNEL = "protection_failures"
        private const val ACCESS = 11
        private const val FAILURES = 12
        private const val RETURN = 13
    }
}
