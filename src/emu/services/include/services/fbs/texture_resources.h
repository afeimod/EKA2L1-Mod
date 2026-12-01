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

namespace eka2l1 {
    class fbs_server;
    namespace common { class ro_stream; }
    namespace loader { struct mbm_file; }
    namespace drivers {
        struct texture_pack_options;
        class texture_pack_manager;
    }

    /** Only positively identified framework resources are excluded. ROM and
     * shared/private game directories are not rejected merely by location. */
    bool is_shared_texture_resource_path(std::u16string_view path);

    /** Synchronous, optional extraction of files actually read by a guest.
     * Recognizes PNG/JPEG and direct/embedded MBM, never guest surfaces.
     * A bounded set of process-instance/UID/root scopes prevents repeated reads
     * or malformed files from causing unbounded export work. No guest object or
     * file pointer is retained. All stream positions and exceptions are isolated.
     */
    class texture_resource_file_exporter {
    public:
        texture_resource_file_exporter();
        ~texture_resource_file_exporter();
        void export_file(fbs_server *serv, common::ro_stream &stream,
            std::u16string_view path, std::uint32_t uid, std::uint64_t process_instance,
            const drivers::texture_pack_options &options) noexcept;

    private:
        struct state;
        std::unique_ptr<state> state_;
    };

    struct texture_resource_scan_limits {
        std::size_t max_bitmaps = 4096;
        std::uint64_t max_input_bytes = 256ull * 1024 * 1024;
        std::uint64_t max_rgba_bytes = 512ull * 1024 * 1024;
        std::uint64_t max_bitmap_input_bytes = 64ull * 1024 * 1024;
        std::uint64_t max_bitmap_rgba_bytes = 64ull * 1024 * 1024;
    };

    struct texture_resource_scan_result {
        std::size_t visited = 0;
        std::size_t processed = 0;
        std::size_t skipped = 0;
        std::uint64_t input_bytes = 0;
        std::uint64_t rgba_bytes = 0;
        bool budget_exhausted = false;
    };

    /**
     * Export the original pixels of every bitmap in an opened MBM/AIF container.
     * requested_file supplies the validated container table, not a list of guest
     * resources to create. Headers are read independently into a private copy, so
     * an invalid unrequested bitmap cannot change normal FBS loading semantics.
     *
     * resource_stream is the original file stream; mbm_base_offset locates the
     * MBM inside it (zero for a standalone MBM). Its position is restored on all
     * exits. Callers reserve a scan once per app/root/resource before calling.
     * No guest allocations, handles, palette changes or replacement writes occur.
     */
    texture_resource_scan_result export_texture_resource_table(fbs_server *serv,
        common::ro_stream &resource_stream, std::uint64_t mbm_base_offset,
        const loader::mbm_file &requested_file, std::uint32_t uid,
        const drivers::texture_pack_options &options, drivers::texture_pack_manager &packs,
        const texture_resource_scan_limits &limits = {});
}
