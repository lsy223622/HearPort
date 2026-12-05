package com.hearport.android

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
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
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
)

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

    fun profile(path: Path): PlaybackProfile {
        val tag = path.name
        val target = values.getInt("$tag.target", if (path == Path.Usb) 25 else 35).coerceIn(15, 250)
        val maximum = values.getInt("$tag.maximum", 100).coerceIn(target, 500)
        val mode = enumValues<TransportMode>().firstOrNull { it.name == values.getString("$tag.mode", null) }
            ?: TransportMode.Datagram
        val encoding = AudioEncoding.entries.firstOrNull { it.name == values.getString("$tag.encoding", null) }
            ?: AudioEncoding.Pcm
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
        accessories = Accessories(this)
        audio = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(NotificationChannel(CHANNEL,
            getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:playback").apply { setReferenceCounted(false) }
        player = HearPortPlayer { scope.launch { finish() } }
        media = MediaSession.Builder(this, player).setSessionActivity(openActivity())
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    return if (controller.isTrusted || controller.packageName == packageName)
                        super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()
                }
            }).build()
        addSession(media)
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
        media.takeIf { configured != null }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (active == null && !startedAtLeastOnce) finish()
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (configured != null) notificationManager.notify(NOTIFICATION, notification(active?.path))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> begin(intent)
            STOP -> finish()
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

    private fun begin(intent: Intent) {
        val route = prefs.route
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
                if (active != null) status.value = status.value.copy(metrics = render?.output.metrics())
                delay(250)
            }
        }
    }

    private fun considerRoutes() {
        val settings = configured ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (active == null && now >= reconnectUntil) {
            finish(status.value.error ?: "The PC could not be reached before the connection timed out.")
            return
        }
        val accessory = if (settings.route == RouteMode.Network) null else accessories.current()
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
        val reserve = outputReserveMs()
        // A Windows PCM capture callback can queue four 2.5 ms datagrams together.
        val minimumWindow = if (requested.mode == TransportMode.Datagram && requested.encoding == AudioEncoding.Pcm) 10 else 5
        val minimumTarget = reserve + minimumWindow
        if (minimumTarget > requested.maximumMs) {
            nextAttempt[path] = android.os.SystemClock.elapsedRealtime() + RECOVERY_MS
            if (active == null) finish("The selected delay is too short for this audio output.")
            return
        }
        val profile = requested.copy(targetMs = maxOf(requested.targetMs, minimumTarget), outputReserveMs = reserve)
        lateinit var attempt: Attempt
        val session = ReceiverSession(
            path, computer, saved, settings.pin, settings.remember, profile,
            volume = (::volume).takeIf { prefs.allowVolume },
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
            metrics = { render?.takeIf { it.attempt === attempt }?.output.metrics() })
        attempt = Attempt(path, profile, session)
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
        startedAtLeastOnce = true
        if (prior != null && prior !== attempt) prior.session.stop(HANDOVER)
        if (!transientLoss) replaceOutput(attempt, reset = prior === attempt)
        publish(if (transientLoss) PlaybackPhase.Interrupted else PlaybackPhase.Playing)
    }

    private fun ended(attempt: Attempt, failure: Throwable?) {
        if (attempts[attempt.path] !== attempt) return
        attempts.remove(attempt.path)
        if (configured == null) return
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
        val eligible = credential != null && prefs.reconnect
        if (failure is SenderStopped && failure.reason != HANDOVER) { finish(); return }
        if (failure is PeerMismatch && attempt.path == Path.Usb && configured?.route == RouteMode.Automatic && selected?.host?.isNotBlank() == true) {
            publish(PlaybackPhase.Reconnecting, error = failure.message)
            return
        }
        if (failure is LinkageError && attempts.isEmpty()) { finish("Could not load the HearPort native library."); return }
        if (failure is TrustRejected && attempts.isEmpty()) { finish(failure.message); return }
        if (!eligible && (startedAtLeastOnce || attempt.path == Path.Network || configured?.route == RouteMode.Usb)) {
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
            val reserve = attempt.profile.outputReserveMs
            val output = PcmOutput(attempt.profile.targetMs - reserve, attempt.profile.maximumMs - reserve) { failure ->
                scope.launch { if (active === attempt) finish(failure.message) }
            }
            render = Render(attempt, output)
        }
    }

    private fun PcmOutput?.metrics() = if (this == null) SessionMetrics(0, 0, 0, 0)
        else SessionMetrics(received.get(), rendered.get(), underruns.get(), bufferedMs)

    private fun volume(percent: Int?): Int? {
        val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maximum <= 0 || !prefs.allowVolume || audio.isVolumeFixed) return null
        return runCatching {
            if (percent != null) audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * maximum / 100.0).roundToInt(), 0)
            (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / maximum).roundToInt()
        }.getOrNull()
    }

    private fun finish(error: String? = null, reason: Int = USER_STOP) {
        if (configured == null && endJob?.isActive == true) return
        configured = null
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
        status.value = PlaybackStatus(phase, selected?.name ?: getString(R.string.pc_audio), path, error, render?.output.metrics())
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
    private class Attempt(val path: Path, val profile: PlaybackProfile, val session: ReceiverSession) {
        var job: Job? = null
    }
    private data class Render(val attempt: Attempt, val output: PcmOutput)

    internal companion object {
        val status = MutableStateFlow(PlaybackStatus())
        private const val START = "com.hearport.android.PLAY"
        private const val STOP = "com.hearport.android.STOP"
        private const val UNPAIR = "com.hearport.android.UNPAIR"
        private const val HOST = "host"
        private const val NAME = "name"
        private const val PORT = "port"
        private const val ID = "id"
        private const val PIN = "pin"
        private const val REMEMBER = "remember"
        private const val CHANNEL = "playback"
        private const val NOTIFICATION = 1
        private const val USER_STOP = 1
        private const val HANDOVER = 2
        private const val UNPAIR_REASON = 3
        private const val RECOVERY_MS = 25_000L
        private const val RETRY_MS = 2_000L

        fun play(context: Context, computer: Computer?, pin: String?, remember: Boolean) {
            val intent = Intent(context, PlaybackService::class.java).setAction(START)
                .putExtra(HOST, computer?.host).putExtra(NAME, computer?.name)
                .putExtra(PORT, computer?.port ?: DEFAULT_PORT).putExtra(ID, computer?.identity)
                .putExtra(PIN, pin).putExtra(REMEMBER, remember)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PlaybackService::class.java).setAction(STOP))
        }

        fun forget(context: Context, id: String) {
            context.startService(Intent(context, PlaybackService::class.java).setAction(UNPAIR).putExtra(ID, id))
        }
    }
}
