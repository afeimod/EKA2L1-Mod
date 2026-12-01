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
#include <common/cvt.h>
#include <common/log.h>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <unordered_set>
#include <limits>
#include <vector>

// Keep PNG inflate buffers and all decoder temporaries under an explicit
// per-thread bound, in addition to the file/dimensions/RGBA work budgets.
namespace {
    struct alignas(std::max_align_t) image_allocation { std::size_t bytes; };
    thread_local std::size_t image_allocated_bytes = 0;
    constexpr std::size_t image_allocation_limit = 128ull * 1024 * 1024;
    void *image_malloc(std::size_t bytes) {
        if (bytes > image_allocation_limit - image_allocated_bytes) return nullptr;
        auto *block = static_cast<image_allocation *>(std::malloc(sizeof(image_allocation) + bytes));
        if (!block) return nullptr;
        block->bytes = bytes;
        image_allocated_bytes += bytes;
        return block + 1;
    }
    void image_free(void *ptr) {
        if (!ptr) return;
        auto *block = static_cast<image_allocation *>(ptr) - 1;
        image_allocated_bytes -= block->bytes;
        std::free(block);
    }
    void *image_realloc(void *ptr, std::size_t bytes) {
        if (!ptr) return image_malloc(bytes);
        auto *block = static_cast<image_allocation *>(ptr) - 1;
        const auto old_bytes = block->bytes;
        if (bytes > image_allocation_limit - (image_allocated_bytes - old_bytes)) return nullptr;
        auto *resized = static_cast<image_allocation *>(std::realloc(block, sizeof(image_allocation) + bytes));
        if (!resized) return nullptr;
        image_allocated_bytes = image_allocated_bytes - old_bytes + bytes;
        resized->bytes = bytes;
        return resized + 1;
    }
}
#define STBI_MALLOC(bytes) image_malloc(bytes)
#define STBI_REALLOC(ptr, bytes) image_realloc(ptr, bytes)
#define STBI_FREE(ptr) image_free(ptr)
#define STBI_MAX_DIMENSIONS 8192
#define STBI_ONLY_PNG
#define STBI_ONLY_JPEG
#define STBI_NO_STDIO
#define STB_IMAGE_STATIC
#define STB_IMAGE_IMPLEMENTATION
#include <stb_image.h>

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
            ~restore_position() {
                try { stream.seek(static_cast<std::int64_t>(position), common::beg); } catch (...) {}
            }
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
                // EColor256 requires the actual ROM/FBS palette. A file read
                // may occur before FBS exists; skip instead of guessing colours.
                if (!serv && header.bit_per_pixels == 8 && header.color) {
                    ++result.skipped;
                    continue;
                }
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

    namespace {
        std::u16string normalized_resource_path(std::u16string_view path) {
            std::u16string result;
            for (auto ch : path) {
                if (ch == u'/') ch = u'\\';
                if (ch >= u'A' && ch <= u'Z') ch += u'a' - u'A';
                if (ch == u'\\' && !result.empty() && result.back() == ch) continue;
                result.push_back(ch);
            }
            return result;
        }

        bool image_resource_signature(const std::uint8_t *bytes, std::size_t left) {
            static constexpr std::uint8_t png[]{137, 80, 78, 71, 13, 10, 26, 10};
            return (left >= sizeof(png) && std::memcmp(bytes, png, sizeof(png)) == 0)
                || (left >= 3 && bytes[0] == 255 && bytes[1] == 216 && bytes[2] == 255);
        }

        bool mbm_resource_signature(const std::uint8_t *bytes, std::size_t left) {
            return left >= 8 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 0x10
                && (bytes[0] == 0x41 || (bytes[0] == 0x37 && bytes[4] == 0x42
                    && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0x10));
        }
    }

    bool is_shared_texture_resource_path(std::u16string_view path) {
        const auto normalized = normalized_resource_path(path);
        const auto root = normalized.size() >= 2 && normalized[1] == u':'
            ? normalized.substr(2) : normalized;
        // These are OS framework stores, irrespective of drive. Do not exclude
        // an entire ROM, resource/apps, system/apps or private directory.
        for (auto directory : {u"\\resource\\skins\\", u"\\resource\\fonts\\",
                u"\\system\\skins\\", u"\\system\\fonts\\"}) {
            if (root.compare(0, std::char_traits<char16_t>::length(directory), directory) == 0) return true;
        }
        const auto slash = normalized.find_last_of(u'\\');
        const auto name = normalized.substr(slash == std::u16string::npos ? 0 : slash + 1);
        const bool framework_store = root.compare(0, 15, u"\\resource\\apps\\") == 0
            || root.compare(0, 13, u"\\system\\data\\") == 0;
        if (framework_store) {
            for (auto prefix : {u"avkon", u"aknicon", u"eikon", u"qgn_", u"sysap", u"commonui"}) {
                if (name.compare(0, std::char_traits<char16_t>::length(prefix), prefix) == 0) return true;
            }
        }
        return false;
    }

    struct texture_resource_file_exporter::state {
        struct scope {
            std::uint32_t uid;
            std::uint64_t process;
            std::string root;
            std::unordered_set<std::u16string> files;
            std::uint64_t input_bytes = 0, rgba_bytes = 0;
        };
        std::mutex mutex;
        std::deque<scope> scopes;
        drivers::texture_pack_manager packs;
    };

    texture_resource_file_exporter::texture_resource_file_exporter() : state_(std::make_unique<state>()) {}
    texture_resource_file_exporter::~texture_resource_file_exporter() = default;

    void texture_resource_file_exporter::export_file(fbs_server *serv, common::ro_stream &stream,
        std::u16string_view path, std::uint32_t uid, std::uint64_t process_instance,
        const drivers::texture_pack_options &options) noexcept {
        // No stream probes, path processing, locking or disk access when off.
        if (!options.dump || !uid) return;
        try {
            if (path.size() > 1024 || is_shared_texture_resource_path(path)) return;
            const auto normalized = normalized_resource_path(path);
            constexpr std::uint64_t max_file_bytes = 32ull * 1024 * 1024;
            constexpr std::uint64_t max_scope_input_bytes = 256ull * 1024 * 1024;
            constexpr std::uint64_t max_scope_rgba_bytes = 512ull * 1024 * 1024;
            const auto bytes = stream.size();
            if (!bytes || bytes > max_file_bytes) return;
            const std::lock_guard<std::mutex> lock(state_->mutex);
            auto scope_it = std::find_if(state_->scopes.begin(), state_->scopes.end(), [&](const auto &item) {
                return item.uid == uid && item.process == process_instance && item.root == options.root;
            });
            if (scope_it == state_->scopes.end()) {
                // Retire old sessions, never retain a guest process/file pointer.
                if (state_->scopes.size() == 16) state_->scopes.pop_front();
                state_->scopes.push_back({uid, process_instance, options.root, {}});
                scope_it = std::prev(state_->scopes.end());
            }
            auto &scope = *scope_it;
            if (scope.files.size() >= 4096 || bytes > max_scope_input_bytes - scope.input_bytes
                || scope.rgba_bytes >= max_scope_rgba_bytes || !scope.files.insert(normalized).second) return;
            scope.input_bytes += bytes; // Charge failures as well as successful extraction.
            const restore_position restore{stream, stream.tell()};
            std::vector<std::uint8_t> data(static_cast<std::size_t>(bytes));
            stream.seek(0, common::beg);
            if (stream.read(data.data(), bytes) != bytes) return;
            drivers::texture_pack_options dump_options = options;
            dump_options.replace = false;
            std::size_t candidates = 0, processed = 0, bitmaps = 0;
            for (std::size_t offset = 0; offset < data.size() && candidates < 128; ++offset) {
                const auto *source = data.data() + offset;
                const auto left = data.size() - offset;
                if (image_resource_signature(source, left)) {
                    ++candidates;
                    int width = 0, height = 0, components = 0;
                    if (!stbi_info_from_memory(source, static_cast<int>(left), &width, &height, &components)
                        || width <= 0 || height <= 0 || width > 8192 || height > 8192) continue;
                    const auto rgba_bytes = static_cast<std::uint64_t>(width) * height * 4;
                    if (rgba_bytes > 64ull * 1024 * 1024 || rgba_bytes > max_scope_rgba_bytes - scope.rgba_bytes) continue;
                    scope.rgba_bytes += rgba_bytes;
                    std::unique_ptr<stbi_uc, decltype(&stbi_image_free)> pixels(
                        stbi_load_from_memory(source, static_cast<int>(left), &width, &height, &components, 4), stbi_image_free);
                    if (pixels) {
                        state_->packs.process(uid, dump_options, "file", 0, width, height, pixels.get());
                        ++processed;
                    }
                } else if (mbm_resource_signature(source, left)) {
                    ++candidates;
                    common::ro_buf_stream view(data.data() + offset, left);
                    loader::mbm_file file(&view);
                    // Only read the table, then let the scan validate each entry
                    // independently, even if index zero happens to be corrupt.
                    file.index_to_loads.push_back(std::numeric_limits<std::size_t>::max());
                    if (!file.do_read_headers()) continue;
                    texture_resource_scan_limits limits;
                    limits.max_bitmaps = 4096 - bitmaps;
                    limits.max_rgba_bytes = max_scope_rgba_bytes - scope.rgba_bytes;
                    const auto result = export_texture_resource_table(serv, view, 0, file, uid,
                        dump_options, state_->packs, limits);
                    scope.rgba_bytes += result.rgba_bytes;
                    bitmaps += result.visited;
                    processed += result.processed;
                }
            }
            LOG_INFO(SERVICE_FBS, "Texture resource read uid={:08X}, process={}, path={}, bytes={}, candidates={}, decoded={}",
                uid, process_instance, common::ucs2_to_utf8(std::u16string(path)), bytes, candidates, processed);
        } catch (...) {
            // This optional synchronous observer must not affect guest I/O.
        }
    }

}
