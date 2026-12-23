package sgnv.anubis.app.data.backup

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sgnv.anubis.app.data.model.AppGroup.VPN_AUTO_UNFREEZE
import sgnv.anubis.app.data.model.AppGroup.VPN_ONLY

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackupImportTest {
    @Test fun oldBackupAndFiveGroupRoundTrip() {
        val old = AppConfigBackupSerializer.parse(
            """{"version":1,"groups":{"LOCAL":["a"],"VPN_ONLY":["b"],"LOCAL_AUTO_UNFREEZE":["c"],"LAUNCH_VPN":["d"]}}""",
            ImportMode.REPLACE
        ) as ParseResult.Success
        assertTrue(old.warnings.isEmpty())
        assertEquals(listOf("b"), old.backup.groups[VPN_ONLY])
        val updated = old.backup.copy(groups = old.backup.groups + (VPN_AUTO_UNFREEZE to listOf("e")))
        val parsed = AppConfigBackupSerializer.parse(
            AppConfigBackupSerializer.toJson(updated), ImportMode.REPLACE
        ) as ParseResult.Success
        assertEquals(updated, parsed.backup)
        assertTrue(parsed.warnings.isEmpty())
    }

    @Test fun duplicateFieldsCannotEraseEarlierValues() {
        for (json in listOf(
            """{"version":1,"groups":{"LOCAL":["a"]},"groups":{}}""",
            """{"version":1,"groups":{"LOCAL":["a"],"LOCAL":[]}}""",
            """{"version":1,"groups":{},"settings":{"freeze_on_boot":true,"freeze_on_boot":false}}""",
        )) assertTrue(json, AppConfigBackupSerializer.parse(json, ImportMode.REPLACE) is ParseResult.Failure)
    }

    @Test fun invalidGroupsBlockReplacementButAllowSettingsMerge() {
        for (value in listOf(null, "null", "[]", "false", "\"bad\"")) {
            val field = value?.let { ""","groups":$it""" }.orEmpty()
            val json = """{"version":1,"settings":{"freeze_on_boot":true}$field}"""
            val rejected = AppConfigBackupSerializer.parse(json, ImportMode.REPLACE)
            assertTrue(json, rejected is ParseResult.Failure)

            val merged = AppConfigBackupSerializer.parse(json, ImportMode.MERGE) as ParseResult.Success
            assertTrue(merged.backup.groups.isEmpty())
            assertEquals(true, merged.backup.settings.freezeOnBoot)
        }
    }

    @Test fun explicitlyEmptyGroupsCanStillReplaceAssignments() {
        val json = """{"version":1,"groups":{}}"""
        val result = AppConfigBackupSerializer.parse(json, ImportMode.REPLACE) as ParseResult.Success
        assertTrue(result.backup.groups.isEmpty())
    }

    @Test fun replacementRejectsMalformedGroupsEvenAfterValidEntries() {
        for (bad in listOf(
            """"UNKNOWN":["b"]""", """"VPN_ONLY":{}""", """"VPN_ONLY":null""",
            """"VPN_ONLY":["a"]""", """"VPN_ONLY":["b","b"]""",
        ) + listOf("null", "false", "1", "{}", "[]", "\"\"", "\" \"", "\"a b\"", "\".app\"", "\"a..b\"")
            .map { """"VPN_ONLY":["b",$it]""" }) {
            val json = """{"version":1,"groups":{"LOCAL":["a"],$bad}}"""
            assertTrue(json, AppConfigBackupSerializer.parse(json, ImportMode.REPLACE) is ParseResult.Failure)
        }
    }

    @Test fun invalidSettingsCannotBeCoercedOrSilentlyDiscarded() {
        for (settings in listOf(
            "null", "false", "[]", """{"launcher_safe_mode":1}""", """{"freeze_on_boot":"false"}""",
            """{"vpn_client_package":true}""", """{"vpn_client_package":" "}""",
            """{"background_monitoring":null}""", """{"unknown":true}""",
        )) {
            val json = """{"version":1,"groups":{},"settings":$settings}"""
            for (mode in ImportMode.entries) {
                assertTrue(json, AppConfigBackupSerializer.parse(json, mode) is ParseResult.Failure)
            }
        }
    }

    @Test fun invalidVersionAndTrailingDataBlockReplacement() {
        for (json in listOf(
            """{"version":"1","groups":{}}""", """{"version":1.5,"groups":{}}""",
            """{"version":2,"groups":{}}""", """{"version":1,"groups":{}}{}""",
        )) assertTrue(json, AppConfigBackupSerializer.parse(json, ImportMode.REPLACE) is ParseResult.Failure)
    }
}
