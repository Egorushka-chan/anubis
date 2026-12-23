package sgnv.anubis.app.service

import sgnv.anubis.app.AnubisApp
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import sgnv.anubis.app.R
import sgnv.anubis.app.shizuku.ShizukuStatus

class StealthWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetManager.updateAppWidget(appWidgetIds, statusViews(context))
    }

    companion object {
        const val ACTION_TOGGLE = "sgnv.anubis.app.WIDGET_TOGGLE"

        fun activeColor(context: Context): Int = context.getColor(R.color.widget_icon_active)
        fun inactiveColor(context: Context): Int = context.getColor(R.color.widget_icon_inactive)
        fun workingColor(context: Context): Int = context.getColor(R.color.widget_icon_working)

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, StealthWidgetProvider::class.java))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, statusViews(context))
        }

        private fun statusViews(context: Context): RemoteViews {
            val app = context.applicationContext as AnubisApp
            val active = app.vpnClientManager.refreshVpnState()?.active
            val warning = when {
                app.shizukuManager.status.value != ShizukuStatus.READY -> "Shizuku недоступен"
                app.orchestrator.paused.value -> "Защита на паузе"
                app.orchestrator.problems.value.isNotEmpty() -> "Ошибка заморозки"
                active == null -> "Проверяю VPN"
                else -> null
            }
            return when {
                warning != null -> buildViews(context, warning, workingColor(context))
                active == true -> buildViews(context, context.getString(R.string.stealth_status_on), activeColor(context))
                else -> buildViews(context, context.getString(R.string.stealth_status_off), inactiveColor(context))
            }
        }

        fun updateAllWidgets(context: Context, text: String, iconColor: Int) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, StealthWidgetProvider::class.java))
            val views = buildViews(context, text, iconColor)
            for (id in ids) manager.updateAppWidget(id, views)
        }

        fun buildViews(context: Context, text: String, iconColor: Int): RemoteViews {
            val pi = ProtectionActionActivity.pending(context, ACTION_TOGGLE)
            return RemoteViews(context.packageName, R.layout.widget_stealth).apply {
                setTextViewText(R.id.widget_status, text)
                setInt(R.id.widget_icon, "setColorFilter", iconColor)
                setOnClickPendingIntent(R.id.widget_root, pi)
            }
        }
    }
}
