/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

namespace eka2l1::drivers {
    /** Options controlling texture-pack disk I/O for one process call. */
    struct texture_pack_options {
        bool dump = false;      ///< Write a missing source image to dump/.
        bool replace = false;   ///< Read a matching image from replacements/.
        std::string root;       ///< Game texture root; empty uses "textures".
    };

    /** A decoded replacement image in tightly packed RGBA8 order. */
    struct texture_pack_image {
        int width = 0;
        int height = 0;
        std::vector<std::uint8_t> rgba;
    };

    /**
     * Build the stable basename used by dump/ and replacements/.
     *
     * The hash is expected to be computed from stable texture metadata and
     * bytes; it is rendered in fixed-width uppercase hexadecimal. The source
     * component is made filename-safe, so callers can safely use the result as
     * a single path component on desktop and Android storage providers.
     */
    std::string texture_pack_filename(std::string_view source, int mip_level, int width,
        int height, std::uint64_t stable_hash);

    /** Compute the exact content key used by texture_pack_manager::process(). */
    std::uint64_t texture_pack_hash(std::string_view source, int mip_level, int width,
        int height, const std::uint8_t *rgba, std::size_t byte_count);

    enum class texture_container_format : std::uint8_t {
        unknown,
        pvr_v2,
        pvr_v3,
        ktx1,
        dds
    };

    struct texture_container_decode_limits {
        std::size_t max_input_bytes = 64ull * 1024ull * 1024ull;
        std::size_t max_output_bytes = 256ull * 1024ull * 1024ull;
        std::uint32_t max_dimension = 8192;
        std::uint32_t max_mip_levels = 16;
        std::size_t max_mip_output_bytes = 64ull * 1024ull * 1024ull;
    };

    /** One canonical RGBA8 mip decoded from a supported texture container. */
    struct texture_container_mip {
        int width = 0;
        int height = 0;
        std::vector<std::uint8_t> rgba;
    };

    /**
     * Bounded, read-only decoder for common non-encrypted texture containers.
     * Supports PVR v2/v3 (RGB/RGBA 8-bit and PVRTC1 2/4bpp), KTX1 (RGB/RGBA8,
     * ETC1 and PVRTC1), and DDS DXT1/3/5 (BC1/2/3), all as 2D mip chains.
     * KTX2, supercompression, arrays, cube containers, ASTC, and proprietary or
     * encrypted payloads are intentionally unsupported. Returns false for bad,
     * unsupported, or over-budget input and never throws.
     */
    struct texture_container_image {
        texture_container_format format = texture_container_format::unknown;
        std::vector<texture_container_mip> mips;
    };

    bool decode_texture_container(const std::uint8_t *data, std::size_t size,
        texture_container_image &result,
        const texture_container_decode_limits &limits = {});

    /**
     * Thread-safe, per-context texture dump/replacement manager.
     *
     * process() accepts tightly packed RGBA8 source pixels. It never throws:
     * invalid input, malformed PNGs, allocation failures and file errors are
     * treated as a cacheable miss. Returned images are immutable to callers and
     * remain valid after the manager is cleared. Disk paths are formed as
     * <root>/<UID>/dump|replacements/<filename>; UID is eight uppercase hex
     * digits. An empty root is defensively mapped to "textures".
     */
    class texture_pack_manager {
    public:
        texture_pack_manager();
        ~texture_pack_manager();
        texture_pack_manager(const texture_pack_manager &) = delete;
        texture_pack_manager &operator=(const texture_pack_manager &) = delete;

        /**
         * Process one source texture. A replacement image is returned when a
         * valid matching PNG exists; dump-only calls return nullptr.
         *
         * @param game_uid  Positive game UID used to isolate packs.
         * @param options  Per-call dump/replacement settings and root.
         * @param source   Stable source label (for example "gles2d" or "fbs").
         * @param mip_level Non-negative mip level included in the filename.
         * @param width,height Source dimensions in pixels.
         * @param rgba Tightly packed width*height*4 RGBA8 bytes.
         */
        std::shared_ptr<const texture_pack_image> process(std::uint32_t game_uid,
            const texture_pack_options &options, const char *source, int mip_level,
            int width, int height, const std::uint8_t *rgba);

        /** Drop all positive and negative cache entries and settings state. */
        void clear();

    private:
        struct state;
        std::unique_ptr<state> state_;
    };
}
