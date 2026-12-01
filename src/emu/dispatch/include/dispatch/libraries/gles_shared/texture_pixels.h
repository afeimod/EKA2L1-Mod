/* Copyright (c) 2026 EKA2L1 Team. SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace eka2l1::dispatch {
    // Canonical RGBA8, with guest row order preserved. Padding is never hashed or exported.
    // GLenum values keep this utility independent of the emulated context and host GL headers.
    inline bool texture_pixels_to_rgba(std::vector<std::uint8_t> &out, int width, int height,
        std::uint32_t format, std::uint32_t type, std::uint32_t alignment,
        const void *pixels, std::size_t available) {
        if (!pixels || width <= 0 || height <= 0 || width > 4096 || height > 4096
            || (alignment != 1 && alignment != 2 && alignment != 4 && alignment != 8)) {
            return false;
        }
        const bool bytes = type == 0x1401; // GL_UNSIGNED_BYTE
        int components = 0;
        switch (format) {
        case 0x1906: // GL_ALPHA
        case 0x1909: components = 1; break; // GL_LUMINANCE
        case 0x190A: components = 2; break; // GL_LUMINANCE_ALPHA
        case 0x1907: components = 3; break; // GL_RGB
        case 0x1908: // GL_RGBA
        case 0x80E1: components = 4; break; // GL_BGRA_EXT
        default: return false;
        }
        if (!bytes && !((type == 0x8363 && format == 0x1907)
            || ((type == 0x8033 || type == 0x8034) && format == 0x1908))) {
            return false;
        }
        const std::size_t pixel_size = bytes ? components : 2;
        const std::size_t row_bytes = static_cast<std::size_t>(width) * pixel_size;
        const std::size_t stride = (row_bytes + alignment - 1) / alignment * alignment;
        if (available < stride * (height - 1) + row_bytes) {
            return false;
        }
        out.resize(static_cast<std::size_t>(width) * height * 4);
        const auto *data = static_cast<const std::uint8_t *>(pixels);
        const auto expand5 = [](unsigned v) { return static_cast<std::uint8_t>((v << 3) | (v >> 2)); };
        const auto expand6 = [](unsigned v) { return static_cast<std::uint8_t>((v << 2) | (v >> 4)); };
        for (int y = 0; y < height; ++y) {
            for (int x = 0; x < width; ++x) {
                const auto *src = data + y * stride + x * pixel_size;
                auto *dst = out.data() + (static_cast<std::size_t>(y) * width + x) * 4;
                dst[0] = dst[1] = dst[2] = 0;
                dst[3] = 255;
                if (bytes) {
                    switch (format) {
                    case 0x1906: dst[3] = src[0]; break;
                    case 0x1909: dst[0] = dst[1] = dst[2] = src[0]; break;
                    case 0x190A: dst[0] = dst[1] = dst[2] = src[0]; dst[3] = src[1]; break;
                    case 0x1907: std::copy_n(src, 3, dst); break;
                    case 0x1908: std::copy_n(src, 4, dst); break;
                    case 0x80E1: dst[0] = src[2]; dst[1] = src[1]; dst[2] = src[0]; dst[3] = src[3]; break;
                    }
                } else {
                    // GLES guest memory is little endian; do not assume aligned uint16_t reads.
                    const unsigned value = src[0] | (static_cast<unsigned>(src[1]) << 8);
                    if (type == 0x8363) { // GL_UNSIGNED_SHORT_5_6_5
                        dst[0] = expand5(value >> 11);
                        dst[1] = expand6((value >> 5) & 63);
                        dst[2] = expand5(value & 31);
                    } else if (type == 0x8033) { // GL_UNSIGNED_SHORT_4_4_4_4
                        for (int c = 0; c < 4; ++c) dst[c] = ((value >> (12 - c * 4)) & 15) * 17;
                    } else { // GL_UNSIGNED_SHORT_5_5_5_1
                        dst[0] = expand5(value >> 11);
                        dst[1] = expand5((value >> 6) & 31);
                        dst[2] = expand5((value >> 1) & 31);
                        dst[3] = (value & 1) ? 255 : 0;
                    }
                }
            }
        }
        return true;
    }

    // Restore the native host channel layout without changing the texture's internal format.
    // Packed guest texels have already been expanded exactly; byte uploads preserve those values.
    inline bool texture_pixels_from_rgba(std::vector<std::uint8_t> &out,
        const std::vector<std::uint8_t> &rgba, std::uint32_t format) {
        if (rgba.empty() || rgba.size() % 4) return false;
        std::size_t components = 0;
        switch (format) {
        case 0x1906: case 0x1909: components = 1; break;
        case 0x190A: components = 2; break;
        case 0x1907: components = 3; break;
        case 0x1908: case 0x80E1: components = 4; break;
        default: return false;
        }
        out.resize(rgba.size() / 4 * components);
        for (std::size_t pixel = 0; pixel < rgba.size() / 4; ++pixel) {
            const auto *src = rgba.data() + pixel * 4;
            auto *dst = out.data() + pixel * components;
            switch (format) {
            case 0x1906: dst[0] = src[3]; break;
            case 0x1909: dst[0] = src[0]; break;
            case 0x190A: dst[0] = src[0]; dst[1] = src[3]; break;
            case 0x1907: std::copy_n(src, 3, dst); break;
            case 0x1908: std::copy_n(src, 4, dst); break;
            case 0x80E1: dst[0] = src[2]; dst[1] = src[1]; dst[2] = src[0]; dst[3] = src[3]; break;
            }
        }
        return true;
    }

    // ETC1 subimages are addressed in 4x4 blocks; partial blocks are legal only at
    // the right/bottom image edge. The compressed payload contains complete blocks.
    inline bool etc1_compressed_subimage_layout(int image_width, int image_height,
        int x, int y, int width, int height, std::size_t available_bytes) {
        if (image_width <= 0 || image_height <= 0 || x < 0 || y < 0 || width <= 0 || height <= 0
            || x > image_width || y > image_height || width > image_width - x || height > image_height - y
            || (x & 3) || (y & 3) || ((width & 3) && x + width != image_width)
            || ((height & 3) && y + height != image_height)) return false;
        const std::size_t blocks_x = static_cast<std::size_t>(width / 4 + (width % 4 != 0));
        const std::size_t blocks_y = static_cast<std::size_t>(height / 4 + (height % 4 != 0));
        return blocks_x <= static_cast<std::size_t>(-1) / blocks_y / 8
            && blocks_x * blocks_y * 8 == available_bytes;
    }

    inline bool patch_texture_rgba(std::vector<std::uint8_t> &dest, int width, int height,
        int x, int y, int patch_width, int patch_height, const std::vector<std::uint8_t> &patch) {
        if (width <= 0 || height <= 0 || x < 0 || y < 0 || patch_width < 0 || patch_height < 0
            || x > width || y > height || patch_width > width - x || patch_height > height - y
            || dest.size() != static_cast<std::size_t>(width) * height * 4
            || patch.size() != static_cast<std::size_t>(patch_width) * patch_height * 4) {
            return false;
        }
        for (int row = 0; row < patch_height; ++row) {
            std::copy_n(patch.data() + static_cast<std::size_t>(row) * patch_width * 4, patch_width * 4,
                dest.data() + (static_cast<std::size_t>(y + row) * width + x) * 4);
        }
        return true;
    }
}
