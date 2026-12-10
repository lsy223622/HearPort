#include "volume_rows.h"

#include <windows.h>

#include <algorithm>
#include <cmath>
#include <utility>

#include <winrt/Microsoft.UI.Dispatching.h>
#include <winrt/Microsoft.UI.Input.h>
#include <winrt/Microsoft.UI.Xaml.Automation.h>
#include <winrt/Microsoft.UI.Xaml.Controls.h>
#include <winrt/Microsoft.UI.Xaml.Controls.Primitives.h>
#include <winrt/Microsoft.UI.Xaml.Input.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>

using namespace winrt::Microsoft::UI::Xaml;
using namespace winrt::Microsoft::UI::Xaml::Controls;

struct VolumeRows::Row : std::enable_shared_from_this<Row> {
  std::uint64_t session;
  std::wstring name;
  VolumeChange change;
  Grid grid;
  Slider slider;
  TextBlock title;
  TextBlock percentage;
  Button mute{nullptr};
  SymbolIcon speaker{nullptr};
  std::optional<std::uint32_t> shown;
  std::uint32_t drag_start = 0;
  std::uint32_t unmuted = 20;
  std::optional<std::uint32_t> pending;
  int wheel = 0;
  bool dragging = false;
  bool setting = false;
  bool adjustable = false;

  Row(const VolumeRowValue& value, VolumeChange callback, bool show_mute)
      : session(value.session), change(std::move(callback)) {
    grid.Height(row_height);
    grid.ColumnSpacing(8);
    for (const auto width : {GridLength{24, GridUnitType::Pixel}, GridLength{146, GridUnitType::Pixel},
                             GridLength{1, GridUnitType::Star}, GridLength{44, GridUnitType::Pixel}}) {
      ColumnDefinition column;
      column.Width(width);
      grid.ColumnDefinitions().Append(column);
    }
    speaker = SymbolIcon(Symbol::Volume);
    speaker.VerticalAlignment(VerticalAlignment::Center);
    if (show_mute) {
      mute = Button();
      mute.Padding({0, 0, 0, 0});
      mute.Width(24);
      mute.Content(speaker);
      grid.Children().Append(mute);
    } else {
      grid.Children().Append(speaker);
    }
    title.TextTrimming(TextTrimming::CharacterEllipsis);
    title.VerticalAlignment(VerticalAlignment::Center);
    Grid::SetColumn(title, 1);
    grid.Children().Append(title);
    slider.Maximum(100);
    slider.StepFrequency(1);
    slider.IsThumbToolTipEnabled(false);
    slider.VerticalAlignment(VerticalAlignment::Center);
    Grid::SetColumn(slider, 2);
    grid.Children().Append(slider);
    percentage.VerticalAlignment(VerticalAlignment::Center);
    percentage.TextAlignment(TextAlignment::Right);
    Grid::SetColumn(percentage, 3);
    grid.Children().Append(percentage);
  }

  std::uint32_t Position() const { return static_cast<std::uint32_t>(std::lround(slider.Value())); }

  void Label() {
    const auto value = Position();
    const auto text = shown ? std::to_wstring(value) + L"%" : std::wstring(L"—");
    if (percentage.Text() != text) percentage.Text(text);
    const auto symbol = shown && value == 0 ? Symbol::Mute : Symbol::Volume;
    if (speaker.Symbol() != symbol) speaker.Symbol(symbol);
    if (mute) {
      const bool chinese = PRIMARYLANGID(GetUserDefaultUILanguage()) == LANG_CHINESE;
      const auto action = name + (value ? (chinese ? L" 静音" : L" mute") : (chinese ? L" 取消静音" : L" unmute"));
      if (Automation::AutomationProperties::GetName(mute) != action) {
        Automation::AutomationProperties::SetName(mute, action);
        ToolTipService::SetToolTip(mute, winrt::box_value(action));
      }
    }
  }

  void Set(const VolumeRowValue& entry) {
    if (name != entry.name) {
      name = entry.name;
      title.Text(name);
      ToolTipService::SetToolTip(title, winrt::box_value(name));
      Automation::AutomationProperties::SetName(slider, name);
    }
    const auto value = entry.percent;
    shown = value;
    adjustable = entry.adjustable && value.has_value();
    if (!adjustable) { dragging = false; pending.reset(); wheel = 0; }
    slider.IsEnabled(adjustable);
    if (mute) mute.IsEnabled(adjustable);
    if (!dragging && !pending) {
      if (value && *value) unmuted = *value;
      setting = true;
      if (Position() != value.value_or(0)) slider.Value(value.value_or(0));
      setting = false;
    }
    Label();
  }

  void EndDrag(bool commit) {
    if (std::exchange(dragging, false)) change(session, false, commit && Position() != drag_start, Position());
  }

  void ConnectInput() {
    using Input::PointerEventHandler;
    using Input::PointerRoutedEventArgs;
    const auto weak = weak_from_this();
    slider.AddHandler(UIElement::PointerPressedEvent(), winrt::box_value(PointerEventHandler(
        [weak](auto&&, const PointerRoutedEventArgs& args) {
          const auto row = weak.lock();
          if (!row || !row->adjustable) return;
          const auto point = args.GetCurrentPoint(row->slider);
          if (point.PointerDeviceType() == winrt::Microsoft::UI::Input::PointerDeviceType::Mouse &&
              !point.Properties().IsLeftButtonPressed()) return;
          row->dragging = true;
          row->drag_start = *row->shown;
          row->pending.reset();
          row->change(row->session, true, false, row->Position());
        })), true);
    slider.AddHandler(UIElement::PointerReleasedEvent(), winrt::box_value(PointerEventHandler(
        [weak](auto&&, const PointerRoutedEventArgs&) { if (const auto row = weak.lock()) row->EndDrag(true); })), true);
    slider.PointerCanceled([weak](auto&&, auto&&) { if (const auto row = weak.lock()) row->EndDrag(false); });
    slider.AddHandler(UIElement::PointerWheelChangedEvent(), winrt::box_value(PointerEventHandler(
        [weak](auto&&, const PointerRoutedEventArgs& args) {
          const auto row = weak.lock();
          if (!row || !row->adjustable) return;
          const auto wheel = args.GetCurrentPoint(row->slider).Properties();
          if (wheel.IsHorizontalMouseWheel()) return;
          args.Handled(true);
          if (row->dragging) return;
          row->wheel += wheel.MouseWheelDelta();
          const int notches = row->wheel / WHEEL_DELTA;
          row->wheel %= WHEEL_DELTA;
          if (notches) row->slider.Value(std::clamp(row->slider.Value() + notches * 5, 0.0, 100.0));
        })), true);
    slider.ValueChanged([weak](auto&&, auto&&) {
      const auto row = weak.lock();
      if (!row || row->setting || !row->adjustable) return;
      row->Label();
      if (row->dragging) {
        row->change(row->session, true, false, row->Position());
        return;
      }
      const bool queued = row->pending.has_value();
      row->pending = row->Position();
      if (!queued) row->slider.DispatcherQueue().TryEnqueue([weak] {
        if (const auto item = weak.lock()) {
          if (const auto value = std::exchange(item->pending, std::nullopt); value && value != item->shown)
            item->change(item->session, false, true, *value);
        }
      });
    });
    if (mute) mute.Click([weak](auto&&, auto&&) {
      if (const auto row = weak.lock(); row && row->adjustable && !row->dragging)
        row->slider.Value(row->Position() ? 0 : row->unmuted);
    });
  }
};

VolumeRows::VolumeRows(VolumeChange change, bool show_mute)
    : change_(std::move(change)), show_mute_(show_mute) {}

void VolumeRows::Set(std::span<const VolumeRowValue> values) {
  if (!std::ranges::equal(rows_, values, {}, &Row::session, &VolumeRowValue::session)) {
    std::vector<std::shared_ptr<Row>> next;
    for (const auto& value : values) {
      const auto existing = std::ranges::find(rows_, value.session, &Row::session);
      if (existing != rows_.end()) next.push_back(*existing);
      else {
        auto row = std::make_shared<Row>(value, change_, show_mute_);
        row->ConnectInput();
        next.push_back(std::move(row));
      }
    }
    auto children = view_.Children();
    for (std::size_t i = rows_.size(); i > 0; --i) {
      const auto& row = rows_[i - 1];
      if (std::ranges::find(next, row) == next.end()) children.RemoveAt(static_cast<unsigned>(i - 1));
    }
    for (std::size_t i = 0; i < next.size(); ++i) {
      const auto index = static_cast<unsigned>(i);
      if (index >= children.Size() || children.GetAt(index) != next[i]->grid)
        children.InsertAt(index, next[i]->grid);
    }
    rows_ = std::move(next);
  }
  for (std::size_t i = 0; i < values.size(); ++i) rows_[i]->Set(values[i]);
}

void VolumeRows::CancelDrags() {
  const auto rows = rows_;
  for (const auto& row : rows) row->EndDrag(false);
}

bool VolumeRows::IsDragging() const { return std::ranges::any_of(rows_, &Row::dragging); }
