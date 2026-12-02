/*
 * Copyright (c) 2026 EKA2L1 Team.
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
#pragma once

#include <common/path_types.h>
#include <services/fbs/palette.h>

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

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
        std::size_t max_files = 4096;
        std::uint64_t max_input_bytes = 256ull * 1024 * 1024;
        // Whole-file reads, including packed resources; larger inputs are refused
        // by the reader before allocation. This is not a streaming archive reader.
        std::uint64_t max_file_input_bytes = 128ull * 1024 * 1024;
        std::uint64_t max_rgba_bytes = 512ull * 1024 * 1024;
        std::uint64_t max_bitmap_input_bytes = 64ull * 1024 * 1024;
        std::uint64_t max_bitmap_rgba_bytes = 64ull * 1024 * 1024;
        std::size_t max_candidates_per_file = 128;
        // Archive work has separate budgets: weak compressed signatures cannot
        // consume image candidates, and one packed file cannot stop later files.
        std::size_t max_archive_entries_per_file = 1024;
        // Count validated archives/streams here, not incidental two-byte zlib
        // headers in executable or packed game data. Rejected probes have their
        // own finite ceiling as well as charged compressed-input/output work.
        std::size_t max_compressed_probes_per_file = 256;
        std::size_t max_failed_compressed_probes_per_file = 256 * 1024;
        std::size_t max_failed_compressed_probes = 1024 * 1024;
        std::size_t max_archive_depth = 3;
        std::uint64_t max_archive_entry_bytes = 32ull * 1024 * 1024;
        std::uint64_t max_file_expanded_bytes = 64ull * 1024 * 1024;
        std::uint64_t max_expanded_bytes = 128ull * 1024 * 1024;
    };

    struct texture_resource_scan_result {
        std::size_t visited = 0;
        std::size_t processed = 0;
        std::size_t skipped = 0;
        std::uint64_t input_bytes = 0;
        std::uint64_t rgba_bytes = 0;
        std::size_t outputs_verified = 0;
        std::size_t write_errors = 0;
        bool budget_exhausted = false;
        bool cancelled = false;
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
        const texture_resource_scan_limits &limits = {},
        const epoc::palette_256 *palette_override = nullptr,
        const std::function<bool()> &cancelled = {});

    /** Pure-value execution plan created while emulator state is protected. */
    struct texture_resource_offline_scan_plan {
        std::uint32_t app_uid = 0;
        bool application_resolved = false;
        bool package_resolved = false;
        bool registry_path_fallback = false;
        bool directory_fallback = false;
        std::vector<guest_path> files;
        std::optional<epoc::palette_256> palette_256;
    };

    /** Copies all request inputs; no server, stream, or emulator pointer is retained. */
    texture_resource_offline_scan_plan make_texture_resource_offline_scan_plan(
        std::uint32_t app_uid, bool application_resolved, std::vector<guest_path> files,
        const epoc::palette_256 *palette_256 = nullptr,
        bool package_resolved = false, bool registry_path_fallback = false,
        bool directory_fallback = false);

    using texture_resource_offline_read_file = std::function<bool(const guest_path &path,
        std::size_t max_bytes, std::vector<std::uint8_t> &out)>;
    using texture_resource_cancel_check = std::function<bool()>;

    struct texture_resource_offline_scan_result {
        bool application_resolved = false;
        bool package_resolved = false;
        bool registry_path_fallback = false;
        bool directory_fallback = false;
        std::size_t files_planned = 0;
        std::size_t files_considered = 0;
        std::size_t files_read = 0;
        std::size_t read_errors = 0;
        std::size_t unrecognized_files = 0;
        std::size_t unsupported_files = 0;
        std::size_t candidates = 0;
        std::size_t images_found = 0;
        std::size_t outputs_verified = 0;
        std::size_t images_skipped = 0;
        std::size_t write_errors = 0;
        std::size_t rejected_signatures = 0;
        std::size_t archives_opened = 0;
        std::size_t archive_entries = 0;
        std::size_t compressed_streams = 0;
        std::size_t encrypted_entries = 0;
        std::size_t archive_errors = 0;
        std::size_t files_limited = 0;
        std::uint64_t expanded_bytes = 0; // Stored members and failed inflate attempts included.
        std::uint64_t compressed_input_bytes = 0; // Failed/overlapping probes also consume work.
        std::uint64_t input_bytes = 0;
        std::uint64_t rgba_bytes = 0;
        bool budget_exhausted = false; // Any limit hit; local limits do not stop later files.
        bool cancelled = false;
    };

    /**
     * Execute a copied plan synchronously. The reader may briefly acquire the
     * emulator state lock to copy one bounded file, but must return before decode
     * or output starts. Only the callback owns access to the live VFS. No guest
     * pointers/streams survive the callback. The cancellation callback may poll a
     * JNI AtomicBoolean on its worker thread and is checked at file/candidate/mip
     * boundaries and every 64 KiB of scanning/inflate work. Recognizes bounded
     * ZIP stored/deflate entries and zlib/gzip streams, including embedded/nested
     * resources. Encrypted ZIP entries and dictionary-dependent zlib streams are
     * reported, never guessed or decrypted. No archive paths are written to disk.
     * Inert unless options.dump is explicitly enabled.
     */
    texture_resource_offline_scan_result scan_offline_texture_resource_files(
        const texture_resource_offline_scan_plan &plan,
        const texture_resource_offline_read_file &read_file,
        const drivers::texture_pack_options &options,
        const texture_resource_scan_limits &limits = {},
        const texture_resource_cancel_check &cancelled = {});

} // namespace eka2l1
