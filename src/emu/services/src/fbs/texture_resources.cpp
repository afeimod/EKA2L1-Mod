/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#include <services/fbs/texture_resources.h>

#include <common/buffer.h>
#include <common/fileutils.h>
#include <drivers/graphics/texture_pack.h>
#include <loader/mbm.h>
#include <services/fbs/bitmap.h>

#include <algorithm>
#include <common/cvt.h>
#include <common/log.h>
#include <cstddef>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fmt/format.h>
#include <array>
#include <mutex>
#include <unordered_set>
#include <limits>
#include <vector>
#include <zlib.h>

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

    namespace {
        constexpr std::size_t offline_cancel_poll_stride = 64 * 1024;

        bool texture_scan_cancelled(const std::function<bool()> &cancelled) noexcept {
            if (!cancelled) return false;
            try { return cancelled(); } catch (...) { return true; }
        }

        std::uint32_t png_read_be32(const std::uint8_t *bytes) {
            return (std::uint32_t(bytes[0]) << 24) | (std::uint32_t(bytes[1]) << 16)
                | (std::uint32_t(bytes[2]) << 8) | std::uint32_t(bytes[3]);
        }

        std::uint32_t png_crc_update(std::uint32_t crc, const std::uint8_t *bytes, std::size_t size) {
            for (std::size_t i = 0; i < size; ++i) {
                crc ^= bytes[i];
                for (int bit = 0; bit < 8; ++bit)
                    crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
            }
            return crc;
        }

        bool texture_dump_output_verified(const std::uint32_t uid, const drivers::texture_pack_options &options,
            const char *source, const int mip_level, const int width, const int height,
            const std::uint8_t *rgba) {
            if (!options.dump || !uid || !rgba || width <= 0 || height <= 0) return false;
            const auto bytes = static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4;
            const auto hash = drivers::texture_pack_hash(source, mip_level, width, height, rgba, bytes);
            const auto filename = drivers::texture_pack_filename(source, mip_level, width, height, hash);
            const host_path root(options.root.empty() ? "textures" : options.root);
            char uid_buffer[9]{};
            std::snprintf(uid_buffer, sizeof(uid_buffer), "%08X", uid);
            const auto path = root / uid_buffer / "dump" / filename;
            if (common::get_file_type(path) != common::FILE_REGULAR) return false;
            const auto signed_size = common::file_size(path);
            if (signed_size < 45 || signed_size > 512ll * 1024 * 1024) return false;
            const auto file_size = static_cast<std::uint64_t>(signed_size);
            common::ro_std_file_stream input(path, true);
            if (!input.valid()) return false;
            const auto read_exact = [&input](void *destination, const std::uint64_t length) {
                return input.read(destination, length) == length;
            };
            std::array<std::uint8_t, 8> signature{};
            if (!read_exact(signature.data(), signature.size())
                || signature != std::array<std::uint8_t, 8>{137, 80, 78, 71, 13, 10, 26, 10}) return false;
            std::uint64_t position = signature.size();
            bool saw_ihdr = false;
            bool saw_idat = false;
            std::size_t chunks = 0;
            std::array<std::uint8_t, 4096> buffer{};
            while (position <= file_size && file_size - position >= 12 && ++chunks <= 100000) {
                std::array<std::uint8_t, 8> chunk_header{};
                if (!read_exact(chunk_header.data(), chunk_header.size())) return false;
                const std::uint32_t chunk_size = png_read_be32(chunk_header.data());
                const auto *type = chunk_header.data() + 4;
                position += chunk_header.size();
                if (chunk_size > file_size - position - 4) return false;
                if (!saw_ihdr) {
                    if (std::memcmp(type, "IHDR", 4) != 0 || chunk_size != 13) return false;
                    std::array<std::uint8_t, 13> ihdr{};
                    if (!read_exact(ihdr.data(), ihdr.size())) return false;
                    position += ihdr.size();
                    if (png_read_be32(ihdr.data()) != static_cast<std::uint32_t>(width)
                        || png_read_be32(ihdr.data() + 4) != static_cast<std::uint32_t>(height)) return false;
                    std::uint32_t crc = png_crc_update(0xFFFFFFFFu, type, 4);
                    crc = png_crc_update(crc, ihdr.data(), ihdr.size()) ^ 0xFFFFFFFFu;
                    std::array<std::uint8_t, 4> stored_crc{};
                    if (!read_exact(stored_crc.data(), stored_crc.size())
                        || png_read_be32(stored_crc.data()) != crc) return false;
                    position += stored_crc.size();
                    saw_ihdr = true;
                    continue;
                }
                std::uint32_t crc = png_crc_update(0xFFFFFFFFu, type, 4);
                std::uint64_t remaining = chunk_size;
                while (remaining) {
                    const auto amount = static_cast<std::size_t>(std::min<std::uint64_t>(remaining, buffer.size()));
                    if (!read_exact(buffer.data(), amount)) return false;
                    crc = png_crc_update(crc, buffer.data(), amount);
                    remaining -= amount;
                }
                position += chunk_size;
                std::array<std::uint8_t, 4> stored_crc{};
                if (!read_exact(stored_crc.data(), stored_crc.size())) return false;
                position += stored_crc.size();
                if (png_read_be32(stored_crc.data()) != (crc ^ 0xFFFFFFFFu)) return false;
                if (std::memcmp(type, "IDAT", 4) == 0) saw_idat = true;
                if (std::memcmp(type, "IEND", 4) == 0)
                    return chunk_size == 0 && position == file_size && saw_ihdr && saw_idat;
            }
            return false;
        }
    }

    texture_resource_scan_result export_texture_resource_table(fbs_server *serv,
        common::ro_stream &resource_stream, const std::uint64_t mbm_base_offset,
        const loader::mbm_file &requested_file, const std::uint32_t uid,
        const drivers::texture_pack_options &options, drivers::texture_pack_manager &packs,
        const texture_resource_scan_limits &limits,
        const epoc::palette_256 *palette_override,
        const std::function<bool()> &cancelled) {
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
                if (texture_scan_cancelled(cancelled)) {
                    result.cancelled = true;
                    break;
                }
                ++result.visited;
                if (!read_resource_header(file, i)) {
                    ++result.skipped;
                    continue;
                }
                file.sbm_headers_loaded[i] = true;
                const auto &header = file.sbm_headers[i];
                // EColor256 requires the actual ROM/FBS palette. A file read
                // may occur before FBS exists; skip instead of guessing colours.
                if (!serv && !palette_override && header.bit_per_pixels == 8 && header.color) {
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
                    if (!epoc::convert_to_rgba8888(serv, file, i, output, false, palette_override)
                        || output.tell() != rgba.size()) {
                        ++result.skipped;
                        continue;
                    }
                    packs.process(uid, dump_options, "fbs", 0, header.size_pixels.x,
                        header.size_pixels.y, rgba.data());
                    ++result.processed;
                    if (texture_dump_output_verified(uid, dump_options, "fbs", 0,
                            header.size_pixels.x, header.size_pixels.y, rgba.data())) {
                        ++result.outputs_verified;
                    } else {
                        ++result.write_errors;
                    }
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

        bool texture_container_signature(const std::uint8_t *bytes, std::size_t left) {
            static constexpr std::uint8_t ktx1[]{0xAB, 'K', 'T', 'X', ' ', '1', '1', 0xBB, 0x0D, 0x0A, 0x1A, 0x0A};
            return (left >= 4 && std::memcmp(bytes, "DDS ", 4) == 0)
                || (left >= 4 && bytes[0] == 'P' && bytes[1] == 'V' && bytes[2] == 'R' && bytes[3] == 3)
                || (left >= 48 && bytes[44] == 'P' && bytes[45] == 'V' && bytes[46] == 'R' && bytes[47] == '!')
                || (left >= sizeof(ktx1) && std::memcmp(bytes, ktx1, sizeof(ktx1)) == 0);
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
                auto *source = data.data() + offset;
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

    texture_resource_offline_scan_plan make_texture_resource_offline_scan_plan(
        const std::uint32_t app_uid, const bool application_resolved, std::vector<guest_path> files,
        const epoc::palette_256 *palette_256, const bool package_resolved,
        const bool registry_path_fallback, const bool directory_fallback) {
        texture_resource_offline_scan_plan plan;
        plan.app_uid = app_uid;
        plan.application_resolved = application_resolved;
        plan.package_resolved = package_resolved;
        plan.registry_path_fallback = registry_path_fallback;
        plan.directory_fallback = directory_fallback;
        plan.files = std::move(files);
        if (palette_256) plan.palette_256 = *palette_256;
        return plan;
    }

    namespace {
        std::uint16_t resource_u16(const std::uint8_t *p) {
            return std::uint16_t(p[0]) | (std::uint16_t(p[1]) << 8);
        }

        std::uint32_t resource_u32(const std::uint8_t *p) {
            return std::uint32_t(p[0]) | (std::uint32_t(p[1]) << 8)
                | (std::uint32_t(p[2]) << 16) | (std::uint32_t(p[3]) << 24);
        }

        bool resource_dimensions(std::uint32_t width, std::uint32_t height) {
            return width && height && width <= 8192 && height <= 8192;
        }

        // A four-byte magic in code/audio is not an image candidate. Validate
        // fixed header structure before spending candidate or decode budgets.
        bool offline_container_header(const std::uint8_t *p, std::size_t size) {
            if (size >= 4 && std::memcmp(p, "DDS ", 4) == 0)
                return size >= 128 && resource_u32(p + 4) == 124 && resource_u32(p + 76) == 32
                    && resource_dimensions(resource_u32(p + 16), resource_u32(p + 12));
            if (size >= 4 && resource_u32(p) == 0x03525650u)
                return size >= 52 && resource_dimensions(resource_u32(p + 28), resource_u32(p + 24))
                    && resource_u32(p + 48) <= size - 52;
            if (size >= 48 && resource_u32(p + 44) == 0x21525650u)
                return size >= 52 && resource_u32(p) >= 52 && resource_u32(p) <= size
                    && resource_dimensions(resource_u32(p + 8), resource_u32(p + 4))
                    && resource_u32(p + 20) <= size - resource_u32(p);
            if (size < 64) return false;
            const auto marker = resource_u32(p + 12);
            if (marker != 0x01020304u && marker != 0x04030201u) return false;
            const auto read = [marker](const std::uint8_t *v) {
                return marker == 0x01020304u ? png_read_be32(v) : resource_u32(v);
            };
            return resource_dimensions(read(p + 36), read(p + 40)) && read(p + 60) <= size - 64;
        }

        std::uint64_t offline_container_rgba(const std::uint8_t *p, std::size_t size,
            std::uint64_t max_mip_bytes, std::size_t &levels) {
            std::uint32_t width = 0, height = 0;
            std::uint64_t mip_count = 0;
            if (std::memcmp(p, "DDS ", 4) == 0) {
                width = resource_u32(p + 16); height = resource_u32(p + 12);
                mip_count = resource_u32(p + 28);
            } else if (resource_u32(p) == 0x03525650u) {
                width = resource_u32(p + 28); height = resource_u32(p + 24);
                mip_count = resource_u32(p + 44);
            } else if (size >= 52 && resource_u32(p + 44) == 0x21525650u) {
                width = resource_u32(p + 8); height = resource_u32(p + 4);
                mip_count = resource_u32(p + 16) & 0x100 ? std::uint64_t(resource_u32(p + 12)) + 1 : 1;
            } else {
                const auto marker = resource_u32(p + 12);
                const auto read = [marker](const std::uint8_t *v) {
                    return marker == 0x01020304u ? png_read_be32(v) : resource_u32(v);
                };
                width = read(p + 36); height = read(p + 40); mip_count = read(p + 56);
            }
            mip_count = std::max<std::uint64_t>(1, mip_count);
            if (mip_count > 16 || !resource_dimensions(width, height)) return 0;
            levels = static_cast<std::size_t>(mip_count);
            std::uint64_t bytes = 0;
            for (std::size_t i = 0; i < levels; ++i) {
                const auto mip_bytes = std::uint64_t(width) * height * 4;
                if (mip_bytes > max_mip_bytes) return 0;
                bytes += mip_bytes;
                width = std::max(1u, width / 2); height = std::max(1u, height / 2);
            }
            return bytes;
        }

        bool offline_mbm_header(const std::uint8_t *p, std::size_t size) {
            if (size < 8) return false;
            const bool rom = resource_u32(p) == 0x10000041;
            if (!rom && size < 24) return false;
            const std::size_t table = rom ? 4 : resource_u32(p + 16);
            if (table > size - 4 || (!rom && table < 20)) return false;
            const auto count = resource_u32(p + table);
            if (!count || count > 65535 || count > (size - table - 4) / 4) return false;
            const auto end = rom ? size : table;
            // Check enough independent headers to reject bogus tables without
            // rejecting a valid MBM just because bitmap zero is corrupt.
            for (std::size_t i = 0; i < std::min<std::size_t>(count, 4096); ++i) {
                const std::size_t start = resource_u32(p + table + 4 + i * 4);
                const std::size_t prefix = rom ? 20 : 0;
                if (start < (rom ? table + 4 + count * 4 : 20) || start > end
                    || prefix > end - start || 40 > end - start - prefix) continue;
                const auto *h = p + start + prefix;
                const auto length = resource_u32(h), header = resource_u32(h + 4);
                const auto bpp = resource_u32(h + 24);
                const auto compression = resource_u32(h + 36);
                if (header >= 40 && length >= header
                    && (rom || (header <= end - start && length <= end - start))
                    && resource_dimensions(resource_u32(h + 8), resource_u32(h + 12))
                    && (bpp == 1 || bpp == 2 || bpp == 4 || bpp == 8 || bpp == 12
                        || bpp == 16 || bpp == 24 || bpp == 32)
                    && (compression <= epoc::bitmap_file_thirty_two_a_bit_rle_compression
                        || (rom && compression >= 50
                            && compression - 50 <= epoc::bitmap_file_thirty_two_a_bit_rle_compression))) return true;
            }
            return false;
        }

        class offline_resource_scanner {
            const texture_resource_offline_scan_plan &plan_;
            const drivers::texture_pack_options &options_;
            const texture_resource_scan_limits &limits_;
            const texture_resource_cancel_check &cancelled_;
            texture_resource_offline_scan_result &result_;
            drivers::texture_pack_manager &packs_;
            std::size_t file_candidates_ = 0, file_entries_ = 0, file_probes_ = 0, file_failed_probes_ = 0;
            std::size_t bitmaps_visited_ = 0, failed_probes_ = 0;
            std::uint64_t file_expanded_ = 0, file_compressed_input_ = 0;
            std::uint64_t directory_work_ = 0, file_directory_work_ = 0;
            std::uint64_t zip_search_work_ = 0, file_zip_search_work_ = 0;
            bool file_limited_ = false, unsupported_ = false, recognized_ = false;
            bool inflate_limited_ = false;

            bool stopped() {
                if (result_.cancelled) return true;
                if (texture_scan_cancelled(cancelled_)) result_.cancelled = true;
                return result_.cancelled;
            }

            void limited() { file_limited_ = true; result_.budget_exhausted = true; }

            bool failed_probe_limit_reached() const {
                return file_failed_probes_ >= limits_.max_failed_compressed_probes_per_file
                    || failed_probes_ >= limits_.max_failed_compressed_probes;
            }

            bool candidate() {
                recognized_ = true;
                if (file_candidates_ >= limits_.max_candidates_per_file) { limited(); return false; }
                ++file_candidates_;
                ++result_.candidates;
                return true;
            }

            void output(const char *source, int level, int width, int height, const std::uint8_t *rgba) {
                ++result_.images_found;
                try {
                    packs_.process(plan_.app_uid, options_, source, level, width, height, rgba);
                    if (texture_dump_output_verified(plan_.app_uid, options_, source, level, width, height, rgba))
                        ++result_.outputs_verified;
                    else ++result_.write_errors;
                } catch (...) { ++result_.write_errors; }
            }

            std::uint64_t remaining_rgba() const {
                return limits_.max_rgba_bytes - std::min(result_.rgba_bytes, limits_.max_rgba_bytes);
            }

            // Skip encoded payloads after recognition. Otherwise PNG's own IDAT
            // zlib stream and incidental magic in pixels become false resources.
            std::size_t encoded_extent(const std::uint8_t *p, std::size_t size) {
                if (p[0] == 137) {
                    std::size_t at = 8;
                    for (std::size_t chunks = 0; chunks < 65536 && size - at >= 12; ++chunks) {
                        if ((chunks % 512) == 0 && stopped()) return 0;
                        const auto bytes = png_read_be32(p + at);
                        if (bytes > size - at - 12) return 0;
                        if (std::memcmp(p + at + 4, "IEND", 4) == 0) return bytes ? 0 : at + 12;
                        at += 12 + bytes;
                    }
                    return 0;
                }
                // JPEG marker lengths keep FFD9 in APP/EXIF data from ending an
                // image. Entropy bytes escape FF and may contain restart markers.
                bool entropy = false;
                std::size_t at = 2, next_poll = offline_cancel_poll_stride;
                while (at < size) {
                    if (at >= next_poll) {
                        if (stopped()) return 0;
                        next_poll = at + offline_cancel_poll_stride;
                    }
                    if (entropy) {
                        while (at < size && p[at] != 255) {
                            if ((at % offline_cancel_poll_stride) == 0 && stopped()) return 0;
                            ++at;
                        }
                    }
                    if (at == size || p[at++] != 255) return 0;
                    while (at < size && p[at] == 255) {
                        if ((at % offline_cancel_poll_stride) == 0 && stopped()) return 0;
                        ++at;
                    }
                    if (at == size) return 0;
                    const auto marker = p[at++];
                    if (marker == 0xD9) return at;
                    if (entropy && (marker == 0 || (marker >= 0xD0 && marker <= 0xD7))) continue;
                    if (marker == 0 || marker == 0xD8 || size - at < 2) return 0;
                    const auto length = (std::size_t(p[at]) << 8) | p[at + 1];
                    if (length < 2 || length > size - at) return 0;
                    entropy = marker == 0xDA;
                    at += length;
                }
                return 0;
            }

            bool crc_matches(const std::uint8_t *p, std::size_t size, std::uint32_t expected) {
                uLong crc = crc32(0, Z_NULL, 0);
                for (std::size_t offset = 0; offset < size;) {
                    if (stopped()) return false;
                    const auto count = std::min(offline_cancel_poll_stride, size - offset);
                    crc = crc32(crc, p + offset, static_cast<uInt>(count));
                    offset += count;
                }
                return crc == expected;
            }

            bool inflate_resource(const std::uint8_t *p, std::size_t size, int window_bits,
                std::vector<std::uint8_t> &out, std::size_t &consumed,
                std::uint64_t expected = std::numeric_limits<std::uint64_t>::max()) {
                inflate_limited_ = false;
                const auto cap = std::min<std::uint64_t>({limits_.max_archive_entry_bytes,
                    limits_.max_file_expanded_bytes - std::min(file_expanded_, limits_.max_file_expanded_bytes),
                    limits_.max_expanded_bytes - std::min(result_.expanded_bytes, limits_.max_expanded_bytes),
                    std::numeric_limits<std::size_t>::max()});
                if (!cap || (expected != std::numeric_limits<std::uint64_t>::max() && expected > cap)) {
                    inflate_limited_ = true;
                    limited();
                    return false;
                }
                z_stream stream{};
                if (inflateInit2(&stream, window_bits) != Z_OK) return false;
                struct end_inflate { z_stream *stream; ~end_inflate() { inflateEnd(stream); } } cleanup{&stream};
                // inflate initializes exactly the produced bytes. Avoid clearing
                // 64 KiB for every incidental compressed-header probe.
                std::array<std::uint8_t, offline_cancel_poll_stride> chunk;
                std::size_t fed = 0;
                while (!stopped()) {
                    if (!stream.avail_in && fed < size) {
                        // Reuse the expansion ceilings for compressed-input work:
                        // repeated/overlapping invalid streams must be bounded too.
                        const auto input_left = std::min(
                            limits_.max_file_expanded_bytes - std::min(file_compressed_input_, limits_.max_file_expanded_bytes),
                            limits_.max_expanded_bytes - std::min(result_.compressed_input_bytes, limits_.max_expanded_bytes));
                        if (!input_left) { inflate_limited_ = true; limited(); return false; }
                        const auto count = std::min<std::uint64_t>({offline_cancel_poll_stride, size - fed, input_left});
                        stream.next_in = const_cast<Bytef *>(p + fed);
                        stream.avail_in = static_cast<uInt>(count);
                        fed += count;
                    }
                    const auto remaining = cap - out.size();
                    if (!remaining) { inflate_limited_ = true; limited(); return false; }
                    stream.next_out = chunk.data();
                    stream.avail_out = static_cast<uInt>(std::min<std::uint64_t>(chunk.size(), remaining));
                    const auto before_in = stream.total_in;
                    const auto available = stream.avail_out;
                    const int status = inflate(&stream, Z_NO_FLUSH);
                    const auto produced = available - stream.avail_out;
                    result_.compressed_input_bytes += stream.total_in - before_in;
                    file_compressed_input_ += stream.total_in - before_in;
                    out.insert(out.end(), chunk.data(), chunk.data() + produced);
                    result_.expanded_bytes += produced;
                    file_expanded_ += produced; // Failed streams also consume work.
                    if (status == Z_STREAM_END) {
                        consumed = static_cast<std::size_t>(stream.total_in);
                        return expected == std::numeric_limits<std::uint64_t>::max() || out.size() == expected;
                    }
                    if (status == Z_NEED_DICT) return false; // Missing dictionary is not encryption.
                    if (status != Z_OK || (!produced && stream.total_in == before_in)) return false;
                }
                return false;
            }

            bool valid_zip_directory(const std::uint8_t *p, std::size_t eocd) {
                const auto count = resource_u16(p + eocd + 10);
                const std::size_t size = resource_u32(p + eocd + 12);
                const std::size_t directory = resource_u32(p + eocd + 16);
                if (resource_u16(p + eocd + 4) || resource_u16(p + eocd + 6)
                    || resource_u16(p + eocd + 8) != count || count == 65535
                    || directory > eocd || size != eocd - directory || count > size / 46) return false;
                // scan_zip starts on a local header or EOCD. A zero-entry ZIP
                // must therefore start with its EOCD, not hide in another ZIP's
                // comment and claim the preceding archive as an empty prefix.
                if (!count) return eocd == 0 && directory == 0;
                std::size_t at = directory;
                for (std::size_t i = 0; i < count; ++i) {
                    if ((i % 1024) == 0 && stopped()) return false;
                    if (at > eocd || eocd - at < 46) return false;
                    // Invalid EOCDs may repeatedly reference overlapping directory
                    // records. Bound validation work independently of expansion,
                    // using the existing file/global input ceilings.
                    if (46 > limits_.max_file_input_bytes - std::min(file_directory_work_, limits_.max_file_input_bytes)
                        || 46 > limits_.max_input_bytes - std::min(directory_work_, limits_.max_input_bytes)) {
                        limited(); return false;
                    }
                    file_directory_work_ += 46;
                    directory_work_ += 46;
                    if (resource_u32(p + at) != 0x02014B50u) return false;
                    const std::size_t record_size = 46u + resource_u16(p + at + 28)
                        + resource_u16(p + at + 30) + resource_u16(p + at + 32);
                    if (record_size > eocd - at) return false;
                    at += record_size;
                }
                return at == eocd;
            }

            // Use the ZIP central directory, not local size fields: data
            // descriptors are common in games. Never create member paths/files.
            std::size_t scan_zip(const std::uint8_t *p, std::size_t size, std::size_t depth) {
                if (size < 22) return 0;
                if (failed_probe_limit_reached()) { limited(); return 0; }
                const auto earliest = size > 65557 ? size - 65557 : 0;
                std::size_t eocd = size - 22;
                bool found = false;
                for (;;) {
                    // False local headers must not turn repeated backward EOCD
                    // searches into unbounded work after separating probe quotas.
                    if (file_zip_search_work_ >= limits_.max_file_input_bytes
                        || zip_search_work_ >= limits_.max_input_bytes) { limited(); return 0; }
                    ++file_zip_search_work_;
                    ++zip_search_work_;
                    if ((file_zip_search_work_ % offline_cancel_poll_stride) == 0 && stopped()) return 0;
                    if (resource_u32(p + eocd) == 0x06054B50u
                        && resource_u16(p + eocd + 20) <= size - eocd - 22
                        && valid_zip_directory(p, eocd)) { found = true; break; }
                    if (result_.cancelled || eocd == earliest) break;
                    --eocd;
                }
                if (!found) {
                    if (!result_.cancelled) { ++file_failed_probes_; ++failed_probes_; ++result_.rejected_signatures; }
                    return 0;
                }
                const auto archive_end = eocd + 22 + resource_u16(p + eocd + 20);
                recognized_ = true;
                if (file_probes_ >= limits_.max_compressed_probes_per_file) { limited(); return archive_end; }
                ++file_probes_;
                const auto count = resource_u16(p + eocd + 10);
                const std::size_t directory = resource_u32(p + eocd + 16);
                ++result_.archives_opened;
                if (depth >= limits_.max_archive_depth) { limited(); return archive_end; }
                std::size_t at = directory;
                for (std::size_t i = 0; i < count && !stopped(); ++i) {
                    if (file_entries_ >= limits_.max_archive_entries_per_file) { limited(); break; }
                    if (at > eocd || eocd - at < 46 || resource_u32(p + at) != 0x02014B50u) {
                        ++result_.archive_errors; unsupported_ = true; break;
                    }
                    ++file_entries_;
                    ++result_.archive_entries;
                    const auto flags = resource_u16(p + at + 8), method = resource_u16(p + at + 10);
                    const auto crc = resource_u32(p + at + 16);
                    const std::size_t compressed = resource_u32(p + at + 20), expanded = resource_u32(p + at + 24);
                    const std::size_t name = resource_u16(p + at + 28), extra = resource_u16(p + at + 30);
                    const std::size_t comment = resource_u16(p + at + 32), local = resource_u32(p + at + 42);
                    const auto disk = resource_u16(p + at + 34);
                    if (name + extra + comment > eocd - at - 46) {
                        ++result_.archive_errors; unsupported_ = true; break;
                    }
                    at += 46 + name + extra + comment;
                    if (flags & (1u | 64u)) { ++result_.encrypted_entries; unsupported_ = true; continue; }
                    if ((method != 0 && method != Z_DEFLATED) || disk || compressed == 0xFFFFFFFFu
                        || expanded == 0xFFFFFFFFu || local == 0xFFFFFFFFu) {
                        ++result_.archive_errors; unsupported_ = true; continue;
                    }
                    if (local > directory || directory - local < 30 || resource_u32(p + local) != 0x04034B50u
                        || resource_u16(p + local + 8) != method
                        || resource_u16(p + local + 6) != flags) {
                        ++result_.archive_errors; unsupported_ = true; continue;
                    }
                    const auto local_name = resource_u16(p + local + 26), local_extra = resource_u16(p + local + 28);
                    const std::size_t payload = local + 30 + local_name + local_extra;
                    if (payload > directory || compressed > directory - payload) {
                        ++result_.archive_errors; unsupported_ = true; continue;
                    }
                    if (!expanded) continue; // Directory or empty member.
                    if (expanded > limits_.max_archive_entry_bytes) { limited(); continue; }
                    if (method == 0) {
                        if (expanded > limits_.max_file_expanded_bytes - std::min(file_expanded_, limits_.max_file_expanded_bytes)
                            || expanded > limits_.max_expanded_bytes - std::min(result_.expanded_bytes, limits_.max_expanded_bytes)) {
                            limited(); continue;
                        }
                        // Stored members need no allocation, but repeated aliases
                        // still consume CRC/scanning work and must share the cap.
                        file_expanded_ += expanded;
                        result_.expanded_bytes += expanded;
                        if (compressed != expanded || !crc_matches(p + payload, expanded, crc)) {
                            if (!result_.cancelled) { ++result_.archive_errors; unsupported_ = true; }
                            continue;
                        }
                        scan(p + payload, expanded, depth + 1);
                    } else {
                        std::vector<std::uint8_t> bytes;
                        std::size_t consumed = 0;
                        if (!inflate_resource(p + payload, compressed, -MAX_WBITS, bytes, consumed, expanded)
                            || consumed != compressed || !crc_matches(bytes.data(), bytes.size(), crc)) {
                            if (!result_.cancelled && !inflate_limited_) { ++result_.archive_errors; unsupported_ = true; }
                            continue;
                        }
                        ++result_.compressed_streams;
                        scan(bytes.data(), bytes.size(), depth + 1);
                    }
                }
                return archive_end;
            }

        public:
            offline_resource_scanner(const texture_resource_offline_scan_plan &plan,
                const drivers::texture_pack_options &options, const texture_resource_scan_limits &limits,
                const texture_resource_cancel_check &cancelled, texture_resource_offline_scan_result &result,
                drivers::texture_pack_manager &packs)
                : plan_(plan), options_(options), limits_(limits), cancelled_(cancelled), result_(result), packs_(packs) {}

            void scan_file(const std::vector<std::uint8_t> &data) {
                file_candidates_ = file_entries_ = file_probes_ = file_failed_probes_ = 0;
                file_expanded_ = file_compressed_input_ = file_directory_work_ = file_zip_search_work_ = 0;
                file_limited_ = unsupported_ = recognized_ = false;
                try { scan(data.data(), data.size(), 0); }
                catch (...) { ++result_.archive_errors; unsupported_ = true; }
                if (file_limited_) ++result_.files_limited;
                if (unsupported_) ++result_.unsupported_files;
                if (!recognized_) ++result_.unrecognized_files;
            }

            void scan(const std::uint8_t *data, std::size_t size, std::size_t depth) {
                for (std::size_t offset = 0; offset < size; ++offset) {
                    if ((offset % offline_cancel_poll_stride) == 0 && stopped()) break;
                    if (result_.cancelled) break;
                    const auto *source = data + offset;
                    const auto left = size - offset;
                    if (left >= 4 && (resource_u32(source) == 0x04034B50u || resource_u32(source) == 0x06054B50u)) {
                        const auto archive_size = scan_zip(source, left, depth);
                        if (archive_size) { offset += archive_size - 1; continue; }
                    }
                    if (image_resource_signature(source, left)) {
                        int width = 0, height = 0, components = 0;
                        if (left > std::numeric_limits<int>::max()
                            || !stbi_info_from_memory(source, static_cast<int>(left), &width, &height, &components)
                            || !resource_dimensions(width, height)) { ++result_.rejected_signatures; continue; }
                        if (!candidate()) break;
                        const auto extent = encoded_extent(source, left);
                        if (result_.cancelled) break;
                        if (extent) offset += extent - 1;
                        const auto encoded_bytes = extent ? extent : left;
                        const auto rgba = static_cast<std::uint64_t>(width) * height * 4;
                        if (rgba > limits_.max_bitmap_rgba_bytes || rgba > remaining_rgba()) {
                            ++result_.images_skipped;
                            if (rgba > remaining_rgba()) limited();
                            continue;
                        }
                        if (bitmaps_visited_ >= limits_.max_bitmaps) { limited(); continue; }
                        if (stopped()) break;
                        ++bitmaps_visited_;
                        result_.rgba_bytes += rgba; // Charge failed decode attempts too.
                        std::unique_ptr<stbi_uc, decltype(&stbi_image_free)> pixels(
                            stbi_load_from_memory(source, static_cast<int>(encoded_bytes), &width, &height, &components, 4),
                            stbi_image_free);
                        if (!pixels) { ++result_.images_skipped; continue; }
                        output("file", 0, width, height, pixels.get());
                    } else if (mbm_resource_signature(source, left)) {
                        if (!offline_mbm_header(source, left)) { ++result_.rejected_signatures; continue; }
                        if (!candidate()) break;
                        common::ro_buf_stream view(const_cast<std::uint8_t *>(source), left);
                        loader::mbm_file file(&view);
                        file.index_to_loads.push_back(std::numeric_limits<std::size_t>::max());
                        if (!file.do_read_headers()) { ++result_.images_skipped; unsupported_ = true; continue; }
                        if (bitmaps_visited_ >= limits_.max_bitmaps) { limited(); continue; }
                        auto table_limits = limits_;
                        table_limits.max_bitmaps = limits_.max_bitmaps - bitmaps_visited_;
                        table_limits.max_rgba_bytes = remaining_rgba();
                        const auto table = export_texture_resource_table(nullptr, view, 0, file,
                            plan_.app_uid, options_, packs_, table_limits,
                            plan_.palette_256 ? &*plan_.palette_256 : nullptr, cancelled_);
                        bitmaps_visited_ += table.visited;
                        result_.images_found += table.processed;
                        result_.images_skipped += table.skipped;
                        result_.outputs_verified += table.outputs_verified;
                        result_.write_errors += table.write_errors;
                        result_.rgba_bytes += table.rgba_bytes;
                        if (table.budget_exhausted) limited();
                        result_.cancelled |= table.cancelled;
                    } else if (texture_container_signature(source, left)) {
                        if (!offline_container_header(source, left)) { ++result_.rejected_signatures; continue; }
                        if (!candidate()) break;
                        std::size_t levels = 0;
                        const auto rgba = offline_container_rgba(source, left, limits_.max_bitmap_rgba_bytes, levels);
                        if (!rgba || rgba > remaining_rgba()
                            || levels > limits_.max_bitmaps - std::min(bitmaps_visited_, limits_.max_bitmaps)) {
                            ++result_.images_skipped;
                            if (rgba > remaining_rgba() || (levels && levels > limits_.max_bitmaps
                                    - std::min(bitmaps_visited_, limits_.max_bitmaps))) limited();
                            continue;
                        }
                        // Reserve the declared mip work before decode, including
                        // failures after an allocation or partial conversion.
                        result_.rgba_bytes += rgba;
                        bitmaps_visited_ += levels;
                        drivers::texture_container_image decoded;
                        drivers::texture_container_decode_limits decode_limits;
                        decode_limits.max_input_bytes = left;
                        decode_limits.max_output_bytes = static_cast<std::size_t>(rgba);
                        decode_limits.max_mip_output_bytes = static_cast<std::size_t>(std::min<std::uint64_t>(
                            {limits_.max_bitmap_rgba_bytes, rgba, std::numeric_limits<std::size_t>::max()}));
                        decode_limits.max_dimension = 8192;
                        decode_limits.max_mip_levels = 16;
                        if (!drivers::decode_texture_container(source, left, decoded, decode_limits)) {
                            unsupported_ = true;
                            ++result_.images_skipped;
                            continue;
                        }
                        for (std::size_t mip_index = 0; mip_index < decoded.mips.size() && !stopped(); ++mip_index) {
                            const auto &mip = decoded.mips[mip_index];
                            const auto expected = static_cast<std::uint64_t>(mip.width) * mip.height * 4;
                            if (!resource_dimensions(mip.width, mip.height) || mip.rgba.size() != expected
                                || expected > limits_.max_bitmap_rgba_bytes || expected > rgba) {
                                ++result_.images_skipped;
                                continue;
                            }
                            output("gles", static_cast<int>(mip_index), mip.width, mip.height, mip.rgba.data());
                        }
                    } else {
                        const bool gzip = left >= 10 && source[0] == 0x1F && source[1] == 0x8B
                            && source[2] == Z_DEFLATED && !(source[3] & 0xE0);
                        const bool zlib = left >= 6 && (source[0] & 15) == Z_DEFLATED && (source[0] >> 4) <= 7
                            && ((unsigned(source[0]) << 8) | source[1]) % 31 == 0;
                        if (!gzip && !zlib) continue;
                        if (depth >= limits_.max_archive_depth) { limited(); continue; }
                        if (failed_probe_limit_reached()) { limited(); continue; }
                        std::vector<std::uint8_t> bytes;
                        std::size_t consumed = 0;
                        if (!inflate_resource(source, left, MAX_WBITS + 32, bytes, consumed)) {
                            if (result_.cancelled) break;
                            ++file_failed_probes_;
                            ++failed_probes_;
                            if (inflate_limited_) { recognized_ = true; continue; }
                            ++result_.rejected_signatures;
                            // Only a whole-file wrapper is confidently a broken
                            // archive; incidental zlib header bytes are not images.
                            if (offset == 0) { unsupported_ = true; ++result_.archive_errors; }
                            continue;
                        }
                        recognized_ = true;
                        if (consumed) offset += consumed - 1;
                        // Incidental headers are common in executables and SIS
                        // game data. Only verified complete streams consume the
                        // archive/stream quota, so noise cannot hide later data.
                        if (file_probes_ >= limits_.max_compressed_probes_per_file) { limited(); continue; }
                        ++file_probes_;
                        ++result_.compressed_streams;
                        scan(bytes.data(), bytes.size(), depth + 1);
                    }
                }
            }
        };
    }

    texture_resource_offline_scan_result scan_offline_texture_resource_files(
        const texture_resource_offline_scan_plan &plan,
        const texture_resource_offline_read_file &read_file,
        const drivers::texture_pack_options &options,
        const texture_resource_scan_limits &limits,
        const texture_resource_cancel_check &cancelled) {
        texture_resource_offline_scan_result result;
        result.application_resolved = plan.application_resolved;
        result.package_resolved = plan.package_resolved;
        result.registry_path_fallback = plan.registry_path_fallback;
        result.directory_fallback = plan.directory_fallback;
        result.files_planned = plan.files.size();
        // The default path is deliberately inert: no callback, filesystem, or
        // texture-pack work is allowed unless dumping was explicitly requested.
        if (!options.dump || !plan.app_uid || !plan.application_resolved || !read_file) return result;

        drivers::texture_pack_options dump_options = options;
        dump_options.replace = false;
        drivers::texture_pack_manager packs;
        std::unordered_set<std::u16string> seen_files;
        offline_resource_scanner scanner(plan, dump_options, limits, cancelled, result, packs);
        const auto file_limit = std::min(plan.files.size(), limits.max_files);
        if (plan.files.size() > file_limit) result.budget_exhausted = true;

        for (std::size_t file_index = 0; file_index < file_limit; ++file_index) {
            if (texture_scan_cancelled(cancelled)) {
                result.cancelled = true;
                break;
            }
            const auto &path = plan.files[file_index];
            const auto path_text = path.utf16();
            const auto normalized_path = normalized_resource_path(path_text);
            if (normalized_path.empty() || is_shared_texture_resource_path(path_text)
                || !seen_files.insert(normalized_path).second) continue;
            ++result.files_considered;

            const auto remaining_input = limits.max_input_bytes
                - std::min<std::uint64_t>(result.input_bytes, limits.max_input_bytes);
            const auto read_cap_u64 = std::min(limits.max_file_input_bytes, remaining_input);
            if (!read_cap_u64 || read_cap_u64 > std::numeric_limits<std::size_t>::max()) {
                result.budget_exhausted = true;
                break;
            }
            std::vector<std::uint8_t> data;
            bool read_ok = false;
            try {
                // The callback contract requires size inspection before allocation,
                // and it must copy bytes only; no stream or guest pointer escapes.
                read_ok = read_file(path, static_cast<std::size_t>(read_cap_u64), data);
            } catch (...) {
                read_ok = false;
            }
            if (!read_ok) {
                ++result.read_errors;
                continue;
            }
            if (data.size() > read_cap_u64) {
                ++result.read_errors;
                ++result.files_limited;
                result.budget_exhausted = true;
                continue;
            }
            ++result.files_read;
            result.input_bytes += data.size();
            if (data.empty()) {
                ++result.unrecognized_files;
                continue;
            }

            scanner.scan_file(data);
            if (result.cancelled) break;
        }
        return result;
    }

}
