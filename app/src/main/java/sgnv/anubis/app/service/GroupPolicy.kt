package sgnv.anubis.app.service

import sgnv.anubis.app.data.model.AppGroup

/** A missing action means preserve the current state, including manual freezes. */
internal data class GroupAction(val group: AppGroup, val freeze: Boolean)

internal object GroupPolicy {
    fun actions(active: Boolean, boot: Boolean = false): List<GroupAction> = buildList {
        // Restrict incompatible apps first. Never auto-enable a launch-only group.
        if (active || boot) add(GroupAction(AppGroup.LOCAL, true))
        if (active) add(GroupAction(AppGroup.LOCAL_AUTO_UNFREEZE, true))
        if (!active || boot) add(GroupAction(AppGroup.VPN_ONLY, true))
        if (!active) add(GroupAction(AppGroup.VPN_AUTO_UNFREEZE, true))
        add(GroupAction(if (active) AppGroup.VPN_AUTO_UNFREEZE else AppGroup.LOCAL_AUTO_UNFREEZE, false))
    }

    suspend fun apply(
        active: Boolean,
        boot: Boolean = false,
        current: () -> Boolean,
        execute: suspend (GroupAction) -> Unit,
    ): Boolean {
        for (action in actions(active, boot)) {
            if (!current()) return false
            execute(action)
        }
        return current()
    }

    fun canLaunch(needsVpn: Boolean, actual: Boolean?, ready: Boolean) =
        ready && actual == needsVpn

    suspend fun allowConnection(
        failed: Collection<String>,
        vpnActive: Boolean,
        confirm: FreezeConfirmation,
    ): Boolean = vpnActive || failed.isEmpty() || confirm(failed.sorted())
}
