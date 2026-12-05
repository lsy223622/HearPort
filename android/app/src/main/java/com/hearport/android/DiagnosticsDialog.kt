package com.hearport.android

import android.content.ClipData
import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DiagnosticsFileProvider : FileProvider()

@Composable
internal fun DiagnosticsDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    val diagnostics = remember(context) { HearPortDiagnostics.get(context) }
    val scope = rememberCoroutineScope()
    var summary by remember { mutableStateOf<DiagnosticsSummary?>(null) }
    var busy by remember { mutableStateOf(false) }
    var clearConfirmation by rememberSaveable { mutableStateOf(false) }
    var status by rememberSaveable { mutableStateOf<Int?>(null) }

    suspend fun refresh() {
        try {
            summary = diagnostics.summary()
        } catch (_: IOException) {
            if (status == null) status = R.string.diagnostics_read_failed
        }
    }

    fun runAction(error: Int, action: suspend () -> Int?) {
        busy = true
        status = null
        scope.launch {
            try {
                status = action()
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = error
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(diagnostics) {
        while (true) {
            if (!busy) refresh()
            delay(1_000)
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) runAction(R.string.diagnostics_export_failed) {
            diagnostics.record(DiagnosticEvent.ExportRequested)
            val exported = diagnostics.export()
            withContext(Dispatchers.IO) {
                try {
                    val stream = context.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Unable to open the chosen document")
                    stream.use { output -> exported.inputStream().use { it.copyTo(output) } }
                } finally {
                    exported.delete()
                }
            }
            R.string.diagnostics_saved
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.diagnostics)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                summary?.let { current ->
                    DiagnosticSummaryRow(
                        stringResource(R.string.diagnostics_level),
                        stringResource(if (current.detailed) R.string.diagnostics_debug else R.string.diagnostics_info),
                    )
                    DiagnosticSummaryRow(
                        stringResource(R.string.diagnostics_entries),
                        stringResource(R.string.diagnostics_entry_count, current.entries),
                    )
                    DiagnosticSummaryRow(
                        stringResource(R.string.diagnostics_size),
                        Formatter.formatFileSize(context, current.bytes),
                    )
                    Row(
                        Modifier.fillMaxWidth()
                            .toggleable(current.detailed, enabled = !busy, role = Role.Switch) { enabled ->
                                runAction(R.string.diagnostics_setting_failed) {
                                    diagnostics.setDetailed(enabled)
                                    null
                                }
                            }
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.diagnostics_detailed), Modifier.weight(1f))
                        Switch(checked = current.detailed, onCheckedChange = null, enabled = !busy)
                    }
                    HorizontalDivider()
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(
                    enabled = !busy,
                    onClick = {
                        try {
                            save.launch(HearPortDiagnostics.EXPORT_FILE_NAME)
                        } catch (_: Exception) {
                            status = R.string.diagnostics_export_failed
                        }
                    },
                ) { Text(stringResource(R.string.diagnostics_export)) }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        runAction(R.string.diagnostics_export_failed) {
                            diagnostics.record(DiagnosticEvent.ExportRequested)
                            val exported = diagnostics.export()
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", exported)
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri(context.getString(R.string.diagnostics), uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(share, null))
                            null
                        }
                    },
                ) { Text(stringResource(R.string.diagnostics_share)) }
                TextButton(enabled = !busy, onClick = { clearConfirmation = true }) {
                    Text(stringResource(R.string.diagnostics_clear), color = MaterialTheme.colorScheme.error)
                }
                status?.let {
                    Text(
                        stringResource(it),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.diagnostics_close)) } },
    )

    if (clearConfirmation) {
        AlertDialog(
            onDismissRequest = { clearConfirmation = false },
            title = { Text(stringResource(R.string.diagnostics_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    clearConfirmation = false
                    runAction(R.string.diagnostics_clear_failed) {
                        diagnostics.clear()
                        R.string.diagnostics_cleared
                    }
                }) { Text(stringResource(R.string.diagnostics_clear_action), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirmation = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun DiagnosticSummaryRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
