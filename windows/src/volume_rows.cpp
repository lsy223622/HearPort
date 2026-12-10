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
#include <winrt/Microsoft.UI.Xaml.Media.h>
#include <winrt/Microsoft.UI.Xaml.Shapes.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.UI.ViewManagement.h>

using namespace winrt::Microsoft::UI::Xaml;
using namespace winrt::Microsoft::UI::Xaml::Controls;

struct VolumeRows::Row : std::enable_shared_from_this<Row> {
  std::uint64_t session;
  std::wstring name;
  VolumeChange change;
  Grid grid;
  Slider slider;
  TextBlock title{nullptr};
  TextBlock percentage;
  Button mute{nullptr};
  SymbolIcon speaker{nullptr};
  FontIcon device_icon{nullptr}, transport_icon{nullptr}, usb_quality{nullptr};
  Shapes::Line muted_slash{nullptr};
  VolumeDeviceForm form = VolumeDeviceForm::unknown;
  bool usb = false;
  LinkStability stability = LinkStability::unknown;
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
    const auto add_column = [&](GridLength width) {
      ColumnDefinition column;
      column.Width(width);
      grid.ColumnDefinitions().Append(column);
    };
    add_column({show_mute ? 32.0 : 24.0, GridUnitType::Pixel});
    if (!show_mute) add_column({146, GridUnitType::Pixel});
    add_column({1, GridUnitType::Star});
    add_column(show_mute ? GridLength{1, GridUnitType::Auto} : GridLength{44, GridUnitType::Pixel});
    if (show_mute) {
      mute = Button();
      mute.Padding({0, 0, 0, 0});
      mute.BorderThickness({0, 0, 0, 0});
      mute.Background(Media::SolidColorBrush(winrt::Windows::UI::Color{}));
      mute.Width(32);
      mute.Height(30);
      mute.HorizontalContentAlignment(HorizontalAlignment::Center);
      mute.VerticalAlignment(VerticalAlignment::Center);

      StackPanel icon;
      icon.Orientation(Orientation::Horizontal);
      icon.Spacing(2);
      Grid device;
      device.Width(18);
      device.Height(18);
      device_icon = FontIcon();
      device_icon.FontFamily(Media::FontFamily(L"Segoe Fluent Icons"));
      device_icon.FontSize(17);
      device.Children().Append(device_icon);
      muted_slash = Shapes::Line();
      muted_slash.X1(2); muted_slash.Y1(16);
      muted_slash.X2(16); muted_slash.Y2(2);
      muted_slash.StrokeThickness(1.5);
      muted_slash.Visibility(Visibility::Collapsed);
      device.Children().Append(muted_slash);
      icon.Children().Append(device);
      transport_icon = FontIcon();
      transport_icon.FontFamily(Media::FontFamily(L"Segoe Fluent Icons"));
      transport_icon.FontSize(11);
      transport_icon.VerticalAlignment(VerticalAlignment::Center);
      transport_icon.Foreground(Media::SolidColorBrush());
      usb_quality = FontIcon();
      usb_quality.FontFamily(Media::FontFamily(L"Segoe Fluent Icons"));
      usb_quality.FontSize(7);
      usb_quality.Foreground(transport_icon.Foreground());
      StackPanel transport;
      transport.VerticalAlignment(VerticalAlignment::Center);
      transport.Children().Append(transport_icon);
      transport.Children().Append(usb_quality);
      icon.Children().Append(transport);
      mute.Content(icon);
      grid.Children().Append(mute);
      PaintLink();
    } else {
      speaker = SymbolIcon(Symbol::Volume);
      speaker.VerticalAlignment(VerticalAlignment::Center);
      grid.Children().Append(speaker);
      title = TextBlock();
      title.TextTrimming(TextTrimming::CharacterEllipsis);
      title.VerticalAlignment(VerticalAlignment::Center);
      Grid::SetColumn(title, 1);
      grid.Children().Append(title);
    }
    slider.Maximum(100);
    slider.StepFrequency(1);
    slider.IsThumbToolTipEnabled(false);
    slider.VerticalAlignment(VerticalAlignment::Center);
    Grid::SetColumn(slider, show_mute ? 1 : 2);
    grid.Children().Append(slider);
    percentage.VerticalAlignment(VerticalAlignment::Center);
    if (show_mute) percentage.MinWidth(38);
    percentage.TextAlignment(TextAlignment::Right);
    Grid::SetColumn(percentage, show_mute ? 2 : 3);
    grid.Children().Append(percentage);
  }

  std::uint32_t Position() const { return static_cast<std::uint32_t>(std::lround(slider.Value())); }

  void PaintLink() {
    device_icon.Glyph(form == VolumeDeviceForm::tablet ? L"\uE70A"
        : form == VolumeDeviceForm::phone ? L"\uE8EA" : L"\uE772");
    transport_icon.Glyph(usb ? L"\uE88E"
        : stability == LinkStability::poor ? L"\uE872"
        : stability == LinkStability::variable ? L"\uE873" : L"\uE874");
    usb_quality.Visibility(usb ? Visibility::Visible : Visibility::Collapsed);
    usb_quality.Glyph(stability == LinkStability::unknown ? L"\uE904"
        : stability == LinkStability::poor ? L"\uE905"
        : stability == LinkStability::variable ? L"\uE906" : L"\uE907");
    const auto high_contrast = winrt::Windows::UI::ViewManagement::AccessibilitySettings().HighContrast();
    const auto rgb = high_contrast ? GetSysColor(COLOR_WINDOWTEXT)
        : LinkColor(usb, stability, mute.ActualTheme() == ElementTheme::Dark);
    transport_icon.Foreground().as<Media::SolidColorBrush>().Color(
        {255, GetRValue(rgb), GetGValue(rgb), GetBValue(rgb)});
    muted_slash.Stroke(mute.Foreground());
  }

  void Label() {
    const auto value = Position();
    const auto text = shown ? std::to_wstring(value) + L"%" : std::wstring(L"—");
    if (percentage.Text() != text) percentage.Text(text);
    const auto symbol = shown && value == 0 ? Symbol::Mute : Symbol::Volume;
    if (speaker && speaker.Symbol() != symbol) speaker.Symbol(symbol);
    if (mute) {
      muted_slash.Visibility(shown && value == 0 ? Visibility::Visible : Visibility::Collapsed);
      const bool chinese = PRIMARYLANGID(GetUserDefaultUILanguage()) == LANG_CHINESE;
      const auto quality = stability == LinkStability::stable ? (chinese ? L"稳定" : L"Stable")
          : stability == LinkStability::variable ? (chinese ? L"波动" : L"Fluctuating")
          : stability == LinkStability::poor ? (chinese ? L"不稳定" : L"Unstable")
          : (chinese ? L"评估中" : L"Assessing link");
      auto description = name + L" · " + quality;
      if (adjustable) {
        description += value ? (chinese ? L" · 静音" : L" · Mute")
                             : (chinese ? L" · 取消静音" : L" · Unmute");
      }
      if (Automation::AutomationProperties::GetName(mute) != description) {
        Automation::AutomationProperties::SetName(mute, description);
        ToolTipService::SetToolTip(mute, winrt::box_value(description));
        ToolTipService::SetToolTip(grid, winrt::box_value(description));
      }
    }
  }

  void Set(const VolumeRowValue& entry) {
    if (name != entry.name) {
      name = entry.name;
      if (title) {
        title.Text(name);
        ToolTipService::SetToolTip(title, winrt::box_value(name));
      }
      Automation::AutomationProperties::SetName(slider, name);
    }
    if (mute && (entry.form != form || entry.usb != usb || entry.stability != stability)) {
      form = entry.form;
      usb = entry.usb;
      stability = entry.stability;
      PaintLink();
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
    if (mute) {
      mute.ActualThemeChanged([weak](auto&&, auto&&) {
        if (const auto row = weak.lock()) row->PaintLink();
      });
      mute.Click([weak](auto&&, auto&&) {
        if (const auto row = weak.lock(); row && row->adjustable && !row->dragging)
          row->slider.Value(row->Position() ? 0 : row->unmuted);
      });
    }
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
