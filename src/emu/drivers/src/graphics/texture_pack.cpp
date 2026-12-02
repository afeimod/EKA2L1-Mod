/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

#include <drivers/graphics/texture_pack.h>

#include <common/fileutils.h>
#include <common/path_types.h>

// Keep stb private to this translation unit. In particular, do not call its
// process-global vertical-flip setting: texture coordinates are owned by the
// graphics caller and dump/replacement must preserve the supplied row order.
#define STBI_ONLY_PNG
#define STB_IMAGE_STATIC
#define STB_IMAGE_IMPLEMENTATION
#include <stb_image.h>
#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include <stb_image_write.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <deque>
#include <limits>
#include <mutex>
#include <unordered_map>
#include <utility>

namespace eka2l1::drivers {
    namespace {
        constexpr std::uint64_t kFnvOffset = 14695981039346656037ull;
        constexpr std::uint64_t kFnvPrime = 1099511628211ull;
        constexpr std::size_t kMaxImageBytes = 256ull * 1024ull * 1024ull;
        constexpr std::size_t kMaxPngBytes = 64ull * 1024ull * 1024ull;
        constexpr std::size_t kMaxCacheEntries = 128;

        void fnv_bytes(std::uint64_t &hash, const void *data, std::size_t size) {
            const auto *bytes = static_cast<const std::uint8_t *>(data);
            for (std::size_t i = 0; i < size; ++i) {
                hash ^= bytes[i];
                hash *= kFnvPrime;
            }
        }

        void fnv_u32(std::uint64_t &hash, std::uint32_t value) {
            // Explicit little-endian byte order makes the name independent of
            // host endianness and object padding.
            const std::uint8_t bytes[4] = {
                static_cast<std::uint8_t>(value),
                static_cast<std::uint8_t>(value >> 8),
                static_cast<std::uint8_t>(value >> 16),
                static_cast<std::uint8_t>(value >> 24)
            };
            fnv_bytes(hash, bytes, sizeof(bytes));
        }

        std::uint64_t stable_hash(std::string_view source, int mip_level, int width,
            int height, const std::uint8_t *rgba, std::size_t byte_count) {
            std::uint64_t hash = kFnvOffset;
            fnv_u32(hash, static_cast<std::uint32_t>(mip_level));
            fnv_u32(hash, static_cast<std::uint32_t>(width));
            fnv_u32(hash, static_cast<std::uint32_t>(height));
            fnv_u32(hash, static_cast<std::uint32_t>(source.size()));
            fnv_bytes(hash, source.data(), source.size());
            fnv_bytes(hash, rgba, byte_count);
            return hash;
        }

        std::string safe_source(std::string_view source) {
            std::string result;
            result.reserve(source.size());
            for (const unsigned char c : source) {
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                    result.push_back(static_cast<char>(c));
                } else {
                    result.push_back('_');
                }
            }
            if (result.empty()) {
                result = "texture";
            }
            return result;
        }

        std::string uid_name(std::uint32_t uid) {
            char buffer[9]{};
            std::snprintf(buffer, sizeof(buffer), "%08X", uid);
            return buffer;
        }

        eka2l1::host_path pack_root(const texture_pack_options &options, std::uint32_t uid) {
            const eka2l1::host_path root(options.root.empty() ? "textures" : options.root);
            return root / uid_name(uid);
        }

        eka2l1::host_path pack_file(const texture_pack_options &options, std::uint32_t uid,
            std::string_view folder, const std::string &filename) {
            return pack_root(options, uid) / folder / filename;
        }

        struct png_write_context {
            FILE *file = nullptr;
            bool failed = false;
        };

        void png_write_callback(void *opaque, void *data, int size) {
            auto *context = static_cast<png_write_context *>(opaque);
            if (!context || !context->file || size < 0
                || std::fwrite(data, 1, static_cast<std::size_t>(size), context->file)
                    != static_cast<std::size_t>(size)) {
                if (context) {
                    context->failed = true;
                }
            }
        }

        bool dump_png(const eka2l1::host_path &path, int width, int height,
            const std::uint8_t *rgba) {
            static std::mutex export_mutex;
            const std::lock_guard<std::mutex> export_guard(export_mutex);
            try {
                const eka2l1::host_path parent = path.parent();
                eka2l1::common::create_directories(parent);
                // The shared export mutex makes the no-overwrite check/write
                // pair atomic across managers. Existing user files are never replaced.
                if (eka2l1::common::exists(path)) {
                    return true;
                }

                static std::atomic<std::uint64_t> temporary_id{ 0 };
                const bool is_content_uri = path.is_content_uri();
                const eka2l1::host_path temporary = is_content_uri
                    ? path
                    : parent / (path.filename().utf8() + ".tmp."
                        + std::to_string(temporary_id.fetch_add(1, std::memory_order_relaxed)));
                FILE *file = eka2l1::common::open_c_file(temporary, "wb");
                if (!file) {
                    return false;
                }

                png_write_context context{file, false};
                const int stride = width * 4;
                const int written = stbi_write_png_to_func(&png_write_callback, &context,
                    width, height, 4, rgba, stride);
                const bool write_okay = written != 0 && !context.failed && std::fflush(file) == 0
                    && std::ferror(file) == 0;
                const bool close_okay = std::fclose(file) == 0;
                if (!(write_okay && close_okay)) {
                    (void)eka2l1::common::remove(temporary);
                    return false;
                }
                if (is_content_uri) {
                    return true;
                }

                // Another manager cannot race due to export_mutex. Recheck for
                // user-created files before publishing; never replace one.
                if (eka2l1::common::exists(path)) {
                    (void)eka2l1::common::remove(temporary);
                    return true;
                }
                if (!eka2l1::common::move_file(temporary, path)) {
                    (void)eka2l1::common::remove(temporary);
                    return eka2l1::common::exists(path);
                }
                return true;
            } catch (...) {
                return false;
            }
        }

        std::shared_ptr<const texture_pack_image> load_png(const eka2l1::host_path &path,
            int source_width, int source_height) {
            if (!eka2l1::common::exists(path)) {
                return nullptr;
            }

            const std::int64_t file_size = eka2l1::common::file_size(path);
            if (file_size < 1 || static_cast<std::uint64_t>(file_size) > kMaxPngBytes) {
                return nullptr;
            }

            FILE *file = eka2l1::common::open_c_file(path, "rb");
            if (!file) {
                return nullptr;
            }

            int width = 0;
            int height = 0;
            int components = 0;
            bool okay = stbi_info_from_file(file, &width, &height, &components) != 0;
            if (okay) {
                okay = width > 0 && height > 0 && width <= 8192 && height <= 8192
                    && source_width > 0 && source_height > 0
                    && width % source_width == 0 && height % source_height == 0
                    && width / source_width == height / source_height
                    && width / source_width >= 1;
            }

            const std::uint64_t byte_count = okay
                ? static_cast<std::uint64_t>(width) * static_cast<std::uint64_t>(height) * 4ull : 0;
            okay = okay && byte_count <= kMaxImageBytes
                && std::fseek(file, 0, SEEK_SET) == 0;
            if (!okay) {
                std::fclose(file);
                return nullptr;
            }

            int decoded_width = 0;
            int decoded_height = 0;
            int decoded_components = 0;
            stbi_uc *pixels = stbi_load_from_file(file, &decoded_width, &decoded_height,
                &decoded_components, 4);
            if (!pixels || decoded_width != width || decoded_height != height) {
                if (pixels) {
                    stbi_image_free(pixels);
                }
                std::fclose(file);
                return nullptr;
            }
            std::fclose(file);

            try {
                auto result = std::make_shared<texture_pack_image>();
                result->width = width;
                result->height = height;
                result->rgba.assign(pixels, pixels + static_cast<std::size_t>(byte_count));
                stbi_image_free(pixels);
                return result;
            } catch (...) {
                stbi_image_free(pixels);
                return nullptr;
            }
        }
    }

    std::uint64_t texture_pack_hash(std::string_view source, int mip_level, int width,
        int height, const std::uint8_t *rgba, std::size_t byte_count) {
        if (mip_level < 0 || width <= 0 || height <= 0 || !rgba
            || width > std::numeric_limits<int>::max() / 4
            || byte_count != static_cast<std::uint64_t>(width) * height * 4ull) {
            return 0;
        }
        return stable_hash(source, mip_level, width, height, rgba, byte_count);
    }

    std::string texture_pack_filename(std::string_view source, int mip_level, int width,
        int height, std::uint64_t stable_hash_value) {
        char hash_buffer[17]{};
        std::snprintf(hash_buffer, sizeof(hash_buffer), "%016llX",
            static_cast<unsigned long long>(stable_hash_value));
        return safe_source(source) + "_" + std::to_string(width) + "x"
            + std::to_string(height) + "_m" + std::to_string(mip_level)
            + "_" + hash_buffer + ".png";
    }

    struct texture_pack_manager::state {
        std::mutex mutex;
        std::unordered_map<std::string, std::shared_ptr<const texture_pack_image>> cache;
        std::deque<std::string> cache_order;
        std::size_t cached_bytes = 0;
        std::string settings_key;
        bool have_settings = false;

        void clear_cache() {
            cache.clear();
            cache_order.clear();
            cached_bytes = 0;
        }

        bool lookup(const std::string &key, std::shared_ptr<const texture_pack_image> &result) {
            const auto found = cache.find(key);
            if (found == cache.end()) {
                return false;
            }
            result = found->second;
            return true;
        }

        void insert(std::string key, std::shared_ptr<const texture_pack_image> result) {
            const auto existing = cache.find(key);
            if (existing != cache.end()) {
                if (existing->second) {
                    cached_bytes -= existing->second->rgba.size();
                }
                existing->second = std::move(result);
                if (existing->second) {
                    cached_bytes += existing->second->rgba.size();
                }
                return;
            }

            const std::size_t result_bytes = result ? result->rgba.size() : 0;
            while (!cache_order.empty() && (cache.size() >= kMaxCacheEntries
                || (result_bytes > kMaxImageBytes - std::min(kMaxImageBytes, cached_bytes)))) {
                const std::string oldest = std::move(cache_order.front());
                cache_order.pop_front();
                const auto old = cache.find(oldest);
                if (old != cache.end()) {
                    if (old->second) {
                        cached_bytes -= old->second->rgba.size();
                    }
                    cache.erase(old);
                }
            }
            // A single image can consume the complete budget; it remains
            // cacheable after evicting all older entries.
            if (result_bytes <= kMaxImageBytes) {
                cache_order.push_back(key);
                cache.emplace(std::move(key), std::move(result));
                cached_bytes += result_bytes;
            }
        }
    };

    texture_pack_manager::texture_pack_manager()
        : state_(std::make_unique<state>()) {
    }

    texture_pack_manager::~texture_pack_manager() = default;

    std::shared_ptr<const texture_pack_image> texture_pack_manager::process(
        std::uint32_t game_uid, const texture_pack_options &options, const char *source,
        int mip_level, int width, int height, const std::uint8_t *rgba) {
        if (game_uid == 0 || !source || source[0] == '\0' || mip_level < 0
            || width <= 0 || height <= 0 || !rgba
            || width > std::numeric_limits<int>::max() / 4) {
            return nullptr;
        }
        const std::uint64_t byte_count_64 = static_cast<std::uint64_t>(width)
            * static_cast<std::uint64_t>(height) * 4ull;
        if (byte_count_64 == 0 || byte_count_64 > kMaxImageBytes) {
            return nullptr;
        }

        try {
            auto &state = *state_;
            const std::lock_guard<std::mutex> guard(state.mutex);
            const std::string settings_key = options.root + '\0'
                + (options.dump ? '1' : '0') + (options.replace ? '1' : '0');
            if (!state.have_settings || state.settings_key != settings_key) {
                state.clear_cache();
                state.settings_key = settings_key;
                state.have_settings = true;
            }
            if (!options.dump && !options.replace) {
                return nullptr;
            }

            const std::size_t byte_count = static_cast<std::size_t>(byte_count_64);
            const std::string_view source_view(source);
            const std::uint64_t hash = stable_hash(source_view, mip_level, width, height,
                rgba, byte_count);
            const std::string filename = texture_pack_filename(source_view, mip_level, width,
                height, hash);
            const eka2l1::host_path dump_path = pack_file(options, game_uid, "dump", filename);
            const eka2l1::host_path replacement_path = pack_file(options, game_uid,
                "replacements", filename);
            const std::string cache_key = replacement_path.utf8() + "|" + dump_path.utf8();

            std::shared_ptr<const texture_pack_image> cached;
            if (state.lookup(cache_key, cached)) {
                return cached;
            }

            if (options.dump) {
                // A failed write is cached just like a missing replacement, so a
                // render loop cannot repeatedly hit a broken storage provider.
                (void)dump_png(dump_path, width, height, rgba);
            }

            std::shared_ptr<const texture_pack_image> result;
            if (options.replace) {
                result = load_png(replacement_path, width, height);
            }
            state.insert(cache_key, result);
            return result;
        } catch (...) {
            // Rendering must not be affected by filesystem, decoder, or allocation
            // failures. A failed call is deliberately not allowed to escape.
            return nullptr;
        }
    }

    void texture_pack_manager::clear() {
        if (!state_) {
            return;
        }
        const std::lock_guard<std::mutex> guard(state_->mutex);
        state_->clear_cache();
        state_->settings_key.clear();
        state_->have_settings = false;
    }
}
