// Copyright (c) 2026 EKA2L1 Team.
// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

namespace eka2l1::epoc {
    // Convert the decoded, word-aligned Symbian upload layout to tight RGBA8.
    // This is independent of the GPU's platform-specific upload swizzles.
    inline bool bitmap_upload_to_rgba(std::vector<std::uint8_t> &rgba, const std::uint8_t *data,
        const std::size_t size, const int width, const int height, const std::uint32_t bpp,
        const std::size_t pixels_per_line, const bool has_alpha, const bool premultiplied) {
        if (!data || width <= 0 || height <= 0 || (bpp != 8 && bpp != 12 && bpp != 16 && bpp != 24 && bpp != 32)) {
            return false;
        }
        const std::size_t bytes_pp = bpp == 12 ? 2 : bpp / 8;
        const std::size_t pitch_pixels = pixels_per_line ? pixels_per_line : width;
        const auto maximum = std::numeric_limits<std::size_t>::max();
        if (pitch_pixels < static_cast<std::size_t>(width) || pitch_pixels > (maximum - 3) / bytes_pp
            || static_cast<std::size_t>(width) > maximum / static_cast<std::size_t>(height) / 4) {
            return false;
        }
        const std::size_t pitch = (pitch_pixels * bytes_pp + 3) & ~std::size_t(3);
        if (static_cast<std::size_t>(height - 1) > maximum / pitch
            || static_cast<std::size_t>(height - 1) * pitch > size
            || static_cast<std::size_t>(width) * bytes_pp > size - static_cast<std::size_t>(height - 1) * pitch) {
            return false;
        }
        rgba.resize(static_cast<std::size_t>(width) * height * 4);
        for (int y = 0; y < height; ++y) {
            for (int x = 0; x < width; ++x) {
                const auto *s = data + y * pitch + x * bytes_pp;
                auto *d = rgba.data() + (static_cast<std::size_t>(y) * width + x) * 4;
                d[3] = 255;
                if (bpp == 8) {
                    d[0] = d[1] = d[2] = d[3] = s[0];
                } else if (bpp == 12) {
                    const auto p = static_cast<std::uint16_t>(s[0] | (s[1] << 8));
                    d[0] = ((p >> 8) & 15) * 17;
                    d[1] = ((p >> 4) & 15) * 17;
                    d[2] = (p & 15) * 17;
                } else if (bpp == 16) {
                    const auto p = static_cast<std::uint16_t>(s[0] | (s[1] << 8));
                    const auto r = (p >> 11) & 31, g = (p >> 5) & 63, b = p & 31;
                    d[0] = (r << 3) | (r >> 2);
                    d[1] = (g << 2) | (g >> 4);
                    d[2] = (b << 3) | (b >> 2);
                } else {
                    d[0] = s[2]; d[1] = s[1]; d[2] = s[0];
                    if (bpp == 32 && has_alpha) {
                        d[3] = s[3];
                        if (premultiplied) {
                            for (int c = 0; c < 3; ++c) {
                                const unsigned straight = d[3] ? (unsigned(d[c]) * 255 + d[3] / 2) / d[3] : 0;
                                d[c] = straight > 255 ? 255 : straight;
                            }
                        }
                    }
                }
            }
        }
        return true;
    }
}
