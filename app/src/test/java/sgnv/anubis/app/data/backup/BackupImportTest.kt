package sgnv.anubis.app.data.backup

import org.junit.Assert.*
import org.junit.Test

class BackupImportTest {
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
}
