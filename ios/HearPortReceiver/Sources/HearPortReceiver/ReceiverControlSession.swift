#if canImport(Network) && os(iOS)
import Foundation
import Network

public final class ReceiverControlSession {
    public let receiver: HearPortReceiver
    public let transport: HearPortQuicTransport
    private let diagnostics: HearPortDiagnostics
    private let audioMode: AudioTransportMode
    private let deviceType: ReceiverDeviceType

    public var onSessionEnded: ((UInt32) -> Void)?
    private var ending = false
    public var onAuthenticated: ((Data, UInt32) -> Void)?
    public var onDiagnosticSessionStarted: (() -> Void)?
    private var deferActivation = false
    private var activated = false
    public var onReady: (() -> Void)?
    var onSystemVolumeRequest: ((UInt32?, @escaping (UInt32?) -> Void) -> Void)?
    public var onAudioFormat: ((AudioStreamFormat) -> Void)?
    public var onError: ((String) -> Void)?
    public var onAuthenticationRejected: ((String) -> Void)?
    var pairedCredential: RememberedCredential? { credential }
    private var endCompletion: (() -> Void)?
    public var onTransportState: ((QuicReceiverState) -> Void)?
    public var onDiagnosticReportReceived: ((UInt32) -> Void)?
    public var onDiagnosticReportSending: (() -> Void)?
    var onMusicTestRound: ((MusicTestRound) -> Void)?
    private(set) var musicTestRound: MusicTestRound?
    var onCalibrationProgress: ((CalibrationProgressSnapshot) -> Void)?
    var onAdaptiveCalibrationResult: ((AdaptiveCalibrationResult) -> Void)?
    private var adaptiveCalibration: AdaptiveCalibrationSession?
    private var lastAdaptiveProgress: UInt64 = 0
    var onCalibrationResult: ((CalibrationResult) -> Void)?
    var calibrationContext: (() -> CalibrationContext)?
    var prepareCalibrationOutputReserve: (() throws -> Double)?
    private var calibration: EnvironmentCalibrationSession?
    var isEnvironmentCalibration: Bool { (peerFeatures & ControlFeature.environmentCalibration) != 0 }
    func interruptCalibration(forOutputChange: Bool = false) {
        adaptiveCalibration?.cancel()
        if !forOutputChange || calibration?.hasStarted == true { calibration?.cancel() }
    }
    var isMusicTest: Bool { (peerFeatures & ControlFeature.musicTest) != 0 }

    private let provider: any Spake2Provider
    private let keychain: KeychainRememberedCredentialStore
    private let debugSessionDiagnostics: DebugSessionDiagnostics
    private let debugReportTransfer: DebugReportTransfer
    private let debugQueue = DispatchQueue(
        label: "com.hearport.receiver.debug-report",
        qos: .utility
    )
    private var decoder = ControlFrameDecoder()
    private var mode: AuthMode = .oneTime
    private var pin: String?
    private var credential: RememberedCredential?
    private var pendingCredential: RememberedCredential?
    private var windowsSPKIHash: Data?
    private var spakeOutput: Spake2Output?
    private var connectSent = false
    private var ready = false
    private var activeAudioStreamID: UInt32?
    private var calibrationRequestPending = false
    private var readyGate = ReceiverReadyGate()
    private var peerFeatures: UInt32 = 0
    public var preparePlayoutBudget: (() throws -> PlayoutBudget)?
    public var requestedBudget = try! PlayoutBudget(targetMilliseconds: 50,
        maximumMilliseconds: 100, outputReserveMilliseconds: 10)
    public var requestedFormat: AudioStreamFormat = .pcm
    public private(set) var activeFormat: AudioStreamFormat = .pcm
    private let clockLock = NSLock()
    private var clockTimer: DispatchSourceTimer?
    private var clockRequestID: UInt32 = 0
    private var clockSentAt: UInt64 = 0
    private var pendingStreamAck: UInt32?
    private var budgetAccepted = false
    private var clockAccepted = false
    private let probeModeLock = NSLock()
    private var probeMode = false
    public var isNetworkProbe: Bool {
        probeModeLock.lock()
        defer { probeModeLock.unlock() }
        return probeMode
    }

    private func setNetworkProbe(_ enabled: Bool) {
        probeModeLock.lock()
        probeMode = enabled
        probeModeLock.unlock()
    }
    private var activeDebugSessionID: Data?
    private var activeDebugStreamID: UInt32?
    private var pendingReportSessionID: Data?
    private var debugEndReason: UInt32?
    private var pairConfirmationVerified = false
    private var rememberedResponseSent = false

    public init(
        receiver: HearPortReceiver,
        transport: HearPortQuicTransport? = nil,
        audioMode: AudioTransportMode = .datagram,
        deviceType: ReceiverDeviceType = .unspecified,
        provider: any Spake2Provider = UnavailableSpake2Provider(),
        keychain: KeychainRememberedCredentialStore = KeychainRememberedCredentialStore()
    ) {
        self.receiver = receiver
        self.transport = transport ?? HearPortQuicTransport(diagnostics: receiver.diagnostics,
                                                           audioMode: audioMode)
        self.audioMode = audioMode
        self.deviceType = deviceType
        diagnostics = receiver.diagnostics
        self.provider = provider
        self.keychain = keychain
        debugSessionDiagnostics = receiver.debugSessionDiagnostics
        debugReportTransfer = receiver.debugSessionDiagnostics.reportTransfer
        self.transport.onProbePacket = { [weak self] data, receivedAt, bytes, count in
            guard let self else { return }
            let record = try? TimedAudioRecord(encoded: data)
            let mapped = record.flatMap { self.receiver.mappedCapture($0, at: receivedAt) }
            if let adaptive = self.adaptiveCalibration, let record {
                adaptive.receive(record, captured: mapped?.0, uncertainty: mapped?.1 ?? 0, at: receivedAt)
                self.transport.noteProbeGeneration(record.generation)
                return
            }
            self.debugSessionDiagnostics.recordProbePacket(data, receivedAt: receivedAt,
                callbackBytes: bytes, callbackPackets: count,
                mappedCapturedAt: mapped?.0, uncertainty: mapped?.1 ?? 0)
            if let record { self.transport.noteProbeGeneration(record.generation) }
        }
        self.transport.onProbeTick = { [weak self] at in
            guard let self else { return }
            if let adaptive = self.adaptiveCalibration {
                adaptive.tick(at: at, uncertainty: self.receiver.clockUncertainty)
                if at >= self.lastAdaptiveProgress && at - self.lastAdaptiveProgress >= 500_000_000 {
                    self.lastAdaptiveProgress = at
                    self.onCalibrationProgress?(adaptive.progress())
                }
                return
            }
            if let request = self.debugSessionDiagnostics.tickProbe(at: at, roundTrip: self.receiver.estimatedRoundTrip, uncertainty: self.receiver.clockUncertainty) {
                self.send(request)
            }
        }
        self.transport.onProbeHeartbeat = { [weak self] at, scheduledAt in
            self?.debugSessionDiagnostics.recordProbeHeartbeat(at: at, scheduledAt: scheduledAt)
        }
        self.transport.onAudioDatagram = { [weak self] data in
            guard let self else { return }
            if self.activeFormat.opus && !self.isMusicTest && !self.isNetworkProbe {
                guard let record = try? TimedAudioRecord(encoded: data) else { return }
                self.receiver.receiveLiveRecord(record)
            } else if self.musicTestRound?.isCompressionTest == true {
                guard let record = try? TimedAudioRecord(encoded: data) else { return }
                self.receiver.receiveMusicRecord(record)
            } else if (self.peerFeatures & ControlFeature.coordinatedAudio) != 0 {
                guard let record = try? TimedAudioRecord(encoded: data) else { return }
                _ = self.receiver.receiveTimedRecord(record)
            } else {
                _ = self.receiver.receiveDatagram(data)
            }
        }
        self.transport.onReliableAudioGeneration = { [weak receiver] streamID, generation in
            receiver?.beginReliableGeneration(streamID, generation: generation) ?? false
        }
        self.transport.audioProgressTiming = { [weak self] in
            guard let self, let timing = self.receiver.progressTiming() else { return nil }
            if self.isNetworkProbe, let progress = self.adaptiveCalibration?.feedback() ?? self.debugSessionDiagnostics.probeProgress() {
                return AudioProgressTiming(playedSourceFrame: progress.played,
                    generatedAt: timing.generatedAt, bufferedMilliseconds: progress.buffered)
            }
            return timing
        }
        self.transport.onControlData = { [weak self] data in
            self?.receiveControlBytes(data)
        }
        self.transport.onControlStreamCreated = { [weak self] in
            self?.sendConnectIfPossible()
        }
        self.transport.onStateChange = { [weak self] state in
            guard let self else { return }
            if state == .closed || state == .failed {
                self.receiver.endMusicRound(reason: "transport_\(state)")
            }
            self.diagnostics.log(
                .info,
                category: .transport,
                message: "session_transport_state",
                fields: ["event": "session_transport_state", "state": "\(state)"]
            )
            self.onTransportState?(state)
            if state == .ready {
                self.sendConnectIfPossible()
            } else if state == .failed || state == .closed {
                self.adaptiveCalibration?.cancel()
                self.calibration?.cancel()
                self.stopClockUpdates()
                if self.debugSessionDiagnostics.isRecording {
                    let reason = state == .closed ? "connection_closed" : "connection_failed"
                    self.debugQueue.async { [weak self] in
                        guard let self, self.debugSessionDiagnostics.isRecording else { return }
                        do {
                            _ = try self.debugSessionDiagnostics.persistPartial(reason: reason)
                        } catch {
                            self.logDebugReportFailure(error, event: "partial_report_persist_failed")
                        }
                    }
                }
                self.ready = false
                self.readyGate = ReceiverReadyGate()
                self.activeAudioStreamID = nil
                self.calibrationRequestPending = false
                self.connectSent = false
                self.pairConfirmationVerified = false
                self.rememberedResponseSent = false
                self.activeDebugSessionID = nil
                self.activeDebugStreamID = nil
                self.setNetworkProbe(false)
                self.receiver.resetForConnection()
            }
        }
        diagnostics.log(
            .debug,
            category: .control,
            message: "control_session_initialized",
            fields: ["event": "control_session_initialized"]
        )
    }

    public func connect(
        host: String,
        port: UInt16 = HearPortQuicTransport.defaultPort,
        mode: AuthMode,
        pin: String? = nil,
        rememberedCredential: RememberedCredential? = nil,
        endpoint: NWEndpoint? = nil,
        deferActivation: Bool = false
    ) {
        self.mode = mode
        self.deferActivation = deferActivation
        self.activated = false
        self.ending = false
        self.pin = pin
        self.connectSent = false
        self.ready = false
        self.activeAudioStreamID = nil
        self.calibrationRequestPending = false
        self.readyGate = ReceiverReadyGate()
        self.peerFeatures = 0
        self.activeFormat = .pcm
        self.musicTestRound = nil
        stopClockUpdates()
        debugSessionDiagnostics.configureProbePlan(nil)
        debugSessionDiagnostics.configureCalibration(nil)
        calibration = nil
        adaptiveCalibration = nil
        setNetworkProbe(false)
        self.activeDebugSessionID = nil
        self.activeDebugStreamID = nil
        self.pendingReportSessionID = nil
        self.debugEndReason = nil
        self.decoder = ControlFrameDecoder()
        self.spakeOutput = nil
        self.pendingCredential = nil
        self.pairConfirmationVerified = false
        self.rememberedResponseSent = false
        receiver.resetForConnection()
        diagnostics.log(
            .info,
            category: .control,
            message: "connect_started",
            fields: [
                "event": "connect_started",
                "host": host,
                "port": "\(port)",
                "auth_mode": "\(mode)"
            ]
        )

        if mode == .remembered {
            do {
                credential = try rememberedCredential ?? keychain.load()
                diagnostics.log(
                    .info,
                    category: .security,
                    message: "remembered_credential_loaded",
                    fields: [
                        "event": "remembered_credential_loaded",
                        "found": credential == nil ? "false" : "true"
                    ]
                )
            } catch {
                diagnostics.log(
                    .error,
                    category: .security,
                    message: "remembered_credential_load_failed",
                    fields: [
                        "event": "remembered_credential_load_failed",
                        "error_type": "\(type(of: error))"
                    ]
                )
                onError?("Unable to load the remembered credential")
                return
            }
            guard let credential else {
                diagnostics.log(
                    .warning,
                    category: .security,
                    message: "remembered_credential_missing",
                    fields: ["event": "remembered_credential_missing"]
                )
                onError?("No remembered PC is stored")
                return
            }
            transport.connect(
                host: host,
                port: port,
                tlsPolicy: .remembered(spkiSHA256: credential.windowsSPKISHA256), endpoint: endpoint
            )
        } else {
            credential = nil
            diagnostics.log(
                .info,
                category: .pairing,
                message: "ephemeral_auth_requested",
                fields: ["event": "ephemeral_auth_requested", "auth_mode": "\(mode)"]
            )
            transport.connect(
                host: host,
                port: port,
                tlsPolicy: .pairing(onPeerSPKIHash: { [weak self] hash in
                    self?.windowsSPKIHash = hash
                }), endpoint: endpoint
            )
        }
    }

    public func activate() {
        transport.perform { [weak self] in self?.beginActivatedSession() }
    }

    public func requestEnvironmentCalibration(seconds: Int, maximum: Int, goal: Int,
                                               completion: @escaping @Sendable (Bool) -> Void) {
        transport.perform { [weak self] in
            guard let self, self.ready, !self.ending,
                  !self.calibrationRequestPending, !self.isEnvironmentCalibration,
                  (self.peerFeatures & ControlFeature.adaptiveCalibration) != 0,
                  !self.isMusicTest, !self.isNetworkProbe, self.activeDebugSessionID == nil,
                  (self.peerFeatures & ControlFeature.timedDiagnostics) == 0,
                  let streamID = self.activeAudioStreamID else {
                self?.diagnostics.log(.warning, category: .control, message: "calibration_request_rejected",
                    fields: ["ready": "\(self?.ready ?? false)", "stream_ready": "\(self?.activeAudioStreamID != nil)",
                             "already_pending": "\(self?.calibrationRequestPending ?? false)"])
                completion(false)
                return
            }
            do {
                var request = CalibrationMessage(kind: .request, planID: streamID)
                request.goal = goal
                request.seconds = seconds
                request.budget = CalibrationBudget(target: 0, maximum: maximum)
                let message = ControlMessage.probeManifest(streamID: streamID, manifest: try request.encoded())
                let payload = try ControlEnvelope(message).encoded()
                self.calibrationRequestPending = true
                try self.transport.sendControl(payload) { [weak self] error in
                    if error != nil { self?.calibrationRequestPending = false }
                    self?.diagnostics.log(error == nil ? .info : .warning, category: .control,
                        message: error == nil ? "calibration_request_sent" : "calibration_request_write_failed",
                        fields: ["stream_id": "\(streamID)", "goal": "\(goal)", "seconds": "\(seconds)", "maximum_ms": "\(maximum)"])
                    completion(error == nil)
                }
            } catch {
                self.calibrationRequestPending = false
                completion(false)
            }
        }
    }

    private func beginActivatedSession() {
        guard ready, !activated else { return }
        activated = true
        let features = peerFeatures
            if (features & ControlFeature.diagnosticsUpload) != 0 {
                debugQueue.async { [weak self] in
                    guard let self else { return }
                    do {
                        guard let report = try self.debugReportTransfer.pendingReport() else {
                            self.sendReceiverReady()
                            return
                        }
                        let chunks = try self.debugReportTransfer.makeChunks()
                        self.beginReportUpload(report, chunks: chunks)
                    } catch {
                        self.logDebugReportFailure(error, event: "pending_report_prepare_failed")
                        self.onError?("Unable to prepare the pending diagnostic report")
                    }
                }
            } else {
                readyGate.receiverReadyWritten = true
                notifyReady()
            }
    }

    public func end(reason: UInt32, completion: (() -> Void)? = nil) {
        transport.perform { [self] in
            guard !ending else { return }
            endCompletion = completion
            guard ready else { cancelOnTransportQueue(); return }
            ending = true
            send(.sessionEnd(reason: reason))
            DispatchQueue.global().asyncAfter(deadline: .now() + .milliseconds(500)) { [self] in
                transport.perform { [self] in if ending { cancelOnTransportQueue() } }
            }
        }
    }

    public func cancel() {
        transport.performSync { cancelOnTransportQueue() }
    }

    private func cancelOnTransportQueue() {
        let completion = endCompletion
        endCompletion = nil
        ending = false
        receiver.endMusicRound(reason: "session_cancelled")
        calibration?.cancel()
        stopClockUpdates()
        diagnostics.log(
            .info,
            category: .control,
            message: "control_session_cancelled",
            fields: ["event": "control_session_cancelled"]
        )
        transport.cancel()
        ready = false
        readyGate = ReceiverReadyGate()
        activeAudioStreamID = nil
        calibrationRequestPending = false
        setNetworkProbe(false)
        connectSent = false
        pairConfirmationVerified = false
        rememberedResponseSent = false
        receiver.resetForConnection()
        completion?()
    }

    private func sendConnectIfPossible() {
        guard !connectSent else { return }
        guard mode == .remembered || (mode == .pair || mode == .oneTime) else { return }
        let peerID = credential?.peerID ?? Data()
        let features = ControlFeature.diagnosticsUpload | ControlFeature.networkProbe |
            ControlFeature.networkProbeRepeat | ControlFeature.coordinatedAudio | ControlFeature.musicTest | ControlFeature.environmentCalibration |
            ControlFeature.compressionMusic | ControlFeature.liveCompression | ControlFeature.adaptiveCalibration |
            ControlFeature.systemVolume | ControlFeature.adaptivePcm |
            (audioMode == .reliable ? ControlFeature.reliableAudio : 0)
        let envelope = ControlEnvelope(.connectRequest(authMode: mode,
                                                       peerID: peerID,
                                                       features: features, deviceType: deviceType))
        do {
            guard receiver.beginAuthentication(authMode: mode, peerID: peerID) else {
                throw PairingSecurityError.providerFailure(-5)
            }
            let encoded = try envelope.encoded()
            diagnostics.log(
                .debug,
                category: .control,
                message: "control_message_sent",
                fields: [
                    "event": "control_message_sent",
                    "message": envelope.message.diagnosticName,
                    "payload_bytes": "\(encoded.count)",
                    "peer_id_bytes": "\(peerID.count)"
                ]
            )
            try transport.sendControl(encoded)
            connectSent = true
        } catch {
            diagnostics.log(
                .error,
                category: .control,
                message: "connect_message_failed",
                fields: ["event": "connect_message_failed", "error_type": "\(type(of: error))"]
            )
            receiver.resetForConnection()
            onError?("Control stream is not available")
        }
    }

    private func receiveControlBytes(_ bytes: Data) {
        do {
            let frames = try decoder.append(bytes)
            diagnostics.log(
                .debug,
                category: .control,
                message: "control_frames_decoded",
                fields: [
                    "event": "control_frames_decoded",
                    "input_bytes": "\(bytes.count)",
                    "frame_count": "\(frames.count)"
                ]
            )
            for frame in frames {
                let envelope = try ControlEnvelope.decode(frame)
                diagnostics.log(
                    .debug,
                    category: .control,
                    message: "control_message_received",
                    fields: [
                        "event": "control_message_received",
                        "message": envelope.message.diagnosticName,
                        "payload_bytes": "\(frame.count)"
                    ]
                )
                try handle(envelope)
            }
        } catch {
            diagnostics.log(
                .error,
                category: .control,
                message: "control_message_decode_failed",
                fields: [
                    "event": "control_message_decode_failed",
                    "input_bytes": "\(bytes.count)",
                    "error_type": "\(type(of: error))"
                ]
            )
            onError?("Malformed control message")
            transport.cancel()
        }
    }

    private func send(_ message: ControlMessage,
                      completion: @escaping @Sendable (NWError?) -> Void = { _ in }) {
        do {
            let envelope = ControlEnvelope(message)
            let encoded = try envelope.encoded()
            diagnostics.log(
                .debug,
                category: .control,
                message: "control_message_sent",
                fields: [
                    "event": "control_message_sent",
                    "message": message.diagnosticName,
                    "payload_bytes": "\(encoded.count)"
                ]
            )
            try transport.sendControl(encoded,
                                      completion: completion)
        } catch {
            diagnostics.log(
                .error,
                category: .control,
                message: "control_message_write_failed",
                fields: [
                    "event": "control_message_write_failed",
                    "message": message.diagnosticName,
                    "error_type": "\(type(of: error))"
                ]
            )
            onError?("Unable to write the control message")
        }
    }

    private func handle(_ envelope: ControlEnvelope) throws {
        diagnostics.log(
            .debug,
            category: .control,
            message: "control_message_handling",
            fields: [
                "event": "control_message_handling",
                "message": envelope.message.diagnosticName
            ]
        )
        switch envelope.message {
        case let .systemVolumeRequest(id, percent):
            guard ready, !ending, mode != .oneTime,
                  (peerFeatures & ControlFeature.systemVolume) != 0 else { return }
            guard let streamID = activeAudioStreamID, let onSystemVolumeRequest else {
                send(.systemVolumeReport(id: id, percent: nil))
                return
            }
            onSystemVolumeRequest(percent) { [weak self] actual in
                guard let self else { return }
                self.transport.perform { [weak self] in
                    guard let self, self.ready, !self.ending,
                          self.activeAudioStreamID == streamID else { return }
                    self.send(.systemVolumeReport(id: id, percent: actual))
                }
            }
        case let .pairSpakeA(peerPoint):
            diagnostics.log(
                .info,
                category: .pairing,
                message: "pairing_spake_a_received",
                fields: ["event": "pairing_spake_a_received", "bytes": "\(peerPoint.count)"]
            )
            try handlePairSpakeA(peerPoint)
        case let .pairConfirmA(confirmation):
            diagnostics.log(
                .info,
                category: .pairing,
                message: "pairing_confirmation_received",
                fields: ["event": "pairing_confirmation_received", "bytes": "\(confirmation.count)"]
            )
            guard let output = spakeOutput,
                  output.verifyPeerConfirmation(confirmation) else {
                diagnostics.log(
                    .warning,
                    category: .security,
                    message: "pairing_confirmation_rejected",
                    fields: ["event": "pairing_confirmation_rejected"]
                )
                throw PairingSecurityError.providerFailure(-1)
            }
            diagnostics.log(
                .info,
                category: .security,
                message: "pairing_confirmation_accepted",
                fields: ["event": "pairing_confirmation_accepted"]
            )
            pairConfirmationVerified = true
            send(.pairConfirmB(output.confirmation))
        case let .pairCredential(peerID, pairSecret):
            guard mode == .pair, pairConfirmationVerified, let windowsSPKIHash else {
                throw PairingSecurityError.invalidLength
            }
            pendingCredential = try RememberedCredential(
                peerID: peerID,
                pairSecret: pairSecret,
                windowsSPKISHA256: windowsSPKIHash
            )
            diagnostics.log(
                .info,
                category: .pairing,
                message: "pairing_credential_received",
                fields: [
                    "event": "pairing_credential_received",
                    "peer_id_bytes": "\(peerID.count)",
                    "credential_bytes": "\(pairSecret.count)"
                ]
            )
        case let .authChallenge(nonce):
            guard mode == .remembered, let credential else {
                throw PairingSecurityError.invalidLength
            }
            let mac = try PairingSecurity.rememberedAuthMAC(
                pairSecret: credential.pairSecret,
                nonce: nonce,
                windowsSPKISHA256: credential.windowsSPKISHA256
            )
            diagnostics.log(
                .info,
                category: .security,
                message: "remembered_auth_challenge_received",
                fields: ["event": "remembered_auth_challenge_received", "nonce_bytes": "\(nonce.count)"]
            )
            rememberedResponseSent = true
            send(.authResponse(peerID: credential.peerID, mac: mac))
        case let .sessionEnd(reason):
            guard ready else { throw ControlMessageError.invalidMessage }
            send(.sessionEndAck, completion: { [weak self] _ in
                self?.onSessionEnded?(reason)
            })
        case .sessionEndAck:
            guard ending else { throw ControlMessageError.invalidMessage }
            cancelOnTransportQueue()
        case let .sessionReady(features):
            switch mode {
            case .remembered:
                guard rememberedResponseSent else {
                    throw PairingSecurityError.providerFailure(-6)
                }
            case .pair:
                guard pairConfirmationVerified, pendingCredential != nil else {
                    throw PairingSecurityError.providerFailure(-7)
                }
            case .oneTime:
                guard pairConfirmationVerified else {
                    throw PairingSecurityError.providerFailure(-8)
                }
            }
            guard receiver.markAuthenticated() else {
                throw PairingSecurityError.providerFailure(-2)
            }
            if mode == .pair, let pendingCredential {
                try keychain.save(pendingCredential)
                credential = pendingCredential
                diagnostics.log(
                    .info,
                    category: .security,
                    message: "remembered_credential_saved",
                    fields: ["event": "remembered_credential_saved"]
                )
            }
            if audioMode == .reliable && (features & ControlFeature.musicTest) == 0 &&
                (features & ControlFeature.reliableAudio) == 0 {
                diagnostics.log(.error, category: .control,
                                message: "reliable_audio_unsupported",
                                fields: ["event": "reliable_audio_unsupported"])
                transport.cancel()
                onError?("This Windows sender does not support Stability mode. Update it or select Low latency.")
                return
            }
            ready = true
            peerFeatures = features
            if (features & ControlFeature.coordinatedAudio) != 0 {
                transport.acceptCoordinatedAudio()
            }
            setNetworkProbe((features & ControlFeature.networkProbe) != 0)
            if isNetworkProbe { transport.enableNetworkProbe() }
            if (features & ControlFeature.musicTest) != 0 { transport.enableMusicTest() }
            if audioMode == .reliable && !isNetworkProbe { transport.acceptReliableAudio() }
            diagnostics.log(
                .info,
                category: .control,
                message: "session_ready",
                fields: [
                    "event": "session_ready",
                    "auth_mode": "\(mode)",
                    "features": "\(features)"
                ]
            )
            let identity = credential?.windowsSPKISHA256 ?? windowsSPKIHash ?? Data()
            onAuthenticated?(identity, features)
            if !deferActivation { beginActivatedSession() }
        case let .startStream(streamID):
            activeAudioStreamID = nil
            if activeDebugSessionID != nil, activeDebugStreamID != streamID {
                throw PairingSecurityError.providerFailure(-12)
            }
            diagnostics.log(
                .info,
                category: .realtime,
                message: "start_stream_received",
                fields: ["event": "start_stream_received", "stream_id": "\(streamID)"]
            )
            if !isNetworkProbe {
                guard receiver.beginStream(streamID) else {
                    throw PairingSecurityError.providerFailure(-3)
                }
            }
            if (audioMode == .reliable || (peerFeatures & ControlFeature.musicTest) != 0) && !isNetworkProbe {
                transport.expectReliableAudio(streamID: streamID,
                                              latestReceivedSequence: { [weak receiver = self.receiver] in
                    receiver?.reliableProgressSequence()
                })
            }
            if isNetworkProbe {
                transport.expectReliableAudio(streamID: streamID,
                                              latestReceivedSequence: { [weak self] in
                    self?.adaptiveCalibration?.feedback()?.sequence ?? self?.debugSessionDiagnostics.probeProgress()?.sequence
                })
            }
            if (peerFeatures & ControlFeature.coordinatedAudio) != 0 {
                clockLock.lock()
                pendingStreamAck = streamID
                budgetAccepted = false
                clockAccepted = false
                clockLock.unlock()
                if !isNetworkProbe, let preparePlayoutBudget {
                    do { requestedBudget = try preparePlayoutBudget() }
                    catch {
                        onError?("Selected delay budget is too small for this audio output.")
                        transport.cancel()
                        return
                    }
                }
                if let adaptiveCalibration {
                    let reserve = adaptiveCalibration.outputReserve
                    requestedBudget = try PlayoutBudget(targetMilliseconds: Double(max(reserve + 5, adaptiveCalibration.setup.budget.maximum / 2)),
                        maximumMilliseconds: Double(adaptiveCalibration.setup.budget.maximum), outputReserveMilliseconds: Double(reserve))
                }
                if let calibration {
                    let reserve = Int(ceil(try prepareCalibrationOutputReserve?() ?? requestedBudget.outputReserveMilliseconds))
                    if let context = calibrationContext?() { calibration.setContext(context) }
                    guard let chosen = calibrationBudgets(maximum: calibration.setup.budget.maximum, outputReserve: reserve)
                        .first(where: { $0.maximum == calibration.setup.budget.maximum }) else {
                        onError?("Selected delay budget is too small for this audio output.")
                        transport.cancel(); return
                    }
                    requestedBudget = try PlayoutBudget(targetMilliseconds: Double(chosen.target), maximumMilliseconds: Double(chosen.maximum),
                        outputReserveMilliseconds: Double(reserve))
                }
                let format = !isNetworkProbe && !isMusicTest &&
                    (peerFeatures & ControlFeature.liveCompression) != 0 ? requestedFormat : .pcm
                guard format.fits(requestedBudget) else {
                    onError?("Selected delay budget is too small for this audio output.")
                    transport.cancel(); return
                }
                activeFormat = format
                send(.audioSetup(streamID: streamID, budget: requestedBudget, format: format))
                startClockUpdates()
                requestClock()
            } else {
                acknowledgeStream(streamID)
            }
        case let .audioSetup(streamID, budget, format):
            clockLock.lock()
            let matches = pendingStreamAck == streamID && budget == requestedBudget &&
                format.opus == activeFormat.opus && format.bitrate == activeFormat.bitrate &&
                format.frameCount == activeFormat.frameCount
            if matches { budgetAccepted = true }
            clockLock.unlock()
            guard matches else { throw ControlMessageError.invalidMessage }
            receiver.configurePlayout(budget)
            activeFormat = format
            onAudioFormat?(format)
            if !isNetworkProbe && !isMusicTest {
                try receiver.configureLiveAudio(streamID: streamID, format: format, budget: budget)
                transport.configureLiveAudio(format)
            }
            debugSessionDiagnostics.configureProbeBudget(budget)
            finishCoordinatedStart()
        case let .clockResponse(requestID, localSent, remoteReceived, remoteSent):
            let received = DispatchTime.now().uptimeNanoseconds
            clockLock.lock()
            let matches = requestID == clockRequestID && localSent == clockSentAt && localSent != 0
            if matches { clockSentAt = 0 }
            clockLock.unlock()
            guard matches else { return }
            let accepted = receiver.observeClock(localSent: localSent, remoteReceived: remoteReceived,
                                  remoteSent: remoteSent, localReceived: received)
            clockLock.lock()
            if accepted { clockAccepted = true }
            clockLock.unlock()
            finishCoordinatedStart()
        case let .error(code, message):
            diagnostics.log(
                .warning,
                category: .control,
                message: "peer_error_received",
                fields: [
                    "event": "peer_error_received",
                    "error_code": "\(code)",
                    "message_bytes": "\(message.utf8.count)"
                ]
            )
            let displayMessage: String
            switch code {
            case .authFailed:
                displayMessage = mode == .remembered ? "The PC rejected the saved pairing. Retry or pair again." :
                    "Authentication failed. Check the pairing code or pair again."
            case .pairingClosed:
                displayMessage = "Pairing is not available on the Windows PC."
            case .audioUnavailable:
                displayMessage = "Windows audio is unavailable."
            case .datagramUnsupported:
                displayMessage = "The Windows PC does not support this audio mode."
            case .protocolError, .streamState, .internalError:
                displayMessage = "The Windows PC reported a connection error."
            }
            // Remembered sessions use a pinned TLS identity. A peer's explicit
            // rejection stops retries, but is not proof that a pairing was deleted.
            if PairingRecovery.stopsRetrying(mode: mode, peerError: code), !ready, credential != nil,
               let onAuthenticationRejected {
                onAuthenticationRejected(displayMessage)
            } else {
                onError?(displayMessage)
            }
        case let .probeManifest(streamID, manifest):
            if isEnvironmentCalibration {
                let message = try CalibrationMessage(encoded: manifest)
                guard message.planID == streamID, isNetworkProbe else { throw ControlMessageError.invalidMessage }
                if message.goal != 0 {
                    switch message.kind {
                    case .setup:
                        guard adaptiveCalibration == nil, calibration == nil, activeDebugSessionID == nil else { throw ControlMessageError.invalidMessage }
                        let reserve = Int(ceil(try prepareCalibrationOutputReserve?() ?? requestedBudget.outputReserveMilliseconds))
                        guard message.budget.maximum >= reserve + 20 else { throw ControlMessageError.invalidMessage }
                        adaptiveCalibration = AdaptiveCalibrationSession(setup: message, reserve: reserve, diagnostics: diagnostics)
                    case .round:
                        guard activeDebugStreamID == streamID, let adaptiveCalibration else { throw ControlMessageError.invalidMessage }
                        let ack = try adaptiveCalibration.begin(message, at: DispatchTime.now().uptimeNanoseconds)
                        transport.noteProbeGeneration(message.generation)
                        send(.probeManifest(streamID: streamID, manifest: try ack.encoded()))
                        onCalibrationProgress?(adaptiveCalibration.progress())
                    case .analyze:
                        guard activeDebugStreamID == streamID, let adaptiveCalibration else { throw ControlMessageError.invalidMessage }
                        debugQueue.async { [weak self] in
                            guard let self, self.activeDebugStreamID == streamID else { return }
                            let choice = adaptiveCalibration.next(at: DispatchTime.now().uptimeNanoseconds)
                            if let data = try? choice.encoded() { self.send(.probeManifest(streamID: streamID, manifest: data)) }
                        }
                    default: throw ControlMessageError.invalidMessage
                    }
                    return
                }
                switch message.kind {
                case .setup:
                    guard calibration == nil, activeDebugSessionID == nil else { throw ControlMessageError.invalidMessage }
                    debugSessionDiagnostics.configureCalibration(message)
                    calibration = debugSessionDiagnostics.calibrationSession()
                    if let progress = calibration?.progress() { onCalibrationProgress?(progress) }
                case .round:
                    guard activeDebugStreamID == streamID, let calibration else { throw ControlMessageError.invalidMessage }
                    let ack = try calibration.beginRound(message, at: DispatchTime.now().uptimeNanoseconds)
                    transport.noteProbeGeneration(message.generation)
                    send(.probeManifest(streamID: streamID, manifest: try ack.encoded()))
                    onCalibrationProgress?(calibration.progress())
                case .analyze:
                    guard activeDebugStreamID == streamID, let calibration else { throw ControlMessageError.invalidMessage }
                    debugQueue.async { [weak self] in
                        guard let self else { return }
                        do {
                            let result = try calibration.analyze(at: DispatchTime.now().uptimeNanoseconds, progress: { done,total in
                                guard self.activeDebugStreamID == streamID else { return }
                                var update = CalibrationMessage(kind: .progress, planID: streamID)
                                update.completed = done; update.total = total
                                if let data = try? update.encoded() { self.send(.probeManifest(streamID: streamID, manifest: data)) }
                                self.onCalibrationProgress?(calibration.progress())
                            })
                            guard self.activeDebugStreamID == streamID else { return }
                            var selection = CalibrationMessage(kind: .selection, planID: streamID)
                            selection.choices = CalibrationSelector.choices(from: result.recommendations)
                            self.send(.probeManifest(streamID: streamID, manifest: try selection.encoded()))
                        } catch {
                            if self.activeDebugStreamID == streamID {
                                self.onError?("Environment calibration was interrupted.")
                                self.transport.cancel()
                            }
                        }
                    }
                default: throw ControlMessageError.invalidMessage
                }
                return
            }
            if (peerFeatures & ControlFeature.musicTest) != 0 {
                guard !isNetworkProbe, activeDebugStreamID == streamID else {
                    throw ControlMessageError.invalidMessage
                }
                let round = try MusicTestRound(encoded: manifest)
                if round.isCompressionTest && (peerFeatures & ControlFeature.compressionMusic) == 0 {
                    transport.cancel()
                    onError?("Compression music tests need the current HearPort Windows app. Update it and retry.")
                    return
                }
                guard receiver.beginMusicRound(streamID: streamID, round: round) else {
                    throw ControlMessageError.invalidMessage
                }
                transport.prepareMusicRound(round)
                musicTestRound = round
                onMusicTestRound?(round)
                diagnostics.log(.info, category: .audio, message: "music_test_round",
                    fields: ["event": "music_test_round", "round": "\(round.index)",
                        "transport": round.reliable ? "reliable_stream" : "datagram",
                        "controller": round.adaptive ? "adaptive_5" : "fixed",
                        "first_sequence": "\(round.firstSequence)",
                        "generation": "\(round.generation)", "seconds": "\(round.seconds)"])
                send(.receiverReady)
                return
            }
            guard isNetworkProbe, (peerFeatures & ControlFeature.coordinatedAudio) != 0,
                  activeDebugSessionID == nil, streamID != 0 else { throw ControlMessageError.invalidMessage }
            debugSessionDiagnostics.configureProbePlan(try CoordinatedProbePlan(encoded: manifest))
        case let .diagnosticsStart(sessionID, streamID, durationSeconds):
            onDiagnosticSessionStarted?()
            guard (peerFeatures & ControlFeature.diagnosticsUpload) != 0,
                  activeDebugSessionID == nil,
                  pendingReportSessionID == nil else {
                throw PairingSecurityError.providerFailure(-9)
            }
            if adaptiveCalibration == nil { debugSessionDiagnostics.begin(
                sessionID: sessionID,
                streamID: streamID,
                durationSeconds: durationSeconds,
                networkProbe: isNetworkProbe,
                networkProbeRepeat: isNetworkProbe &&
                    (peerFeatures & ControlFeature.networkProbeRepeat) != 0,
                compressionMusic: isMusicTest
            ) }
            activeDebugSessionID = sessionID
            activeDebugStreamID = streamID
            _ = diagnostics.logAsync(
                .info,
                category: .realtime,
                message: "debug_capture_armed",
                fields: [
                    "event": "debug_capture_armed",
                    "session_id": Self.hex(sessionID),
                    "stream_id": "\(streamID)",
                    "duration_seconds": "\(durationSeconds)"
                ]
            )
        case let .diagnosticsEnd(sessionID, reason):
            guard activeDebugSessionID == sessionID, activeDebugStreamID != nil else {
                throw PairingSecurityError.providerFailure(-10)
            }
            if let adaptiveCalibration, let streamID = activeDebugStreamID {
                activeDebugStreamID = nil; activeDebugSessionID = nil
                if reason != 1 { adaptiveCalibration.cancel() }
                let result = adaptiveCalibration.result(complete: reason == 1)
                result.save()
                diagnostics.log(.info, category: .transport, message: "adaptive_completed", fields: [
                    "plan_id": "\(streamID)", "complete": "\(result.complete)", "applicable": "\(result.canApply)",
                    "observations": "\(result.observations.count)", "comparison": result.transportComparison ?? "insufficient"])
                onAdaptiveCalibrationResult?(result)
                var ack = CalibrationMessage(kind: .complete, planID: streamID)
                ack.goal = adaptiveCalibration.setup.goal
                send(.probeManifest(streamID: streamID, manifest: try ack.encoded()))
                return
            }
            activeDebugStreamID = nil
            debugEndReason = reason
            receiver.endMusicRound(reason: "diagnostics_end")
            if reason != 1 { calibration?.cancel() }
            onDiagnosticReportSending?()
            let endReason = reason == 1 ? "duration_expired" : "sender_reason_\(reason)"
            debugQueue.async { [weak self] in
                guard let self else { return }
                _ = self.diagnostics.flushAsync(timeout: 2.0)
                do {
                    _ = try self.debugSessionDiagnostics.finish(
                        reason: endReason,
                        diagnostics: self.diagnostics
                    )
                    if let result = self.debugSessionDiagnostics.completedCalibration() {
                        self.onCalibrationResult?(result)
                    }
                    guard let report = try self.debugReportTransfer.pendingReport(),
                          report.sessionID == sessionID else {
                        throw DebugReportTransferError.noPendingReport
                    }
                    let chunks = try self.debugReportTransfer.makeChunks()
                    self.beginReportUpload(report, chunks: chunks)
                } catch {
                    self.logDebugReportFailure(error, event: "final_report_prepare_failed")
                    self.onError?("Unable to prepare the diagnostic report")
                }
            }
        case let .diagnosticsReportReceived(sessionID):
            guard pendingReportSessionID == sessionID else {
                throw PairingSecurityError.providerFailure(-11)
            }
            let completedReason = debugEndReason
            let completedCalibration = calibration
            calibration = nil
            debugEndReason = nil
            debugQueue.async { [weak self] in
                guard let self else { return }
                do {
                    try self.debugReportTransfer.acknowledge(sessionID: sessionID)
                    self.pendingReportSessionID = nil
                    if self.activeDebugSessionID == sessionID {
                        self.activeDebugSessionID = nil
                        self.activeDebugStreamID = nil
                    }
                    if let completedReason {
                        if let result = self.debugSessionDiagnostics.completedCalibration(),
                           let confirmed = completedCalibration?.confirm(result, planID: result.planID) {
                            self.onCalibrationResult?(confirmed)
                        }
                        self.stopClockUpdates()
                        self.onDiagnosticReportReceived?(completedReason)
                    } else {
                        self.sendReceiverReady()
                    }
                } catch {
                    self.logDebugReportFailure(error, event: "report_acknowledgement_failed")
                    self.onError?("Unable to confirm the diagnostic report")
                }
            }
        case .connectRequest, .pairSpakeB, .pairConfirmB,
             .authResponse, .startStreamAck, .receiverReady,
             .diagnosticsReportStart, .diagnosticsReportChunk,
             .diagnosticsReportEnd, .audioProgress, .clockRequest, .repairRequest, .systemVolumeReport:
            throw PairingSecurityError.providerFailure(-4)
        }
    }

    private func acknowledgeStream(_ streamID: UInt32) {
        send(.startStreamAck(streamID), completion: { [weak self] error in
            guard let self else { return }
            guard error == nil else {
                self.onError?("Unable to write StartStreamAck")
                return
            }
            self.diagnostics.log(.info, category: .control, message: "start_stream_ack_written",
                fields: ["event": "start_stream_ack_written", "stream_id": "\(streamID)"])
            if !self.isNetworkProbe, self.receiver.acknowledgeStartStream(streamID) {
                self.activeAudioStreamID = streamID
                self.readyGate.audioStreamAcknowledged = true
                self.notifyReady()
            }
        })
    }

    deinit { clockTimer?.cancel() }

    private func requestClock() {
        let now = DispatchTime.now().uptimeNanoseconds
        clockLock.lock()
        if clockSentAt != 0 && now >= clockSentAt && now - clockSentAt < 2_000_000_000 {
            clockLock.unlock()
            return
        }
        clockRequestID = clockRequestID &+ 1
        if clockRequestID == 0 { clockRequestID = 1 }
        let requestID = clockRequestID
        clockSentAt = now
        clockLock.unlock()
        send(.clockRequest(requestID: requestID, localSent: now))
    }

    private func finishCoordinatedStart() {
        clockLock.lock()
        guard budgetAccepted, clockAccepted, let streamID = pendingStreamAck else {
            clockLock.unlock()
            return
        }
        pendingStreamAck = nil
        clockLock.unlock()
        acknowledgeStream(streamID)
    }

    private func startClockUpdates() {
        clockLock.lock()
        let timer = DispatchSource.makeTimerSource(queue: debugQueue)
        timer.schedule(deadline: .now() + .seconds(2), repeating: .seconds(2))
        timer.setEventHandler { [weak self] in self?.requestClock() }
        clockTimer?.cancel()
        clockTimer = timer
        timer.resume()
        clockLock.unlock()
    }

    private func stopClockUpdates() {
        clockLock.lock()
        clockTimer?.cancel()
        clockTimer = nil
        pendingStreamAck = nil
        clockSentAt = 0
        budgetAccepted = false
        clockAccepted = false
        clockLock.unlock()
    }

    private func beginReportUpload(_ report: PendingDiagnosticReport, chunks: [Data]) {
        guard report.data.count <= Int(UInt32.max),
              !chunks.isEmpty, chunks.count <= Int(UInt32.max) else {
            logDebugReportFailure(DebugReportTransferError.reportTooLarge,
                                  event: "report_upload_rejected")
            onError?("The diagnostic report is too large to send")
            return
        }
        pendingReportSessionID = report.sessionID
        onDiagnosticReportSending?()
        send(
            .diagnosticsReportStart(
                sessionID: report.sessionID,
                formatVersion: report.formatVersion,
                totalBytes: UInt32(report.data.count),
                chunkCount: UInt32(chunks.count)
            ),
            completion: { [weak self] error in
                guard let self else { return }
                if let error {
                    self.logDebugReportFailure(error, event: "report_start_send_failed")
                    self.onError?("Unable to start the diagnostic report upload")
                    return
                }
                self.sendReportChunk(sessionID: report.sessionID, chunks: chunks, index: 0)
            }
        )
    }

    private func sendReportChunk(sessionID: Data, chunks: [Data], index: Int) {
        guard index < chunks.count else {
            send(.diagnosticsReportEnd(sessionID: sessionID), completion: { [weak self] error in
                guard let self, let error else { return }
                self.logDebugReportFailure(error, event: "report_end_send_failed")
                self.onError?("Unable to finish the diagnostic report upload")
            })
            return
        }
        send(
            .diagnosticsReportChunk(
                sessionID: sessionID,
                index: UInt32(index),
                bytes: chunks[index]
            ),
            completion: { [weak self] error in
                guard let self else { return }
                if let error {
                    self.logDebugReportFailure(error, event: "report_chunk_send_failed")
                    self.onError?("Unable to send the diagnostic report")
                    return
                }
                self.sendReportChunk(sessionID: sessionID, chunks: chunks, index: index + 1)
            }
        )
    }

    private func sendReceiverReady() {
        send(.receiverReady, completion: { [weak self] error in
            guard let self else { return }
            if let error {
                self.logDebugReportFailure(error, event: "receiver_ready_send_failed")
                self.onError?("Unable to resume the audio session")
                return
            }
            self.readyGate.receiverReadyWritten = true
            self.notifyReady()
        })
    }

    private func notifyReady() {
        guard readyGate.takeNotification(networkProbe: isNetworkProbe) else { return }
        onReady?()
    }

    private func logDebugReportFailure(_ error: Error, event: String) {
        diagnostics.log(
            .error,
            category: .control,
            message: event,
            fields: ["event": event, "error_type": "\(type(of: error))"]
        )
    }

    private static func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    private func handlePairSpakeA(_ peerPoint: Data) throws {
        guard (mode == .pair || mode == .oneTime),
              let pin,
              let windowsSPKIHash else {
            throw PairingSecurityError.invalidLength
        }
        let scalar = try PairingSecurity.pinScalar(pin)
        let identityA = try PairingSecurity.identityA(windowsSPKISHA256: windowsSPKIHash)
        let identityB = PairingSecurity.identityB()
        let exchange = try provider.begin(
            role: .receiverPartyB,
            scalar: scalar,
            identityA: identityA,
            identityB: identityB
        )
        let output = try exchange.finish(peerPoint: peerPoint)
        spakeOutput = output
        diagnostics.log(
            .info,
            category: .security,
            message: "pairing_spake_completed",
            fields: [
                "event": "pairing_spake_completed",
                "peer_point_bytes": "\(peerPoint.count)",
                "public_point_bytes": "\(exchange.publicPoint.count)"
            ]
        )
        send(.pairSpakeB(exchange.publicPoint))
    }
}
#endif
