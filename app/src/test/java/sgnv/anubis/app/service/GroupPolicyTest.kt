package sgnv.anubis.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import sgnv.anubis.app.data.backup.AppConfigBackupSerializer
import sgnv.anubis.app.data.backup.ImportMode
import sgnv.anubis.app.data.backup.ParseResult
import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.model.AppGroup.*
import sgnv.anubis.app.vpn.SelectedVpnClient
import sgnv.anubis.app.vpn.VpnControlMode

class GroupPolicyTest {
    private fun apply(active: Boolean, initial: Set<AppGroup>, boot: Boolean = false) = runBlocking {
        val frozen = initial.toMutableSet()
        assertTrue(GroupPolicy.apply(active, boot, { true }) {
            if (it.freeze) frozen.add(it.group) else frozen.remove(it.group)
        })
        frozen.toSet()
    }

    @Test fun connectionPreservesOnDemandAndLaunchOnly() {
        assertEquals(setOf(LOCAL, LOCAL_AUTO_UNFREEZE, VPN_ONLY, LAUNCH_VPN),
            apply(true, AppGroup.entries.toSet()))
        assertEquals(setOf(LOCAL, LOCAL_AUTO_UNFREEZE), apply(true, emptySet()))
    }

    @Test fun disconnectFreezesBothVpnGroups() {
        assertEquals(setOf(VPN_ONLY, VPN_AUTO_UNFREEZE), apply(false, emptySet()))
        assertEquals(setOf(LOCAL, VPN_ONLY, VPN_AUTO_UNFREEZE, LAUNCH_VPN),
            apply(false, AppGroup.entries.toSet()))
    }

    @Test fun failedEnableRestoresNotificationsWithoutThawingOnDemandApps() {
        val afterPreparation = GroupPolicy.actions(true).filter { it.freeze }.map { it.group }.toSet()
        assertEquals(setOf(LOCAL, VPN_ONLY, VPN_AUTO_UNFREEZE), apply(false, afterPreparation))
    }

    @Test fun failedDisconnectKeepsLocalGroupsFrozen() {
        val initial = setOf(LOCAL, LOCAL_AUTO_UNFREEZE, VPN_ONLY)
        assertEquals(initial, apply(true, initial))
    }

    @Test fun networkLossStopsThawAndNewPassFreezesVpnApps() = runBlocking {
        var active = true
        val processed = mutableListOf<GroupAction>()
        assertFalse(GroupPolicy.apply(true, current = { active }) {
            processed.add(it)
            if (it.group == LOCAL_AUTO_UNFREEZE) active = false
        })
        assertTrue(processed.all { it.freeze })
        assertTrue(apply(false, emptySet()).containsAll(listOf(VPN_ONLY, VPN_AUTO_UNFREEZE)))
    }

    @Test fun unavailableOrChangingNetworkBlocksLaunch() {
        for (required in listOf(true, false)) {
            assertFalse(GroupPolicy.canLaunch(required, null, true))
            assertFalse(GroupPolicy.canLaunch(required, !required, true))
            assertFalse(GroupPolicy.canLaunch(required, required, false))
            assertTrue(GroupPolicy.canLaunch(required, required, true))
        }
    }

    @Test fun bootHonorsActualNetwork() {
        assertEquals(setOf(LOCAL, VPN_ONLY, VPN_AUTO_UNFREEZE), apply(false, emptySet(), true))
        assertEquals(setOf(LOCAL, LOCAL_AUTO_UNFREEZE, VPN_ONLY), apply(true, emptySet(), true))
    }

    @Test fun partialFailureRequiresExplicitConsent() = runBlocking {
        val failures = listOf("test.b", "test.a")
        assertFalse(GroupPolicy.allowConnection(failures, false) { false })
        assertTrue(GroupPolicy.allowConnection(failures, false) {
            assertEquals(listOf("test.a", "test.b"), it)
            true
        })
        assertTrue(GroupPolicy.allowConnection(failures, true) { error("already connected") })
        assertTrue(GroupPolicy.allowConnection(emptyList(), false) { error("nothing failed") })
    }

    @Test fun interruptionStopsBatchAndRecoveryUsesLatestNetwork() = runBlocking {
        val seen = mutableListOf<GroupAction>()
        var ready = true
        assertFalse(GroupPolicy.apply(active = true, current = { ready }) {
            seen.add(it)
            ready = false
        })
        assertEquals(listOf(GroupAction(LOCAL, true)), seen)
        assertFalse(GroupPolicy.apply(active = false, current = { false }) { error("paused") })
        assertTrue(GroupPolicy.apply(active = false, current = { true }) { seen.add(it) })
        assertEquals(GroupPolicy.actions(false), seen.drop(1))
    }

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

    @Test fun karingUsesSeparateCommandsAndUnknownClientRemainsManual() {
        assertEquals(VpnControlMode.SEPARATE, SelectedVpnClient.fromPackage("com.nebula.karing").controlMode)
        assertEquals(VpnControlMode.MANUAL, SelectedVpnClient.fromPackage("test.manual").controlMode)
    }
}
