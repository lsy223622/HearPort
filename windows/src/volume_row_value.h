#pragma once

#include <cstdint>
#include <functional>
#include <optional>
#include <string>

struct VolumeRowValue {
  std::uint64_t session;
  std::wstring name;
  std::optional<std::uint32_t> percent;
  bool adjustable = false;
};

using VolumeChange = std::function<void(std::uint64_t, bool, bool, std::uint32_t)>;
