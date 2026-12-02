/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include <drivers/graphics/texture_pack.h>

#include <algorithm>
#include <array>
#include <cstring>
#include <limits>
#include <utility>

// These CPU decoders are already part of the drivers target's OGL source set.
void decompressBlockETC2(unsigned int, unsigned int, std::uint8_t *, int, int, int, int);
std::uint32_t PVRTDecompressPVRTC(const void *, std::uint32_t, std::uint32_t, std::uint32_t,
    std::uint32_t, std::uint8_t *);

namespace eka2l1::drivers {
    namespace {
        constexpr std::size_t kRgbaBytesPerPixel = 4;
        constexpr std::uint32_t kMaxSafeDimension = 8192;

        std::uint32_t u32le(const std::uint8_t *p) {
            return std::uint32_t(p[0]) | (std::uint32_t(p[1]) << 8)
                | (std::uint32_t(p[2]) << 16) | (std::uint32_t(p[3]) << 24);
        }

        std::uint32_t u32be(const std::uint8_t *p) {
            return (std::uint32_t(p[0]) << 24) | (std::uint32_t(p[1]) << 16)
                | (std::uint32_t(p[2]) << 8) | std::uint32_t(p[3]);
        }

        std::uint64_t u64le(const std::uint8_t *p) {
            return std::uint64_t(u32le(p)) | (std::uint64_t(u32le(p + 4)) << 32);
        }

        bool range_ok(std::size_t size, std::size_t offset, std::size_t count) {
            return offset <= size && count <= size - offset;
        }

        bool add_mip(texture_container_image &out, std::uint32_t width, std::uint32_t height,
            const texture_container_decode_limits &limits, std::size_t &decoded_bytes,
            texture_container_mip *&mip) {
            if (!width || !height || width > limits.max_dimension || height > limits.max_dimension
                || width > kMaxSafeDimension || height > kMaxSafeDimension
                || std::size_t(width) > std::numeric_limits<std::size_t>::max() / height / 4) {
                return false;
            }
            const std::size_t bytes = std::size_t(width) * height * 4;
            if (bytes > limits.max_mip_output_bytes
                || bytes > limits.max_output_bytes - std::min(limits.max_output_bytes, decoded_bytes)) {
                return false;
            }
            out.mips.push_back({});
            mip = &out.mips.back();
            mip->width = static_cast<int>(width);
            mip->height = static_cast<int>(height);
            mip->rgba.resize(bytes);
            decoded_bytes += bytes;
            return true;
        }

        std::size_t pvrtc_size(std::uint32_t width, std::uint32_t height, bool two_bpp) {
            const std::size_t block_width = std::max<std::uint32_t>(width, two_bpp ? 16 : 8);
            const std::size_t block_height = std::max<std::uint32_t>(height, 8);
            return block_width * block_height * (two_bpp ? 2 : 4) / 8;
        }

        bool decode_pvrtc_mip(const std::uint8_t *src, std::size_t src_size,
            std::uint32_t width, std::uint32_t height, bool two_bpp, bool alpha,
            texture_container_mip &mip) {
            if ((width & (width - 1)) || (height & (height - 1))
                || src_size != pvrtc_size(width, height, two_bpp)) {
                return false;
            }
            std::vector<std::uint32_t> aligned_payload((src_size + sizeof(std::uint32_t) - 1)
                / sizeof(std::uint32_t));
            std::memcpy(aligned_payload.data(), src, src_size);
            PVRTDecompressPVRTC(aligned_payload.data(), two_bpp ? 1u : 0u,
                width, height, 0u, mip.rgba.data());
            if (!alpha) {
                for (std::size_t i = 3; i < mip.rgba.size(); i += 4) mip.rgba[i] = 255;
            }
            return true;
        }

        bool decode_etc1_mip(const std::uint8_t *src, std::size_t src_size,
            std::uint32_t width, std::uint32_t height, texture_container_mip &mip) {
            const std::size_t blocks_x = (width + 3) / 4;
            const std::size_t blocks_y = (height + 3) / 4;
            if (blocks_x > std::numeric_limits<std::size_t>::max() / blocks_y / 8
                || src_size != blocks_x * blocks_y * 8) return false;
            for (std::size_t by = 0; by < blocks_y; ++by) {
                for (std::size_t bx = 0; bx < blocks_x; ++bx) {
                    const auto *block = src + (by * blocks_x + bx) * 8;
                    const auto word = [](const std::uint8_t *p) {
                        return (std::uint32_t(p[0]) << 24) | (std::uint32_t(p[1]) << 16)
                            | (std::uint32_t(p[2]) << 8) | std::uint32_t(p[3]);
                    };
                    std::uint8_t rgb[4 * 4 * 3]{};
                    decompressBlockETC2(word(block), word(block + 4), rgb, 4, 4, 0, 0);
                    for (std::size_t y = 0; y < 4 && by * 4 + y < height; ++y) {
                        for (std::size_t x = 0; x < 4 && bx * 4 + x < width; ++x) {
                            const std::size_t dst = ((by * 4 + y) * width + bx * 4 + x) * 4;
                            const std::size_t pixel = (y * 4 + x) * 3;
                            std::copy_n(rgb + pixel, 3, mip.rgba.data() + dst);
                            mip.rgba[dst + 3] = 255;
                        }
                    }
                }
            }
            return true;
        }

        std::array<std::uint8_t, 4> rgb565(std::uint16_t value) {
            const unsigned r = (value >> 11) & 31;
            const unsigned g = (value >> 5) & 63;
            const unsigned b = value & 31;
            return { static_cast<std::uint8_t>((r << 3) | (r >> 2)),
                static_cast<std::uint8_t>((g << 2) | (g >> 4)),
                static_cast<std::uint8_t>((b << 3) | (b >> 2)), 255 };
        }

        bool decode_bc_mip(const std::uint8_t *src, std::size_t src_size,
            std::uint32_t width, std::uint32_t height, unsigned bc_kind,
            texture_container_mip &mip) {
            const std::size_t block_bytes = bc_kind == 1 ? 8 : 16;
            const std::size_t blocks_x = (width + 3) / 4;
            const std::size_t blocks_y = (height + 3) / 4;
            if (blocks_x > std::numeric_limits<std::size_t>::max() / blocks_y / block_bytes
                || src_size != blocks_x * blocks_y * block_bytes) return false;
            for (std::size_t by = 0; by < blocks_y; ++by) {
                for (std::size_t bx = 0; bx < blocks_x; ++bx) {
                    const auto *block = src + (by * blocks_x + bx) * block_bytes;
                    const auto *color = block + (bc_kind == 1 ? 0 : 8);
                    const std::uint16_t c0 = std::uint16_t(color[0]) | (std::uint16_t(color[1]) << 8);
                    const std::uint16_t c1 = std::uint16_t(color[2]) | (std::uint16_t(color[3]) << 8);
                    std::array<std::array<std::uint8_t, 4>, 4> colors{};
                    colors[0] = rgb565(c0);
                    colors[1] = rgb565(c1);
                    const bool force_four = bc_kind != 1;
                    if (c0 > c1 || force_four) {
                        for (int c = 0; c < 3; ++c) {
                            colors[2][c] = static_cast<std::uint8_t>((2 * colors[0][c] + colors[1][c]) / 3);
                            colors[3][c] = static_cast<std::uint8_t>((colors[0][c] + 2 * colors[1][c]) / 3);
                        }
                        colors[2][3] = colors[3][3] = 255;
                    } else {
                        for (int c = 0; c < 3; ++c) colors[2][c] = (colors[0][c] + colors[1][c]) / 2;
                        colors[2][3] = 255;
                        colors[3] = { 0, 0, 0, 0 };
                    }
                    const std::uint32_t color_bits = u32le(color + 4);
                    std::uint64_t alpha_bits = 0;
                    std::array<std::uint8_t, 8> alpha_table{};
                    if (bc_kind == 2) {
                        for (int i = 0; i < 8; ++i) alpha_bits |= std::uint64_t(block[i]) << (8 * i);
                    } else if (bc_kind == 3) {
                        const std::uint8_t a0 = block[0], a1 = block[1];
                        alpha_table[0] = a0;
                        alpha_table[1] = a1;
                        if (a0 > a1) {
                            for (int i = 1; i <= 6; ++i)
                                alpha_table[i + 1] = static_cast<std::uint8_t>(((7 - i) * a0 + i * a1) / 7);
                        } else {
                            for (int i = 1; i <= 4; ++i)
                                alpha_table[i + 1] = static_cast<std::uint8_t>(((5 - i) * a0 + i * a1) / 5);
                            alpha_table[6] = 0;
                            alpha_table[7] = 255;
                        }
                        for (int i = 0; i < 6; ++i) alpha_bits |= std::uint64_t(block[2 + i]) << (8 * i);
                    }
                    for (std::size_t py = 0; py < 4 && by * 4 + py < height; ++py) {
                        for (std::size_t px = 0; px < 4 && bx * 4 + px < width; ++px) {
                            const unsigned pixel = static_cast<unsigned>(py * 4 + px);
                            auto rgba = colors[(color_bits >> (pixel * 2)) & 3];
                            if (bc_kind == 2) rgba[3] = static_cast<std::uint8_t>(((alpha_bits >> (pixel * 4)) & 15) * 17);
                            if (bc_kind == 3) rgba[3] = alpha_table[(alpha_bits >> (pixel * 3)) & 7];
                            const std::size_t dst = ((by * 4 + py) * width + bx * 4 + px) * 4;
                            std::copy(rgba.begin(), rgba.end(), mip.rgba.begin() + dst);
                        }
                    }
                }
            }
            return true;
        }

        bool unpack_masked_pixel(std::uint32_t value, std::uint32_t mask, std::uint8_t &channel) {
            if (!mask) return false;
            unsigned shift = 0;
            while (shift < 32 && ((mask >> shift) & 1u) == 0) ++shift;
            if (shift == 32) return false;
            const std::uint32_t range = mask >> shift;
            if ((range & (range + 1u)) != 0) return false;
            const std::uint32_t sample = (value & mask) >> shift;
            channel = static_cast<std::uint8_t>((std::uint64_t(sample) * 255 + range / 2) / range);
            return true;
        }

        bool decode_pvr_v2(const std::uint8_t *data, std::size_t size,
            const texture_container_decode_limits &limits, texture_container_image &out) {
            // Legacy PVRTexLib header, 13 little-endian uint32 fields. The tag is
            // the ASCII bytes "PVR!"; this is distinct from the v3 magic.
            if (size < 52 || u32le(data + 44) != 0x21525650u) return false;
            const std::uint32_t header_size = u32le(data);
            const std::uint32_t height0 = u32le(data + 4), width0 = u32le(data + 8);
            const std::uint32_t mip_extra = u32le(data + 12), flags = u32le(data + 16);
            const std::uint32_t payload_size = u32le(data + 20), bpp = u32le(data + 24);
            const std::uint32_t masks[4] = { u32le(data + 28), u32le(data + 32),
                u32le(data + 36), u32le(data + 40) };
            const std::uint32_t surfaces = u32le(data + 48);
            const std::uint32_t pixel_type = flags & 0xff;
            const bool has_mips = (flags & (1u << 8)) != 0;
            const std::uint32_t mip_count = has_mips ? mip_extra + 1 : 1;
            if (header_size < 52 || header_size > size || !width0 || !height0
                || surfaces > 1 || (flags & ((1u << 12) | (1u << 14)))
                || mip_count == 0 || mip_count > limits.max_mip_levels
                || !range_ok(size, header_size, payload_size)) return false;
            const bool pvrtc2 = pixel_type == 0x18;
            const bool pvrtc4 = pixel_type == 0x19;
            const bool compressed = pvrtc2 || pvrtc4;
            if (!compressed && (pixel_type < 0x10 || pixel_type > 0x17)) return false;
            std::uint32_t width = width0, height = height0;
            std::size_t offset = header_size, decoded_bytes = 0, used_payload = 0;
            out.format = texture_container_format::pvr_v2;
            for (std::uint32_t level = 0; level < mip_count; ++level) {
                texture_container_mip *mip = nullptr;
                if (!add_mip(out, width, height, limits, decoded_bytes, mip)) return false;
                std::size_t level_bytes = 0;
                if (compressed) {
                    level_bytes = pvrtc_size(width, height, pvrtc2);
                    const bool alpha = (flags & (1u << 15)) != 0 || masks[3] != 0;
                    if (!range_ok(size, offset, level_bytes)
                        || !decode_pvrtc_mip(data + offset, level_bytes, width, height, pvrtc2, alpha, *mip)) return false;
                } else {
                    if (bpp != 16 && bpp != 24 && bpp != 32) return false;
                    const std::size_t pixel_bytes = bpp / 8;
                    level_bytes = std::size_t(width) * height * pixel_bytes;
                    if (!range_ok(size, offset, level_bytes) || !masks[0] || !masks[1] || !masks[2]) return false;
                    for (std::size_t i = 0, pixels = std::size_t(width) * height; i < pixels; ++i) {
                        const auto *src = data + offset + i * pixel_bytes;
                        std::uint32_t value = 0;
                        for (std::size_t b = 0; b < pixel_bytes; ++b) value |= std::uint32_t(src[b]) << (b * 8);
                        auto *dst = mip->rgba.data() + i * 4;
                        if (!unpack_masked_pixel(value, masks[0], dst[0])
                            || !unpack_masked_pixel(value, masks[1], dst[1])
                            || !unpack_masked_pixel(value, masks[2], dst[2])) return false;
                        dst[3] = 255;
                        if (masks[3] && !unpack_masked_pixel(value, masks[3], dst[3])) return false;
                    }
                }
                offset += level_bytes;
                used_payload += level_bytes;
                width = std::max(1u, width / 2);
                height = std::max(1u, height / 2);
            }
            return used_payload <= payload_size;
        }

        bool decode_pvr(const std::uint8_t *data, std::size_t size,
            const texture_container_decode_limits &limits, texture_container_image &out) {
            if (size < 52 || u32le(data) != 0x03525650u) return false;
            const std::uint64_t pixel_format = u64le(data + 8);
            const std::uint32_t channel_type = u32le(data + 20);
            std::uint32_t height = u32le(data + 24), width = u32le(data + 28);
            const std::uint32_t depth = u32le(data + 32), surfaces = u32le(data + 36);
            const std::uint32_t faces = u32le(data + 40), mip_raw = u32le(data + 44);
            const std::uint32_t metadata_size = u32le(data + 48);
            const std::uint32_t mip_count = std::max(1u, mip_raw);
            if (depth != 1 || surfaces != 1 || faces != 1 || mip_count > limits.max_mip_levels
                || width == 0 || height == 0 || channel_type != 0
                || !range_ok(size, 52, metadata_size)) return false;
            std::size_t offset = 52 + metadata_size, decoded_bytes = 0;
            out.format = texture_container_format::pvr_v3;
            for (std::uint32_t level = 0; level < mip_count; ++level) {
                texture_container_mip *mip = nullptr;
                if (!add_mip(out, width, height, limits, decoded_bytes, mip)) return false;
                std::size_t payload = 0;
                const bool compressed = (pixel_format >> 32) == 0 && (pixel_format & 0xffffffffu) <= 3;
                bool is_rgb = false;
                if (compressed) {
                    const unsigned id = static_cast<unsigned>(pixel_format);
                    const bool two_bpp = id <= 1;
                    const bool alpha = (id & 1) != 0;
                    payload = pvrtc_size(width, height, two_bpp);
                    if (!range_ok(size, offset, payload)
                        || !decode_pvrtc_mip(data + offset, payload, width, height, two_bpp, alpha, *mip)) return false;
                    is_rgb = !alpha;
                } else {
                    const std::uint32_t channels = static_cast<std::uint32_t>(pixel_format);
                    const std::uint32_t bits = static_cast<std::uint32_t>(pixel_format >> 32);
                    std::array<char, 4> order{};
                    std::array<unsigned, 4> channel_bits{};
                    std::size_t channel_count = 0;
                    for (std::size_t i = 0; i < 4; ++i) {
                        order[i] = static_cast<char>(channels >> (i * 8));
                        channel_bits[i] = (bits >> (i * 8)) & 0xff;
                        if (order[i]) {
                            if (channel_bits[i] != 8) return false;
                            ++channel_count;
                        }
                    }
                    if ((channel_count != 3 && channel_count != 4)
                        || !(std::string_view(order.data(), channel_count) == "rgb"
                            || std::string_view(order.data(), channel_count) == "bgr"
                            || std::string_view(order.data(), channel_count) == "rgba"
                            || std::string_view(order.data(), channel_count) == "bgra")) return false;
                    payload = std::size_t(width) * height * channel_count;
                    if (!range_ok(size, offset, payload)) return false;
                    const auto *src = data + offset;
                    for (std::size_t i = 0, pixels = std::size_t(width) * height; i < pixels; ++i) {
                        auto *dst = mip->rgba.data() + i * 4;
                        dst[3] = 255;
                        for (std::size_t c = 0; c < channel_count; ++c) {
                            const char channel = order[c];
                            dst[channel == 'r' ? 0 : channel == 'g' ? 1 : channel == 'b' ? 2 : 3]
                                = src[i * channel_count + c];
                        }
                    }
                    is_rgb = channel_count == 3;
                }
                (void)is_rgb;
                offset += payload;
                width = std::max(1u, width / 2);
                height = std::max(1u, height / 2);
            }
            return true;
        }

        bool decode_ktx(const std::uint8_t *data, std::size_t size,
            const texture_container_decode_limits &limits, texture_container_image &out) {
            constexpr std::uint8_t identifier[12] = { 0xAB, 'K', 'T', 'X', ' ', '1', '1', 0xBB, 0x0D, 0x0A, 0x1A, 0x0A };
            if (size < 64 || std::memcmp(data, identifier, sizeof(identifier)) != 0) return false;
            const std::uint32_t marker = u32le(data + 12);
            const bool big_endian = marker == 0x01020304u;
            if (!big_endian && marker != 0x04030201u) return false;
            const auto read = [big_endian](const std::uint8_t *p) { return big_endian ? u32be(p) : u32le(p); };
            const std::uint32_t gl_type = read(data + 16), type_size = read(data + 20);
            const std::uint32_t gl_format = read(data + 24), internal = read(data + 28);
            std::uint32_t width = read(data + 36), height = read(data + 40);
            const std::uint32_t depth = read(data + 44), arrays = read(data + 48);
            const std::uint32_t faces = read(data + 52), mip_raw = read(data + 56);
            const std::uint32_t kv_bytes = read(data + 60);
            const std::uint32_t mip_count = std::max(1u, mip_raw);
            if (!width || !height || depth || arrays || faces != 1 || mip_count > limits.max_mip_levels
                || !range_ok(size, 64, kv_bytes)) return false;
            std::size_t offset = 64 + kv_bytes, decoded_bytes = 0;
            out.format = texture_container_format::ktx1;
            for (std::uint32_t level = 0; level < mip_count; ++level) {
                if (!range_ok(size, offset, 4)) return false;
                const std::size_t image_size = read(data + offset);
                offset += 4;
                texture_container_mip *mip = nullptr;
                if (!add_mip(out, width, height, limits, decoded_bytes, mip)) return false;
                std::size_t expected = 0;
                enum class decoder { rgb, rgba, etc1, pvrtc2, pvrtc4 } kind;
                if (gl_type == 0x1401 && type_size == 1 && gl_format == 0x1907
                    && (internal == 0x1907 || internal == 0x8051)) {
                    kind = decoder::rgb;
                    const std::size_t row_bytes = std::size_t(width) * 3;
                    expected = ((row_bytes + 3) & ~std::size_t(3)) * height;
                } else if (gl_type == 0x1401 && type_size == 1 && gl_format == 0x1908
                    && (internal == 0x1908 || internal == 0x8058)) {
                    kind = decoder::rgba;
                    expected = std::size_t(width) * height * 4;
                } else if (gl_type == 0 && gl_format == 0 && internal == 0x8D64) {
                    kind = decoder::etc1;
                    expected = ((width + 3) / 4) * ((height + 3) / 4) * 8;
                } else if (gl_type == 0 && gl_format == 0
                    && (internal == 0x8C00 || internal == 0x8C02)) {
                    kind = decoder::pvrtc4;
                    expected = pvrtc_size(width, height, false);
                } else if (gl_type == 0 && gl_format == 0
                    && (internal == 0x8C01 || internal == 0x8C03)) {
                    kind = decoder::pvrtc2;
                    expected = pvrtc_size(width, height, true);
                } else return false;
                if (image_size != expected || !range_ok(size, offset, image_size)) return false;
                const auto *src = data + offset;
                if (kind == decoder::rgb) {
                    const std::size_t row_stride = ((std::size_t(width) * 3 + 3) & ~std::size_t(3));
                    for (std::size_t y = 0; y < height; ++y) {
                        for (std::size_t x = 0; x < width; ++x) {
                            const auto *pixel = src + y * row_stride + x * 3;
                            auto *dst = mip->rgba.data() + (y * width + x) * 4;
                            std::copy_n(pixel, 3, dst);
                            dst[3] = 255;
                        }
                    }
                } else if (kind == decoder::rgba) {
                    std::copy_n(src, image_size, mip->rgba.data());
                } else if (kind == decoder::etc1) {
                    if (!decode_etc1_mip(src, image_size, width, height, *mip)) return false;
                } else {
                    const bool two_bpp = kind == decoder::pvrtc2;
                    const bool alpha = internal == 0x8C02 || internal == 0x8C03;
                    if (!decode_pvrtc_mip(src, image_size, width, height, two_bpp, alpha, *mip)) return false;
                }
                offset += image_size;
                offset = (offset + 3) & ~std::size_t(3);
                width = std::max(1u, width / 2);
                height = std::max(1u, height / 2);
            }
            return true;
        }

        bool decode_dds(const std::uint8_t *data, std::size_t size,
            const texture_container_decode_limits &limits, texture_container_image &out) {
            if (size < 128 || u32le(data) != 0x20534444u || u32le(data + 4) != 124
                || u32le(data + 76) != 32 || !(u32le(data + 80) & 0x4)) return false;
            std::uint32_t height = u32le(data + 12), width = u32le(data + 16);
            const std::uint32_t depth = u32le(data + 24), mip_raw = u32le(data + 28);
            const std::uint32_t fourcc = u32le(data + 84), caps2 = u32le(data + 112);
            if (!width || !height || depth > 1 || (caps2 & (0x200u | 0x200000u))) return false;
            unsigned bc_kind = 0;
            if (fourcc == 0x31545844u) bc_kind = 1; // DXT1 / BC1
            else if (fourcc == 0x33545844u) bc_kind = 2; // DXT3 / BC2
            else if (fourcc == 0x35545844u) bc_kind = 3; // DXT5 / BC3
            else return false;
            const std::uint32_t mip_count = std::max(1u, mip_raw);
            if (mip_count > limits.max_mip_levels) return false;
            std::size_t offset = 128, decoded_bytes = 0;
            out.format = texture_container_format::dds;
            for (std::uint32_t level = 0; level < mip_count; ++level) {
                const std::size_t block_bytes = bc_kind == 1 ? 8 : 16;
                const std::size_t blocks_x = (width + 3) / 4, blocks_y = (height + 3) / 4;
                if (blocks_x > std::numeric_limits<std::size_t>::max() / blocks_y / block_bytes)
                    return false;
                const std::size_t payload = blocks_x * blocks_y * block_bytes;
                if (!range_ok(size, offset, payload)) return false;
                texture_container_mip *mip = nullptr;
                if (!add_mip(out, width, height, limits, decoded_bytes, mip)
                    || !decode_bc_mip(data + offset, payload, width, height, bc_kind, *mip)) return false;
                offset += payload;
                width = std::max(1u, width / 2);
                height = std::max(1u, height / 2);
            }
            return true;
        }
    }

    bool decode_texture_container(const std::uint8_t *data, std::size_t size,
        texture_container_image &result, const texture_container_decode_limits &limits) {
        result = {};
        if (!data || size < 4 || size > limits.max_input_bytes || !limits.max_output_bytes
            || !limits.max_dimension || !limits.max_mip_levels) return false;
        try {
            texture_container_image decoded;
            bool okay = false;
            if (size >= 4 && u32le(data) == 0x03525650u) okay = decode_pvr(data, size, limits, decoded);
            else if (size >= 48 && u32le(data + 44) == 0x21525650u)
                okay = decode_pvr_v2(data, size, limits, decoded);
            if (!okay && size >= 12 && data[0] == 0xAB && data[1] == 'K' && data[2] == 'T')
                okay = decode_ktx(data, size, limits, decoded);
            if (!okay && size >= 4 && u32le(data) == 0x20534444u) okay = decode_dds(data, size, limits, decoded);
            if (!okay || decoded.mips.empty()) return false;
            result = std::move(decoded);
            return true;
        } catch (...) {
            result = {};
            return false;
        }
    }
}
