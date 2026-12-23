package sgnv.anubis.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import sgnv.anubis.app.R
import sgnv.anubis.app.service.RemovalChoice
import sgnv.anubis.app.ui.MainViewModel

@Composable
internal fun GroupRemovalDialog(viewModel: MainViewModel) {
    val pending by viewModel.pendingRemoval.collectAsState()
    val prompt = pending ?: return
    val apps by viewModel.installedApps.collectAsState()
    val label = apps.find { it.packageName == prompt.packageName }?.label ?: prompt.packageName
    val warning = when (prompt.vpnActive) {
        true -> R.string.group_removal_vpn_on
        false -> R.string.group_removal_vpn_off
        null -> R.string.group_removal_vpn_unknown
    }
    AlertDialog(
        onDismissRequest = viewModel::dismissRemoval,
        title = { Text(stringResource(R.string.group_removal_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (prompt.failed) {
                    Text(stringResource(R.string.group_removal_failed), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.group_removal_message, label))
                Text(stringResource(warning), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { viewModel.confirmRemoval(prompt, RemovalChoice.UNFREEZE) }) {
                    Text(stringResource(R.string.group_removal_unfreeze))
                }
                TextButton(onClick = { viewModel.confirmRemoval(prompt, RemovalChoice.KEEP_DISABLED) }) {
                    Text(stringResource(R.string.group_removal_keep))
                }
                TextButton(onClick = viewModel::dismissRemoval) { Text(stringResource(R.string.common_cancel)) }
            }
        }
    )
}
