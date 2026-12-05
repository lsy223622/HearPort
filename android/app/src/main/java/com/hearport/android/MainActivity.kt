package com.hearport.android

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.navigation.NavigableListDetailPaneScaffold
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var preferences: Preferences
    private lateinit var credentials: CredentialStore
    private var incoming: Intent? = null
    private var showConnectionDetails by mutableStateOf(false)
    private var resumed = false
    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread {
            if (resumed && preferences.route != RouteMode.Usb) resumeIfEligible()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = Preferences(this)
        credentials = CredentialStore(this)
        HearPortDiagnostics.get(this).record(DiagnosticEvent.AppOpened)
        if (savedInstanceState == null) incoming = intent
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                HearPortScreen(showConnectionDetails, { showConnectionDetails = it }, ::applyWakePreference)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incoming = intent
        if (resumed) handleEntry()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applyWakePreference()
        handleEntry()
    }

    override fun onStart() {
        super.onStart()
        val network = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(network, networks)
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networks)
        super.onStop()
    }

    private fun applyWakePreference() {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val status = PlaybackService.status.value
        val testRunning = status.calibrationPending || status.diagnostic?.phase == ReceiverDiagnosticPhase.Running
        if (preferences.keepScreenAwake || testRunning) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun handleEntry() {
        val request = incoming.also { incoming = null }
        val status = PlaybackService.status.value
        if (request?.action == Intent.ACTION_VIEW) {
            HearPortDiagnostics.get(this).record(DiagnosticEvent.AutomationCommand)
            when (val action = request.dataString?.let(ConnectionAction::parse)) {
                is ConnectionAction.Connect -> if (status.active) {
                    if (status.route != action.route) showNotice(R.string.automation_busy)
                } else {
                    val pc = preferences.lastComputer(credentials)
                    if (pc == null) showNotice(R.string.automation_no_pc)
                    else PlaybackService.play(this, pc, null, true, action.route, reuse = true)
                }
                ConnectionAction.Disconnect -> PlaybackService.stop(this)
                ConnectionAction.Status -> {
                    showConnectionDetails = true
                    setResult(RESULT_OK, Intent().putExtra("status", status.phase.name.lowercase())
                        .putExtra("route", status.path?.name?.lowercase()))
                }
                ConnectionAction.Mark -> HearPortDiagnostics.get(this).record(DiagnosticEvent.AutomationMarker)
                null -> showNotice(R.string.automation_invalid)
            }
            return
        }
        resumeIfEligible()
    }

    private fun resumeIfEligible() {
        if (!PlaybackService.status.value.active && preferences.reconnect && !PlaybackService.automaticResumePaused) {
            preferences.lastComputer(credentials)?.let { PlaybackService.play(this, it, null, true, reuse = true) }
        }
    }

    private fun showNotice(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

private data class PairTarget(val computer: Computer?, val calibration: CalibrationRequest? = null)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun HearPortScreen(showDetails: Boolean, changeDetails: (Boolean) -> Unit, applyWakePreference: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Preferences(context) }
    val store = remember { CredentialStore(context) }
    val usb = remember { Accessories(context) }
    var discovery by remember { mutableStateOf<Discovery?>(null) }
    var saved by remember { mutableStateOf(store.computers()) }
    var attached by remember { mutableStateOf(usb.current() != null) }
    var route by remember { mutableStateOf(prefs.route) }
    val status by PlaybackService.status.collectAsStateWithLifecycle()
    val currentCalibrationResult by PlaybackService.calibrationResult.collectAsStateWithLifecycle()
    val savedCalibration = remember { SavedCalibration(context) }
    val calibrationResult = currentCalibrationResult ?: remember(currentCalibrationResult) { savedCalibration.load() }
    val active = status.active
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showManual by rememberSaveable { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var showAutomation by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var calibrationComputer by remember { mutableStateOf<Computer?>(null) }
    var showCalibration by rememberSaveable { mutableStateOf(false) }
    var showCalibrationResults by rememberSaveable { mutableStateOf(false) }
    var target by remember { mutableStateOf<PairTarget?>(null) }
    var forget by remember { mutableStateOf<Computer?>(null) }
    val navigator = rememberListDetailPaneScaffoldNavigator<String>()
    val scope = rememberCoroutineScope()
    var pendingRequest by remember { mutableStateOf(false) }

    LifecycleStartEffect(route) {
        val browser = if (route == RouteMode.Usb) null else Discovery(context).apply { start() }
        discovery = browser
        val watcher = scope.launch {
            while (true) {
                attached = usb.current() != null
                saved = store.computers()
                delay(500)
            }
        }
        onStopOrDispose {
            watcher.cancel()
            browser?.close()
            discovery = null
        }
    }

    val browser = discovery
    val found = if (browser == null) emptyList() else browser.computers.collectAsStateWithLifecycle().value
    val savedIds = saved.mapNotNull { it.identity }.toSet()
    val other = found.filter { it.identity == null || it.identity !in savedIds }
    val selected = (saved + other).firstOrNull { it.key() == navigator.currentDestination?.contentKey }
    fun select(computer: Computer) {
        scope.launch { navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, computer.key()) }
    }
    fun openCalibration(computer: Computer) {
        calibrationComputer = networkComputer(computer, found) ?: computer
        showCalibration = true
    }
    fun canCalibrate(computer: Computer) = !active && networkComputer(computer, found) != null
    fun connect(computer: Computer?, calibration: CalibrationRequest? = null) {
        val available = computer?.let { pc -> found.firstOrNull { it.identity != null && it.identity == pc.identity } ?: pc }
        if (computer?.identity?.let(savedIds::contains) == true) {
            pendingRequest = true
            PlaybackService.play(context, available, null, true,
                if (calibration == null) null else RouteMode.Network, calibration = calibration)
        } else {
            target = PairTarget(available, calibration)
        }
    }
    LaunchedEffect(status.phase) {
        pendingRequest = false
        saved = store.computers()
    }
    LaunchedEffect(currentCalibrationResult) { if (currentCalibrationResult != null) showCalibrationResults = true }
    LaunchedEffect(status.calibrationPending, status.diagnostic?.phase) { applyWakePreference() }

    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.app_name)) }, actions = {
            TextButton(onClick = { showSettings = true }) { Text(stringResource(R.string.settings)) }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (active || status.phase == PlaybackPhase.Failed || status.diagnostic != null) {
                SessionBar(status, active, { changeDetails(true) }) { PlaybackService.stop(context) }
            }
            NavigableListDetailPaneScaffold(
                navigator = navigator,
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                listPane = {
                    AnimatedPane {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.computers), style = MaterialTheme.typography.headlineSmall)
                            saved.forEach { pc -> ComputerRow(pc, selected?.key() == pc.key(),
                                if (canCalibrate(pc)) ({ openCalibration(pc) }) else null) { select(pc) } }
                            if (saved.isNotEmpty() && other.isNotEmpty()) HorizontalDivider()
                            other.forEach { pc -> ComputerRow(pc, selected?.key() == pc.key(),
                                if (canCalibrate(pc)) ({ openCalibration(pc) }) else null) { select(pc) } }
                            if (route != RouteMode.Network) {
                                ListItem(headlineContent = { Text(stringResource(R.string.usb_pc)) },
                                    supportingContent = if (attached) null else {
                                        { Text(stringResource(R.string.attach_usb)) }
                                    },
                                    modifier = Modifier.clickable(enabled = attached && !active && !pendingRequest) { connect(null) })
                            }
                            if (route != RouteMode.Usb) {
                                TextButton(onClick = { showManual = true }, enabled = !active) {
                                    Text(stringResource(R.string.manual_address))
                                }
                            }
                        }
                    }
                },
                detailPane = {
                    AnimatedPane {
                        selected?.let { pc ->
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(pc.name, style = MaterialTheme.typography.headlineMedium)
                                if (pc.host.isNotBlank() && pc.host != pc.name) {
                                    Text(pc.host, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                val isSaved = pc.identity?.let(savedIds::contains) == true
                                Button(onClick = { connect(pc) }, enabled = !active && !pendingRequest) {
                                    Text(stringResource(if (isSaved) R.string.connect else R.string.pair))
                                }
                                if (isSaved) {
                                    TextButton(onClick = { forget = pc }, enabled = !active || pc.name == status.computer) {
                                        Text(stringResource(R.string.forget))
                                    }
                                }
                                if (canCalibrate(pc)) {
                                    TextButton(onClick = { openCalibration(pc) }) {
                                        Text(stringResource(R.string.network_calibration))
                                    }
                                }
                            }
                        }
                    }
                },
            )
        }
    }

    if (showManual) {
        ManualDialog({ showManual = false }) { computer ->
            showManual = false
            val known = saved.firstOrNull { it.host == computer.host && it.port == computer.port }
            connect(known ?: computer)
        }
    }
    target?.let { pairing ->
        PairDialog(pairing.computer, { target = null }, forceRemember = pairing.calibration != null) { pin, remember ->
            target = null
            pendingRequest = true
            PlaybackService.play(context, pairing.computer, pin, remember,
                if (pairing.calibration == null) null else RouteMode.Network, calibration = pairing.calibration)
        }
    }
    forget?.let { computer ->
        AlertDialog(onDismissRequest = { forget = null },
            title = { Text(stringResource(R.string.forget_named, computer.name)) },
            confirmButton = { TextButton(onClick = {
                computer.identity?.let { id ->
                    if (active) PlaybackService.forget(context, id) else store.forget(id)
                }
                saved = store.computers()
                forget = null
            }) { Text(stringResource(R.string.forget)) } },
            dismissButton = { TextButton(onClick = { forget = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (showSettings) {
        SettingsDialog(prefs, route, status.metrics, active, { showSettings = false }, {
            route = it
            applyWakePreference()
            PlaybackService.changeRoute(context)
        }, { showDiagnostics = true }, { showAutomation = true }, { showAbout = true },
            calibration = if (status.phase == PlaybackPhase.Playing && status.diagnostic == null && !status.calibrationPending) {
                { calibrationComputer = null; showCalibration = true }
            } else null,
            calibrationResults = calibrationResult?.let { { showCalibrationResults = true } })
    }
    if (showDetails) ConnectionDetailsDialog(status) { changeDetails(false) }
    if (showDiagnostics) DiagnosticsDialog(dismiss = { showDiagnostics = false })
    if (showAutomation) AutomationDialog { showAutomation = false }
    if (showAbout) AboutDialog { showAbout = false }
    if (showCalibration) CalibrationDialog(prefs.profile(Path.Network).maximumMs, { showCalibration = false }) { request ->
        showCalibration = false
        val pc = calibrationComputer
        if (pc == null) PlaybackService.calibrate(context, request) else connect(pc, request)
    }
    if (showCalibrationResults) calibrationResult?.let { result ->
        CalibrationResultsDialog(result, { showCalibrationResults = false }) { parameters ->
            prefs.saveProfile(Path.Network, parameters.toPlaybackProfile())
            showCalibrationResults = false
        }
    }
}

private fun Computer.key() = identity ?: "$host:$port"

private fun networkComputer(computer: Computer, found: List<Computer>) =
    found.firstOrNull { it.identity != null && it.identity == computer.identity }
        ?: computer.takeIf { it.host.isNotBlank() }

@Composable
private fun ComputerRow(computer: Computer, selected: Boolean, onCalibrate: (() -> Unit)?, onClick: () -> Unit) {
    Surface(color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium) {
        Text(computer.name, Modifier.fillMaxWidth().combinedClickable(onClick = onClick,
            onLongClick = onCalibrate, onLongClickLabel = stringResource(R.string.network_calibration))
            .padding(horizontal = 16.dp, vertical = 14.dp),
            style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SessionBar(status: PlaybackStatus, active: Boolean, details: () -> Unit, stop: () -> Unit) {
    val phase = when (status.phase) {
        PlaybackPhase.Connecting -> R.string.connecting
        PlaybackPhase.Playing -> R.string.playing
        PlaybackPhase.Reconnecting -> R.string.reconnecting
        PlaybackPhase.Interrupted -> R.string.interrupted
        PlaybackPhase.Failed -> R.string.connection_failed
        else -> R.string.connect
    }
    val diagnostic = status.diagnostic
    var now by remember(diagnostic) { mutableStateOf(System.nanoTime()) }
    LaunchedEffect(diagnostic) {
        if (diagnostic?.phase == ReceiverDiagnosticPhase.Running) while (true) {
            delay(250)
            now = System.nanoTime()
        }
    }
    val heading = when (diagnostic?.phase) {
        ReceiverDiagnosticPhase.Uploading -> stringResource(R.string.diagnostic_upload)
        ReceiverDiagnosticPhase.Complete -> stringResource(if (diagnostic.kind == ReceiverDiagnosticKind.Calibration)
            R.string.calibration_result else R.string.diagnostic_complete)
        ReceiverDiagnosticPhase.Running -> stringResource(when (diagnostic.kind) {
            ReceiverDiagnosticKind.Timed -> R.string.diagnostic_timed
            ReceiverDiagnosticKind.Network -> R.string.diagnostic_network
            ReceiverDiagnosticKind.Music -> R.string.diagnostic_music
            ReceiverDiagnosticKind.Calibration -> R.string.network_calibration
        })
        else -> stringResource(if (status.calibrationPending) R.string.calibration_preparing else phase)
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.connection_details), onClick = details),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    status.computer?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                    val path = status.path?.let { stringResource(if (it == Path.Usb) R.string.usb else R.string.network) }
                    Text(listOfNotNull(heading, path).joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    status.calibration?.let { progress ->
                        Text(stringResource(R.string.calibration_progress, progress.index, progress.count, progress.remainingSeconds),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (diagnostic?.phase == ReceiverDiagnosticPhase.Running && diagnostic.kind != ReceiverDiagnosticKind.Calibration) {
                        if (diagnostic.rounds > 0) Text(stringResource(R.string.diagnostic_round, diagnostic.round, diagnostic.rounds))
                        if (diagnostic.endsAtNs > 0) {
                            val seconds = ((diagnostic.endsAtNs - now).coerceAtLeast(0) + 999_999_999L) / 1_000_000_000L
                            Text(stringResource(R.string.diagnostic_countdown, seconds.toInt()), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                if (active) TextButton(onClick = stop) { Text(stringResource(R.string.notification_stop)) }
            }
            if (status.phase == PlaybackPhase.Connecting || status.phase == PlaybackPhase.Reconnecting ||
                status.calibrationPending || diagnostic?.phase == ReceiverDiagnosticPhase.Uploading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ManualDialog(dismiss: () -> Unit, connect: (Computer) -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    val computer = Computer.manual(address)
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.manual_address)) },
        text = {
            OutlinedTextField(address, { address = it }, singleLine = true,
                label = { Text(stringResource(R.string.host)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        },
        confirmButton = { Button(onClick = { computer?.let(connect) }, enabled = computer != null) {
            Text(stringResource(R.string.continue_label))
        } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun PairDialog(computer: Computer?, dismiss: () -> Unit, forceRemember: Boolean, pair: (String, Boolean) -> Unit) {
    var pin by remember { mutableStateOf("") }
    var rememberPc by rememberSaveable { mutableStateOf(true) }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(computer?.name ?: stringResource(R.string.usb_pc)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(pin, { pin = it.filter { digit -> digit in '0'..'9' }.take(6) },
                    label = { Text(stringResource(R.string.pc_pin)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                if (!forceRemember) ToggleRow(R.string.remember_pc, rememberPc) { rememberPc = it }
            }
        },
        confirmButton = { Button(onClick = { pair(pin, forceRemember || rememberPc) }, enabled = pin.length == 6) {
            Text(stringResource(R.string.connect))
        } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun SettingsDialog(
    prefs: Preferences, route: RouteMode, metrics: SessionMetrics, active: Boolean,
    dismiss: () -> Unit, changeRoute: (RouteMode) -> Unit, diagnostics: () -> Unit,
    automation: () -> Unit, about: () -> Unit,
    calibration: (() -> Unit)?, calibrationResults: (() -> Unit)?,
) {
    var draftRoute by rememberSaveable { mutableStateOf(route) }
    var reconnect by rememberSaveable { mutableStateOf(prefs.reconnect) }
    var volume by rememberSaveable { mutableStateOf(prefs.allowVolume) }
    var keepAwake by rememberSaveable { mutableStateOf(prefs.keepScreenAwake) }
    var network by remember { mutableStateOf(prefs.profile(Path.Network)) }
    var usb by remember { mutableStateOf(prefs.profile(Path.Usb)) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.connection_mode), style = MaterialTheme.typography.titleSmall)
                RouteMode.entries.forEach { mode ->
                    val name = when (mode) {
                        RouteMode.Automatic -> R.string.automatic
                        RouteMode.Network -> R.string.network_only
                        RouteMode.Usb -> R.string.usb_only
                    }
                    FilterChip(draftRoute == mode, { draftRoute = mode }, { Text(stringResource(name)) })
                }
                ToggleRow(R.string.auto_reconnect, reconnect) { reconnect = it }
                ToggleRow(R.string.keep_awake, keepAwake) { keepAwake = it }
                ToggleRow(R.string.remote_volume, volume) { volume = it }
                HorizontalDivider()
                ProfileEditor(R.string.network, network) { network = it }
                HorizontalDivider()
                ProfileEditor(R.string.usb, usb) { usb = it }
                if (active) {
                    HorizontalDivider()
                    Text(stringResource(R.string.playback_stats, metrics.bufferedMs, metrics.underruns, metrics.rendered),
                        style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.apply_next_connection), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                TextButton(onClick = { dismiss(); automation() }) { Text(stringResource(R.string.automation)) }
                calibration?.let { start ->
                    TextButton(onClick = { dismiss(); start() }) { Text(stringResource(R.string.network_calibration)) }
                }
                calibrationResults?.let { show ->
                    TextButton(onClick = { dismiss(); show() }) { Text(stringResource(R.string.calibration_result)) }
                }
                TextButton(onClick = { dismiss(); diagnostics() }) { Text(stringResource(R.string.diagnostics)) }
                TextButton(onClick = { dismiss(); about() }) { Text(stringResource(R.string.about)) }
            }
        },
        confirmButton = { Button(onClick = {
            prefs.route = draftRoute
            prefs.reconnect = reconnect
            prefs.allowVolume = volume
            prefs.keepScreenAwake = keepAwake
            prefs.saveProfile(Path.Network, network)
            prefs.saveProfile(Path.Usb, usb)
            changeRoute(draftRoute)
            dismiss()
        }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun ProfileEditor(label: Int, profile: PlaybackProfile, change: (PlaybackProfile) -> Unit) {
    Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (mode in TransportMode.entries) {
            FilterChip(profile.mode == mode, { change(profile.copy(mode = mode)) }, {
                Text(stringResource(if (mode == TransportMode.Reliable) R.string.reliable else R.string.datagram))
            })
        }
    }
    AudioEncoding.entries.forEach { encoding ->
        val name = when (encoding) {
            AudioEncoding.Pcm -> R.string.pcm
            AudioEncoding.Opus192 -> R.string.opus_192
            AudioEncoding.Opus256 -> R.string.opus_256
        }
        FilterChip(profile.encoding == encoding, { change(profile.copy(encoding = encoding)) }, { Text(stringResource(name)) })
    }
    if (profile.encoding != AudioEncoding.Pcm) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (frames in listOf(120, 240, 480)) {
                FilterChip(profile.opusFrames == frames, { change(profile.copy(opusFrames = frames)) },
                    { Text(stringResource(R.string.opus_frames, frames)) })
            }
        }
    }
    var target by rememberSaveable { mutableStateOf(profile.targetMs.toString()) }
    var maximum by rememberSaveable { mutableStateOf(profile.maximumMs.toString()) }
    fun update() {
        val t = target.toIntOrNull() ?: return
        val m = maximum.toIntOrNull() ?: return
        if (t in 10..2000 && m in maxOf(20, t)..2000) change(profile.copy(targetMs = t, maximumMs = m))
    }
    val t = target.toIntOrNull()
    val m = maximum.toIntOrNull()
    val valid = t != null && m != null && t in 10..2000 && m in maxOf(20, t)..2000
    OutlinedTextField(target, { target = it.filter(Char::isDigit).take(4); update() }, label = { Text(stringResource(R.string.target_ms)) },
        singleLine = true, isError = !valid, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    OutlinedTextField(maximum, { maximum = it.filter(Char::isDigit).take(4); update() }, label = { Text(stringResource(R.string.maximum_ms)) },
        singleLine = true, isError = !valid, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
private fun ToggleRow(label: Int, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(value, onChange)
    }
}
