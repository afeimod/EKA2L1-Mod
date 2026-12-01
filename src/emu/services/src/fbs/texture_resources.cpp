/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include <services/fbs/texture_resources.h>

#include <common/buffer.h>
#include <drivers/graphics/texture_pack.h>
#include <loader/mbm.h>
#include <services/fbs/bitmap.h>

#include <algorithm>
#include <limits>
#include <vector>

namespace eka2l1 {
    namespace {
        constexpr std::uint64_t sbm_header_bytes = 10 * sizeof(std::uint32_t);

        // ro_window_ref_stream exposes its parent's absolute tell(). Use a
        // relative, read-bounded view instead, including for embedded AIF MBMs.
        class resource_view final : public common::ro_stream {
            common::ro_stream &parent_;
            std::uint64_t base_, size_, position_ = 0;

        public:
            resource_view(common::ro_stream &parent, std::uint64_t base)
                : parent_(parent), base_(base), size_(parent.size() - base) {}

            bool valid() override { return position_ <= size_; }
            std::uint64_t tell() override { return position_; }
            std::uint64_t size() override { return size_; }
            std::uint64_t left() override { return position_ < size_ ? size_ - position_ : 0; }
            void seek(std::int64_t amount, common::seek_where wh) override {
                const std::uint64_t origin = wh == common::beg ? 0 : (wh == common::cur ? position_ : size_);
                if (amount < 0) {
                    const std::uint64_t magnitude = static_cast<std::uint64_t>(-(amount + 1)) + 1;
                    position_ = magnitude > origin ? size_ + 1 : origin - magnitude;
                } else {
                    const auto distance = static_cast<std::uint64_t>(amount);
                    position_ = distance > size_ || origin > size_ - distance ? size_ + 1 : origin + distance;
                }
            }
            std::uint64_t read(void *dest, std::uint64_t bytes) override {
                bytes = std::min(bytes, left());
                if (!bytes) return 0;
                parent_.seek(static_cast<std::int64_t>(base_ + position_), common::beg);
                const auto read_bytes = parent_.read(dest, bytes);
                position_ += read_bytes;
                return read_bytes;
            }
        };

        struct restore_position {
            common::ro_stream &stream;
            std::uint64_t position;
            ~restore_position() { stream.seek(static_cast<std::int64_t>(position), common::beg); }
        };

        bool read_resource_header(loader::mbm_file &file, std::size_t index) {
            const auto size = file.stream->size();
            const std::uint64_t offset = file.trailer.sbm_offsets[index];
            std::uint64_t end = file.is_rom_version && index + 1 < file.trailer.sbm_offsets.size()
                ? file.trailer.sbm_offsets[index + 1] : size;
            // Direct-file index tables can reorder or alias bitmap offsets;
            // their payload bounds do not depend on the next indexed offset.
            // A trailing offset table is metadata, never bitmap payload.
            if (!file.is_rom_version && file.header.trailer_off > offset)
                end = std::min<std::uint64_t>(end, file.header.trailer_off);
            const std::uint64_t prefix = file.is_rom_version ? 5 * sizeof(std::uint32_t) : 0;
            if (!offset || offset >= size || end > size || end <= offset
                || prefix > end - offset || sbm_header_bytes > end - offset - prefix) {
                return false;
            }
            file.stream->seek(static_cast<std::int64_t>(offset + prefix), common::beg);
            auto &header = file.sbm_headers[index];
            if (!header.internalize(*file.stream) || header.header_len < sbm_header_bytes
                || header.bitmap_size < header.header_len) {
                return false;
            }
            const std::uint64_t payload = header.bitmap_size - header.header_len;
            if (file.is_rom_version) {
                if (payload > end) return false;
                const auto data_offset = (end - payload) & ~std::uint64_t(3);
                if (data_offset < offset + prefix + sbm_header_bytes || payload > end - data_offset) return false;
                if (header.compression >= epoc::LEGACY_BMP_COMPRESS_IN_MEMORY_TYPE_BASE)
                    header.compression -= epoc::LEGACY_BMP_COMPRESS_IN_MEMORY_TYPE_BASE;
            } else if (header.header_len > end - offset || payload > end - offset - header.header_len) {
                return false;
            }
            const auto bpp = header.bit_per_pixels;
            if (bpp != 1 && bpp != 2 && bpp != 4 && bpp != 8
                && bpp != 12 && bpp != 16 && bpp != 24 && bpp != 32) return false;
            return header.size_pixels.x > 0 && header.size_pixels.y > 0
                && header.size_pixels.x <= 8192 && header.size_pixels.y <= 8192
                && header.compression <= epoc::bitmap_file_thirty_two_a_bit_rle_compression;
        }
    }

    texture_resource_scan_result export_texture_resource_table(fbs_server *serv,
        common::ro_stream &resource_stream, const std::uint64_t mbm_base_offset,
        const loader::mbm_file &requested_file, const std::uint32_t uid,
        const drivers::texture_pack_options &options, drivers::texture_pack_manager &packs,
        const texture_resource_scan_limits &limits) {
        texture_resource_scan_result result;
        if (!options.dump || !uid) return result;
        const restore_position restore{ resource_stream, resource_stream.tell() };
        try {
            const auto resource_size = resource_stream.size();
            if (mbm_base_offset >= resource_size
                || resource_size > static_cast<std::uint64_t>(std::numeric_limits<std::int64_t>::max())
                || requested_file.trailer.count != requested_file.trailer.sbm_offsets.size()
                || requested_file.sbm_headers.size() != requested_file.trailer.count) return result;

            resource_view view(resource_stream, mbm_base_offset);
            auto file = requested_file;
            file.stream = &view;
            file.sbm_headers_loaded.assign(file.sbm_headers.size(), false);
            // Full export never turns unrequested entries into guest FBS objects.
            // Each header is read independently; corrupt neighbours are skipped.
            drivers::texture_pack_options dump_options = options;
            dump_options.replace = false;
            const auto count = std::min<std::size_t>(file.trailer.count, limits.max_bitmaps);
            for (std::size_t i = 0; i < count; ++i) {
                ++result.visited;
                if (!read_resource_header(file, i)) {
                    ++result.skipped;
                    continue;
                }
                file.sbm_headers_loaded[i] = true;
                const auto &header = file.sbm_headers[i];
                const std::uint64_t input_bytes = header.bitmap_size - header.header_len;
                const std::uint64_t rgba_bytes = static_cast<std::uint64_t>(header.size_pixels.x)
                    * header.size_pixels.y * 4;
                if (input_bytes > limits.max_bitmap_input_bytes || rgba_bytes > limits.max_bitmap_rgba_bytes) {
                    ++result.skipped;
                    continue;
                }
                if (input_bytes > limits.max_input_bytes - std::min(result.input_bytes, limits.max_input_bytes)
                    || rgba_bytes > limits.max_rgba_bytes - std::min(result.rgba_bytes, limits.max_rgba_bytes)) {
                    result.budget_exhausted = true;
                    break;
                }
                // Charge attempts too: many malformed compressed entries cannot
                // evade the work budget simply by failing their final conversion.
                result.input_bytes += input_bytes;
                result.rgba_bytes += rgba_bytes;
                try {
                    std::vector<std::uint8_t> rgba(static_cast<std::size_t>(rgba_bytes));
                    common::wo_buf_stream output(rgba.data(), rgba.size());
                    if (!epoc::convert_to_rgba8888(serv, file, i, output, false)
                        || output.tell() != rgba.size()) {
                        ++result.skipped;
                        continue;
                    }
                    packs.process(uid, dump_options, "fbs", 0, header.size_pixels.x,
                        header.size_pixels.y, rgba.data());
                    ++result.processed;
                } catch (...) {
                    ++result.skipped;
                }
            }
            if (file.trailer.count > count) result.budget_exhausted = true;
        } catch (...) {
            // Optional export must never change the requested bitmap's IPC result.
        }
        return result;
    }
}
