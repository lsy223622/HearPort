package com.hearport.android

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun ConnectionDetailsDialog(status: PlaybackStatus, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.connection_details)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                status.computer?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                val path = status.path
                if (path != null) Text(if (path == Path.Usb) stringResource(R.string.usb)
                    else status.address ?: stringResource(R.string.network))
                if (status.phase == PlaybackPhase.Playing || status.phase == PlaybackPhase.Interrupted) {
                    Text(stringResource(R.string.identity_verified))
                }
                status.profile?.let { profile ->
                    Detail(R.string.transport, stringResource(if (profile.mode == TransportMode.Reliable)
                        R.string.reliable else R.string.datagram))
                    Detail(R.string.audio_format, stringResource(when (profile.encoding) {
                        AudioEncoding.Pcm -> R.string.pcm
                        AudioEncoding.Opus192 -> R.string.opus_192
                        AudioEncoding.Opus256 -> R.string.opus_256
                    }))
                    Text(stringResource(R.string.details_budget, profile.targetMs, profile.maximumMs))
                }
                status.link?.let { timing ->
                    Detail(R.string.link_stability, stringResource(when (timing.stability) {
                        LinkStability.Unknown -> R.string.link_unknown
                        LinkStability.Poor -> R.string.link_poor
                        LinkStability.Variable -> R.string.link_variable
                        LinkStability.Stable -> R.string.link_stable
                    }))
                    Detail(R.string.round_trip, timing.latestMs?.let { stringResource(R.string.ms_value, it) } ?: "—")
                    Detail(R.string.delay_variation, timing.spreadMs?.let { stringResource(R.string.ms_value, it) } ?: "—")
                    Detail(R.string.probe_samples, timing.samples.toString())
                }
                if (status.active) {
                    Text(stringResource(R.string.played_packets, status.metrics.received, status.metrics.rendered,
                        status.metrics.underruns))
                } else if (status.computer == null) {
                    Text(stringResource(R.string.no_connection))
                }
                status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun Detail(label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun AutomationDialog(dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.automation)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.automation_help))
                SelectionContainer {
                    Text("hearport://connect\nhearport://connect?route=network\nhearport://connect?route=usb\n" +
                        "hearport://disconnect\nhearport://status\nhearport://mark")
                }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun AboutDialog(dismiss: () -> Unit) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val info = remember { context.packageManager.getPackageInfo(context.packageName, 0) }
    @Suppress("DEPRECATION")
    val version = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.about)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.app_version, info.versionName ?: "—", version))
                Text("lsy223622")
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/lsy223622/HearPort"))) }
                }) { Text(stringResource(R.string.github_repository)) }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } })
}
