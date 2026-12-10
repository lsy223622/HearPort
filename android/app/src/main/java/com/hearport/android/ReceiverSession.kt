package com.hearport.android

import com.google.protobuf.ByteString
import hearport.v1.HearportV1.*
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class PlaybackProfile(
    val mode: TransportMode = TransportMode.Datagram,
    val targetMs: Int = 35,
    val maximumMs: Int = 100,
    val encoding: AudioEncoding = AudioEncoding.Pcm,
    val opusFrames: Int = 240,
    val outputReserveMs: Int = 10,
)

internal open class TrustRejected(message: String) : IOException(message)
internal class PeerMismatch : TrustRejected("This PC’s certificate does not match the selected computer")
internal class SenderStopped(val reason: Int) : IOException("The PC ended playback")
internal data class SessionMetrics(val received: Int, val rendered: Int, val underruns: Int, val bufferedMs: Int)

internal data class MediaVolume(val percent: Int, val adjustable: Boolean)

internal class ReceiverSession(
    private val path: Path,
    private val computer: Computer?,
    private val remembered: Credential?,
    private val pin: String?,
    private val savePair: Boolean,
    private val profile: PlaybackProfile,
    private val deviceType: ReceiverDeviceType,
    private val legacyVolumeEnabled: Boolean,
    private val volume: (Int?) -> MediaVolume?,
    private val onPaired: (Credential, Computer) -> Unit,
    private val onReady: () -> Unit,
    private val onAudio: (AudioBlock) -> Unit,
    private val metrics: () -> SessionMetrics,
    private val diagnostics: ReceiverDiagnostics? = null,
    private val onDiagnosticState: (ReceiverDiagnosticState) -> Unit = {},
    private val onCalibrationProgress: (CalibrationProgress) -> Unit = {},
    private val onCalibrationResult: (CalibrationResult) -> Unit = {},
    private val onRoundTrip: (Long) -> Unit = {},
) {
    private val end = AtomicInteger()
    private var closeAt = 0L
    private var remoteEnd: Int? = null
    private var closingAcknowledged = false
    private var handle = 0L
    private var pairing = 0L
    private var confirmation: ByteArray? = null
    private var confirmed = false
    private var credentialDelivered = false
    private var challengeAnswered = false
    private lateinit var peer: ByteArray
    private var verified = false
    private var authenticated = false
    private var offered = 0
    private var negotiated = 0
    private var activeStream = 0
    private var streamSetupDeadline = 0L
    private var acknowledged = false
    private var readyNotified = false
    private var opus: OpusPlayout? = null
    private val calibrationRequest = AtomicReference<CalibrationMessage?>()
    @Volatile private var calibrationStream = 0
    private var calibration: CalibrationSession? = null
    private var calibrationResult: CalibrationResult? = null
    private var nextCalibrationProgress = 0L
    private var capture: ReceiverDiagnostics.Capture? = null
    private var diagnosticId: ByteString? = null
    private var diagnosticStream = 0
    private var diagnosticState: ReceiverDiagnosticState? = null
    private var probe: NetworkProbe? = null
    private var probeStream = 0
    private var probeRound = 0
    private var music: MusicRound? = null
    private var musicStats: MusicStats? = null
    private var upload: ReportUpload? = null
    private val diagnosticStreams = mutableMapOf<Long, DiagnosticRecords>()
    private val networkProbe get() = negotiated and NETWORK_PROBE != 0
    private val musicTest get() = negotiated and MUSIC_TEST != 0
    private val environmentCalibration get() = negotiated and ENVIRONMENT_CALIBRATION != 0
    private val effectiveProfile: PlaybackProfile get() {
        val setup = calibration?.setup
        if (setup != null) return profile.copy(encoding = AudioEncoding.Pcm,
            targetMs = if (setup.goal == 0) calibrationBudgetTarget(setup.budget.maximum)
                else maxOf(reserveMs + 5, setup.budget.maximum / 2),
            maximumMs = setup.budget.maximum)
        return if (networkProbe || musicTest) profile.copy(encoding = AudioEncoding.Pcm) else profile
    }
    private val wantsOpus get() = effectiveProfile.encoding != AudioEncoding.Pcm
    private var budgetAccepted = false
    private var generation = 0
    private var newest: Int? = null
    private var reliableStreams = mutableMapOf<Long, ReliableRecords>()
    private val clock = ClockMapping()
    private var clockId = 0
    private var clockSent = 0L
    private var nextClock = 0L
    private var nextFeedback = 0L
    private var pending = ByteArray(0)
    private val outgoing = ArrayDeque<ByteArray>()
    private var sendOffset = 0
    private val reserveMs = profile.outputReserveMs

    fun stop(reason: Int) { end.compareAndSet(0, reason) }

    fun requestCalibration(goal: Int, seconds: Int, maximum: Int): Boolean {
        val stream = calibrationStream
        if (stream == 0 || end.get() != 0) return false
        val request = CalibrationMessage(CalibrationMessage.Kind.REQUEST, planId = stream,
            goal = goal, seconds = seconds, budget = CalibrationBudget(0, maximum))
        return runCatching { request.encode() }.isSuccess && calibrationRequest.compareAndSet(null, request)
    }

    fun run(link: PacketLink) {
        val openedAt = System.nanoTime()
        try {
            if (path == Path.Usb) {
                while (link.identity == null && end.get() == 0) {
                    if (System.nanoTime() - openedAt > 7_000_000_000L) throw IOException("Waiting for the USB computer timed out")
                    if (link.receive(10) != null) throw IOException("Unexpected USB QUIC packet before handshake")
                }
                if (end.get() != 0) return
            }

            val connectedAt = System.nanoTime()
            handle = NativeQuic.open()
            check(handle != 0L)
            while (true) {
                val now = System.nanoTime()
                if (!authenticated && now - connectedAt > 10_000_000_000L) throw IOException("Connection timed out")
                if (activeStream != 0 && !acknowledged && now >= streamSetupDeadline) throw IOException("Audio setup timed out")
                if (end.get() != 0 && !authenticated) break
                if (closeAt != 0L && (closingAcknowledged || now >= closeAt ||
                        (remoteEnd != null && outgoing.isEmpty()))) break
                val status = NativeQuic.tick(handle)
                if (status < 0) {
                    remoteEnd?.let { throw SenderStopped(it) }
                    throw EOFException("QUIC connection closed")
                }
                if (status == 1 && !verified) verifyPeer(link)
                if (verified) {
                    if (end.get() != 0 && closeAt == 0L) startClosing(now)
                    if (closeAt == 0L) periodic(now)
                    flushControl()
                }
                flushPackets(link)
                link.receive(3)?.let { NativeQuic.acceptPacket(handle, it) }
                if (verified) readIncoming()
            }
            remoteEnd?.let { throw SenderStopped(it) }
        } finally {
            if (diagnosticState?.phase == ReceiverDiagnosticPhase.Running && capture != null) {
                runCatching {
                    finishMusic(false, System.nanoTime())
                    finishCapture("interrupted", System.nanoTime())
                }
            }
            capture?.close()
            upload?.close()
            opus?.close()
            if (pairing != 0L) NativeQuic.freePairing(pairing)
            if (handle != 0L) {
                runCatching {
                    NativeQuic.end(handle)
                    flushPackets(link)
                }
                NativeQuic.free(handle)
            }
        }
    }

    private fun verifyPeer(link: PacketLink) {
        peer = spkiHash(NativeQuic.peerCertificate(handle))
        val advertised = link.identity ?: computer?.identity
        if ((advertised != null && peer.toHex() != advertised) ||
            (remembered != null && !sameIdentity(peer, remembered.spki))) {
            throw PeerMismatch()
        }
        val volumeFeatures = if (remembered != null || savePair) {
            SYSTEM_VOLUME_PERMISSIONS or (if (legacyVolumeEnabled) SYSTEM_VOLUME else 0)
        } else 0
        offered = COORDINATED or ADAPTIVE_PCM or LIVE_OPUS or volumeFeatures or
            (if (profile.mode == TransportMode.Reliable) RELIABLE else 0) or
            (if (diagnostics != null) DIAGNOSTICS_UPLOAD or NETWORK_PROBE or NETWORK_PROBE_REPEAT or MUSIC_TEST or
                COMPRESSION_MUSIC or ENVIRONMENT_CALIBRATION or ADAPTIVE_CALIBRATION else 0)
        val request = ConnectRequest.newBuilder().setFeatures(offered).setDeviceType(deviceType)
        if (remembered != null) {
            request.authMode = AuthMode.AUTH_MODE_REMEMBERED
            request.peerId = ByteString.copyFrom(remembered.peerId)
        } else {
            if (pin == null) throw TrustRejected("Enter the PIN shown on the PC")
            request.authMode = if (savePair) AuthMode.AUTH_MODE_PAIR else AuthMode.AUTH_MODE_ONE_TIME
        }
        post { setConnectRequest(request) }
        verified = true
    }

    private fun readIncoming() {
        for (id in NativeQuic.readableStreams(handle).sorted()) {
            for (batch in 0 until 16) {
                val chunk = NativeQuic.readStream(handle, id) ?: break
                val flags = chunk[0].toInt()
                val data = chunk.copyOfRange(1, chunk.size)
                if (id == 0L) {
                    if (flags != 0) throw EOFException("Control stream closed")
                    receiveControl(data)
                } else if (id and 3L == 3L && authenticated && (networkProbe || musicTest)) {
                    if (flags == 2) {
                        diagnosticStreams.remove(id)
                        reliableStreams.remove(id)
                    } else if (activeStream != 0 && (!musicTest || music != null)) {
                        if (music?.compression == false) {
                            receiveReliable(id, flags, data)
                        } else {
                            require(diagnosticStreams.size < 32 || diagnosticStreams.containsKey(id))
                            val reader = diagnosticStreams.getOrPut(id) { DiagnosticRecords(activeStream) }
                            reader.append(data) { acceptDiagnosticAudio(it, reliable = true) }
                            if (flags == 1) {
                                reader.finish()
                                diagnosticStreams.remove(id)
                            }
                        }
                    }
                } else if (id and 3L == 3L && authenticated && negotiated and RELIABLE != 0) {
                    receiveReliable(id, flags, data)
                } else {
                    throw IOException("Unexpected QUIC stream")
                }
                // quiche can release a stream immediately after returning FIN or RESET.
                if (flags != 0) break
            }
        }
        for (i in 0 until 128) {
            val packet = NativeQuic.readDatagram(handle) ?: break
            if (!authenticated) continue
            if (networkProbe || musicTest) acceptDiagnosticAudio(packet, reliable = false)
            else if (negotiated and RELIABLE == 0) acceptAudio(packet, null)
        }
    }

    private fun receiveReliable(id: Long, flags: Int, data: ByteArray) {
        if (flags == 2) {
            reliableStreams.remove(id)
            return
        }
        require(reliableStreams.size < 32 || reliableStreams.containsKey(id))
        val decoder = reliableStreams.getOrPut(id) { ReliableRecords(negotiated and COORDINATED != 0, wantsOpus) }
        decoder.append(data) { packet ->
            if (musicTest) acceptDiagnosticAudio(packet, reliable = true)
            else acceptAudio(packet, decoder.generation)
        }
        if (flags == 1) {
            decoder.finish()
            reliableStreams.remove(id)
        }
    }

    private fun receiveControl(bytes: ByteArray) {
        pending += bytes
        var offset = 0
        while (pending.size - offset >= 4) {
            val length = pending.i32(offset)
            require(length in 1..65_536) { "Invalid HearPort control frame" }
            if (pending.size - offset < length + 4) break
            val payload = ByteString.copyFrom(pending, offset + 4, length)
            dispatch(ControlEnvelope.parseFrom(payload))
            offset += length + 4
        }
        pending = pending.copyOfRange(offset, pending.size)
    }

    private fun dispatch(message: ControlEnvelope) {
        when (message.messageCase) {
            ControlEnvelope.MessageCase.PAIR_SPAKE_A -> {
                require(!authenticated && pairing == 0L && !confirmed && remembered == null && pin != null)
                val point = ByteArray(65)
                val bytes = pin.encodeToByteArray()
                pairing = try { NativeQuic.beginPairing(bytes, peer, point) } finally { bytes.fill(0) }
                require(pairing != 0L)
                confirmation = NativeQuic.finishPairing(pairing, message.pairSpakeA.spakePA.toByteArray())
                    ?: throw TrustRejected("Pairing could not be completed")
                post { setPairSpakeB(PairSpakeB.newBuilder().setSpakePB(ByteString.copyFrom(point))) }
            }
            ControlEnvelope.MessageCase.PAIR_CONFIRM_A -> {
                val reply = confirmation
                if (pairing == 0L || reply == null || !NativeQuic.verifyPairing(pairing, message.pairConfirmA.confirmation.toByteArray())) {
                    throw TrustRejected("Pairing confirmation failed. Check the PC PIN.")
                }
                confirmed = true
                post { setPairConfirmB(PairConfirmB.newBuilder().setConfirmation(ByteString.copyFrom(reply))) }
                confirmation = null
                NativeQuic.freePairing(pairing)
                pairing = 0
            }
            ControlEnvelope.MessageCase.PAIR_CREDENTIAL -> {
                require(confirmed && savePair && !credentialDelivered && !authenticated)
                val received = message.pairCredential
                val credential = Credential(peer, received.peerId.toByteArray(), received.pairSecret.toByteArray())
                val selected = computer?.copy(identity = credential.id) ?: Computer("USB PC", "", identity = credential.id)
                onPaired(credential, selected)
                credentialDelivered = true
            }
            ControlEnvelope.MessageCase.AUTH_CHALLENGE -> {
                val saved = remembered ?: throw TrustRejected("Unexpected remembered-device challenge")
                require(!authenticated && !challengeAnswered)
                val mac = saved.mac(message.authChallenge.nonce.toByteArray())
                post { setAuthResponse(AuthResponse.newBuilder().setPeerId(ByteString.copyFrom(saved.peerId))
                    .setMac(ByteString.copyFrom(mac))) }
                challengeAnswered = true
            }
            ControlEnvelope.MessageCase.SESSION_READY -> {
                require(!authenticated && (challengeAnswered || (confirmed && (!savePair || credentialDelivered))))
                negotiated = message.sessionReady.features and (offered or
                    (if (offered and DIAGNOSTICS_UPLOAD != 0) TIMED_DIAGNOSTICS else 0))
                if (!networkProbe && !musicTest && profile.mode == TransportMode.Reliable && negotiated and RELIABLE == 0) {
                    throw IOException("The PC did not accept Reliable Audio")
                }
                if (wantsOpus && (negotiated and LIVE_OPUS == 0 || negotiated and COORDINATED == 0)) {
                    throw IOException("The PC did not accept Opus")
                }
                authenticated = true
                if (negotiated and DIAGNOSTICS_UPLOAD != 0) {
                    val report = diagnostics?.pending(peer)
                    if (report == null) sendReceiverReady() else startUpload(report, null)
                }
            }
            ControlEnvelope.MessageCase.START_STREAM -> prepareStream(message.startStream.streamId)
            ControlEnvelope.MessageCase.AUDIO_SETUP -> {
                val setup = message.audioSetup
                val selected = effectiveProfile
                require(authenticated && activeStream != 0 && !acknowledged && setup.streamId == activeStream &&
                    setup.targetMs == selected.targetMs && setup.maximumMs == selected.maximumMs &&
                    setup.outputReserveMs == reserveMs && setup.audioCodec == (if (wantsOpus) 1 else 0) &&
                    setup.audioBitrate == selected.encoding.bitrate &&
                    setup.audioFrameCount == (if (wantsOpus) profile.opusFrames else 0))
                budgetAccepted = true
                acknowledgeWhenReady()
            }
            ControlEnvelope.MessageCase.CLOCK_RESPONSE -> {
                val response = message.clockResponse
                if (authenticated && clockSent != 0L && response.requestId == clockId && response.localSentNs == clockSent) {
                    val now = System.nanoTime()
                    val accepted = clock.observe(clockSent, response.remoteReceivedNs, response.remoteSentNs, now)
                    capture?.clock(clockSent, response.remoteReceivedNs, response.remoteSentNs, now, accepted, clock.uncertainty())
                    if (accepted) {
                        onRoundTrip(now - clockSent - (response.remoteSentNs - response.remoteReceivedNs))
                        acknowledgeWhenReady()
                    }
                    clockSent = 0
                }
            }
            ControlEnvelope.MessageCase.DIAGNOSTICS_START -> startDiagnostic(message.diagnosticsStart)
            ControlEnvelope.MessageCase.DIAGNOSTICS_END -> endDiagnostic(message.diagnosticsEnd)
            ControlEnvelope.MessageCase.DIAGNOSTICS_REPORT_RECEIVED -> confirmUpload(message.diagnosticsReportReceived.sessionId)
            ControlEnvelope.MessageCase.PROBE_MANIFEST -> handleManifest(message.probeManifest)
            ControlEnvelope.MessageCase.SYSTEM_VOLUME_REQUEST -> {
                val reportsPermission = negotiated and SYSTEM_VOLUME_PERMISSIONS != 0
                require(authenticated && (reportsPermission || negotiated and SYSTEM_VOLUME != 0))
                val request = message.systemVolumeRequest
                val desired = if (request.hasVolumePercent()) request.volumePercent else null
                require(desired == null || desired in 0..100)
                val response = SystemVolumeReport.newBuilder().setRequestId(request.requestId)
                val actual = volume(desired)
                if (reportsPermission) response.canAdjust = actual?.adjustable == true
                if (actual != null && (reportsPermission || actual.adjustable)) {
                    response.volumePercent = actual.percent
                }
                post { setSystemVolumeReport(response) }
            }
            ControlEnvelope.MessageCase.SESSION_END -> {
                require(authenticated)
                require(message.sessionEnd.reason in 1..3)
                remoteEnd = message.sessionEnd.reason
                post { setSessionEndAck(SessionEndAck.getDefaultInstance()) }
                closeAt = System.nanoTime() + CLOSE_WAIT
            }
            ControlEnvelope.MessageCase.SESSION_END_ACK -> {
                require(authenticated && closeAt != 0L)
                closingAcknowledged = true
            }
            ControlEnvelope.MessageCase.ERROR -> {
                val error = message.error
                val details = error.message.take(180).ifBlank { "The PC refused the connection" }
                if (error.code in listOf(ErrorCode.ERROR_CODE_AUTH_FAILED, ErrorCode.ERROR_CODE_PAIRING_CLOSED)) {
                    throw TrustRejected(details)
                }
                throw IOException(details)
            }
            else -> throw IOException("Unexpected HearPort control message")
        }
    }

    private fun prepareStream(id: Int) {
        require(authenticated && id != 0 && (diagnosticId == null || diagnosticStream == id))
        require(!networkProbe || (diagnosticStream == id && (calibration != null || probeStream == id)))
        val selected = effectiveProfile
        require(selected.targetMs in (reserveMs + 1)..selected.maximumMs)
        activeStream = id
        streamSetupDeadline = System.nanoTime() + 4_000_000_000L
        acknowledged = false
        readyNotified = false
        budgetAccepted = false
        opus?.close()
        opus = if (wantsOpus) OpusPlayout(profile, ::emitAudio) else null
        generation = 0
        newest = null
        if (negotiated and COORDINATED == 0) {
            budgetAccepted = true
            acknowledgeWhenReady()
            return
        }
        clock.clear()
        nextClock = 0
        post { setAudioSetup(AudioSetup.newBuilder().setStreamId(id).setTargetMs(selected.targetMs)
            .setMaximumMs(selected.maximumMs).setOutputReserveMs(reserveMs)
            .apply { if (wantsOpus) setAudioCodec(1).setAudioBitrate(selected.encoding.bitrate).setAudioFrameCount(selected.opusFrames) }) }
    }

    private fun acknowledgeWhenReady() {
        if (activeStream == 0 || acknowledged || !budgetAccepted ||
            (negotiated and COORDINATED != 0 && clock.toLocal(0) == null)) return
        post { setStartStreamAck(StartStreamAck.newBuilder().setStreamId(activeStream)) }
        acknowledged = true
        if (negotiated and ADAPTIVE_CALIBRATION != 0 &&
            negotiated and (TIMED_DIAGNOSTICS or NETWORK_PROBE or MUSIC_TEST) == 0) calibrationStream = activeStream
    }

    private fun periodic(now: Long) {
        if (!authenticated) return
        pumpReport(now)
        calibrationRequest.get()?.takeIf { calibrationStream != 0 }?.let {
            calibrationStream = 0
            sendManifest(it)
        }
        opus?.advance(now)
        if (negotiated and COORDINATED != 0 && activeStream != 0 && now >= nextClock) {
            clockId = if (clockId == Int.MAX_VALUE) 1 else clockId + 1
            clockSent = now
            nextClock = now + if (acknowledged) 1_000_000_000L else 250_000_000L
            post { setClockRequest(ClockRequest.newBuilder().setRequestId(clockId).setLocalSentNs(now)) }
        }
        if (diagnosticState?.phase == ReceiverDiagnosticPhase.Running && networkProbe && acknowledged) {
            val currentProbe = probe
            val probeProgress = currentProbe?.tick(now, effectiveProfile)
            if (currentProbe != null && probeRound != currentProbe.roundNumber) {
                probeRound = currentProbe.roundNumber
                diagnosticState?.let { publishDiagnostic(it.copy(round = probeRound, rounds = currentProbe.roundCount)) }
            }
            if (now >= nextFeedback) {
                nextFeedback = now + 40_000_000L
                val derived = calibration?.feedback(now)
                when {
                    derived != null && derived.reliable -> sendProgress(derived.generation, derived.sequence,
                        derived.bufferedMs, now, derived.playedSourceFrame)
                    probeProgress != null -> sendProgress(probeProgress.generation, probeProgress.sequence,
                        probeProgress.bufferedMs, now, probeProgress.source)
                }
            }
            if (now >= nextCalibrationProgress) {
                nextCalibrationProgress = now + 1_000_000_000L
                calibration?.let { onCalibrationProgress(it.progress(now)) }
            }
        } else if (acknowledged && (if (musicTest) music?.reliable == true else negotiated and RELIABLE != 0) &&
            generation != 0 && now >= nextFeedback) {
            nextFeedback = now + 40_000_000L
            sendProgress(generation, newest, metrics().bufferedMs, now)
        }
    }

    private fun sendProgress(generation: Int, sequence: Int?, bufferedMs: Int, now: Long, sourceFrame: Long? = null) {
        val progress = AudioProgress.newBuilder().setStreamId(activeStream).setGeneration(generation)
            .setFeedbackAtNs(clock.toRemote(now) ?: now).setBufferedMs(bufferedMs)
        sequence?.let { progress.latestReceivedSequence = it }
        sourceFrame?.let { progress.playedSourceFrame = it }
        post { setAudioProgress(progress) }
    }

    private fun calibrationBudgetTarget(cap: Int): Int =
        listOf(cap * 2, cap * 3, (cap - 5) * 4).map { ((it + 19) / 20) * 5 }
            .firstOrNull { it > reserveMs && it + 5 <= cap }
            ?: throw IOException("The calibration delay is too short for this audio output")

    private fun publishDiagnostic(state: ReceiverDiagnosticState) {
        diagnosticState = state
        onDiagnosticState(state)
    }

    private fun startDiagnostic(start: DiagnosticsStart) {
        val store = requireNotNull(diagnostics)
        require(authenticated && negotiated and DIAGNOSTICS_UPLOAD != 0 && diagnosticId == null && upload == null &&
            start.sessionId.size() == 16 && start.streamId != 0 && start.durationSeconds in 60..86_400)
        require(!networkProbe || (calibration?.setup?.planId ?: probeStream) == start.streamId)
        val kind = when {
            environmentCalibration -> ReceiverDiagnosticKind.Calibration
            networkProbe -> ReceiverDiagnosticKind.Network
            musicTest -> ReceiverDiagnosticKind.Music
            else -> ReceiverDiagnosticKind.Timed
        }
        val now = System.nanoTime()
        diagnosticId = start.sessionId
        diagnosticStream = start.streamId
        if ((calibration?.setup?.goal ?: 0) == 0) {
            capture = store.begin(peer, start.sessionId, start.streamId, start.durationSeconds, path, kind, now)
        }
        publishDiagnostic(ReceiverDiagnosticState(kind, ReceiverDiagnosticPhase.Running,
            now + start.durationSeconds * 1_000_000_000L))
    }

    private fun handleManifest(manifest: ProbeManifest) {
        require(authenticated && negotiated and COORDINATED != 0 && manifest.streamId != 0)
        val bytes = manifest.manifest.toByteArray()
        val now = System.nanoTime()
        if (environmentCalibration) {
            require(networkProbe)
            val message = CalibrationMessage.decode(bytes)
            require(manifest.streamId == message.planId)
            when (message.kind) {
                CalibrationMessage.Kind.SETUP -> {
                    require(calibration == null && diagnosticId == null &&
                        (message.goal == 0 || negotiated and ADAPTIVE_CALIBRATION != 0))
                    if (message.goal == 0) calibrationBudgetTarget(message.budget.maximum)
                    else require(message.budget.maximum >= reserveMs + 20)
                    calibration = CalibrationSession(message, reserveMs, profile.mode == TransportMode.Reliable)
                }
                CalibrationMessage.Kind.ROUND -> {
                    val active = requireNotNull(calibration)
                    require(diagnosticStream == manifest.streamId && acknowledged)
                    sendManifest(active.begin(message, now))
                    onCalibrationProgress(active.progress(now))
                }
                CalibrationMessage.Kind.ANALYZE -> {
                    val active = requireNotNull(calibration)
                    require(diagnosticStream == manifest.streamId && acknowledged)
                    sendManifest(active.analyze(now) { done, total ->
                        if (done == total || done % 20 == 0) {
                            sendManifest(CalibrationMessage(CalibrationMessage.Kind.PROGRESS, planId = message.planId,
                                completed = done, total = total))
                        }
                    })
                }
                else -> throw IOException("Unexpected calibration message")
            }
        } else if (musicTest) {
            require(diagnosticStream == manifest.streamId && acknowledged && !networkProbe)
            val round = MusicRound.decode(bytes)
            val previous = music
            require(round.index == (previous?.index ?: 0) + 1 &&
                (previous == null || round.generation - previous.generation > 0) &&
                (!round.compression || negotiated and COMPRESSION_MUSIC != 0))
            finishMusic(true, now)
            music = round
            musicStats = MusicStats(round, now)
            generation = round.generation
            newest = null
            readyNotified = false
            val musicProfile = effectiveProfile.copy(
                mode = if (round.reliable) TransportMode.Reliable else TransportMode.Datagram,
                encoding = round.encoding, opusFrames = round.frames,
            )
            opus = if (round.bitrate != 0) OpusPlayout(
                musicProfile,
                ::emitMusicBlock, firstSequence = round.first, sequenceEnd = round.first + round.seconds * 400,
                onDecode = { time, frames, decoded ->
                    musicStats?.decoded(time, frames, decoded)
                },
            ) else null
            diagnosticState?.let { publishDiagnostic(it.copy(round = round.index, rounds = round.count,
                endsAtNs = now + round.seconds * 1_000_000_000L, musicProfile = musicProfile)) }
            sendReceiverReady()
        } else {
            require(networkProbe && negotiated and NETWORK_PROBE_REPEAT != 0 && probe == null && diagnosticId == null)
            probe = NetworkProbe.decode(bytes)
            probeStream = manifest.streamId
        }
    }

    private fun sendManifest(message: CalibrationMessage) = post {
        setProbeManifest(ProbeManifest.newBuilder().setStreamId(message.planId)
            .setManifest(ByteString.copyFrom(message.encode())))
    }

    private fun endDiagnostic(end: DiagnosticsEnd) {
        require(authenticated && diagnosticId == end.sessionId && diagnosticStream != 0 && end.reason != 0)
        val state = requireNotNull(diagnosticState)
        val now = System.nanoTime()
        val activeCalibration = calibration
        val reason = end.reason
        diagnosticStream = 0
        acknowledged = false
        activeStream = 0
        finishMusic(reason == 1, now)
        if (activeCalibration != null) {
            val result = activeCalibration.finish(now, reason == 1)
            if (activeCalibration.setup.goal != 0) {
                val setup = activeCalibration.setup
                sendManifest(CalibrationMessage(CalibrationMessage.Kind.COMPLETE, planId = setup.planId, goal = setup.goal))
                calibration = null
                diagnosticId = null
                onCalibrationResult(result)
                publishDiagnostic(state.copy(phase = ReceiverDiagnosticPhase.Complete, reason = reason))
                return
            }
            calibrationResult = result
        }
        val report = finishCapture(if (reason == 1) "duration_expired" else "sender_reason_$reason", now)
        startUpload(report, reason)
    }

    private fun finishCapture(reason: String, now: Long): ReceiverDiagnostics.Report {
        val recording = requireNotNull(capture)
        val extra = calibrationResult?.reportSections ?: probe?.reportRounds().orEmpty()
        return try {
            recording.finish(reason, now, effectiveProfile, metrics(), extra, probe?.reportPlayback().orEmpty())
        } finally {
            recording.close()
            capture = null
        }
    }

    private fun sendReceiverReady() = post { setReceiverReady(ReceiverReady.getDefaultInstance()) }

    private class ReportUpload(
        val report: ReceiverDiagnostics.Report,
        val reason: Int?,
        val source: InputStream,
        var deadline: Long,
    ) {
        val chunks = (report.size + REPORT_CHUNK_BYTES - 1) / REPORT_CHUNK_BYTES
        var index = 0
        var endSent = false
        private var closed = false
        fun close() {
            if (!closed) source.close()
            closed = true
        }
    }

    private fun startUpload(report: ReceiverDiagnostics.Report, reason: Int?) {
        require(upload == null)
        val sending = ReportUpload(report, reason, report.file.inputStream().buffered(),
            System.nanoTime() + REPORT_TIMEOUT)
        upload = sending
        diagnosticState?.let { publishDiagnostic(it.copy(phase = ReceiverDiagnosticPhase.Uploading, reason = reason ?: 0)) }
        post { setDiagnosticsReportStart(DiagnosticsReportStart.newBuilder().setSessionId(report.id)
            .setFormatVersion(1).setTotalBytes(report.size).setChunkCount(sending.chunks)) }
    }

    private fun pumpReport(now: Long) {
        val sending = upload ?: return
        if (now >= sending.deadline) throw IOException("Diagnostic report upload timed out")
        if (sending.endSent || outgoing.size >= 4) return
        sending.deadline = now + REPORT_TIMEOUT
        if (sending.index == sending.chunks) {
            sending.close()
            post { setDiagnosticsReportEnd(DiagnosticsReportEnd.newBuilder().setSessionId(sending.report.id)) }
            sending.endSent = true
            return
        }
        val length = minOf(REPORT_CHUNK_BYTES, sending.report.size - sending.index * REPORT_CHUNK_BYTES)
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = sending.source.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("The pending diagnostic report is incomplete")
            offset += count
        }
        val index = sending.index++
        post { setDiagnosticsReportChunk(DiagnosticsReportChunk.newBuilder().setSessionId(sending.report.id)
            .setChunkIndex(index).setChunkData(ByteString.copyFrom(bytes))) }
    }

    private fun confirmUpload(id: ByteString) {
        val sent = requireNotNull(upload)
        require(authenticated && sent.endSent && sent.report.id == id)
        requireNotNull(diagnostics).acknowledge(sent.report)
        upload = null
        if (sent.reason == null) {
            val next = diagnostics.pending(peer)
            if (next == null) sendReceiverReady() else startUpload(next, null)
            return
        }
        calibrationResult?.let(onCalibrationResult)
        calibrationResult = null
        diagnosticId = null
        diagnosticState?.let { publishDiagnostic(it.copy(phase = ReceiverDiagnosticPhase.Complete, reason = sent.reason)) }
    }

    private fun acceptDiagnosticAudio(packet: ByteArray, reliable: Boolean) {
        if (closeAt != 0L || end.get() != 0 || !acknowledged ||
            packet.size !in 33..1024 || packet.i32(0) != activeStream) return
        val now = System.nanoTime()
        val timestamp = clock.toLocal(packet.i64(16))
        if (networkProbe) {
            val active = calibration
            if (active != null) {
                active.receive(packet, timestamp, now, clock.uncertainty() ?: 0L)
                capture?.packet(packet, now, timestamp, clock.uncertainty(), "accepted", 0)
            } else if (probe?.receive(packet, timestamp, now, reliable, effectiveProfile) == true) {
                capture?.packet(packet, now, timestamp, clock.uncertainty(), "accepted", 0)
            }
            return
        }
        val round = music ?: return
        if (round.reliable != reliable || packet.i32(4) != round.generation) return
        val stats = requireNotNull(musicStats)
        stats.packets++
        stats.wireBytes += packet.size + (if (reliable && round.compression) 2 else 0)
        if (!round.valid(packet) || timestamp == null) {
            stats.invalid++
            return
        }
        val selected = effectiveProfile
        val deadline = timestamp + (selected.maximumMs - reserveMs) * 1_000_000L
        val sequence = packet.i32(8)
        stats.received++
        if (newest?.let { sequence - it > 0 } != false) newest = sequence
        if (deadline <= now) {
            stats.late++
            return
        }
        val sample = round.frames / 120
        if (stats.seen[sequence / sample - round.first / sample]) return
        stats.seen.set(sequence / sample - round.first / sample)
        if (sequence % 16 == 0) capture?.packet(packet, now, timestamp, clock.uncertainty(), "accepted", metrics().bufferedMs)
        if (round.bitrate != 0) {
            opus?.accept(packet, timestamp)
        } else {
            val started = System.nanoTime()
            val block = if (round.profile == 1) {
                val input = ByteBuffer.wrap(packet, 32, 480).order(ByteOrder.LITTLE_ENDIAN)
                AudioBlock(sequence, FloatArray(240) { input.short / 32768f }, deadline)
            } else pcmBlock(packet, 32, sequence, deadline)
            stats.decoded(System.nanoTime() - started, 0, true)
            emitMusicBlock(block)
        }
    }

    private fun emitMusicBlock(block: AudioBlock) {
        musicStats?.let { it.coverage.set(block.sequence - it.round.first) }
        emitAudio(block)
    }

    private fun finishMusic(complete: Boolean, now: Long) {
        val stats = musicStats ?: return
        opus?.close()
        opus = null
        musicStats = null
        if (stats.round.compression) capture?.compressionSummary(stats.summary(activeStream.takeIf { it != 0 }
            ?: capture?.stream ?: 0, complete, now, effectiveProfile))
    }

    private fun acceptAudio(packet: ByteArray, sourceGeneration: Int?) {
        if (closeAt != 0L || end.get() != 0 || !acknowledged || packet.size < 8 || packet.i32(0) != activeStream) return
        val timed = negotiated and COORDINATED != 0
        val currentGeneration: Int
        val sequence: Int
        val block = if (timed) {
            if (packet.size !in 33..1024) return
            val now = System.nanoTime()
            val timestamp = clock.toLocal(packet.i64(16))
            if (timestamp == null) {
                capture?.packet(packet, now, null, null, "clock_unavailable", metrics().bufferedMs, timed)
                return
            }
            val deadline = timestamp + (profile.maximumMs - reserveMs) * 1_000_000L
            if (deadline <= now) {
                capture?.packet(packet, now, timestamp, clock.uncertainty(), "late", metrics().bufferedMs, timed)
                return
            }
            currentGeneration = packet.i32(4)
            sequence = packet.i32(8)
            if (wantsOpus) {
                if (currentGeneration == 0 || packet.u16(14) != 5 || packet.u16(12) != profile.opusFrames) return
                if (generation != 0 && currentGeneration - generation < 0) return
                if (currentGeneration != generation) {
                    if (generation != 0) readyNotified = false
                    newest = null
                }
                generation = currentGeneration
                if (newest?.let { sequence - it > 0 } != false) newest = sequence
                capture?.packet(packet, now, timestamp, clock.uncertainty(), "accepted", metrics().bufferedMs, timed)
                opus?.accept(packet, timestamp)
                return
            }
            capture?.packet(packet, now, timestamp, clock.uncertainty(), "accepted", metrics().bufferedMs, timed)
            runCatching { timedPcm(packet, deadline) }.getOrNull() ?: return
        } else {
            if (packet.size != AUDIO_BYTES) return
            currentGeneration = sourceGeneration ?: 1
            sequence = packet.i32(4)
            capture?.packet(packet, System.nanoTime(), null, null, "accepted", metrics().bufferedMs, timed)
            pcmBlock(packet, 8, sequence)
        }
        if (currentGeneration == 0 || (generation != 0 && currentGeneration - generation < 0)) return
        if (generation != currentGeneration) {
            if (generation != 0) readyNotified = false
            generation = currentGeneration
            newest = null
        }
        if (newest?.let { sequence - it > 0 } != false) newest = sequence
        emitAudio(block)
    }

    private fun emitAudio(block: AudioBlock) {
        if (!readyNotified) {
            onReady()
            readyNotified = true
        }
        onAudio(block)
    }

    private fun startClosing(now: Long) {
        post { setSessionEnd(SessionEnd.newBuilder().setReason(end.get())) }
        closeAt = now + CLOSE_WAIT
    }

    private fun post(content: ControlEnvelope.Builder.() -> Unit) {
        val payload = ControlEnvelope.newBuilder().apply(content).build().toByteArray()
        check(outgoing.size < 64) { "HearPort control queue is full" }
        outgoing.addLast(ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array())
    }

    private fun flushControl() {
        while (outgoing.isNotEmpty()) {
            val next = outgoing.first()
            val written = NativeQuic.writeControl(handle, next, sendOffset)
            if (written < 0) throw IOException("Could not write the control stream")
            if (written == 0) return
            sendOffset += written
            if (sendOffset == next.size) {
                outgoing.removeFirst()
                sendOffset = 0
            }
        }
    }

    private fun flushPackets(link: PacketLink) {
        repeat(128) { link.send(NativeQuic.nextPacket(handle) ?: return) }
    }

    private companion object {
        const val DIAGNOSTICS_UPLOAD = 1
        const val RELIABLE = 2
        const val NETWORK_PROBE = 4
        const val NETWORK_PROBE_REPEAT = 8
        const val COORDINATED = 16
        const val MUSIC_TEST = 32
        const val ENVIRONMENT_CALIBRATION = 64
        const val TIMED_DIAGNOSTICS = 128
        const val COMPRESSION_MUSIC = 256
        const val LIVE_OPUS = 512
        const val ADAPTIVE_CALIBRATION = 1024
        const val SYSTEM_VOLUME = 2048
        const val ADAPTIVE_PCM = 4096
        const val SYSTEM_VOLUME_PERMISSIONS = 8192
        const val CLOSE_WAIT = 250_000_000L
        const val REPORT_CHUNK_BYTES = 60 * 1024
        const val REPORT_TIMEOUT = 30_000_000_000L
    }
}
