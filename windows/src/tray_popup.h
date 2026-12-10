#pragma once

#include "link_presentation.h"
#include "volume_row_value.h"

#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <span>

class TrayPopup {
 public:
  TrayPopup(std::function<void()> open_home, std::function<void()> open_settings,
            std::function<void()> toggle_sender, VolumeChange change_volume);
  ~TrayPopup();
  HRESULT Show(const RECT& anchor);
  void Hide();
  bool visible() const;
  void Update(bool connected, bool usb, LinkStability stability, bool running, std::span<const VolumeRowValue> volumes, unsigned connected_count);

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};
