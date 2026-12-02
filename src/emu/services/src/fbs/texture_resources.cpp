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
        std::size_t bitmaps_visited = 0;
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
                result.budget_exhausted = true;
                break;
            }
            ++result.files_read;
            result.input_bytes += data.size();
            if (data.empty()) {
                ++result.unrecognized_files;
                continue;
            }

            std::size_t file_candidates = 0;
            bool had_unsupported_candidate = false;
            for (std::size_t offset = 0; offset < data.size(); ++offset) {
                if ((offset % offline_cancel_poll_stride) == 0 && texture_scan_cancelled(cancelled)) {
                    result.cancelled = true;
                    break;
                }
                auto *source = data.data() + offset;
                const auto left = data.size() - offset;
                if (image_resource_signature(source, left)) {
                    if (file_candidates >= limits.max_candidates_per_file) {
                        result.budget_exhausted = true;
                        break;
                    }
                    ++file_candidates;
                    ++result.candidates;
                    int width = 0, height = 0, components = 0;
                    if (!stbi_info_from_memory(source, static_cast<int>(left), &width, &height, &components)
                        || width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                        ++result.images_skipped;
                        continue;
                    }
                    const auto rgba_bytes = static_cast<std::uint64_t>(width) * height * 4;
                    const auto remaining_rgba = limits.max_rgba_bytes
                        - std::min(result.rgba_bytes, limits.max_rgba_bytes);
                    if (rgba_bytes > limits.max_bitmap_rgba_bytes || rgba_bytes > remaining_rgba) {
                        ++result.images_skipped;
                        result.budget_exhausted |= rgba_bytes > remaining_rgba;
                        continue;
                    }
                    if (texture_scan_cancelled(cancelled)) {
                        result.cancelled = true;
                        break;
                    }
                    std::unique_ptr<stbi_uc, decltype(&stbi_image_free)> pixels(
                        stbi_load_from_memory(source, static_cast<int>(left), &width, &height, &components, 4),
                        stbi_image_free);
                    if (!pixels) {
                        ++result.images_skipped;
                        continue;
                    }
                    result.rgba_bytes += rgba_bytes;
                    ++result.images_found;
                    try {
                        packs.process(plan.app_uid, dump_options, "file", 0, width, height, pixels.get());
                        if (texture_dump_output_verified(plan.app_uid, dump_options, "file", 0,
                                width, height, pixels.get())) ++result.outputs_verified;
                        else ++result.write_errors;
                    } catch (...) {
                        ++result.write_errors;
                    }
                } else if (mbm_resource_signature(source, left)) {
                    if (file_candidates >= limits.max_candidates_per_file) {
                        result.budget_exhausted = true;
                        break;
                    }
                    ++file_candidates;
                    ++result.candidates;
                    try {
                        common::ro_buf_stream view(source, left);
                        loader::mbm_file file(&view);
                        file.index_to_loads.push_back(std::numeric_limits<std::size_t>::max());
                        if (!file.do_read_headers()) {
                            had_unsupported_candidate = true;
                            ++result.images_skipped;
                            continue;
                        }
                        if (bitmaps_visited >= limits.max_bitmaps) {
                            result.budget_exhausted = true;
                            break;
                        }
                        texture_resource_scan_limits table_limits = limits;
                        table_limits.max_bitmaps = limits.max_bitmaps - bitmaps_visited;
                        table_limits.max_files = 1;
                        table_limits.max_file_input_bytes = std::min<std::uint64_t>(
                            limits.max_file_input_bytes, left);
                        table_limits.max_rgba_bytes = limits.max_rgba_bytes
                            - std::min(result.rgba_bytes, limits.max_rgba_bytes);
                        const auto table_result = export_texture_resource_table(nullptr, view, 0, file,
                            plan.app_uid, dump_options, packs, table_limits,
                            plan.palette_256 ? &*plan.palette_256 : nullptr, cancelled);
                        bitmaps_visited += table_result.visited;
                        result.images_found += table_result.processed;
                        result.images_skipped += table_result.skipped;
                        result.outputs_verified += table_result.outputs_verified;
                        result.write_errors += table_result.write_errors;
                        result.rgba_bytes += table_result.rgba_bytes;
                        result.budget_exhausted |= table_result.budget_exhausted;
                        if (table_result.cancelled) {
                            result.cancelled = true;
                            break;
                        }
                    } catch (...) {
                        had_unsupported_candidate = true;
                        ++result.images_skipped;
                    }
                } else if (texture_container_signature(source, left)) {
                    if (file_candidates >= limits.max_candidates_per_file) {
                        result.budget_exhausted = true;
                        break;
                    }
                    ++file_candidates;
                    ++result.candidates;
                    drivers::texture_container_image decoded;
                    drivers::texture_container_decode_limits decode_limits;
                    decode_limits.max_input_bytes = std::min<std::size_t>(
                        limits.max_file_input_bytes, left);
                    const auto remaining_rgba = limits.max_rgba_bytes
                        - std::min(result.rgba_bytes, limits.max_rgba_bytes);
                    decode_limits.max_output_bytes = static_cast<std::size_t>(std::min<std::uint64_t>(
                        remaining_rgba, std::numeric_limits<std::size_t>::max()));
                    decode_limits.max_mip_output_bytes = static_cast<std::size_t>(std::min<std::uint64_t>(
                        {limits.max_bitmap_rgba_bytes, remaining_rgba,
                         std::numeric_limits<std::size_t>::max()}));
                    decode_limits.max_dimension = 8192;
                    decode_limits.max_mip_levels = 16;
                    if (!drivers::decode_texture_container(source, left, decoded, decode_limits)) {
                        had_unsupported_candidate = true;
                        ++result.images_skipped;
                        continue;
                    }
                    for (std::size_t mip_index = 0; mip_index < decoded.mips.size(); ++mip_index) {
                        if (texture_scan_cancelled(cancelled)) {
                            result.cancelled = true;
                            break;
                        }
                        const auto &mip = decoded.mips[mip_index];
                        if (mip.width <= 0 || mip.height <= 0 || mip.width > 8192 || mip.height > 8192) {
                            ++result.images_skipped;
                            continue;
                        }
                        const auto expected_bytes = static_cast<std::uint64_t>(mip.width)
                            * mip.height * 4;
                        const auto remaining_rgba = limits.max_rgba_bytes
                            - std::min(result.rgba_bytes, limits.max_rgba_bytes);
                        if (mip.rgba.size() != expected_bytes
                            || expected_bytes > limits.max_bitmap_rgba_bytes
                            || expected_bytes > remaining_rgba) {
                            ++result.images_skipped;
                            result.budget_exhausted |= expected_bytes > remaining_rgba;
                            continue;
                        }
                        result.rgba_bytes += expected_bytes;
                        ++result.images_found;
                        try {
                            const int mip_level = static_cast<int>(mip_index);
                            packs.process(plan.app_uid, dump_options, "gles", mip_level,
                                mip.width, mip.height, mip.rgba.data());
                            if (texture_dump_output_verified(plan.app_uid, dump_options, "gles", mip_level,
                                    mip.width, mip.height, mip.rgba.data())) ++result.outputs_verified;
                            else ++result.write_errors;
                        } catch (...) {
                            ++result.write_errors;
                        }
                    }
                    if (result.cancelled) break;
                }
            }
            if (had_unsupported_candidate) ++result.unsupported_files;
            if (!file_candidates) ++result.unrecognized_files;
            if (result.cancelled || result.budget_exhausted) break;
        }
        return result;
    }

}
