package com.hearport.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal data class CalibrationRequest(val goal: Int, val seconds: Int, val maximum: Int) {
    val valid get() = goal in 1..3 && seconds in setOf(15, 30, 60, 120) && maximum in 20..2000
}

@Composable
internal fun CalibrationDialog(maxDelay: Int, dismiss: () -> Unit, start: (CalibrationRequest) -> Unit) {
    var goal by rememberSaveable { mutableIntStateOf(2) }
    var seconds by rememberSaveable { mutableIntStateOf(30) }
    var maximum by rememberSaveable { mutableStateOf(maxDelay.toString()) }
    val request = CalibrationRequest(goal, seconds, maximum.toIntOrNull() ?: 0)
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.network_calibration)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val goals = listOf(R.string.calibration_low_latency, R.string.calibration_balanced, R.string.calibration_stable)
                goals.forEachIndexed { index, label ->
                    FilterChip(goal == index + 1, { goal = index + 1 }, { Text(stringResource(label)) })
                }
                Text(stringResource(R.string.calibration_duration), style = MaterialTheme.typography.labelLarge)
                listOf(15, 30, 60, 120).forEach { value ->
                    FilterChip(seconds == value, { seconds = value }, { Text(value.toString()) })
                }
                OutlinedTextField(maximum, { maximum = it.filter(Char::isDigit).take(4) }, singleLine = true,
                    label = { Text(stringResource(R.string.calibration_maximum)) }, isError = !request.valid)
            }
        }, confirmButton = { Button(onClick = { start(request) }, enabled = request.valid) {
            Text(stringResource(R.string.calibration_start))
        } }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun CalibrationResultsDialog(result: CalibrationResult, dismiss: () -> Unit, apply: (AdaptiveParameters) -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.calibration_result)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (result.recommendations.isEmpty()) Text(stringResource(R.string.calibration_no_result))
                result.recommendations.forEach { recommendation ->
                    val parameters = recommendation.parameters
                    val goal = when (recommendation.profile) {
                        1 -> R.string.calibration_low_latency
                        3 -> R.string.calibration_stable
                        else -> R.string.calibration_balanced
                    }
                    Text(stringResource(goal), style = MaterialTheme.typography.titleSmall)
                    if (parameters == null) Text(stringResource(R.string.calibration_no_result)) else {
                        Text(stringResource(if (parameters.reliable) R.string.reliable else R.string.datagram))
                        Text(stringResource(R.string.details_budget, parameters.budget.target, parameters.budget.maximum))
                        recommendation.measurement?.let { measurement ->
                            Text(stringResource(R.string.calibration_gaps, measurement.gapRatio * 100,
                                measurement.longestGapMilliseconds))
                        }
                        if (recommendation.canApply) {
                            TextButton(onClick = { apply(parameters) }) { Text(stringResource(R.string.calibration_apply)) }
                        } else {
                            Text(stringResource(R.string.calibration_no_result),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } })
}

internal fun AdaptiveParameters.toPlaybackProfile() = PlaybackProfile(
    mode = if (reliable) TransportMode.Reliable else TransportMode.Datagram,
    targetMs = budget.target,
    maximumMs = budget.maximum,
    encoding = when {
        !format.opus -> AudioEncoding.Pcm
        format.bitrate == AudioEncoding.Opus192.bitrate -> AudioEncoding.Opus192
        else -> AudioEncoding.Opus256
    },
    opusFrames = if (format.opus) format.frameCount else 240,
)
