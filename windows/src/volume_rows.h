#pragma once

#include <memory>
#include <span>
#include <vector>

#include <winrt/Microsoft.UI.Xaml.Controls.h>

#include "volume_row_value.h"

class VolumeRows {
 public:
  static constexpr int row_height = 34;
  VolumeRows(VolumeChange change, bool show_mute);
  void Set(std::span<const VolumeRowValue> values);
  void CancelDrags();
  bool IsDragging() const;
  const winrt::Microsoft::UI::Xaml::Controls::StackPanel& view() const { return view_; }

 private:
  struct Row;
  VolumeChange change_;
  bool show_mute_;
  winrt::Microsoft::UI::Xaml::Controls::StackPanel view_;
  std::vector<std::shared_ptr<Row>> rows_;
};
