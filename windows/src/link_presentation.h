#pragma once

#include <windows.h>

#include <span>

enum class LinkStability { unknown, poor, variable, stable };

struct ConnectionCountPoint {
  double x, y;
};

inline std::span<const ConnectionCountPoint> ConnectionCountDigit(unsigned count) {
  static constexpr ConnectionCountPoint two[]{
      {.02,.22},{.11,.10},{.26,.03},{.49,0},{.72,.03},{.90,.13},{.97,.27},
      {.94,.40},{.83,.51},{.02,1},{1,1}};
  static constexpr ConnectionCountPoint three[]{
      {.02,.11},{.20,.03},{.46,0},{.71,.04},{.89,.14},{.94,.25},{.88,.36},
      {.72,.43},{.46,.47},{.73,.49},{.92,.59},{1,.73},{.96,.85},{.77,.96},
      {.50,1},{.24,.97},{.02,.88}};
  static constexpr ConnectionCountPoint four[]{
      {.73,1},{.73,0},{0,.66},{1,.66}};
  static constexpr ConnectionCountPoint five[]{
      {.93,0},{.13,0},{.06,.45},{.24,.40},{.48,.38},{.73,.42},{.93,.54},
      {1,.69},{.96,.84},{.77,.95},{.50,1},{.23,.97},{.02,.88}};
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
