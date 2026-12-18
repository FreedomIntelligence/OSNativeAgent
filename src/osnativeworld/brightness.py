"""Android Settings brightness slider conversion helpers.

Android exposes display brightness as a linear setting, while the public
Settings slider uses Hybrid Log Gamma (HLG) perceptual space.  Benchmark task
percentages and the typed OS action use the public slider scale so GUI and
OS-native treatments target the same visible setting.
"""

from __future__ import annotations

import math


_HLG_R = 0.5
_HLG_A = 0.17883277
_HLG_B = 0.28466892
_HLG_C = 0.55991073
_MAX_BRIGHTNESS_RAW = 255
_MIN_BRIGHTNESS_RAW = 1


def brightness_slider_percent_to_raw(level_percent: int) -> int:
    if isinstance(level_percent, bool) or not 0 <= int(level_percent) <= 100:
        raise ValueError("brightness_percent_out_of_range")
    gamma = int(level_percent) / 100.0
    if gamma <= _HLG_R:
        linear_hlg = (gamma / _HLG_R) ** 2
    else:
        linear_hlg = math.exp((gamma - _HLG_C) / _HLG_A) + _HLG_B
    linear = max(0.0, min(12.0, linear_hlg)) / 12.0
    # Android BrightnessSynchronizer maps active-display int brightness
    # [1, 255] to float [0, 1]. Raw zero is the legacy off sentinel, not the
    # lower endpoint of the public slider. Using raw/255 biases low values.
    return round(linear * (_MAX_BRIGHTNESS_RAW - _MIN_BRIGHTNESS_RAW) + _MIN_BRIGHTNESS_RAW)


def brightness_raw_to_slider_percent(raw_level: int) -> int:
    if isinstance(raw_level, bool) or not 0 <= int(raw_level) <= _MAX_BRIGHTNESS_RAW:
        raise ValueError("brightness_raw_out_of_range")
    normalized_hlg = max(0, int(raw_level) - _MIN_BRIGHTNESS_RAW) * 12.0 / (
        _MAX_BRIGHTNESS_RAW - _MIN_BRIGHTNESS_RAW
    )
    if normalized_hlg <= 1.0:
        gamma = math.sqrt(normalized_hlg) * _HLG_R
    else:
        gamma = _HLG_A * math.log(normalized_hlg - _HLG_B) + _HLG_C
    return round(max(0.0, min(1.0, gamma)) * 100.0)


__all__ = [
    "brightness_raw_to_slider_percent",
    "brightness_slider_percent_to_raw",
]
