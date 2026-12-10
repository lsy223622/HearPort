package com.hearport.android

import hearport.v1.HearportV1.ReceiverDeviceType

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal enum class PlaybackPhase { Idle, Connecting, Playing, Reconnecting, Interrupted, Failed }

internal data class PlaybackStatus(
    val phase: PlaybackPhase = PlaybackPhase.Idle,
    val computer: String? = null,
    val path: Path? = null,
    val error: String? = null,
    val metrics: SessionMetrics = SessionMetrics(0, 0, 0, 0),
    val route: RouteMode? = null,
    val profile: PlaybackProfile? = null,
    val address: String? = null,
    val link: LinkStatus? = null,
    val diagnostic: ReceiverDiagnosticState? = null,
    val calibration: CalibrationProgress? = null,
    val calibrationPending: Boolean = false,
) {
    val active get() = phase != PlaybackPhase.Idle && phase != PlaybackPhase.Failed
}

internal class Preferences(context: Context) {
    private val values = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    var route: RouteMode
        get() = enumValues<RouteMode>().firstOrNull { it.name == values.getString("route", null) } ?: RouteMode.Automatic
        set(value) { values.edit().putString("route", value.name).apply() }
    var reconnect: Boolean
        get() = values.getBoolean("reconnect", true)
        set(value) { values.edit().putBoolean("reconnect", value).apply() }
    var allowVolume: Boolean
        get() = values.getBoolean("volume", false)
        set(value) { values.edit().putBoolean("volume", value).apply() }
    var keepScreenAwake: Boolean
        get() = values.getBoolean("keepScreenAwake", false)
        set(value) { values.edit().putBoolean("keepScreenAwake", value).apply() }
    var lastComputerId: String?
        get() = values.getString("lastComputerId", null)
        set(value) { values.edit().putString("lastComputerId", value).apply() }

    fun lastComputer(store: CredentialStore): Computer? {
        val computers = store.computers()
        val lastId = lastComputerId
        return if (lastId == null) computers.singleOrNull() else computers.firstOrNull { it.identity == lastId }
    }

    fun profile(path: Path): PlaybackProfile {
        val tag = path.name
        val target = values.getInt("$tag.target", 50).coerceIn(10, 2000)
        val maximum = values.getInt("$tag.maximum", 100).coerceIn(maxOf(20, target), 2000)
        val mode = enumValues<TransportMode>().firstOrNull { it.name == values.getString("$tag.mode", null) }
            ?: if (path == Path.Usb) TransportMode.Reliable else TransportMode.Datagram
        val encoding = AudioEncoding.entries.firstOrNull { it.name == values.getString("$tag.encoding", null) }
            ?: if (path == Path.Usb) AudioEncoding.Pcm else AudioEncoding.Opus256
        val frames = values.getInt("$tag.opusFrames", 240).takeIf { it in listOf(120, 240, 480) } ?: 240
        return PlaybackProfile(mode, target, maximum, encoding, frames)
    }

    fun saveProfile(path: Path, profile: PlaybackProfile) {
        values.edit().putString("${path.name}.mode", profile.mode.name)
            .putInt("${path.name}.target", profile.targetMs)
            .putInt("${path.name}.maximum", profile.maximumMs)
            .putString("${path.name}.encoding", profile.encoding.name)
            .putInt("${path.name}.opusFrames", profile.opusFrames).apply()
    }
}

@UnstableApi
class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private lateinit var prefs: Preferences
    private lateinit var credentials: CredentialStore
    private lateinit var accessories: Accessories
    private lateinit var audio: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var media: MediaSession
    private lateinit var player: HearPortPlayer
    private lateinit var focus: AudioFocusRequest
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var localDiagnostics: HearPortDiagnostics
    private lateinit var receiverDiagnostics: ReceiverDiagnostics
    private var discovery: Discovery? = null
    private var loop: Job? = null
    private var endJob: Job? = null
    private var configured: Settings? = null
    private var selected: Computer? = null
    private var credential: Credential? = null
    private var active: Attempt? = null
    private val attempts = mutableMapOf<Path, Attempt>()
    private val nextAttempt = mutableMapOf<Path, Long>()
    private var requestedUsb = false
    private var focusHeld = false
    private var transientLoss = false
    private var reconnectUntil = 0L
    private var startedAtLeastOnce = false
    private var mediaPhase: PlaybackPhase? = null
    private var notifiedPath: Path? = null
    private var diagnosticState: ReceiverDiagnosticState? = null
    private var calibrationProgress: CalibrationProgress? = null
    private var calibrationRequest: CalibrationRequest? = null
    private var calibrationRequestedAt: Long? = null
    private var routeBeforeCalibration: RouteMode? = null
    private var lastMetricsAt = 0L

    @Volatile private var render: Render? = null

    private val usbEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED && accessories.current() == null) {
                attempts[Path.Usb]?.session?.stop(HANDOVER)
                requestedUsb = false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Preferences(this)
        credentials = CredentialStore(this)
        localDiagnostics = HearPortDiagnostics.get(this)
        receiverDiagnostics = ReceiverDiagnostics(File(filesDir, "diagnostic-reports"))
        accessories = Accessories(this)
        audio = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(NotificationChannel(CHANNEL,
            getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:playback").apply { setReferenceCounted(false) }
        player = HearPortPlayer(
            resumePlayback = { scope.launch { resumeLast() } },
            stopPlayback = { scope.launch { if (diagnosticState == null && calibrationRequest == null) stopManually() } })
        media = MediaSession.Builder(this, player).setSessionActivity(openActivity())
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    return if (controller.isTrusted || controller.packageName == packageName)
                        super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()
                }

                override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo):
                    ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    val pc = prefs.lastComputer(credentials)
                        ?: return Futures.immediateFailedFuture(IllegalStateException("No paired PC"))
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(
                        listOf(HearPortPlayer.liveItem(getString(R.string.pc_audio), pc.name)), 0, 0))
                }
            }).build()
        addSession(media)
        updateMedia(PlaybackPhase.Idle)
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener { event ->
                when (event) {
                    AudioManager.AUDIOFOCUS_LOSS -> finish()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        transientLoss = true
                        replaceOutput(null)
                        publish(PlaybackPhase.Interrupted)
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        transientLoss = false
                        active?.let { replaceOutput(it); publish(PlaybackPhase.Playing) }
                    }
                }
            }.build()
        ContextCompat.registerReceiver(this, usbEvents, IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED),
            ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        media.takeIf { controllerInfo.isTrusted || controllerInfo.packageName == packageName }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (active == null && !startedAtLeastOnce) finish()
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (configured != null) notificationManager.notify(NOTIFICATION, notification(active?.path))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> begin(intent)
            STOP -> stopManually()
            Intent.ACTION_MEDIA_BUTTON -> super.onStartCommand(intent, flags, startId)
            CALIBRATE -> {
                val request = calibrationFrom(intent) ?: return START_NOT_STICKY
                val running = active
                if (running != null && diagnosticState == null && calibrationRequest == null && credential != null) {
                    calibrationRequest = request
                    requestCalibration(running)
                }
            }
            CHANGE_ROUTE -> {
                val current = configured
                if (current != null && current.route != prefs.route) {
                    begin(playIntent(this, selected?.copy(identity = credential?.id ?: selected?.identity),
                        current.pin, current.remember, prefs.route))
                }
            }
            UNPAIR -> {
                val id = intent.getStringExtra(ID)
                if (id != null && id == credential?.id) finish(reason = UNPAIR_REASON)
                else {
                    if (id != null) credentials.forget(id)
                    if (configured == null) stopSelf(startId)
                }
            }
            else -> {
                if (configured == null) stopSelf(startId)
                else super.onStartCommand(intent, flags, startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun resumeLast() {
        if (configured != null || endJob?.isActive == true) return
        val pc = prefs.lastComputer(credentials) ?: return
        begin(playIntent(this, pc, null, true, null))
    }

    private fun begin(intent: Intent) {
        val route = RouteMode.entries.find { it.name == intent.getStringExtra(ROUTE) } ?: prefs.route
        if (intent.getBooleanExtra(REUSE, false) && configured != null) return
        val host = intent.getStringExtra(HOST)
        val id = intent.getStringExtra(ID)
        val pc = if (host != null || id != null) Computer(intent.getStringExtra(NAME) ?: getString(R.string.pc_audio),
            host.orEmpty(), intent.getIntExtra(PORT, DEFAULT_PORT), id) else null
        val pin = intent.getStringExtra(PIN)?.takeIf { it.matches(Regex("[0-9]{6}")) }
        val saved = try {
            id?.let(credentials::load)
        } catch (_: Exception) {
            finish("The saved pairing is unavailable. Pair this PC again.")
            return
        }
        if (pin == null && saved == null) {
            finish("Enter the PIN shown on the PC.")
            return
        }
        automaticResumePaused = false
        calibrationRequest = calibrationFrom(intent)
        calibrationRequestedAt = null
        routeBeforeCalibration = if (calibrationRequest == null) null else prefs.route
        diagnosticState = null
        calibrationProgress = null
        if (calibrationRequest != null) calibrationResult.value = null
        localDiagnostics.record(DiagnosticEvent.SessionRequested)

        val previous = attempts.values.toList()
        configured = null
        active = null
        replaceOutput(null)
        endJob?.cancel()
        loop?.cancel()
        previous.forEach { it.session.stop(HANDOVER) }
        if (previous.isEmpty()) {
            start(pc, pin, saved, route, intent.getBooleanExtra(REMEMBER, true))
        } else {
            endJob = scope.launch {
                previous.forEach { it.job?.join() }
                attempts.clear()
                start(pc, pin, saved, route, intent.getBooleanExtra(REMEMBER, true))
            }
        }
    }

    private fun start(pc: Computer?, pin: String?, saved: Credential?, route: RouteMode, remember: Boolean) {
        selected = pc
        credential = saved
        configured = Settings(route, remember, pin)
        active = null
        replaceOutput(null)
        discovery?.close()
        discovery = if (route == RouteMode.Usb) null else Discovery(this).apply { start() }
        startedAtLeastOnce = false
        nextAttempt.clear()
        requestedUsb = false
        reconnectUntil = android.os.SystemClock.elapsedRealtime() + RECOVERY_MS
        transientLoss = false
        mediaPhase = null
        updateMedia(PlaybackPhase.Connecting)
        startForeground(NOTIFICATION, notification(null))
        if (!focusHeld) focusHeld = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!focusHeld) {
            finish("Android denied audio focus.")
            return
        }
        if (!wakeLock.isHeld) wakeLock.acquire()
        publish(PlaybackPhase.Connecting)
        loop = scope.launch {
            while (configured != null) {
                considerRoutes()
                val connection = active
                if (connection != null) {
                    val now = System.nanoTime()
                    val metrics = render?.output.metrics()
                    status.value = status.value.copy(metrics = metrics, link = connection.timing.status(now))
                    if (now - lastMetricsAt >= 1_000_000_000L) {
                        lastMetricsAt = now
                        localDiagnostics.record(DiagnosticEvent.PlaybackMetrics, connection.path, metrics)
                    }
                }
                delay(250)
            }
        }
    }

    private fun considerRoutes() {
        val settings = configured ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (calibrationRequestedAt?.let { now - it >= RECOVERY_MS } == true && diagnosticState == null) {
            calibrationRequest = null
            calibrationRequestedAt = null
            finish(getString(R.string.calibration_unavailable))
            return
        }
        if (active == null && now >= reconnectUntil) {
            finish(status.value.error ?: "The PC could not be reached before the connection timed out.")
            return
        }
        val accessory = if (settings.route == RouteMode.Network || diagnosticState != null || calibrationRequest != null)
            null else accessories.current()
        val usbUsable = accessory != null && accessories.authorized(accessory)
        if (accessory != null && !usbUsable && !requestedUsb && active == null) {
            requestedUsb = true
            runCatching { accessories.request(accessory) }
        }
        val canTryUsb = usbUsable && Path.Usb !in attempts &&
            now >= (nextAttempt[Path.Usb] ?: 0L) && (active == null || credential != null)
        if (canTryUsb && (credential != null || attempts.isEmpty())) {
            val device = requireNotNull(accessory)
            launchAttempt(Path.Usb, selected) { accessories.open(device) }
        }
        if (settings.route == RouteMode.Usb || active?.path == Path.Usb ||
            Path.Network in attempts || now < (nextAttempt[Path.Network] ?: 0L)) return
        if (Path.Usb in attempts && (active == null || credential == null)) return

        val choice = selected ?: return
        val knownId = credential?.id ?: choice.identity
        val computer = discovery?.computers?.value?.firstOrNull { knownId != null && it.identity == knownId }
            ?: choice.takeIf { it.host.isNotBlank() } ?: return
        launchAttempt(Path.Network, computer) { UdpLink(computer) }
    }

    private fun launchAttempt(path: Path, computer: Computer?, open: () -> PacketLink) {
        val settings = configured ?: return
        val saved = credential
        val requested = prefs.profile(path)
        val reserve = try {
            outputReserveMs()
        } catch (failure: Exception) {
            nextAttempt[path] = android.os.SystemClock.elapsedRealtime() + RECOVERY_MS
            if (active == null) finish(failure.message ?: "Could not initialize audio output.")
            return
        }
        // Keep the sender window large enough for one 10 ms Windows capture batch.
        val minimumWindow = if (requested.mode == TransportMode.Datagram) 10 else 5
        val minimumTarget = reserve + minimumWindow
        if (minimumTarget > requested.maximumMs) {
            nextAttempt[path] = android.os.SystemClock.elapsedRealtime() + RECOVERY_MS
            if (active == null) finish("The selected delay is too short for this audio output.")
            return
        }
        val profile = requested.copy(targetMs = maxOf(requested.targetMs, minimumTarget), outputReserveMs = reserve)
        localDiagnostics.record(DiagnosticEvent.RouteAttempted, path)
        lateinit var attempt: Attempt
        val session = ReceiverSession(
            path, computer, saved, settings.pin, settings.remember, profile,
            deviceType = if (resources.configuration.smallestScreenWidthDp >= 600)
                ReceiverDeviceType.RECEIVER_DEVICE_TYPE_ANDROID_TABLET
            else ReceiverDeviceType.RECEIVER_DEVICE_TYPE_ANDROID_PHONE,
            legacyVolumeEnabled = prefs.allowVolume,
            volume = ::volume,
            onPaired = { record, pc ->
                credentials.save(record, pc)
                scope.launch {
                    if (attempts[path] === attempt) {
                        credential = record
                        selected = pc
                        configured = configured?.copy(pin = null)
                    }
                }
            },
            onReady = { scope.launch { ready(attempt) } },
            onAudio = { block -> render?.takeIf { it.attempt === attempt }?.output?.push(block) },
            metrics = { render?.takeIf { it.attempt === attempt }?.output.metrics() },
            diagnostics = receiverDiagnostics,
            onDiagnosticState = { state -> scope.launch { updateDiagnostic(attempt, state) } },
            onCalibrationProgress = { progress -> scope.launch {
                if (active === attempt) {
                    calibrationProgress = progress
                    status.value = status.value.copy(calibration = progress)
                }
            } },
            onCalibrationResult = { result -> scope.launch {
                if (attempts[path] === attempt) {
                    runCatching { SavedCalibration(this@PlaybackService).save(result) }
                    calibrationResult.value = result
                }
            } },
            onRoundTrip = { rtt -> scope.launch { attempt.timing.record(System.nanoTime(), rtt) } })
        attempt = Attempt(path, profile, computer, session)
        attempts[path] = attempt
        attempt.job = scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching { open().use(session::run) }.exceptionOrNull()
            }
            ended(attempt, failure)
        }
        if (active == null) publish(if (startedAtLeastOnce) PlaybackPhase.Reconnecting else PlaybackPhase.Connecting, path)
    }

    private fun ready(attempt: Attempt) {
        if (configured == null || attempts[attempt.path] !== attempt) return
        if (active?.path == Path.Usb && attempt.path == Path.Network) {
            attempt.session.stop(HANDOVER)
            return
        }
        val prior = active
        active = attempt
        if (prior !== attempt) localDiagnostics.record(DiagnosticEvent.RouteSelected, attempt.path)
        credential?.id?.let { prefs.lastComputerId = it }
        startedAtLeastOnce = true
        if (prior != null && prior !== attempt) prior.session.stop(HANDOVER)
        if (!transientLoss) replaceOutput(attempt, reset = prior === attempt)
        publish(if (transientLoss) PlaybackPhase.Interrupted else PlaybackPhase.Playing)
        if (calibrationRequest != null && calibrationRequestedAt == null && diagnosticState == null) requestCalibration(attempt)
    }

    private fun requestCalibration(attempt: Attempt) {
        val request = calibrationRequest ?: return
        if (!attempt.session.requestCalibration(request.goal, request.seconds, request.maximum)) {
            calibrationRequest = null
            status.value = status.value.copy(error = getString(R.string.calibration_unavailable), calibrationPending = false)
            return
        }
        calibrationResult.value = null
        routeBeforeCalibration = routeBeforeCalibration ?: configured?.route
        configured = configured?.copy(route = RouteMode.Network)
        if (discovery == null) discovery = Discovery(this).apply { start() }
        calibrationRequestedAt = android.os.SystemClock.elapsedRealtime()
        status.value = status.value.copy(calibrationPending = true)
    }

    private fun updateDiagnostic(attempt: Attempt, state: ReceiverDiagnosticState) {
        if (configured == null || attempts[attempt.path] !== attempt) return
        val prior = active
        if (prior != null && prior !== attempt) prior.session.stop(HANDOVER)
        if (diagnosticState == null) localDiagnostics.record(DiagnosticEvent.TestStarted, attempt.path)
        active = attempt
        diagnosticState = state
        if (state.kind == ReceiverDiagnosticKind.Calibration) {
            calibrationRequest = null
            calibrationRequestedAt = null
        }
        startedAtLeastOnce = true
        if (state.kind == ReceiverDiagnosticKind.Network || state.kind == ReceiverDiagnosticKind.Calibration ||
            state.phase != ReceiverDiagnosticPhase.Running) replaceOutput(null)
        publish(PlaybackPhase.Playing)
    }

    private fun ended(attempt: Attempt, failure: Throwable?) {
        if (attempts[attempt.path] !== attempt) return
        attempts.remove(attempt.path)
        if (configured == null) return
        localDiagnostics.record(if (failure == null) DiagnosticEvent.RouteEnded else DiagnosticEvent.RouteFailed, attempt.path)
        val wasActive = active === attempt
        nextAttempt[attempt.path] = android.os.SystemClock.elapsedRealtime() + RETRY_MS
        if (wasActive) {
            active = null
            replaceOutput(null)
            reconnectUntil = android.os.SystemClock.elapsedRealtime() + RECOVERY_MS
        }
        if (failure is SenderStopped && failure.reason == UNPAIR_REASON) {
            credential?.let { credentials.forget(it.id) }
            finish("The PC removed this pairing.")
            return
        }
        if (active != null) return
        var resumeAfterCalibration = false
        if (wasActive && diagnosticState != null) {
            val finalDiagnostic = diagnosticState?.takeIf { it.phase == ReceiverDiagnosticPhase.Complete }
            localDiagnostics.record(DiagnosticEvent.TestFinished, attempt.path)
            diagnosticState = null
            calibrationProgress = null
            val resume = routeBeforeCalibration.also { routeBeforeCalibration = null }
            if (resume == null || finalDiagnostic == null) {
                finish(failure?.takeUnless { it is SenderStopped }?.message)
                if (finalDiagnostic != null) status.value = status.value.copy(diagnostic = finalDiagnostic)
                return
            }
            configured = configured?.copy(route = resume)
            resumeAfterCalibration = true
        }
        val eligible = credential != null && prefs.reconnect
        val preparingCalibration = calibrationRequestedAt != null
        if (failure is SenderStopped && failure.reason != HANDOVER && !preparingCalibration &&
            !resumeAfterCalibration) { finish(); return }
        if (failure is PeerMismatch && attempt.path == Path.Usb && configured?.route == RouteMode.Automatic && selected?.host?.isNotBlank() == true) {
            publish(PlaybackPhase.Reconnecting, error = failure.message)
            return
        }
        if (failure is LinkageError && attempts.isEmpty()) { finish("Could not load the HearPort native library."); return }
        if (failure is TrustRejected && attempts.isEmpty()) {
            automaticResumePaused = true
            finish(failure.message)
            return
        }
        if (!eligible && !preparingCalibration && !resumeAfterCalibration &&
            (startedAtLeastOnce || attempt.path == Path.Network || configured?.route == RouteMode.Usb)) {
            finish(failure?.message)
            return
        }
        publish(if (startedAtLeastOnce) PlaybackPhase.Reconnecting else PlaybackPhase.Connecting, error = failure?.message)
    }

    private fun replaceOutput(attempt: Attempt?, reset: Boolean = false) {
        if (attempt != null && render?.attempt === attempt && !reset) return
        val previous = render
        render = null
        previous?.output?.close()
        if (attempt != null) {
            val profile = diagnosticState?.musicProfile ?: attempt.profile
            val reserve = profile.outputReserveMs
            val output = PcmOutput(profile.targetMs - reserve, profile.maximumMs - reserve) { failure ->
                scope.launch { if (active === attempt) finish(failure.message) }
            }
            render = Render(attempt, output)
        }
    }

    private fun PcmOutput?.metrics() = if (this == null) SessionMetrics(0, 0, 0, 0)
        else SessionMetrics(received.get(), rendered.get(), underruns.get(), bufferedMs)

    private fun volume(percent: Int?): MediaVolume? {
        val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maximum <= 0) return null
        val canAdjust = prefs.allowVolume && !audio.isVolumeFixed
        val writeSucceeded = if (percent != null && canAdjust) {
            runCatching {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * maximum / 100.0).roundToInt(), 0)
            }.isSuccess
        } else true
        return runCatching {
            val current = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / maximum).roundToInt()
            MediaVolume(current, canAdjust && writeSucceeded)
        }.getOrNull()
    }

    private fun stopManually() {
        automaticResumePaused = true
        finish()
    }

    private fun finish(error: String? = null, reason: Int = USER_STOP) {
        if (configured == null && endJob?.isActive == true) return
        configured = null
        calibrationRequest = null
        calibrationRequestedAt = null
        routeBeforeCalibration = null
        diagnosticState = null
        calibrationProgress = null
        localDiagnostics.record(DiagnosticEvent.SessionStopped)
        loop?.cancel()
        endJob?.cancel()
        active = null
        replaceOutput(null)
        val inFlight = attempts.values.toList()
        inFlight.forEach { it.session.stop(reason) }
        discovery?.close()
        discovery = null
        if (focusHeld) audio.abandonAudioFocusRequest(focus)
        focusHeld = false
        if (wakeLock.isHeld) wakeLock.release()
        updateMedia(if (error == null) PlaybackPhase.Idle else PlaybackPhase.Failed)
        status.value = if (error == null) PlaybackStatus() else PlaybackStatus(PlaybackPhase.Failed, selected?.name, error = error)
        val forgetId = if (reason == UNPAIR_REASON) credential?.id else null
        endJob = scope.launch {
            inFlight.forEach { it.job?.join() }
            attempts.clear()
            forgetId?.let { credentials.forget(it) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun publish(phase: PlaybackPhase, path: Path? = active?.path, error: String? = null) {
        val connection = active
        status.value = PlaybackStatus(phase, selected?.name ?: getString(R.string.pc_audio), path, error,
            render?.output.metrics(), configured?.route, diagnosticState?.musicProfile ?: connection?.profile,
            connection?.computer?.takeIf { path == Path.Network }?.let {
                val address = if (':' in it.host) "[${it.host}]" else it.host
                "$address:${it.port}"
            },
            connection?.timing?.status(System.nanoTime()), diagnosticState, calibrationProgress, calibrationRequest != null)
        if (mediaPhase != phase || notifiedPath != path) {
            updateMedia(phase)
            notifiedPath = path
            notificationManager.notify(NOTIFICATION, notification(path))
        }
    }

    private fun updateMedia(phase: PlaybackPhase) {
        mediaPhase = phase
        player.update(phase, getString(R.string.pc_audio), selected?.name)
    }

    private fun openActivity(): PendingIntent = PendingIntent.getActivity(
        this, 1, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(path: Path?): Notification {
        val stop = PendingIntent.getService(this, 2, Intent(this, PlaybackService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val style = Notification.MediaStyle().setMediaSession(media.platformToken).setShowActionsInCompactView(0)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(getString(R.string.pc_audio))
            .setContentText(listOfNotNull(selected?.name, path?.name).joinToString(" · "))
            .setCategory(Notification.CATEGORY_TRANSPORT).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(openActivity()).addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                getString(R.string.notification_stop), stop).build())
            .setStyle(style).build()
    }

    override fun onDestroy() {
        configured = null
        attempts.values.forEach { it.session.stop(USER_STOP) }
        discovery?.close()
        replaceOutput(null)
        if (focusHeld) audio.abandonAudioFocusRequest(focus)
        if (wakeLock.isHeld) wakeLock.release()
        unregisterReceiver(usbEvents)
        removeSession(media)
        media.release()
        player.release()
        scope.cancel()
        super.onDestroy()
    }

    private data class Settings(val route: RouteMode, val remember: Boolean, val pin: String?)
    private class Attempt(val path: Path, val profile: PlaybackProfile, val computer: Computer?, val session: ReceiverSession) {
        var job: Job? = null
        val timing = LinkTiming()
    }
    private data class Render(val attempt: Attempt, val output: PcmOutput)

    internal companion object {
        val status = MutableStateFlow(PlaybackStatus())
        val calibrationResult = MutableStateFlow<CalibrationResult?>(null)
        var automaticResumePaused = false
            private set
        private const val START = "com.hearport.android.PLAY"
        private const val STOP = "com.hearport.android.STOP"
        private const val CHANGE_ROUTE = "com.hearport.android.CHANGE_ROUTE"
        private const val CALIBRATE = "com.hearport.android.CALIBRATE"
        private const val UNPAIR = "com.hearport.android.UNPAIR"
        private const val HOST = "host"
        private const val NAME = "name"
        private const val PORT = "port"
        private const val ID = "id"
        private const val PIN = "pin"
        private const val REMEMBER = "remember"
        private const val ROUTE = "route"
        private const val REUSE = "reuse"
        private const val GOAL = "calibrationGoal"
        private const val SECONDS = "calibrationSeconds"
        private const val MAXIMUM = "calibrationMaximum"
        private const val CHANNEL = "playback"
        private const val NOTIFICATION = 1
        private const val USER_STOP = 1
        private const val HANDOVER = 2
        private const val UNPAIR_REASON = 3
        private const val RECOVERY_MS = 25_000L
        private const val RETRY_MS = 2_000L

        private fun playIntent(context: Context, computer: Computer?, pin: String?, remember: Boolean,
                               route: RouteMode?): Intent =
            Intent(context, PlaybackService::class.java).setAction(START)
                .putExtra(HOST, computer?.host).putExtra(NAME, computer?.name)
                .putExtra(PORT, computer?.port ?: DEFAULT_PORT).putExtra(ID, computer?.identity)
                .putExtra(PIN, pin).putExtra(REMEMBER, remember)
                .putExtra(ROUTE, route?.name)

        fun play(context: Context, computer: Computer?, pin: String?, remember: Boolean,
                 route: RouteMode? = null, reuse: Boolean = false, calibration: CalibrationRequest? = null) {
            val intent = playIntent(context, computer, pin, remember, route).putExtra(REUSE, reuse)
            ContextCompat.startForegroundService(context, calibration?.let { intent.withCalibration(it) } ?: intent)
        }

        fun stop(context: Context) {
            automaticResumePaused = true
            if (status.value.active) context.startService(Intent(context, PlaybackService::class.java).setAction(STOP))
        }

        fun changeRoute(context: Context) {
            if (status.value.active && status.value.diagnostic == null && !status.value.calibrationPending) {
                context.startService(Intent(context, PlaybackService::class.java).setAction(CHANGE_ROUTE))
            }
        }

        fun calibrate(context: Context, request: CalibrationRequest) {
            if (status.value.active) context.startService(
                Intent(context, PlaybackService::class.java).setAction(CALIBRATE).withCalibration(request))
        }

        private fun Intent.withCalibration(request: CalibrationRequest) =
            putExtra(GOAL, request.goal).putExtra(SECONDS, request.seconds).putExtra(MAXIMUM, request.maximum)

        private fun calibrationFrom(intent: Intent): CalibrationRequest? {
            val goal = intent.getIntExtra(GOAL, 0)
            val seconds = intent.getIntExtra(SECONDS, 0)
            val maximum = intent.getIntExtra(MAXIMUM, 0)
            return CalibrationRequest(goal, seconds, maximum).takeIf { it.valid }
        }

        fun forget(context: Context, id: String) {
            context.startService(Intent(context, PlaybackService::class.java).setAction(UNPAIR).putExtra(ID, id))
        }
    }
}

@UnstableApi
class HearPortMediaButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        Preferences(context).lastComputer(CredentialStore(context)) != null
}
