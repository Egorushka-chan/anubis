package sgnv.anubis.app.data.backup

import android.content.SharedPreferences
import org.json.JSONObject
import sgnv.anubis.app.data.db.ManagedAppDao
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.settings.AppSettings
import sgnv.anubis.app.util.AppLogger

/**
 * Write preferences last, inside the Room transaction. A failed commit can still
 * change the in-memory preferences, so retain the old values even on failure.
 * If the process dies between commits, one changed assignment distinguishes
 * the two possible Room snapshots (all rows committed or all rolled back).
 */
internal class ImportSettings(private val prefs: SharedPreferences) {
    private var previous: Map<String, Any?> = emptyMap()
    private var pending = false

    fun apply(settings: BackupSettings, changed: String?, oldGroup: AppGroup?): Int {
        val values = buildMap<String, Any> {
            settings.vpnClientPackage?.let { put(AppSettings.KEY_VPN_CLIENT_PACKAGE, it) }
            settings.backgroundMonitoring?.let { put(AppSettings.KEY_BACKGROUND_MONITORING, it) }
            settings.freezeOnBoot?.let { put(AppSettings.KEY_FREEZE_ON_BOOT, it) }
            settings.launcherSafeMode?.let { put(AppSettings.KEY_LAUNCHER_SAFE_MODE, it) }
        }
        if (values.isEmpty()) return 0
        val snapshot = prefs.all
        previous = values.keys.associateWith { snapshot[it] }
        val editor = prefs.edit().write(values)
        if (changed != null) {
            val undo = JSONObject()
            previous.forEach { (key, value) -> undo.put(key, value ?: JSONObject.NULL) }
            val marker = JSONObject()
                .put("package", changed)
                .put("group", oldGroup?.name.orEmpty())
                .put("undo", undo)
            editor.putString(PENDING, marker.toString())
            pending = true
        }
        check(editor.commit()) { "Не удалось сохранить настройки" }
        return values.size
    }

    fun rollback() {
        if (previous.isEmpty()) return
        check(prefs.edit().write(previous).remove(PENDING).commit()) {
            "Не удалось восстановить настройки после сбоя импорта"
        }
    }

    fun finish() {
        if (pending) prefs.edit().clearMarker()
    }

    companion object {
        const val PENDING = "pending_import_undo"

        suspend fun recover(prefs: SharedPreferences, dao: ManagedAppDao) {
            val marker = JSONObject(prefs.getString(PENDING, null) ?: return)
            val current = dao.get(marker.getString("package"))?.group?.name.orEmpty()
            val editor = prefs.edit()
            if (current == marker.getString("group")) {
                val undo = marker.getJSONObject("undo")
                editor.write(undo.keys().asSequence().associateWith { key ->
                    if (undo.isNull(key)) null else undo.get(key)
                })
            }
            editor.clearMarker()
        }

        private fun SharedPreferences.Editor.clearMarker() {
            // Both stores have already committed. Never roll them back for a cleanup error.
            if (!remove(PENDING).commit()) {
                AppLogger.e("ImportSettings", "Could not clear the interrupted import marker")
            }
        }

        private fun SharedPreferences.Editor.write(values: Map<String, Any?>) = apply {
            for ((key, value) in values) {
                when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    else -> error("Неверный тип настройки $key")
                }
            }
        }
    }
}
