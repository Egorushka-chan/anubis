package sgnv.anubis.app.policy

import sgnv.anubis.app.data.NeverRestrictApps
import sgnv.anubis.app.vpn.VpnClientType

/**
 * Single source of truth for "do not freeze blindly" rules.
 */
object FreezeSafetyPolicy {

    enum class Decision { ALLOW, CONFIRM_VPN, BLOCK }

    private val vpnClientPackages: Set<String> = VpnClientType.entries
        .mapTo(mutableSetOf()) { it.packageName }

    fun decision(packageName: String): Decision = when {
        NeverRestrictApps.isNeverRestrict(packageName) -> Decision.BLOCK
        packageName in vpnClientPackages -> Decision.CONFIRM_VPN
        else -> Decision.ALLOW
    }

    fun canAssign(packageName: String, vpnConfirmed: Boolean = false): Boolean =
        when (decision(packageName)) {
            Decision.ALLOW -> true
            Decision.CONFIRM_VPN -> vpnConfirmed
            Decision.BLOCK -> false
        }
}
