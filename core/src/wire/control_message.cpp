#include "hearport/wire/control_message.h"
#include "hearport/wire/control_framing.h"

#include <algorithm>
#include <limits>
#include <stdexcept>
#include <utility>

namespace hearport::wire {
namespace {

constexpr std::size_t kMaxPayload = kControlMessageMaxBytes;

std::uint8_t ByteValue(std::byte value) noexcept {
  return std::to_integer<std::uint8_t>(value);
}

void AppendVarint(std::uint64_t value, std::vector<std::byte>& output) {
  while (value >= 0x80u) {
    output.push_back(std::byte{static_cast<unsigned char>(value | 0x80u)});
    value >>= 7;
  }
  output.push_back(std::byte{static_cast<unsigned char>(value)});
}

void AppendTag(std::uint32_t field,
               std::uint8_t wire_type,
               std::vector<std::byte>& output) {
  AppendVarint((field << 3) | wire_type, output);
}

void AppendBytes(std::uint32_t field,
                 std::span<const std::byte> value,
                 std::vector<std::byte>& output) {
  AppendTag(field, 2, output);
  if (value.size() > std::numeric_limits<std::uint32_t>::max()) {
    throw std::invalid_argument("protobuf bytes field is too large");
  }
  AppendVarint(static_cast<std::uint32_t>(value.size()), output);
  output.insert(output.end(), value.begin(), value.end());
}

void AppendString(std::uint32_t field,
                  const std::string& value,
                  std::vector<std::byte>& output) {
  AppendBytes(field,
              std::span<const std::byte>(
                  reinterpret_cast<const std::byte*>(value.data()),
                  value.size()),
              output);
}

class Reader {
 public:
  explicit Reader(std::span<const std::byte> bytes) : bytes_(bytes) {}

  template <typename T>
  bool ReadVarint(T& value) noexcept {
    value = 0;
    constexpr auto bits = sizeof(T) * 8;
    constexpr auto count = (bits + 6) / 7;
    for (std::size_t index = 0; index < count; ++index) {
      if (offset_ == bytes_.size()) {
        return false;
      }
      const auto byte = ByteValue(bytes_[offset_++]);
      if (index == count - 1 && byte >= (1u << (bits - index * 7))) {
        return false;
      }
      value |= static_cast<T>(byte & 0x7fu) << (index * 7);
      if ((byte & 0x80u) == 0) {
        return true;
      }
    }
    return false;
  }

  bool ReadTag(std::uint32_t& field, std::uint8_t& wire_type) noexcept {
    std::uint32_t tag = 0;
    if (!ReadVarint(tag) || tag == 0 || (tag >> 3) == 0 ||
        (tag >> 3) > 0x1fffffff) {
      return false;
    }
    field = tag >> 3;
    wire_type = static_cast<std::uint8_t>(tag & 0x07u);
    return wire_type == 0 || wire_type == 1 || wire_type == 2 ||
           wire_type == 5;
  }

  bool Skip(std::uint8_t wire_type) noexcept {
    switch (wire_type) {
      case 0: {
        std::uint64_t value = 0;
        return ReadVarint(value);
      }
      case 1:
        if (bytes_.size() - offset_ < 8) return false;
        offset_ += 8;
        return true;
      case 2: {
        std::uint32_t length = 0;
        if (!ReadVarint(length) || length > kMaxPayload ||
            length > bytes_.size() - offset_) {
          return false;
        }
        offset_ += length;
        return true;
      }
      case 5:
        if (bytes_.size() - offset_ < 4) return false;
        offset_ += 4;
        return true;
      default:
        return false;
    }
  }

  bool ReadBytes(std::vector<std::byte>& value) noexcept {
    std::uint32_t length = 0;
    if (!ReadVarint(length) || length > kMaxPayload ||
        length > bytes_.size() - offset_) {
      return false;
    }
    value.assign(bytes_.begin() + static_cast<std::ptrdiff_t>(offset_),
                 bytes_.begin() +
                     static_cast<std::ptrdiff_t>(offset_ + length));
    offset_ += length;
    return true;
  }

  bool ReadString(std::string& value) noexcept {
    std::vector<std::byte> bytes;
    if (!ReadBytes(bytes)) {
      return false;
    }
    value.resize(bytes.size());
    std::transform(bytes.begin(), bytes.end(), value.begin(), ByteValue);
    return true;
  }

  bool AtEnd() const noexcept { return offset_ == bytes_.size(); }

 private:
  std::span<const std::byte> bytes_;
  std::size_t offset_ = 0;
};

bool ExactLength(const std::vector<std::byte>& value, std::size_t length) {
  return value.size() == length;
}

bool NoDiagnosticFields(const ControlEnvelope& envelope) noexcept {
  return envelope.duration_seconds == 0 && envelope.reason == 0 &&
         envelope.format_version == 0 && envelope.total_bytes == 0 &&
         envelope.chunk_count == 0 && envelope.chunk_index == 0;
}

bool NoControlHeaderFields(const ControlEnvelope& envelope) noexcept {
  return envelope.auth_mode == AuthMode::unspecified &&
         envelope.error_code == ErrorCode::unspecified &&
         envelope.error_message.empty() && envelope.feature_bits == 0;
}

bool ValidateEnvelope(const ControlEnvelope& envelope) noexcept {
  if (envelope.type != ControlMessageType::connect_request &&
      envelope.device_type != ReceiverDeviceType::unspecified) {
    return false;
  }
  if (envelope.type != ControlMessageType::system_volume_report && envelope.volume_can_adjust) {
    return false;
  }
  if (envelope.type != ControlMessageType::audio_progress &&
      envelope.type != ControlMessageType::repair_request &&
      (envelope.audio_generation != 0 || envelope.audio_sequence != 0 ||
       envelope.has_audio_sequence)) {
    return false;
  }
  switch (envelope.type) {
    case ControlMessageType::system_volume_request:
    case ControlMessageType::system_volume_report:
      return envelope.request_id != 0 && envelope.volume_percent.value_or(0) <= 100;
    case ControlMessageType::session_end: {
      auto empty=envelope; empty.type=ControlMessageType::receiver_ready; empty.reason=0;
      return (envelope.reason==1 || envelope.reason==2 || envelope.reason==3) && ValidateEnvelope(empty);
    }
    case ControlMessageType::session_end_ack: {
      auto empty=envelope; empty.type=ControlMessageType::receiver_ready;
      return ValidateEnvelope(empty);
    }
    case ControlMessageType::probe_manifest:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.stream_id != 0 && !envelope.bytes1.empty() && envelope.bytes1.size() <= 2048;
    case ControlMessageType::audio_setup:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ((envelope.audio_codec == 0 && envelope.audio_bitrate == 0 &&
               envelope.audio_frame_count == 0 && envelope.codec_lookahead_frames == 0) ||
              (envelope.audio_codec == 1 &&
               (envelope.audio_bitrate == 192000 || envelope.audio_bitrate == 256000) &&
               (envelope.audio_frame_count == 120 || envelope.audio_frame_count == 240 ||
                envelope.audio_frame_count == 480) && envelope.codec_lookahead_frames <= 960)) &&
             envelope.stream_id != 0 && envelope.maximum_ms <= 2000 &&
             envelope.target_ms > envelope.output_reserve_ms &&
             envelope.maximum_ms >= envelope.target_ms;
    case ControlMessageType::clock_request:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.request_id != 0 && envelope.local_sent_ns != 0;
    case ControlMessageType::clock_response:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.request_id != 0 && envelope.local_sent_ns != 0 &&
             envelope.remote_received_ns != 0 &&
             envelope.remote_sent_ns >= envelope.remote_received_ns;
    case ControlMessageType::repair_request:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.stream_id != 0 && envelope.audio_generation != 0 &&
             !envelope.repair_sequences.empty() && envelope.repair_sequences.size() <= 16 &&
             envelope.duration_seconds == 0 && envelope.maximum_ms > 0 &&
             envelope.maximum_ms <= 2000;
    case ControlMessageType::connect_request:
      return IsValidAuthMode(envelope.auth_mode) &&
             ((envelope.auth_mode == AuthMode::remembered &&
               ExactLength(envelope.bytes1, 16)) ||
              (envelope.auth_mode != AuthMode::remembered &&
               envelope.bytes1.empty())) &&
             envelope.error_code == ErrorCode::unspecified &&
             envelope.bytes2.empty() && envelope.error_message.empty() &&
             envelope.stream_id == 0 && NoDiagnosticFields(envelope);
    case ControlMessageType::session_ready:
      return envelope.auth_mode == AuthMode::unspecified &&
             envelope.error_code == ErrorCode::unspecified &&
             envelope.error_message.empty() && envelope.bytes1.empty() &&
             envelope.bytes2.empty() && envelope.stream_id == 0 &&
             NoDiagnosticFields(envelope);
    case ControlMessageType::error:
      return IsValidErrorCode(envelope.error_code) &&
             envelope.auth_mode == AuthMode::unspecified &&
             envelope.bytes1.empty() && envelope.bytes2.empty() &&
             envelope.stream_id == 0 && envelope.feature_bits == 0 &&
             NoDiagnosticFields(envelope);
    case ControlMessageType::pair_spake_a:
    case ControlMessageType::pair_spake_b:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 65) && envelope.bytes2.empty() &&
             envelope.stream_id == 0;
    case ControlMessageType::pair_confirm_a:
    case ControlMessageType::pair_confirm_b:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 32) && envelope.bytes2.empty() &&
             envelope.stream_id == 0;
    case ControlMessageType::pair_credential:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 16) &&
             ExactLength(envelope.bytes2, 32) && envelope.stream_id == 0;
    case ControlMessageType::auth_challenge:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 32) && envelope.bytes2.empty() &&
             envelope.stream_id == 0;
    case ControlMessageType::auth_response:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 16) &&
             ExactLength(envelope.bytes2, 32) && envelope.stream_id == 0;
    case ControlMessageType::start_stream:
    case ControlMessageType::start_stream_ack:
      return envelope.stream_id != 0 && NoControlHeaderFields(envelope) &&
             NoDiagnosticFields(envelope) && envelope.bytes1.empty() &&
             envelope.bytes2.empty();
    case ControlMessageType::receiver_ready:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.stream_id == 0 && envelope.bytes1.empty() &&
             envelope.bytes2.empty();
    case ControlMessageType::diagnostics_start:
      return NoControlHeaderFields(envelope) &&
             envelope.reason == 0 && envelope.format_version == 0 &&
             envelope.total_bytes == 0 && envelope.chunk_count == 0 &&
             envelope.chunk_index == 0 && ExactLength(envelope.bytes1, 16) &&
             envelope.bytes2.empty() && envelope.stream_id != 0 &&
             envelope.duration_seconds >= 60 &&
             envelope.duration_seconds <= 86400;
    case ControlMessageType::diagnostics_end:
      return NoControlHeaderFields(envelope) && envelope.duration_seconds == 0 &&
             envelope.reason != 0 && envelope.format_version == 0 &&
             envelope.total_bytes == 0 && envelope.chunk_count == 0 &&
             envelope.chunk_index == 0 && ExactLength(envelope.bytes1, 16) &&
             envelope.bytes2.empty() && envelope.stream_id == 0;
    case ControlMessageType::diagnostics_report_start:
      return NoControlHeaderFields(envelope) && envelope.duration_seconds == 0 &&
             envelope.reason == 0 && envelope.format_version != 0 &&
             envelope.total_bytes != 0 && envelope.chunk_count != 0 &&
             envelope.chunk_index == 0 && ExactLength(envelope.bytes1, 16) &&
             envelope.bytes2.empty() && envelope.stream_id == 0;
    case ControlMessageType::diagnostics_report_chunk:
      return NoControlHeaderFields(envelope) && envelope.duration_seconds == 0 &&
             envelope.reason == 0 && envelope.format_version == 0 &&
             envelope.total_bytes == 0 && envelope.chunk_count == 0 &&
             ExactLength(envelope.bytes1, 16) &&
             !envelope.bytes2.empty() &&
             envelope.bytes2.size() <= kDiagnosticReportChunkMaxBytes &&
             envelope.stream_id == 0;
    case ControlMessageType::diagnostics_report_end:
    case ControlMessageType::diagnostics_report_received:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             ExactLength(envelope.bytes1, 16) && envelope.bytes2.empty() &&
             envelope.stream_id == 0;
    case ControlMessageType::audio_progress:
      return NoControlHeaderFields(envelope) && NoDiagnosticFields(envelope) &&
             envelope.bytes1.empty() && envelope.bytes2.empty() &&
             envelope.stream_id != 0 && envelope.audio_generation != 0 &&
             (envelope.has_audio_sequence || envelope.audio_sequence == 0);
  }
  return false;
}

bool ParseConnect(std::span<const std::byte> bytes,
                  ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool auth_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 0) {
      std::uint32_t value = 0;
      if (!reader.ReadVarint(value)) return false;
      envelope.auth_mode = value <= 3 ? static_cast<AuthMode>(value)
                                      : AuthMode::unspecified;
      auth_seen = true;
    } else if (field == 2 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
    } else if (field == 3 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.feature_bits)) return false;
    } else if (field == 4 && wire_type == 0) {
      std::uint32_t value = 0;
      if (!reader.ReadVarint(value)) return false;
      envelope.device_type = value <= static_cast<std::uint32_t>(ReceiverDeviceType::android_tablet)
          ? static_cast<ReceiverDeviceType>(value) : ReceiverDeviceType::unspecified;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return auth_seen;
}

bool ParseBytes1(std::span<const std::byte> bytes,
                 ControlEnvelope& envelope) noexcept;

bool ParseSessionReady(std::span<const std::byte> bytes,
                       ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.feature_bits)) return false;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return true;
}

bool ParseDiagnosticsStart(std::span<const std::byte> bytes,
                           ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool session_seen = false;
  bool stream_seen = false;
  bool duration_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      session_seen = true;
    } else if (field == 2 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.stream_id)) return false;
      stream_seen = true;
    } else if (field == 3 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.duration_seconds)) return false;
      duration_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return session_seen && stream_seen && duration_seen;
}

bool ParseDiagnosticsEnd(std::span<const std::byte> bytes,
                         ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool session_seen = false;
  bool reason_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      session_seen = true;
    } else if (field == 2 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.reason)) return false;
      reason_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return session_seen && reason_seen;
}

bool ParseDiagnosticsReportStart(std::span<const std::byte> bytes,
                                 ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool session_seen = false;
  bool format_seen = false;
  bool total_seen = false;
  bool chunks_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      session_seen = true;
    } else if (field == 2 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.format_version)) return false;
      format_seen = true;
    } else if (field == 3 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.total_bytes)) return false;
      total_seen = true;
    } else if (field == 4 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.chunk_count)) return false;
      chunks_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return session_seen && format_seen && total_seen && chunks_seen;
}

bool ParseDiagnosticsReportChunk(std::span<const std::byte> bytes,
                                 ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool session_seen = false;
  bool index_seen = false;
  bool data_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      session_seen = true;
    } else if (field == 2 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.chunk_index)) return false;
      index_seen = true;
    } else if (field == 3 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes2)) return false;
      data_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return session_seen && index_seen && data_seen;
}

bool ParseDiagnosticsReportSession(std::span<const std::byte> bytes,
                                   ControlEnvelope& envelope) noexcept {
  return ParseBytes1(bytes, envelope);
}

bool ParseEmpty(std::span<const std::byte> bytes) noexcept {
  Reader reader(bytes);
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type) || !reader.Skip(wire_type)) return false;
  }
  return true;
}

bool ParseError(std::span<const std::byte> bytes,
                ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool code_seen = false;
  bool message_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 0) {
      std::uint32_t value = 0;
      if (!reader.ReadVarint(value)) return false;
      envelope.error_code = value <= 7 ? static_cast<ErrorCode>(value)
                                       : ErrorCode::unspecified;
      code_seen = true;
    } else if (field == 2 && wire_type == 2) {
      if (!reader.ReadString(envelope.error_message)) return false;
      message_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return code_seen;
}

bool ParseBytes1(std::span<const std::byte> bytes,
                 ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool value_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      value_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return value_seen;
}

bool ParseCredential(std::span<const std::byte> bytes,
                     ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool first_seen = false;
  bool second_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes1)) return false;
      first_seen = true;
    } else if (field == 2 && wire_type == 2) {
      if (!reader.ReadBytes(envelope.bytes2)) return false;
      second_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return first_seen && second_seen;
}

bool ParseStream(std::span<const std::byte> bytes,
                 ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool value_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.stream_id)) return false;
      value_seen = true;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return value_seen;
}

bool ParseAudioProgress(std::span<const std::byte> bytes,
                        ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  bool stream_seen = false;
  bool generation_seen = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return false;
    if (field == 1 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.stream_id)) return false;
      stream_seen = true;
    } else if (field == 2 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.audio_generation)) return false;
      generation_seen = true;
    } else if (field == 3 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.audio_sequence)) return false;
      envelope.has_audio_sequence = true;
    } else if (field == 4 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.played_source_frame)) return false;
      envelope.has_played_source_frame = true;
    } else if (field == 5 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.feedback_at_ns)) return false;
    } else if (field == 6 && wire_type == 0) {
      if (!reader.ReadVarint(envelope.buffered_ms)) return false;
    } else if (!reader.Skip(wire_type)) {
      return false;
    }
  }
  return stream_seen && generation_seen;
}

bool ParseSystemVolume(std::span<const std::byte> bytes, ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire = 0;
    if (!reader.ReadTag(field, wire)) return false;
    if (field == 1 && wire == 0) {
      if (!reader.ReadVarint(envelope.request_id)) return false;
    } else if (field == 2 && wire == 0) {
      std::uint32_t percent = 0;
      if (!reader.ReadVarint(percent)) return false;
      envelope.volume_percent = percent;
    } else if (field == 3 && wire == 0 && envelope.type == ControlMessageType::system_volume_report) {
      std::uint32_t value = 0;
      if (!reader.ReadVarint(value)) return false;
      envelope.volume_can_adjust = value != 0;
    } else if (!reader.Skip(wire)) {
      return false;
    }
  }
  return true;
}

bool ParseCoordinated(std::span<const std::byte> bytes,
                      ControlEnvelope& envelope) noexcept {
  Reader reader(bytes);
  unsigned seen = 0;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire = 0;
    if (!reader.ReadTag(field, wire)) return false;
    if (envelope.type == ControlMessageType::probe_manifest) {
      if (field == 1 && wire == 0) { if (!reader.ReadVarint(envelope.stream_id)) return false; seen |= 1; }
      else if (field == 2 && wire == 2) { if (!reader.ReadBytes(envelope.bytes1)) return false; seen |= 2; }
      else if (!reader.Skip(wire)) return false;
      continue;
    }
    if (envelope.type == ControlMessageType::audio_setup && field >= 5 && field <= 8 && wire == 0) {
      auto* value = field == 5 ? &envelope.audio_codec : field == 6 ? &envelope.audio_bitrate :
                    field == 7 ? &envelope.audio_frame_count : &envelope.codec_lookahead_frames;
      if (!reader.ReadVarint(*value)) return false;
      continue;
    }
    if (wire != 0 || field == 0 || field > 4) {
      if (!reader.Skip(wire)) return false;
      continue;
    }
    seen |= 1u << (field - 1);
    if (envelope.type == ControlMessageType::audio_setup) {
      auto* value = field == 1 ? &envelope.stream_id : field == 2 ? &envelope.target_ms :
                    field == 3 ? &envelope.maximum_ms : &envelope.output_reserve_ms;
      if (!reader.ReadVarint(*value)) return false;
    } else if (envelope.type == ControlMessageType::repair_request) {
      if (field == 4) {
        std::uint32_t sequence = 0;
        if (!reader.ReadVarint(sequence) || envelope.repair_sequences.size() >= 16) return false;
        envelope.repair_sequences.push_back(sequence);
      } else {
        auto* value = field == 1 ? &envelope.stream_id : field == 2 ?
                      &envelope.audio_generation : &envelope.maximum_ms;
        if (!reader.ReadVarint(*value)) return false;
      }
    } else if (field == 1) {
      if (!reader.ReadVarint(envelope.request_id)) return false;
    } else {
      auto* value = field == 2 ? &envelope.local_sent_ns : field == 3 ?
                    &envelope.remote_received_ns : &envelope.remote_sent_ns;
      if (!reader.ReadVarint(*value)) return false;
    }
  }
  return (seen & ((envelope.type == ControlMessageType::clock_request || envelope.type == ControlMessageType::probe_manifest) ? 3u : 15u)) ==
                 ((envelope.type == ControlMessageType::clock_request || envelope.type == ControlMessageType::probe_manifest) ? 3u : 15u);
}

}  // namespace

std::vector<std::byte> EncodeControlEnvelope(const ControlEnvelope& envelope) {
  if (!ValidateEnvelope(envelope)) {
    throw std::invalid_argument("invalid HearPort control envelope");
  }
  std::vector<std::byte> submessage;
  auto scalar = [&](std::uint32_t field, std::uint64_t value) {
    AppendTag(field, 0, submessage);
    AppendVarint(value, submessage);
  };
  switch (envelope.type) {
    case ControlMessageType::probe_manifest:
      scalar(1, envelope.stream_id);
      AppendBytes(2, envelope.bytes1, submessage);
      break;
    case ControlMessageType::audio_setup:
      scalar(1, envelope.stream_id);
      scalar(2, envelope.target_ms);
      scalar(3, envelope.maximum_ms);
      scalar(4, envelope.output_reserve_ms);
      if (envelope.audio_codec != 0) {
        scalar(5, envelope.audio_codec);
        scalar(6, envelope.audio_bitrate);
        scalar(7, envelope.audio_frame_count);
        if (envelope.codec_lookahead_frames) scalar(8, envelope.codec_lookahead_frames);
      }
      break;
    case ControlMessageType::clock_request:
    case ControlMessageType::clock_response:
      scalar(1, envelope.request_id);
      scalar(2, envelope.local_sent_ns);
      if (envelope.type == ControlMessageType::clock_response) {
        scalar(3, envelope.remote_received_ns);
        scalar(4, envelope.remote_sent_ns);
      }
      break;
    case ControlMessageType::system_volume_request:
    case ControlMessageType::system_volume_report:
      scalar(1, envelope.request_id);
      if (envelope.volume_percent) scalar(2, *envelope.volume_percent);
      if (envelope.volume_can_adjust) scalar(3, *envelope.volume_can_adjust);
      break;
    case ControlMessageType::repair_request:
      scalar(1, envelope.stream_id);
      scalar(2, envelope.audio_generation);
      scalar(3, envelope.maximum_ms);
      for (auto sequence : envelope.repair_sequences) scalar(4, sequence);
      break;
    case ControlMessageType::connect_request:
      AppendTag(1, 0, submessage);
      AppendVarint(static_cast<std::uint32_t>(envelope.auth_mode), submessage);
      if (!envelope.bytes1.empty()) AppendBytes(2, envelope.bytes1, submessage);
      if (envelope.feature_bits != 0) {
        AppendTag(3, 0, submessage);
        AppendVarint(envelope.feature_bits, submessage);
      }
      if (envelope.device_type != ReceiverDeviceType::unspecified)
        scalar(4, static_cast<std::uint32_t>(envelope.device_type));
      break;
    case ControlMessageType::session_ready:
      if (envelope.feature_bits != 0) {
        AppendTag(1, 0, submessage);
        AppendVarint(envelope.feature_bits, submessage);
      }
      break;
    case ControlMessageType::error:
      AppendTag(1, 0, submessage);
      AppendVarint(static_cast<std::uint32_t>(envelope.error_code), submessage);
      if (!envelope.error_message.empty())
        AppendString(2, envelope.error_message, submessage);
      break;
    case ControlMessageType::pair_spake_a:
    case ControlMessageType::pair_spake_b:
    case ControlMessageType::pair_confirm_a:
    case ControlMessageType::pair_confirm_b:
    case ControlMessageType::auth_challenge:
      AppendBytes(1, envelope.bytes1, submessage);
      break;
    case ControlMessageType::pair_credential:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendBytes(2, envelope.bytes2, submessage);
      break;
    case ControlMessageType::auth_response:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendBytes(2, envelope.bytes2, submessage);
      break;
    case ControlMessageType::start_stream:
    case ControlMessageType::start_stream_ack:
      AppendTag(1, 0, submessage);
      AppendVarint(envelope.stream_id, submessage);
      break;
    case ControlMessageType::session_end:
      AppendTag(1,0,submessage); AppendVarint(envelope.reason,submessage); break;
    case ControlMessageType::session_end_ack:
    case ControlMessageType::receiver_ready:
      break;
    case ControlMessageType::diagnostics_start:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendTag(2, 0, submessage);
      AppendVarint(envelope.stream_id, submessage);
      AppendTag(3, 0, submessage);
      AppendVarint(envelope.duration_seconds, submessage);
      break;
    case ControlMessageType::diagnostics_end:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendTag(2, 0, submessage);
      AppendVarint(envelope.reason, submessage);
      break;
    case ControlMessageType::diagnostics_report_start:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendTag(2, 0, submessage);
      AppendVarint(envelope.format_version, submessage);
      AppendTag(3, 0, submessage);
      AppendVarint(envelope.total_bytes, submessage);
      AppendTag(4, 0, submessage);
      AppendVarint(envelope.chunk_count, submessage);
      break;
    case ControlMessageType::diagnostics_report_chunk:
      AppendBytes(1, envelope.bytes1, submessage);
      AppendTag(2, 0, submessage);
      AppendVarint(envelope.chunk_index, submessage);
      AppendBytes(3, envelope.bytes2, submessage);
      break;
    case ControlMessageType::diagnostics_report_end:
    case ControlMessageType::diagnostics_report_received:
      AppendBytes(1, envelope.bytes1, submessage);
      break;
    case ControlMessageType::audio_progress:
      AppendTag(1, 0, submessage);
      AppendVarint(envelope.stream_id, submessage);
      AppendTag(2, 0, submessage);
      AppendVarint(envelope.audio_generation, submessage);
      if (envelope.has_audio_sequence) {
        AppendTag(3, 0, submessage);
        AppendVarint(envelope.audio_sequence, submessage);
      }
      if (envelope.has_played_source_frame) scalar(4, envelope.played_source_frame);
      if (envelope.feedback_at_ns != 0) scalar(5, envelope.feedback_at_ns);
      if (envelope.buffered_ms != 0) scalar(6, envelope.buffered_ms);
      break;
  }

  const std::uint32_t envelope_field = [&] {
    switch (envelope.type) {
      case ControlMessageType::connect_request: return 1u;
      case ControlMessageType::session_ready: return 2u;
      case ControlMessageType::error: return 3u;
      case ControlMessageType::pair_spake_a: return 10u;
      case ControlMessageType::pair_spake_b: return 11u;
      case ControlMessageType::pair_confirm_a: return 12u;
      case ControlMessageType::pair_confirm_b: return 13u;
      case ControlMessageType::pair_credential: return 14u;
      case ControlMessageType::auth_challenge: return 20u;
      case ControlMessageType::auth_response: return 21u;
      case ControlMessageType::start_stream: return 30u;
      case ControlMessageType::start_stream_ack: return 31u;
      case ControlMessageType::session_end: return 45u;
      case ControlMessageType::session_end_ack: return 46u;
      case ControlMessageType::receiver_ready: return 32u;
      case ControlMessageType::diagnostics_start: return 33u;
      case ControlMessageType::diagnostics_end: return 34u;
      case ControlMessageType::diagnostics_report_start: return 35u;
      case ControlMessageType::diagnostics_report_chunk: return 36u;
      case ControlMessageType::diagnostics_report_end: return 37u;
      case ControlMessageType::diagnostics_report_received: return 38u;
      case ControlMessageType::audio_progress: return 39u;
      case ControlMessageType::probe_manifest: return 44u;
      case ControlMessageType::audio_setup: return 40u;
      case ControlMessageType::clock_request: return 41u;
      case ControlMessageType::clock_response: return 42u;
      case ControlMessageType::repair_request: return 43u;
      case ControlMessageType::system_volume_request: return 47u;
      case ControlMessageType::system_volume_report: return 48u;
    }
    return 0u;
  }();

  std::vector<std::byte> output;
  AppendBytes(envelope_field, submessage, output);
  if (output.size() > kMaxPayload) {
    throw std::invalid_argument("serialized control envelope is too large");
  }
  return output;
}

std::optional<ControlEnvelope> DecodeControlEnvelope(
    std::span<const std::byte> payload) noexcept {
  if (payload.empty() || payload.size() > kMaxPayload) return std::nullopt;
  Reader reader(payload);
  std::uint32_t selected_field = 0;
  std::vector<std::byte> selected_submessage;
  bool found = false;
  while (!reader.AtEnd()) {
    std::uint32_t field = 0;
    std::uint8_t wire_type = 0;
    if (!reader.ReadTag(field, wire_type)) return std::nullopt;
    const bool known_field =
        field == 1 || field == 2 || field == 3 || field == 10 ||
        field == 11 || field == 12 || field == 13 || field == 14 ||
        field == 20 || field == 21 || field == 30 || field == 31 ||
        (field >= 32 && field <= 48);
    if (!known_field || wire_type != 2) {
      if (!reader.Skip(wire_type)) return std::nullopt;
      continue;
    }
    if (!reader.ReadBytes(selected_submessage)) return std::nullopt;
    selected_field = field;
    found = true;
  }

  if (!found) return std::nullopt;
  ControlEnvelope envelope;
  bool parsed = false;
  switch (selected_field) {
    case 47:
    case 48:
      envelope.type = selected_field == 47 ? ControlMessageType::system_volume_request
                                           : ControlMessageType::system_volume_report;
      parsed = ParseSystemVolume(selected_submessage, envelope);
      break;
    case 45:
      envelope.type=ControlMessageType::session_end;
      parsed=ParseStream(selected_submessage,envelope);
      envelope.reason=envelope.stream_id; envelope.stream_id=0;
      break;
    case 46:
      envelope.type=ControlMessageType::session_end_ack;
      parsed=ParseEmpty(selected_submessage); break;
    case 44:
    case 40:
    case 41:
    case 42:
    case 43:
      envelope.type = selected_field == 44 ? ControlMessageType::probe_manifest :
                      selected_field == 40 ? ControlMessageType::audio_setup :
                      selected_field == 41 ? ControlMessageType::clock_request :
                      selected_field == 42 ? ControlMessageType::clock_response :
                                             ControlMessageType::repair_request;
      parsed = ParseCoordinated(selected_submessage, envelope);
      break;
    case 1:
      envelope.type = ControlMessageType::connect_request;
      parsed = ParseConnect(selected_submessage, envelope);
      break;
    case 2:
      envelope.type = ControlMessageType::session_ready;
      parsed = ParseSessionReady(selected_submessage, envelope);
      break;
    case 3:
      envelope.type = ControlMessageType::error;
      parsed = ParseError(selected_submessage, envelope);
      break;
    case 10:
      envelope.type = ControlMessageType::pair_spake_a;
      parsed = ParseBytes1(selected_submessage, envelope);
      break;
    case 11:
      envelope.type = ControlMessageType::pair_spake_b;
      parsed = ParseBytes1(selected_submessage, envelope);
      break;
    case 12:
      envelope.type = ControlMessageType::pair_confirm_a;
      parsed = ParseBytes1(selected_submessage, envelope);
      break;
    case 13:
      envelope.type = ControlMessageType::pair_confirm_b;
      parsed = ParseBytes1(selected_submessage, envelope);
      break;
    case 14:
      envelope.type = ControlMessageType::pair_credential;
      parsed = ParseCredential(selected_submessage, envelope);
      break;
    case 20:
      envelope.type = ControlMessageType::auth_challenge;
      parsed = ParseBytes1(selected_submessage, envelope);
      break;
    case 21:
      envelope.type = ControlMessageType::auth_response;
      parsed = ParseCredential(selected_submessage, envelope);
      break;
    case 30:
      envelope.type = ControlMessageType::start_stream;
      parsed = ParseStream(selected_submessage, envelope);
      break;
    case 31:
      envelope.type = ControlMessageType::start_stream_ack;
      parsed = ParseStream(selected_submessage, envelope);
      break;
    case 32:
      envelope.type = ControlMessageType::receiver_ready;
      parsed = ParseEmpty(selected_submessage);
      break;
    case 33:
      envelope.type = ControlMessageType::diagnostics_start;
      parsed = ParseDiagnosticsStart(selected_submessage, envelope);
      break;
    case 34:
      envelope.type = ControlMessageType::diagnostics_end;
      parsed = ParseDiagnosticsEnd(selected_submessage, envelope);
      break;
    case 35:
      envelope.type = ControlMessageType::diagnostics_report_start;
      parsed = ParseDiagnosticsReportStart(selected_submessage, envelope);
      break;
    case 36:
      envelope.type = ControlMessageType::diagnostics_report_chunk;
      parsed = ParseDiagnosticsReportChunk(selected_submessage, envelope);
      break;
    case 37:
      envelope.type = ControlMessageType::diagnostics_report_end;
      parsed = ParseDiagnosticsReportSession(selected_submessage, envelope);
      break;
    case 38:
      envelope.type = ControlMessageType::diagnostics_report_received;
      parsed = ParseDiagnosticsReportSession(selected_submessage, envelope);
      break;
    case 39:
      envelope.type = ControlMessageType::audio_progress;
      parsed = ParseAudioProgress(selected_submessage, envelope);
      break;
  }
  return parsed && ValidateEnvelope(envelope)
             ? std::optional{std::move(envelope)}
             : std::nullopt;
}

}  // namespace hearport::wire
