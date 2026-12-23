package sgnv.anubis.app.service

import sgnv.anubis.app.data.model.AppGroup
import sgnv.anubis.app.data.repository.AppRepository

internal data class RemovalPrompt(
    val packageName: String,
    val group: AppGroup,
    val vpnActive: Boolean?,
    val failed: Boolean = false,
)

internal enum class RemovalChoice { UNFREEZE, KEEP_DISABLED }

/** Called under groupOpMutex, released while the user decides. */
internal class GroupRemoval(
    private val repository: AppRepository,
    private val enabled: (String) -> Boolean?,
    private val vpnActive: () -> Boolean?,
    private val unfreeze: suspend (String) -> Boolean,
) {
    suspend fun request(pkg: String, expectedGroup: AppGroup? = null): RemovalPrompt? {
        val group = repository.getAppGroup(pkg) ?: return null
        if (expectedGroup != null && expectedGroup != group) return null
        // Room stores membership only. An already disabled package may have been
        // disabled outside Anubis, even if it belongs to an auto-unfreeze group.
        if (enabled(pkg) == false) return RemovalPrompt(pkg, group, vpnActive())
        repository.removeApp(pkg)
        return null
    }

    suspend fun confirm(prompt: RemovalPrompt, choice: RemovalChoice): RemovalPrompt? {
        val pkg = prompt.packageName
        if (repository.getAppGroup(pkg) != prompt.group) return null
        if (choice == RemovalChoice.UNFREEZE) {
            val alreadyEnabled = enabled(pkg) ?: return prompt.copy(failed = true)
            if (!alreadyEnabled) {
                val active = vpnActive()
                if (active != prompt.vpnActive) return prompt.copy(vpnActive = active, failed = false)
                if (!unfreeze(pkg) || enabled(pkg) != true) return prompt.copy(failed = true)
            }
        }
        repository.removeApp(pkg)
        return null
    }
}
