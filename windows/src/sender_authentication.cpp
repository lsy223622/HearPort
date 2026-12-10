#include "hearport/windows/sender_authentication.h"

#include <atomic>

#include <algorithm>
#include <charconv>
#include <limits>
#include <sstream>
#include <string_view>
#include <utility>

namespace hearport::windows {
namespace {
std::atomic<std::uint64_t> next_volume_session{1};

template <std::size_t N>
std::span<const std::byte> Span(const std::array<std::byte, N>& value) {
  return std::span<const std::byte>(value.data(), value.size());
}

template <std::size_t N>
std::span<std::byte> MutableSpan(std::array<std::byte, N>& value) {
  return std::span<std::byte>(value.data(), value.size());
}

std::uint32_t ReadU32(const std::array<std::byte, 4>& bytes) noexcept {
  return (static_cast<std::uint32_t>(bytes[0]) << 24) |
         (static_cast<std::uint32_t>(bytes[1]) << 16) |
         (static_cast<std::uint32_t>(bytes[2]) << 8) |
         static_cast<std::uint32_t>(bytes[3]);
}

}  // namespace

SenderAuthentication::SenderAuthentication(
    SenderService& service,
    security::Bytes32 windows_spki_sha256,
    ProtectedCredentialStore credential_store,
    std::filesystem::path report_root,
    std::shared_ptr<SenderPairingState> pairing)
    : service_(service),
      windows_spki_sha256_(windows_spki_sha256),
      credential_store_(std::move(credential_store)),
      report_store_(std::move(report_root)),
      pairing_(pairing ? std::move(pairing) : std::make_shared<SenderPairingState>()) {}

bool SenderAuthentication::OpenPairingWindow() {
  std::lock_guard lock(pairing_->mutex);
  if (!security::Spake2Session::ProviderAvailable() || !ChoosePairingPin()) {
    return false;
  }
  ++pairing_->epoch;
  pairing_->window.Open(security::PairingWindow::Clock::now());
  return pairing_->ready &&
         pairing_->window.IsOpen(security::PairingWindow::Clock::now());
}

std::string SenderAuthentication::pairing_pin() const {
  std::lock_guard lock(pairing_->mutex);
  if (!pairing_->ready ||
      !pairing_->window.IsOpen(security::PairingWindow::Clock::now())) return {};
  return std::string(reinterpret_cast<const char*>(pairing_->pin.data()),
                     pairing_->pin.size());
}

void SenderAuthentication::SetConnectionHandler(
    std::function<void(bool, bool, std::uint64_t)> handler) {
  std::lock_guard lock(mutex_);
  connection_handler_ = std::move(handler);
}

void SenderAuthentication::SetPeerEndingHandler(std::function<void()> handler) {
  std::lock_guard lock(mutex_);
  peer_ending_handler_ = std::move(handler);
}

void SenderAuthentication::SetCalibrationRequestHandler(
    std::function<void(CalibrationOptions)> handler) {
  std::lock_guard lock(mutex_);
  calibration_request_handler_ = std::move(handler);
}

bool SenderAuthentication::ChoosePairingPin() {
  std::array<std::byte, 4> random{};
  constexpr std::uint32_t kLimit =
      std::numeric_limits<std::uint32_t>::max() -
      (std::numeric_limits<std::uint32_t>::max() % 1'000'000u);
  do {
    if (!security::RandomBytes(random)) return false;
  } while (ReadU32(random) >= kLimit);

  const auto numeric = ReadU32(random) % 1'000'000u;
  const auto pin_text = std::to_string(numeric);
  const auto first = 6 - pin_text.size();
  for (std::size_t index = 0; index < first; ++index) {
    pairing_->pin[index] = std::byte{'0'};
  }
  for (std::size_t index = 0; index < pin_text.size(); ++index) {
    pairing_->pin[first + index] = std::byte{static_cast<unsigned char>(
        pin_text[index])};
  }
  const auto scalar = security::PinToScalar(Span(pairing_->pin));
  if (!scalar.has_value()) return false;
  pairing_->scalar = *scalar;
  pairing_->ready = true;
  return true;
}

bool SenderAuthentication::Send(const wire::ControlEnvelope& envelope) {
  try {
    const auto payload = wire::EncodeControlEnvelope(envelope);
    return service_.SendControlPayload(payload);
  } catch (...) {
    return false;
  }
}

bool SenderAuthentication::CanReadSystemVolume() const {
  return authenticated_ && session_credential_ && stream_id_ && flow_ == Flow::idle &&
         (peer_supports_system_volume_ || peer_reports_volume_permission_) &&
         !calibration_request_pending_ &&
         !service_.debug_duration() && !service_.network_probe() &&
         !service_.music_test() && !service_.environment_calibration();
}

std::optional<ReceiverVolumeState> SenderAuthentication::ReceiverVolume(std::uint64_t session) {
  std::lock_guard lock(mutex_);
  if (!session || session != volume_session_) return std::nullopt;
  if (!CanReadSystemVolume()) return ReceiverVolumeState{device_type_};
  return ReceiverVolumeState{device_type_, system_volume_, volume_adjustable_, volume_adjusting_};
}

bool SenderAuthentication::RequestSystemVolume(std::uint64_t session, std::optional<std::uint32_t> percent) {
  std::lock_guard lock(mutex_);
  if (!session || session != volume_session_) return false;
  if (!CanReadSystemVolume() || (percent && (!volume_adjustable_ || *percent > 100))) return false;
  const auto now = std::chrono::steady_clock::now();
  if (!percent && now - volume_requested_at_ < std::chrono::seconds(2)) return false;
  if (++volume_request_id_ == 0) ++volume_request_id_;
  wire::ControlEnvelope request;
  request.type = wire::ControlMessageType::system_volume_request;
  request.request_id = volume_request_id_;
  request.volume_percent = percent;
  volume_requested_at_ = now;
  volume_request_pending_ = Send(request);
  if (percent) volume_adjusting_ = volume_request_pending_;
  return volume_request_pending_;
}

bool SenderAuthentication::Fail(ErrorCode code, std::string_view message) {
  wire::ControlEnvelope error;
  error.type = wire::ControlMessageType::error;
  error.error_code = code;
  error.error_message = std::string(message);
  Send(error);
  return false;
}

bool SenderAuthentication::HandleConnect(
    const wire::ControlEnvelope& envelope) {
  std::lock_guard pairing_lock(pairing_->mutex);
  peer_identity_.clear();
  if (!envelope.bytes1.empty()) peer_identity_.assign(reinterpret_cast<const char*>(envelope.bytes1.data()), envelope.bytes1.size());
  if (flow_ != Flow::idle || authenticated_ ||
      !service_.ReceiveConnect(envelope.auth_mode, envelope.bytes1)) {
    return Fail(ErrorCode::protocol, "unexpected ConnectRequest");
  }
  peer_supports_diagnostics_ =
      (envelope.feature_bits & wire::kFeatureDiagnosticsUpload) != 0;
  peer_supports_network_probe_ =
      (envelope.feature_bits &
       (wire::kFeatureNetworkProbe | wire::kFeatureNetworkProbeRepeat)) ==
      (wire::kFeatureNetworkProbe | wire::kFeatureNetworkProbeRepeat);
  peer_wants_reliable_ =
      (envelope.feature_bits & wire::kFeatureReliableAudio) != 0;
  peer_supports_music_test_ = (envelope.feature_bits & wire::kFeatureMusicTest) != 0;
  peer_supports_compression_ = (envelope.feature_bits & wire::kFeatureCompressionMusic) != 0;
  peer_supports_adaptive_calibration_ = (envelope.feature_bits & wire::kFeatureAdaptiveCalibration) != 0;
  peer_supports_live_compression_ = (envelope.feature_bits & wire::kFeatureLiveCompression) != 0;
  wire::ControlEnvelope default_format;
  if (!service_.ConfigureAudioFormat(default_format)) return false;
  peer_supports_calibration_ = (envelope.feature_bits & wire::kFeatureEnvironmentCalibration) != 0;
  peer_supports_system_volume_ = (envelope.feature_bits & wire::kFeatureSystemVolume) != 0;
  peer_reports_volume_permission_ = (envelope.feature_bits & wire::kFeatureSystemVolumePermissions) != 0;
  device_type_ = envelope.device_type;
  peer_coordinated_audio_ = (envelope.feature_bits & wire::kFeatureCoordinatedAudio) != 0;
  service_.ConfigureCoordinatedAudio(peer_coordinated_audio_);
  service_.ConfigureAdaptivePcm(peer_coordinated_audio_ &&
      (envelope.feature_bits & wire::kFeatureAdaptivePcm) != 0);

  if (envelope.auth_mode == AuthMode::remembered) {
    const auto credential = credential_store_.Load(envelope.bytes1);
    if (!credential.has_value() ||
        !security::ConstantTimeEqual(
            Span(credential->windows_spki_sha256),
            Span(windows_spki_sha256_))) {
      return Fail(ErrorCode::auth_failed, "remembered peer is not trusted");
    }
    remembered_verifier_.emplace(*credential);
    session_credential_ = credential;
    const auto nonce = remembered_verifier_->IssueChallenge();
    if (!nonce.has_value()) {
      return Fail(ErrorCode::internal, "unable to create auth challenge");
    }
    wire::ControlEnvelope challenge;
    challenge.type = wire::ControlMessageType::auth_challenge;
    challenge.bytes1.assign(nonce->begin(), nonce->end());
    flow_ = Flow::remembered_challenge;
    return Send(challenge);
  }

  if (!pairing_->ready ||
      !pairing_->window.IsOpen(security::PairingWindow::Clock::now()) ||
      !security::Spake2Session::ProviderAvailable()) {
    return Fail(ErrorCode::pairing_closed, "pairing window is closed");
  }
  const auto identity_a = security::BuildWindowsIdentity(windows_spki_sha256_);
  const auto identity_b = security::BuildReceiverIdentity();
  spake_session_ = security::Spake2Session::Begin(
      security::Spake2Role::windows_party_a, pairing_->scalar, identity_a,
      identity_b);
  if (!spake_session_.has_value()) {
    return Fail(ErrorCode::auth_failed, "SPAKE2 setup failed");
  }
  pairing_epoch_ = pairing_->epoch;
  remember_pairing_ = envelope.auth_mode == AuthMode::pair;
  wire::ControlEnvelope message;
  message.type = wire::ControlMessageType::pair_spake_a;
  message.bytes1.assign(spake_session_->public_point().begin(),
                        spake_session_->public_point().end());
  flow_ = Flow::pairing_wait_b;
  return Send(message);
}

bool SenderAuthentication::HandlePairSpakeB(
    const wire::ControlEnvelope& envelope) {
  std::lock_guard pairing_lock(pairing_->mutex);
  if (flow_ != Flow::pairing_wait_b || !spake_session_.has_value()) {
    return Fail(ErrorCode::protocol, "unexpected PairSpakeB");
  }
  auto result = std::move(*spake_session_).Finish(envelope.bytes1);
  spake_session_.reset();
  if (!result.has_value()) {
    pairing_->window.RecordFailure(security::PairingWindow::Clock::now());
    return Fail(ErrorCode::auth_failed, "invalid SPAKE2 public point");
  }
  wire::ControlEnvelope confirmation;
  confirmation.type = wire::ControlMessageType::pair_confirm_a;
  confirmation.bytes1.assign(result->confirmation().begin(),
                            result->confirmation().end());
  spake_result_ = std::move(*result);
  flow_ = Flow::pairing_wait_confirm_b;
  return Send(confirmation);
}

bool SenderAuthentication::HandlePairConfirmB(
    const wire::ControlEnvelope& envelope) {
  std::lock_guard pairing_lock(pairing_->mutex);
  if (pairing_epoch_ != pairing_->epoch || !pairing_->window.IsOpen(security::PairingWindow::Clock::now()) ||
      flow_ != Flow::pairing_wait_confirm_b || !spake_result_.has_value() ||
      !spake_result_->VerifyPeerConfirmation(envelope.bytes1)) {
    pairing_->window.RecordFailure(security::PairingWindow::Clock::now());
    return Fail(ErrorCode::auth_failed, "SPAKE2 confirmation failed");
  }
  pairing_->window.Close();
  return CompleteAuthentication(remember_pairing_);
}

bool SenderAuthentication::HandleAuthResponse(
    const wire::ControlEnvelope& envelope) {
  if (flow_ != Flow::remembered_challenge || !remembered_verifier_.has_value() ||
      !remembered_verifier_->Verify(envelope.bytes1, envelope.bytes2)) {
    return Fail(ErrorCode::auth_failed, "remembered authentication failed");
  }
  peer_identity_.assign(reinterpret_cast<const char*>(envelope.bytes1.data()), envelope.bytes1.size());
  return CompleteAuthentication(false);
}

bool SenderAuthentication::CompleteAuthentication(bool remember) {
  if (remember) {
    security::RememberedCredential credential;
    if (!security::RandomBytes(MutableSpan(credential.peer_id)) ||
        !security::RandomBytes(MutableSpan(credential.pair_secret))) {
      return Fail(ErrorCode::internal, "unable to create remembered credential");
    }
    credential.windows_spki_sha256 = windows_spki_sha256_;
    peer_identity_.assign(reinterpret_cast<const char*>(credential.peer_id.data()), credential.peer_id.size());
    if (!credential_store_.Save(credential)) {
      return Fail(ErrorCode::internal, "unable to protect remembered credential");
    }
    session_credential_ = credential;
    wire::ControlEnvelope credential_message;
    credential_message.type = wire::ControlMessageType::pair_credential;
    credential_message.bytes1.assign(credential.peer_id.begin(),
                                     credential.peer_id.end());
    credential_message.bytes2.assign(credential.pair_secret.begin(),
                                     credential.pair_secret.end());
    if (!Send(credential_message)) return false;
  }
  service_.SetAuthenticatedPeer(peer_identity_);
  if (!service_.MarkAuthenticated()) {
    return Fail(ErrorCode::protocol, "session authentication state rejected");
  }
  if (service_.music_test() && (!peer_coordinated_audio_ || !peer_supports_music_test_ || !peer_supports_compression_)) {
    return Fail(ErrorCode::protocol, "Update HearPort on iPad to use automatic music tests.");
  }
  if (service_.environment_calibration() && (!peer_coordinated_audio_ || !peer_supports_calibration_)) {
    return Fail(ErrorCode::protocol, "Update HearPort on iPad to use environment calibration.");
  }
  service_.ConfigureReliableAudio(peer_wants_reliable_ && !service_.network_probe());
  if (service_.debug_duration().has_value() && !peer_supports_diagnostics_) {
    service_.LogDiagnostic("debug_session_refused receiver_feature_missing=1");
    return Fail(ErrorCode::protocol,
                "Update HearPort on iPad to use timed diagnostics.");
  }
  if (service_.network_probe() && !peer_supports_network_probe_) {
    service_.LogDiagnostic("network_probe_refused receiver_feature_missing=1");
    return Fail(ErrorCode::protocol,
                "Update HearPort on iPad to use the network test.");
  }
  if (service_.network_probe() && peer_coordinated_audio_ &&
      !service_.environment_calibration() && !peer_supports_compression_) {
    return Fail(ErrorCode::protocol, "Update HearPort on iPad to use compression traffic tests.");
  }
  wire::ControlEnvelope ready;
  ready.type = wire::ControlMessageType::session_ready;
  ready.feature_bits = peer_supports_diagnostics_
                           ? wire::kFeatureDiagnosticsUpload
                           : 0;
  if (service_.debug_duration().has_value()) ready.feature_bits |= wire::kFeatureTimedDiagnostics;
  if (peer_wants_reliable_) ready.feature_bits |= wire::kFeatureReliableAudio;
  if (peer_coordinated_audio_) ready.feature_bits |= wire::kFeatureCoordinatedAudio;
  if (peer_coordinated_audio_ && peer_supports_live_compression_)
    ready.feature_bits |= wire::kFeatureLiveCompression;
  if (peer_coordinated_audio_ && peer_supports_adaptive_calibration_) ready.feature_bits |= wire::kFeatureAdaptiveCalibration;
  if (service_.music_test()) ready.feature_bits |= wire::kFeatureMusicTest;
  if (service_.music_test()) ready.feature_bits |= wire::kFeatureCompressionMusic;
  if (service_.environment_calibration()) ready.feature_bits |= wire::kFeatureEnvironmentCalibration;
  if (session_credential_) {
    if (peer_reports_volume_permission_) ready.feature_bits |= wire::kFeatureSystemVolumePermissions;
    else if (peer_supports_system_volume_) ready.feature_bits |= wire::kFeatureSystemVolume;
  }
  if (service_.network_probe()) {
    ready.feature_bits |=
        wire::kFeatureNetworkProbe | wire::kFeatureNetworkProbeRepeat;
  }
  if (!Send(ready)) return false;
  authenticated_ = true;
  if (peer_supports_diagnostics_) {
    flow_ = Flow::waiting_receiver_ready;
    return true;
  }
  return StartMediaStream();
}

bool SenderAuthentication::HandleReceiverReady() {
  if (service_.music_test() && flow_ == Flow::debug_stream_active && service_.AcknowledgeMusicRound()) return true;
  if (flow_ == Flow::debug_complete) return true;
  if (flow_ != Flow::waiting_receiver_ready) {
    return Fail(ErrorCode::protocol, "unexpected ReceiverReady");
  }
  return StartMediaStream(service_.debug_duration().has_value());
}

bool SenderAuthentication::StartMediaStream(bool diagnostic) {
  std::array<std::byte, 4> random{};
  if (!security::RandomBytes(random)) return false;
  stream_id_ = ReadU32(random);
  if (stream_id_ == 0) stream_id_ = 1;
  if (diagnostic) {
    if (!security::RandomBytes(MutableSpan(debug_session_id_))) return false;
    if (!service_.BeginStream(stream_id_, Span(debug_session_id_))) return false;
    if (service_.network_probe()) {
      service_.ConfigureDebugDuration(std::chrono::seconds(service_.environment_calibration() ? 3600 :
          (peer_coordinated_audio_ ? kCoordinatedProbeDurationSeconds : kNetworkProbeDurationSeconds)));
      if (peer_coordinated_audio_) {
        wire::ControlEnvelope manifest;
        manifest.type = wire::ControlMessageType::probe_manifest;
        manifest.stream_id = stream_id_;
        manifest.bytes1 = service_.environment_calibration() ? EncodeCalibrationMessage(service_.calibration_setup(stream_id_)) :
            EncodeProbeManifest(MakeCoordinatedProbeRounds(stream_id_));
        if (!Send(manifest)) return false;
      }
    }
    const auto duration = service_.debug_duration();
    if (!duration.has_value()) return false;
    wire::ControlEnvelope diagnostics_start;
    diagnostics_start.type = wire::ControlMessageType::diagnostics_start;
    diagnostics_start.bytes1.assign(debug_session_id_.begin(),
                                    debug_session_id_.end());
    diagnostics_start.stream_id = stream_id_;
    diagnostics_start.duration_seconds =
        static_cast<std::uint32_t>(duration->count());
    if (!Send(diagnostics_start)) return false;
  } else if (!service_.BeginStream(stream_id_)) {
    return false;
  }
  wire::ControlEnvelope start;
  start.type = wire::ControlMessageType::start_stream;
  start.stream_id = stream_id_;
  flow_ = diagnostic ? Flow::debug_stream_ack : Flow::stream_ack;
  return Send(start);
}

bool SenderAuthentication::HandleReportStart(
    const wire::ControlEnvelope& envelope) {
  if (report_upload_active_ ||
      (flow_ != Flow::waiting_receiver_ready &&
       flow_ != Flow::awaiting_debug_report)) {
    return Fail(ErrorCode::protocol, "unexpected diagnostic report start");
  }
  const auto result = report_store_.Begin(
      envelope.bytes1, envelope.format_version, envelope.total_bytes,
      envelope.chunk_count);
  if (result == DebugReportBeginResult::rejected) {
    return Fail(ErrorCode::protocol, "invalid diagnostic report metadata");
  }
  std::copy(envelope.bytes1.begin(), envelope.bytes1.end(),
            report_upload_session_id_.begin());
  report_upload_active_ = true;
  return true;
}

bool SenderAuthentication::HandleReportChunk(
    const wire::ControlEnvelope& envelope) {
  if (!report_upload_active_ || envelope.bytes1.size() !=
                                    report_upload_session_id_.size() ||
      !std::equal(envelope.bytes1.begin(), envelope.bytes1.end(),
                  report_upload_session_id_.begin()) ||
      !report_store_.WriteChunk(envelope.bytes1, envelope.chunk_index,
                                envelope.bytes2)) {
    return Fail(ErrorCode::protocol, "invalid diagnostic report chunk");
  }
  return true;
}

bool SenderAuthentication::HandleReportEnd(
    const wire::ControlEnvelope& envelope) {
  if (!report_upload_active_ || envelope.bytes1.size() !=
                                    report_upload_session_id_.size() ||
      !std::equal(envelope.bytes1.begin(), envelope.bytes1.end(),
                  report_upload_session_id_.begin()) ||
      !report_store_.Commit(envelope.bytes1)) {
    return Fail(ErrorCode::protocol, "incomplete diagnostic report");
  }

  const bool completing_debug =
      flow_ == Flow::awaiting_debug_report &&
      envelope.bytes1.size() == debug_session_id_.size() &&
      std::equal(envelope.bytes1.begin(), envelope.bytes1.end(),
                 debug_session_id_.begin());
  const auto report_directory = report_store_.SessionDirectory(envelope.bytes1);
  wire::ControlEnvelope received;
  received.type = wire::ControlMessageType::diagnostics_report_received;
  received.bytes1 = envelope.bytes1;
  report_upload_active_ = false;
  report_upload_session_id_.fill(std::byte{0});
  if (completing_debug) flow_ = Flow::debug_complete;
  std::ostringstream message;
  message << "ipad_diagnostic_report_committed path="
          << report_directory.string();
  service_.LogDiagnostic(message.str());
  if (!Send(received)) return false;
  if (completing_debug) {
    service_.MarkDebugResultReceived(envelope.bytes1);
  }
  return true;
}

void SenderAuthentication::OnDebugSessionEnded(
    std::array<std::byte, 16> session_id, std::uint32_t reason) {
  std::lock_guard lock(mutex_);
  if (flow_ != Flow::debug_stream_active || session_id != debug_session_id_) {
    service_.LogDiagnostic("debug_session_end_control_skipped state_mismatch=1");
    return;
  }
  wire::ControlEnvelope end;
  end.type = wire::ControlMessageType::diagnostics_end;
  end.bytes1.assign(session_id.begin(), session_id.end());
  end.reason = reason;
  flow_ = Flow::awaiting_debug_report;
  if (!Send(end)) {
    service_.LogDiagnostic("debug_session_end_control_failed");
  }
}

bool SenderAuthentication::HandleControlPayload(
    std::span<const std::byte> payload) {
  std::lock_guard lock(mutex_);
  auto envelope = wire::DecodeControlEnvelope(payload);
  if (!envelope.has_value()) {
    return Fail(ErrorCode::protocol, "malformed control envelope");
  }
  switch (envelope->type) {
    case wire::ControlMessageType::system_volume_report:
      if (CanReadSystemVolume() && volume_request_pending_ &&
          envelope->request_id == volume_request_id_) {
        system_volume_ = envelope->volume_percent;
        volume_adjustable_ = system_volume_.has_value() &&
            (peer_reports_volume_permission_ ? envelope->volume_can_adjust.value_or(false)
                                             : peer_supports_system_volume_);
        volume_request_pending_ = false;
        volume_adjusting_ = false;
      }
      return true;
    case wire::ControlMessageType::session_end_ack:
      if (!authenticated_) return false;
      service_.AcknowledgeEnd();
      return true;
    case wire::ControlMessageType::session_end: {
      if (!authenticated_) return false;
      if (envelope->reason == 3) {
        // A stale session must not revoke a newer pairing made on another route.
        std::lock_guard pairing_lock(pairing_->mutex);
        const auto credential = session_credential_
            ? credential_store_.Load(session_credential_->peer_id) : std::nullopt;
        if (credential && session_credential_ &&
            security::ConstantTimeEqual(Span(credential->peer_id), Span(session_credential_->peer_id)) &&
            security::ConstantTimeEqual(Span(credential->pair_secret), Span(session_credential_->pair_secret)) &&
            security::ConstantTimeEqual(Span(credential->windows_spki_sha256), Span(session_credential_->windows_spki_sha256)) &&
            !credential_store_.Remove(session_credential_->peer_id)) {
          return Fail(ErrorCode::internal, "unable to remove revoked pairing");
        }
      }
      if (peer_ending_handler_) peer_ending_handler_();
      wire::ControlEnvelope ack;
      ack.type = wire::ControlMessageType::session_end_ack;
      return Send(ack);
    }
    case wire::ControlMessageType::probe_manifest: {
      const auto message = DecodeCalibrationMessage(envelope->bytes1);
      if (!message) return Fail(ErrorCode::protocol, "invalid calibration message");
      if (message->kind == CalibrationMessageKind::request) {
        if (!authenticated_ || flow_ != Flow::idle || !stream_id_ ||
            envelope->stream_id != stream_id_ || message->plan_id != stream_id_ ||
            service_.debug_duration() || service_.network_probe() || service_.music_test() ||
            service_.environment_calibration() || calibration_request_pending_ ||
            (message->goal && !peer_supports_adaptive_calibration_) || !calibration_request_handler_) {
          return Fail(ErrorCode::protocol, "unexpected calibration request");
        }
        calibration_request_pending_ = true;
        calibration_request_handler_({message->seconds, message->budget.maximum_ms, message->goal});
        return true;
      }
      if (message->kind == CalibrationMessageKind::complete) {
        if (!authenticated_ || !service_.adaptive_calibration() || flow_ != Flow::awaiting_debug_report ||
            message->goal != service_.calibration_setup(stream_id_).goal || envelope->stream_id != stream_id_ || message->plan_id != stream_id_) return Fail(ErrorCode::protocol,"unexpected local calibration result");
        flow_ = Flow::debug_complete;
        service_.MarkDebugResultReceived(debug_session_id_);
        return true;
      }
      if (!authenticated_ || !service_.environment_calibration() || !peer_supports_calibration_ ||
          flow_ != Flow::debug_stream_active || envelope->stream_id != stream_id_) {
        return Fail(ErrorCode::protocol, "unexpected calibration message");
      }
      if (!service_.HandleCalibrationMessage(*message)) return Fail(ErrorCode::protocol, "invalid calibration state");
      return true;
    }
    case wire::ControlMessageType::audio_setup:
      if (!authenticated_ || !peer_coordinated_audio_ || envelope->stream_id != stream_id_ ||
          (flow_ != Flow::stream_ack && flow_ != Flow::debug_stream_ack) ||
          (service_.environment_calibration() &&
           envelope->maximum_ms != service_.calibration_setup(stream_id_).budget.maximum_ms) ||
          !service_.ConfigurePlayoutBudget(envelope->target_ms, envelope->maximum_ms,
                                          envelope->output_reserve_ms)) {
        return Fail(ErrorCode::stream_state, "unexpected AudioSetup");
      }
      if (envelope->audio_codec != 0 && (!peer_supports_live_compression_ ||
          service_.network_probe() || service_.music_test()))
        return Fail(ErrorCode::protocol, "unexpected live audio codec");
      if (!service_.ConfigureAudioFormat(*envelope))
        return Fail(ErrorCode::audio_unavailable, "Unable to initialize audio codec");
      return Send(*envelope);
    case wire::ControlMessageType::clock_request: {
      if (!authenticated_ || !peer_coordinated_audio_) {
        return Fail(ErrorCode::stream_state, "unexpected ClockRequest");
      }
      wire::ControlEnvelope response;
      response.type = wire::ControlMessageType::clock_response;
      response.request_id = envelope->request_id;
      response.local_sent_ns = envelope->local_sent_ns;
      response.remote_received_ns = static_cast<std::uint64_t>(
          std::chrono::duration_cast<std::chrono::nanoseconds>(
              std::chrono::steady_clock::now().time_since_epoch()).count());
      response.remote_sent_ns = static_cast<std::uint64_t>(
          std::chrono::duration_cast<std::chrono::nanoseconds>(
              std::chrono::steady_clock::now().time_since_epoch()).count());
      return Send(response);
    }
    case wire::ControlMessageType::connect_request:
      return HandleConnect(*envelope);
    case wire::ControlMessageType::pair_spake_b:
      return HandlePairSpakeB(*envelope);
    case wire::ControlMessageType::pair_confirm_b:
      return HandlePairConfirmB(*envelope);
    case wire::ControlMessageType::auth_response:
      return HandleAuthResponse(*envelope);
    case wire::ControlMessageType::receiver_ready:
      return HandleReceiverReady();
    case wire::ControlMessageType::diagnostics_report_start:
      return HandleReportStart(*envelope);
    case wire::ControlMessageType::diagnostics_report_chunk:
      return HandleReportChunk(*envelope);
    case wire::ControlMessageType::diagnostics_report_end:
      return HandleReportEnd(*envelope);
    case wire::ControlMessageType::start_stream_ack:
      if ((flow_ != Flow::stream_ack && flow_ != Flow::debug_stream_ack) ||
          !service_.MarkStartStreamAckWritten(envelope->stream_id)) {
        return Fail(ErrorCode::stream_state, "unexpected StartStreamAck");
      }
      flow_ = flow_ == Flow::debug_stream_ack
                  ? Flow::debug_stream_active
                  : Flow::idle;
      if (!volume_session_) volume_session_ = next_volume_session.fetch_add(1, std::memory_order_relaxed);
      if (connection_handler_) connection_handler_(true, peer_wants_reliable_, volume_session_);
      return true;
    case wire::ControlMessageType::audio_progress:
      if ((!peer_wants_reliable_ && !service_.network_probe() && !service_.music_test()) || !authenticated_) {
        return Fail(ErrorCode::stream_state, "unexpected AudioProgress");
      }
      if (flow_ != Flow::idle && flow_ != Flow::debug_stream_active) {
        return true;
      }
      if (!service_.ObserveAudioProgress(
              envelope->stream_id, envelope->audio_generation,
              envelope->has_audio_sequence
                  ? std::optional<std::uint32_t>(envelope->audio_sequence)
                  : std::nullopt,
              envelope->feedback_at_ns,
              envelope->has_played_source_frame ? std::optional(envelope->played_source_frame) : std::nullopt,
              envelope->buffered_ms)) {
        return Fail(ErrorCode::stream_state, "unexpected AudioProgress");
      }
      return true;
    case wire::ControlMessageType::repair_request:
      if (!authenticated_ || !peer_coordinated_audio_) {
        return Fail(ErrorCode::stream_state, "unexpected RepairRequest");
      }
      return service_.HandleRepairRequest(*envelope);
    default:
      return Fail(ErrorCode::protocol, "unexpected control message");
  }
}

void SenderAuthentication::OnCaptureReset() {
  std::lock_guard lock(mutex_);
  if (authenticated_ && flow_ == Flow::idle) {
    (void)StartMediaStream();
  }
}

void SenderAuthentication::Reset() noexcept {
  std::lock_guard lock(mutex_);
  if (authenticated_ && connection_handler_) connection_handler_(false, false, volume_session_);
  volume_session_ = 0;
  if (report_upload_active_) {
    report_store_.Abort(report_upload_session_id_);
  }
  flow_ = Flow::idle;
  authenticated_ = false;
  session_credential_.reset();
  calibration_request_pending_ = false;
  remember_pairing_ = false;
  peer_supports_diagnostics_ = false;
  peer_supports_network_probe_ = false;
  peer_wants_reliable_ = false;
  peer_coordinated_audio_ = false;
  peer_supports_calibration_ = false;
  peer_supports_system_volume_ = false;
  peer_reports_volume_permission_ = false;
  device_type_ = wire::ReceiverDeviceType::unspecified;
  system_volume_.reset();
  volume_adjustable_ = false;
  volume_request_pending_ = false;
  volume_adjusting_ = false;
  volume_requested_at_ = {};
  peer_supports_adaptive_calibration_ = false;
  report_upload_active_ = false;
  report_upload_session_id_.fill(std::byte{0});
  debug_session_id_.fill(std::byte{0});
  spake_session_.reset();
  spake_result_.reset();
  remembered_verifier_.reset();
  stream_id_ = 0;
}

}  // namespace hearport::windows
