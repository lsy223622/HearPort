#pragma once

#include <cstddef>
#include <memory>
#include <span>

namespace hearport::windows {

class AndroidAccessory {
 public:
  virtual ~AndroidAccessory() = default;
  virtual std::size_t Read(std::span<std::byte> buffer) = 0;
  virtual std::size_t Write(std::span<const std::byte> bytes) = 0;
};

std::unique_ptr<AndroidAccessory> FindAndroidAccessory();

}  // namespace hearport::windows
