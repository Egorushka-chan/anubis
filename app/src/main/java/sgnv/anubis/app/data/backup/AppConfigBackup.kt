package sgnv.anubis.app.data.backup

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import sgnv.anubis.app.data.model.AppGroup
import java.io.IOException
import java.io.StringReader

/**
 * Snapshot of user-configurable state — group memberships and the small set of
 * settings persisted in plain SharedPreferences. Tunguska automation tokens live
 * in EncryptedSharedPreferences and are deliberately excluded so the export file
 * stays safe to share or store outside the device. Issue #131.
 */
data class AppConfigBackup(
    val version: Int,
    val exportedAt: String,
    val appVersion: String,
    val settings: BackupSettings,
    val groups: Map<AppGroup, List<String>>,
)

data class BackupSettings(
    val vpnClientPackage: String? = null,
    val backgroundMonitoring: Boolean? = null,
    val freezeOnBoot: Boolean? = null,
    val launcherSafeMode: Boolean? = null,
)

sealed class ParseResult {
    data class Success(val backup: AppConfigBackup, val warnings: List<String>) : ParseResult()
    data class Failure(val message: String) : ParseResult()
}

object AppConfigBackupSerializer {
    const val CURRENT_VERSION = 1

    private const val KEY_VERSION = "version"
    private const val KEY_EXPORTED_AT = "exportedAt"
    private const val KEY_APP_VERSION = "appVersion"
    private const val KEY_SETTINGS = "settings"
    private const val KEY_GROUPS = "groups"

    private const val SETTING_VPN_CLIENT_PACKAGE = "vpn_client_package"
    private const val SETTING_BACKGROUND_MONITORING = "background_monitoring"
    private const val SETTING_FREEZE_ON_BOOT = "freeze_on_boot"
    private const val SETTING_LAUNCHER_SAFE_MODE = "launcher_safe_mode"
    private val packageName = Regex("[a-zA-Z][a-zA-Z0-9_]*+(?:\\.[a-zA-Z][a-zA-Z0-9_]*+)*+")

    fun toJson(backup: AppConfigBackup): String {
        val root = JSONObject()
        root.put(KEY_VERSION, backup.version)
        root.put(KEY_EXPORTED_AT, backup.exportedAt)
        root.put(KEY_APP_VERSION, backup.appVersion)

        val settings = JSONObject()
        backup.settings.vpnClientPackage?.let { settings.put(SETTING_VPN_CLIENT_PACKAGE, it) }
        backup.settings.backgroundMonitoring?.let { settings.put(SETTING_BACKGROUND_MONITORING, it) }
        backup.settings.freezeOnBoot?.let { settings.put(SETTING_FREEZE_ON_BOOT, it) }
        backup.settings.launcherSafeMode?.let { settings.put(SETTING_LAUNCHER_SAFE_MODE, it) }
        root.put(KEY_SETTINGS, settings)

        val groups = JSONObject()
        for ((group, packages) in backup.groups) {
            val arr = JSONArray()
            packages.forEach { arr.put(it) }
            groups.put(group.name, arr)
        }
        root.put(KEY_GROUPS, groups)

        return root.toString(2)
    }

    fun parse(json: String, mode: ImportMode): ParseResult = try {
        JsonReader(StringReader(json)).use { reader ->
            val warnings = mutableListOf<String>()
            var version: Int? = null
            var exportedAt = ""
            var appVersion = ""
            var settings = BackupSettings()
            var groups: Map<AppGroup, List<String>>? = null
            reader.readFields { key ->
                when (key) {
                    KEY_VERSION -> {
                        require(reader.peek() == JsonToken.NUMBER) { "Нужна целочисленная версия файла" }
                        version = reader.nextString().toIntOrNull()
                    }
                    KEY_EXPORTED_AT, KEY_APP_VERSION -> {
                        require(reader.peek() == JsonToken.STRING) { "Поле $key должно быть строкой" }
                        if (key == KEY_EXPORTED_AT) exportedAt = reader.nextString()
                        else appVersion = reader.nextString()
                    }
                    KEY_SETTINGS -> settings = reader.readSettings()
                    KEY_GROUPS -> {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            groups = reader.readGroups(mode, warnings)
                        } else if (mode == ImportMode.MERGE) {
                            warnings += "Некорректное поле groups пропущено"
                            reader.skipValue()
                        } else {
                            throw IllegalArgumentException("Для замены групп нужен объект groups")
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Лишние данные после JSON" }
            val fileVersion = requireNotNull(version) { "Отсутствует или некорректно поле version" }
            require(fileVersion in 1..CURRENT_VERSION) { "Версия файла $fileVersion не поддерживается" }
            require(mode != ImportMode.REPLACE || groups != null) { "Для замены групп нужен объект groups" }
            ParseResult.Success(AppConfigBackup(fileVersion, exportedAt, appVersion, settings, groups.orEmpty()), warnings)
        }
    } catch (e: IllegalArgumentException) {
        ParseResult.Failure(e.message ?: "Неверный формат файла")
    } catch (e: IllegalStateException) {
        ParseResult.Failure("Неверный тип значения в JSON")
    } catch (e: IOException) {
        ParseResult.Failure("Не удалось прочитать JSON")
    }

    // JSONObject on Android silently keeps only the last value of a duplicate key.
    private inline fun JsonReader.readFields(read: (String) -> Unit) {
        beginObject()
        val keys = mutableSetOf<String>()
        while (hasNext()) {
            val key = nextName()
            require(keys.add(key)) { "Поле «$key» указано несколько раз" }
            read(key)
        }
        endObject()
    }

    private fun JsonReader.readSettings(): BackupSettings {
        var settings = BackupSettings()
        readFields { key ->
            settings = when (key) {
                SETTING_VPN_CLIENT_PACKAGE -> settings.copy(vpnClientPackage = readPackageName())
                SETTING_BACKGROUND_MONITORING -> settings.copy(backgroundMonitoring = nextBoolean())
                SETTING_FREEZE_ON_BOOT -> settings.copy(freezeOnBoot = nextBoolean())
                SETTING_LAUNCHER_SAFE_MODE -> settings.copy(launcherSafeMode = nextBoolean())
                else -> throw IllegalArgumentException("Неизвестная настройка «$key»")
            }
        }
        return settings
    }

    private fun JsonReader.readGroups(mode: ImportMode, warnings: MutableList<String>): Map<AppGroup, List<String>> {
        val groups = mutableMapOf<AppGroup, List<String>>()
        val seen = mutableSetOf<String>()
        readFields { key ->
            val group = AppGroup.entries.find { it.name == key }
            if (group == null) {
                require(mode == ImportMode.MERGE) { "Неизвестная группа «$key»" }
                warnings += "Неизвестная группа «$key» — пропущена"
                skipValue()
                return@readFields
            }
            require(peek() == JsonToken.BEGIN_ARRAY) { "В группе «$key» нужен массив пакетов" }
            beginArray()
            groups[group] = buildList {
                while (hasNext()) {
                    val pkg = readPackageName()
                    require(seen.add(pkg)) { "Пакет «$pkg» указан несколько раз" }
                    add(pkg)
                }
            }
            endArray()
        }
        return groups
    }

    private fun JsonReader.readPackageName(): String {
        require(peek() == JsonToken.STRING) { "Имя пакета должно быть строкой" }
        val pkg = nextString()
        require(packageName.matches(pkg)) { "Некорректное имя пакета" }
        return pkg
    }
}
