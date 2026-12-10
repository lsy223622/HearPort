#pragma once

#include <cstdint>
#include <functional>
#include <optional>
#include <string>

#include "link_presentation.h"

enum class VolumeDeviceForm { unknown, phone, tablet };

struct VolumeRowValue {
  std::uint64_t session;
  std::wstring name;
  std::optional<std::uint32_t> percent;
  bool adjustable = false;
  VolumeDeviceForm form = VolumeDeviceForm::unknown;
  bool usb = false;
  LinkStability stability = LinkStability::unknown;
};

using VolumeChange = std::function<void(std::uint64_t, bool, bool, std::uint32_t)>;
