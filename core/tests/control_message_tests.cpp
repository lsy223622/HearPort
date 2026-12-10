#include <cassert>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <iostream>
#include <span>
#include <vector>

#include "hearport/wire/control_message.h"

namespace {

void AppendVarint(std::uint32_t value, std::vector<std::byte>& output) {
  while (value >= 0x80u) {
    output.push_back(std::byte{static_cast<unsigned char>((value & 0x7fu) | 0x80u)});
    value >>= 7;
  }
  output.push_back(std::byte{static_cast<unsigned char>(value)});
}

void Append(std::span<const std::byte> bytes, std::vector<std::byte>& output) {
  output.insert(output.end(), bytes.begin(), bytes.end());
}

std::vector<std::byte> VarintField(std::uint32_t field, std::uint32_t value) {
  std::vector<std::byte> output;
  AppendVarint((field << 3) | 0u, output);
  AppendVarint(value, output);
  return output;
}

std::vector<std::byte> BytesField(std::uint32_t field,
                                  std::span<const std::byte> bytes) {
  std::vector<std::byte> output;
  AppendVarint((field << 3) | 2u, output);
  AppendVarint(static_cast<std::uint32_t>(bytes.size()), output);
  Append(bytes, output);
  return output;
}

std::vector<std::byte> Envelope(std::uint32_t field,
                                std::span<const std::byte> body) {
  return BytesField(field, body);
}

std::vector<std::byte> Join(std::initializer_list<std::vector<std::byte>> fields) {
  std::vector<std::byte> output;
  for (const auto& field : fields) Append(field, output);
  return output;
}

void Require(bool condition, const char* message) {
  if (!condition) {
    std::cerr << "test failure: " << message << '\n';
    std::exit(EXIT_FAILURE);
  }
}

}  // namespace

int main() {
  using hearport::AuthMode;
  using hearport::wire::ControlEnvelope;
  using hearport::wire::ControlMessageType;

  ControlEnvelope connect;
  connect.type = ControlMessageType::connect_request;
  connect.auth_mode = AuthMode::pair;
  const auto connect_bytes = hearport::wire::EncodeControlEnvelope(connect);
  assert(connect_bytes.size() == 4);
  assert(std::to_integer<unsigned int>(connect_bytes[0]) == 0x0a);
  assert(std::to_integer<unsigned int>(connect_bytes[1]) == 0x02);
  assert(std::to_integer<unsigned int>(connect_bytes[2]) == 0x08);
  assert(std::to_integer<unsigned int>(connect_bytes[3]) == 0x02);
  const auto decoded_connect = hearport::wire::DecodeControlEnvelope(connect_bytes);
  assert(decoded_connect.has_value());
  assert(decoded_connect->type == ControlMessageType::connect_request);
  assert(decoded_connect->auth_mode == AuthMode::pair);

  const auto identified_connect = Envelope(1, Join({VarintField(1, 2), VarintField(4, 3)}));
  const auto decoded_identified = hearport::wire::DecodeControlEnvelope(identified_connect);
  Require(decoded_identified &&
              hearport::wire::EncodeControlEnvelope(*decoded_identified) == identified_connect,
          "connect request preserves the receiver device type");
  const auto future_connect = Envelope(1, Join({VarintField(1, 2), VarintField(4, 99)}));
  const auto decoded_future = hearport::wire::DecodeControlEnvelope(future_connect);
  Require(decoded_future &&
              hearport::wire::EncodeControlEnvelope(*decoded_future) == connect_bytes,
          "unknown receiver device type leaves the connection usable");

  ControlEnvelope ack;
  ack.type = ControlMessageType::start_stream_ack;
  ack.stream_id = 7;
  const auto ack_bytes = hearport::wire::EncodeControlEnvelope(ack);
  assert(ack_bytes.size() == 5);
  assert(std::to_integer<unsigned int>(ack_bytes[0]) == 0xfa);
  assert(std::to_integer<unsigned int>(ack_bytes[1]) == 0x01);
  assert(std::to_integer<unsigned int>(ack_bytes[2]) == 0x02);
  assert(std::to_integer<unsigned int>(ack_bytes[3]) == 0x08);
  assert(std::to_integer<unsigned int>(ack_bytes[4]) == 0x07);
  assert(hearport::wire::DecodeControlEnvelope(ack_bytes)->stream_id == 7);

  const auto with_unknown = std::vector<std::byte>{
      std::byte{0x10}, std::byte{0x01}, connect_bytes[0], connect_bytes[1],
      connect_bytes[2], connect_bytes[3]};
  const auto decoded_with_unknown =
      hearport::wire::DecodeControlEnvelope(with_unknown);
  assert(decoded_with_unknown.has_value());
  assert(decoded_with_unknown->auth_mode == AuthMode::pair);

  const auto duplicate_scalar = std::vector<std::byte>{
      std::byte{0x0a}, std::byte{0x04}, std::byte{0x08}, std::byte{0x01},
      std::byte{0x08}, std::byte{0x02}};
  const auto decoded_duplicate =
      hearport::wire::DecodeControlEnvelope(duplicate_scalar);
  assert(decoded_duplicate.has_value());
  assert(decoded_duplicate->auth_mode == AuthMode::pair);

  const auto wrong_wire_after_valid = std::vector<std::byte>{
      std::byte{0x0a}, std::byte{0x02}, std::byte{0x08}, std::byte{0x02},
      std::byte{0x09}, std::byte{0x00}, std::byte{0x00}, std::byte{0x00},
      std::byte{0x00}, std::byte{0x00}, std::byte{0x00}, std::byte{0x00},
      std::byte{0x00}};
  const auto decoded_wrong_wire =
      hearport::wire::DecodeControlEnvelope(wrong_wire_after_valid);
  assert(decoded_wrong_wire.has_value());
  assert(decoded_wrong_wire->auth_mode == AuthMode::pair);

  auto malformed = ack_bytes;
  malformed.push_back(std::byte{0});
  assert(!hearport::wire::DecodeControlEnvelope(malformed).has_value());

  const auto session_id = std::vector<std::byte>(16, std::byte{0x11});
  const auto connect_features =
      Envelope(1, Join({VarintField(1, 2), VarintField(3, 1)}));
  const auto session_ready_features = Envelope(2, VarintField(1, 1));
  const auto receiver_ready = Envelope(32, {});
  const auto diagnostics_start = Envelope(
      33, Join({BytesField(1, session_id), VarintField(2, 7), VarintField(3, 60)}));
  const auto network_probe_start = Envelope(
      33, Join({BytesField(1, session_id), VarintField(2, 7), VarintField(3, 610)}));
  const auto diagnostics_end = Envelope(
      34, Join({BytesField(1, session_id), VarintField(2, 1)}));
  const auto report_start = Envelope(
      35, Join({BytesField(1, session_id), VarintField(2, 1),
                VarintField(3, 123), VarintField(4, 2)}));
  const auto report_chunk = Envelope(
      36, Join({BytesField(1, session_id), VarintField(2, 0),
                BytesField(3, std::vector<std::byte>{std::byte{'a'},
                                                    std::byte{'b'},
                                                    std::byte{'c'}})}));
  const auto report_end = Envelope(37, BytesField(1, session_id));
  const auto report_received = Envelope(38, BytesField(1, session_id));
  const std::vector<std::vector<std::byte>> new_messages{
      receiver_ready, diagnostics_start, diagnostics_end, report_start,
      report_chunk, report_end, report_received};
  for (const auto& message : new_messages) {
    const auto decoded = hearport::wire::DecodeControlEnvelope(message);
    Require(decoded.has_value(), "new diagnostic control message decodes");
    Require(hearport::wire::EncodeControlEnvelope(*decoded) == message,
            "diagnostic control message round-trips byte-for-byte");
  }
  const auto decoded_network_probe_start =
      hearport::wire::DecodeControlEnvelope(network_probe_start);
  Require(decoded_network_probe_start.has_value() &&
              decoded_network_probe_start->duration_seconds == 610,
          "network probe duration decodes");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_network_probe_start) ==
              network_probe_start,
          "network probe duration round-trips");
  const auto maximum_duration_start = Envelope(
      33, Join({BytesField(1, session_id), VarintField(2, 7), VarintField(3, 86400)}));
  Require(hearport::wire::DecodeControlEnvelope(maximum_duration_start).has_value(),
          "one-day diagnostic duration is accepted");
  const auto excessive_duration_start = Envelope(
      33, Join({BytesField(1, session_id), VarintField(2, 7), VarintField(3, 86401)}));
  Require(!hearport::wire::DecodeControlEnvelope(excessive_duration_start).has_value(),
          "diagnostic duration over one day is rejected");
  const auto decoded_connect_features =
      hearport::wire::DecodeControlEnvelope(connect_features);
  Require(decoded_connect_features.has_value(), "ConnectRequest features decode");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_connect_features) ==
              connect_features,
          "ConnectRequest features round-trip");
  const auto decoded_ready_features =
      hearport::wire::DecodeControlEnvelope(session_ready_features);
  Require(decoded_ready_features.has_value(), "SessionReady features decode");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_ready_features) ==
              session_ready_features,
          "SessionReady features round-trip");

  ControlEnvelope progress;
  progress.type = ControlMessageType::audio_progress;
  progress.stream_id = 7;
  progress.audio_generation = 1;
  progress.has_audio_sequence = true;
  progress.audio_sequence = 0;
  const auto progress_bytes = Envelope(
      39, Join({VarintField(1, 7), VarintField(2, 1), VarintField(3, 0)}));
  Require(hearport::wire::EncodeControlEnvelope(progress) == progress_bytes,
          "zero-sequence audio progress uses canonical field 39 bytes");
  const auto decoded_progress =
      hearport::wire::DecodeControlEnvelope(progress_bytes);
  Require(decoded_progress.has_value() && decoded_progress->has_audio_sequence &&
              decoded_progress->audio_sequence == 0,
          "audio progress preserves present sequence zero");
  progress.has_audio_sequence = false;
  Require(hearport::wire::EncodeControlEnvelope(progress) ==
              Envelope(39, Join({VarintField(1, 7), VarintField(2, 1)})),
          "audio progress can report before the first record");
  Require(!hearport::wire::DecodeControlEnvelope(
              Envelope(39, Join({VarintField(1, 7), VarintField(2, 0)})))
              .has_value(),
          "zero audio generation is rejected");

  const auto invalid_session = Envelope(
      33, Join({BytesField(1, std::span<const std::byte>(session_id).first(15)),
                VarintField(2, 7), VarintField(3, 60)}));
  Require(!hearport::wire::DecodeControlEnvelope(invalid_session).has_value(),
          "session IDs with invalid length are rejected");

  std::vector<std::byte> maximum_chunk(60 * 1024, std::byte{0xa5});
  const auto maximum_chunk_message = Envelope(
      36, Join({BytesField(1, session_id), VarintField(2, 0),
                BytesField(3, maximum_chunk)}));
  const auto decoded_maximum_chunk =
      hearport::wire::DecodeControlEnvelope(maximum_chunk_message);
  Require(decoded_maximum_chunk.has_value(), "60 KiB report chunk is accepted");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_maximum_chunk) ==
              maximum_chunk_message,
          "maximum report chunk round-trips");

  maximum_chunk.push_back(std::byte{0xa5});
  const auto oversized_chunk_message = Envelope(
      36, Join({BytesField(1, session_id), VarintField(2, 0),
                BytesField(3, maximum_chunk)}));
  Require(!hearport::wire::DecodeControlEnvelope(oversized_chunk_message).has_value(),
          "report chunks larger than 60 KiB are rejected");
  const auto setup = Envelope(40, Join({VarintField(1, 7), VarintField(2, 50),
                                       VarintField(3, 100), VarintField(4, 10)}));
  const auto decoded_setup = hearport::wire::DecodeControlEnvelope(setup);
  Require(decoded_setup.has_value(), "coordinated audio setup decodes");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_setup) == setup,
          "audio setup keeps its budget on the wire");
  const auto opus_setup = Envelope(40, Join({VarintField(1, 7), VarintField(2, 50),
      VarintField(3, 100), VarintField(4, 10), VarintField(5, 1),
      VarintField(6, 256000), VarintField(7, 240), VarintField(8, 120)}));
  const auto opus_decoded = hearport::wire::DecodeControlEnvelope(opus_setup);
  Require(opus_decoded && hearport::wire::EncodeControlEnvelope(*opus_decoded) == opus_setup,
          "audio setup preserves negotiated Opus format and lookahead");
  Require(!hearport::wire::DecodeControlEnvelope(Envelope(40, Join({
      VarintField(1, 7), VarintField(2, 50), VarintField(3, 100),
      VarintField(4, 10), VarintField(5, 1), VarintField(6, 256000),
      VarintField(7, 121)}))), "unsupported Opus frame duration is rejected");
  const std::vector<std::byte> clock_body{
      std::byte{8}, std::byte{1}, std::byte{16}, std::byte{0x80},
      std::byte{0x80}, std::byte{0x80}, std::byte{0x80}, std::byte{0x80},
      std::byte{0x20}, std::byte{0}};
  const auto clock = Envelope(41, std::span(clock_body).first(9));
  const auto decoded_clock = hearport::wire::DecodeControlEnvelope(clock);
  Require(decoded_clock.has_value(), "64-bit clock request decodes");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_clock) == clock,
          "clock timestamps are not truncated to 32 bits");
  Require(!hearport::wire::DecodeControlEnvelope(
              Envelope(40, Join({VarintField(1, 7), VarintField(2, 100),
                                 VarintField(3, 50), VarintField(4, 10)}))),
          "target cannot exceed maximum budget");
  const auto manifest = Envelope(44, Join({VarintField(1, 7), BytesField(2, session_id)}));
  const auto decoded_manifest = hearport::wire::DecodeControlEnvelope(manifest);
  Require(decoded_manifest.has_value(), "probe manifest decodes");
  Require(hearport::wire::EncodeControlEnvelope(*decoded_manifest) == manifest,
          "probe manifest is preserved exactly");
  const auto read_volume = Envelope(47, VarintField(1, 7));
  const auto set_zero = Envelope(47, Join({VarintField(1, 7), VarintField(2, 0)}));
  const auto reported = Envelope(48, Join({VarintField(1, 7), VarintField(2, 100)}));
  for (const auto& payload : {read_volume, set_zero, reported}) {
    const auto decoded = hearport::wire::DecodeControlEnvelope(payload);
    Require(decoded.has_value() && decoded->request_id == 7, "volume request ID decodes");
    Require(hearport::wire::EncodeControlEnvelope(*decoded) == payload,
            "volume zero, omitted volume and maximum volume stay distinct");
  }
  for (const auto can_adjust : {0u, 1u}) {
    const auto permissions = Envelope(48, Join({VarintField(1, 7), VarintField(2, 40),
                                                 VarintField(3, can_adjust)}));
    const auto decoded = hearport::wire::DecodeControlEnvelope(permissions);
    Require(decoded && hearport::wire::EncodeControlEnvelope(*decoded) == permissions,
            "volume reports preserve explicit adjustment permission");
  }
  Require(!hearport::wire::DecodeControlEnvelope(
              Envelope(47, Join({VarintField(1, 7), VarintField(2, 101)}))),
          "out-of-range system volume is rejected");
  Require(!hearport::wire::DecodeControlEnvelope(Envelope(48, VarintField(2, 50))),
          "volume report requires a request ID");

  const std::vector<std::byte> group_bomb(65536, std::byte{0x0b});
  Require(!hearport::wire::DecodeControlEnvelope(group_bomb).has_value(),
          "deprecated group wire type flood is rejected");
  const auto nested_group = Envelope(1, std::vector<std::byte>{
      std::byte{0x0b}, std::byte{0x0c}, std::byte{0x08}, std::byte{0x02}});
  Require(!hearport::wire::DecodeControlEnvelope(nested_group).has_value(),
          "deprecated group wire types inside envelopes are rejected");
  return 0;
}
