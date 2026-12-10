#pragma once

#include <windows.h>

#include <span>

enum class LinkStability { unknown, poor, variable, stable };

struct ConnectionCountPoint {
  double x, y;
};

inline std::span<const ConnectionCountPoint> ConnectionCountDigit(unsigned count) {
  // Seven-segment strokes share endpoints so both renderers round the same corners.
  static constexpr ConnectionCountPoint two[]{
      {0,0},{1,0},{1,.5},{0,.5},{0,1},{1,1}};
  static constexpr ConnectionCountPoint three[]{
      {0,0},{1,0},{1,.5},{0,.5},{1,.5},{1,1},{0,1}};
  static constexpr ConnectionCountPoint four[]{
      {0,0},{0,.5},{1,.5},{1,0},{1,1}};
  static constexpr ConnectionCountPoint five[]{
      {1,0},{0,0},{0,.5},{1,.5},{1,1},{0,1}};
  switch (count) {
    case 2: return two;
    case 3: return three;
    case 4: return four;
    case 5: return five;
    default: return {};
  }
}

inline COLORREF LinkColor(bool usb, LinkStability stability, bool dark) {
  switch (stability) {
    case LinkStability::stable: return usb ? RGB(0, 122, 255) : RGB(30, 210, 167);
    case LinkStability::variable: return RGB(255, 149, 0);
    case LinkStability::poor: return RGB(255, 59, 48);
    default: return dark ? RGB(172, 172, 177) : RGB(106, 106, 112);
  }
}

inline int LinkBars(LinkStability stability) {
  return stability == LinkStability::poor ? 1 : stability == LinkStability::variable ? 2 : 3;
}
