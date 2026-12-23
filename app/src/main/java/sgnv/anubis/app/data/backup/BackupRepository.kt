package sgnv.anubis.app.data.backup

import android.content.SharedPreferences
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import sgnv.anubis.app.data.db.AppDatabase
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.ManagedApp
import sgnv.anubis.app.policy.FreezeSafetyPolicy
import sgnv.anubis.app.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class ImportMode { REPLACE, MERGE }

data class ImportResult(
    val groupAdditions: Map<AppGroup, Int>,
    val settingsApplied: Int,
    val warnings: List<String>,
) {
    val totalAppsAdded: Int get() = groupAdditions.values.sum()
}

class BackupRepository(
    private val prefs: SharedPreferences,
    private val database: AppDatabase,
) {
    private val dao = database.managedAppDao()

    suspend fun export(appVersion: String): String {
        val apps = dao.getAll().groupBy { it.group }
        val groups = AppGroup.entries.associateWith { group ->
            apps[group].orEmpty().map { it.packageName }
        }

        val settings = BackupSettings(
            vpnClientPackage = prefs.getString(AppSettings.KEY_VPN_CLIENT_PACKAGE, null)
                ?.takeIf { it.isNotBlank() },
            backgroundMonitoring = prefs.optBooleanOrNull(AppSettings.KEY_BACKGROUND_MONITORING),
            freezeOnBoot = prefs.optBooleanOrNull(AppSettings.KEY_FREEZE_ON_BOOT),
            launcherSafeMode = prefs.optBooleanOrNull(AppSettings.KEY_LAUNCHER_SAFE_MODE),
        )

        val backup = AppConfigBackup(
            version = AppConfigBackupSerializer.CURRENT_VERSION,
            exportedAt = isoTimestamp(),
            appVersion = appVersion,
            settings = settings,
            groups = groups,
        )
        return AppConfigBackupSerializer.toJson(backup)
    }

    suspend fun import(json: String, mode: ImportMode): Result<ImportResult> = withContext(Dispatchers.IO) {
        try {
            when (val parsed = AppConfigBackupSerializer.parse(json, mode)) {
                is ParseResult.Failure -> Result.failure(IllegalArgumentException(parsed.message))
                is ParseResult.Success -> Result.success(importBackup(parsed, mode))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun importBackup(parsed: ParseResult.Success, mode: ImportMode): ImportResult {
        val warnings = parsed.warnings.toMutableList()
        val apps = parsed.backup.groups.flatMap { (group, packages) ->
            packages.mapNotNull { pkg ->
                if (FreezeSafetyPolicy.canAssign(pkg)) ManagedApp(pkg, group)
                else {
                    warnings += "Пропущен защищённый пакет $pkg ($group)"
                    null
                }
            }
        }
        if (mode == ImportMode.REPLACE && apps.isEmpty() && warnings.isNotEmpty()) {
            throw IllegalArgumentException("Нет доступных назначений. Группы сохранены.\n" + warnings.joinToString("\n"))
        }

        val settings = ImportSettings(prefs)
        val caller = currentCoroutineContext()
        // Do not mistake cancellation while returning from a committed transaction for a rollback.
        return withContext(NonCancellable) {
            val result = try {
                database.withTransaction {
                    val before = dao.getAll().associate { it.packageName to it.group }
                    if (mode == ImportMode.REPLACE) dao.deleteAll()
                    val inserted = dao.insertNew(apps)
                    val added = apps.filterIndexed { index, _ -> inserted[index] != -1L }
                    check(mode != ImportMode.REPLACE || added.size == apps.size) { "Не удалось записать все группы" }

                    val after = added.associate { it.packageName to it.group }
                    val changed = after.keys.firstOrNull { before[it] != after[it] }
                        ?: before.keys.firstOrNull { mode == ImportMode.REPLACE && it !in after }
                    val count = settings.apply(parsed.backup.settings, changed, before[changed])
                    caller.ensureActive()
                    ImportResult(added.groupingBy { it.group }.eachCount(), count, warnings)
                }
            } catch (e: Throwable) {
                settings.rollback()
                throw e
            }
            settings.finish()
            result
        }
    }

    private fun SharedPreferences.optBooleanOrNull(key: String): Boolean? =
        if (contains(key)) getBoolean(key, false) else null

    private fun isoTimestamp(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    companion object {
        const val SUGGESTED_FILENAME_PREFIX = "anubis-config"
        const val MIME_TYPE = "application/json"
    }
}
