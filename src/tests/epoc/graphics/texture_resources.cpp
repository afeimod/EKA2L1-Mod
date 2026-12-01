/* Copyright (c) 2026 EKA2L1 Team. SPDX-License-Identifier: GPL-2.0-or-later */
#include <catch2/catch.hpp>
#include <common/buffer.h>
#include <common/fileutils.h>
#include <drivers/graphics/texture_pack.h>
#include <loader/mbm.h>
#include <services/fbs/texture_resources.h>

#include <algorithm>
#include <cstring>
#include <string>
#include <vector>

namespace {
    using namespace eka2l1;

    void append_word(std::vector<std::uint8_t> &out, std::uint32_t word) {
        for (unsigned shift = 0; shift < 32; shift += 8) out.push_back(static_cast<std::uint8_t>(word >> shift));
    }

    void set_word(std::vector<std::uint8_t> &out, std::size_t offset, std::uint32_t word) {
        for (unsigned shift = 0; shift < 32; shift += 8) out[offset++] = static_cast<std::uint8_t>(word >> shift);
    }

    // Ordinary direct-file MBM: bitmaps precede the trailing index table.
    // Include truecolour, straight-alpha and RLE16 entries; only index 0 is
    // requested by the guest in every test below.
    std::vector<std::uint8_t> resource_fixture() {
        std::vector<std::uint8_t> result;
        for (auto word : {0x10000037u, 0x10000042u, 0u, 0u, 0u}) append_word(result, word);
        std::vector<std::uint32_t> offsets;
        auto bitmap = [&](std::uint32_t bpp, std::uint32_t color, std::uint32_t compression,
                          const std::vector<std::uint8_t> &pixels) {
            offsets.push_back(static_cast<std::uint32_t>(result.size()));
            for (auto word : {static_cast<std::uint32_t>(40 + pixels.size()), 40u, 1u, 1u, 0u, 0u,
                              bpp, color, 0u, compression}) append_word(result, word);
            result.insert(result.end(), pixels.begin(), pixels.end());
        };
        bitmap(24, 1, 0, {0, 0, 255, 0}); // red BGR + aligned row padding
        bitmap(32, 2, 0, {255, 0, 0, 128}); // blue BGRA, straight alpha
        bitmap(16, 1, 3, {1, 0xE0, 0x07}); // two green RGB565 words (one is row padding)
        set_word(result, 16, static_cast<std::uint32_t>(result.size()));
        append_word(result, static_cast<std::uint32_t>(offsets.size()));
        for (auto offset : offsets) append_word(result, offset);
        return result;
    }

    std::vector<std::uint8_t> rom_resource_fixture() {
        const auto ordinary = resource_fixture();
        std::vector<std::uint8_t> result(20, 0);
        set_word(result, 0, 0x10000041);
        set_word(result, 4, 3);
        const std::size_t starts[]{20, 64, 108};
        const std::size_t lengths[]{44, 44, 43};
        for (std::size_t i = 0; i < 3; ++i) {
            set_word(result, 8 + i * 4, static_cast<std::uint32_t>(result.size()));
            result.insert(result.end(), 20, 0); // CBitwiseBitmap prefix
            const auto header_start = result.size();
            result.insert(result.end(), ordinary.begin() + starts[i], ordinary.begin() + starts[i] + lengths[i]);
            set_word(result, header_start + 36, i == 2 ? 53 : 50);
            while (result.size() % 4) result.push_back(0);
        }
        return result;
    }

    std::vector<std::string> filenames(const host_path &path) {
        std::vector<std::string> result;
        auto it = common::make_directory_iterator(path, "");
        if (!it || !it->is_valid()) return result;
        common::dir_entry entry{};
        while (it->next_entry(entry) == 0)
            if (entry.name != "." && entry.name != "..") result.push_back(entry.name.utf8());
        std::sort(result.begin(), result.end());
        return result;
    }

    drivers::texture_pack_options dump_options(const char *root) {
        drivers::texture_pack_options options;
        options.dump = true;
        options.root = root;
        common::delete_folder(host_path(root));
        return options;
    }
}

TEST_CASE("FBS container scan exports unrequested entries with canonical replacement hashes", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    REQUIRE(requested.sbm_headers[1].bitmap_size == 0);
    const auto original_header = requested.sbm_headers[0];
    auto options = dump_options("fbs_scan_canonical_fixture");
    drivers::texture_pack_manager packs;
    stream.seek(7, common::beg);
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs);
    CHECK(result.visited == 3);
    CHECK(result.processed == 3);
    CHECK(result.skipped == 0);
    CHECK_FALSE(result.budget_exhausted);
    CHECK(stream.tell() == 7);
    CHECK(requested.sbm_headers[1].bitmap_size == 0);
    CHECK(requested.is_header_loaded(0));
    CHECK_FALSE(requested.is_header_loaded(1));
    CHECK_FALSE(requested.is_header_loaded(2));
    CHECK(std::memcmp(&requested.sbm_headers[0], &original_header, sizeof(original_header)) == 0);

    const host_path directory = host_path(options.root) / "0000CAFE" / "dump";
    const auto exported = filenames(directory);
    REQUIRE(exported.size() == 3);
    const auto replacements = host_path(options.root) / "0000CAFE" / "replacements";
    common::create_directories(replacements);
    for (const auto &name : exported) REQUIRE(common::copy_file(directory / name, replacements / name, true));
    options.dump = false;
    options.replace = true;
    const std::vector<std::vector<std::uint8_t>> expected{
        {255, 0, 0, 255}, {0, 0, 255, 128}, {0, 255, 0, 255}
    };
    for (const auto &rgba : expected) {
        const auto replacement = packs.process(0xCAFE, options, "fbs", 0, 1, 1, rgba.data());
        REQUIRE(replacement);
        CHECK(replacement->rgba == rgba);
    }
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS embedded AIF scan preserves parent position and requested loader", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    common::ro_buf_stream mbm_stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&mbm_stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    std::vector<std::uint8_t> aif(44, 0xDA);
    aif.insert(aif.end(), bytes.begin(), bytes.end());
    common::ro_buf_stream parent(aif.data(), aif.size());
    parent.seek(13, common::beg);
    const auto requested_position = mbm_stream.tell();
    auto options = dump_options("fbs_scan_embedded_fixture");
    drivers::texture_pack_manager packs;
    const auto result = export_texture_resource_table(nullptr, parent, 44, requested, 0xCAFE, options, packs);
    CHECK(result.processed == 3);
    CHECK(parent.tell() == 13);
    CHECK(mbm_stream.tell() == requested_position);
    CHECK(requested.stream == &mbm_stream);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 3);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS direct-file scan preserves reordered and aliased bitmap indices", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    const std::size_t table = bytes.size() - 16;
    set_word(bytes, table + 4, 108);
    set_word(bytes, table + 8, 20);
    SECTION("reordered offsets") { set_word(bytes, table + 12, 64); }
    SECTION("aliased offsets") { set_word(bytes, table + 12, 20); }
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    auto options = dump_options("fbs_scan_reordered_fixture");
    drivers::texture_pack_manager packs;
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs);
    CHECK(result.visited == 3);
    CHECK(result.processed == 3);
    CHECK(result.skipped == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS ROM container scan normalizes compression without guest bitmap creation", "[graphics][texture_resources]") {
    auto bytes = rom_resource_fixture();
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    REQUIRE(requested.is_rom_version);
    REQUIRE(requested.sbm_headers[2].bitmap_size == 0);
    auto options = dump_options("fbs_scan_rom_fixture");
    drivers::texture_pack_manager packs;
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs);
    CHECK(result.processed == 3);
    CHECK(result.skipped == 0);
    CHECK(requested.sbm_headers[2].bitmap_size == 0);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 3);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS scan skips corrupt unrequested images and continues", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    // The second entry starts after the first 40-byte header and four pixels.
    SECTION("invalid header") { set_word(bytes, 64, 12); } // bitmap_size < header_len
    SECTION("short raw payload") { set_word(bytes, 64, 43); } // BGRA needs four bytes
    SECTION("unsupported pixel format") { set_word(bytes, 64 + 24, 0xFFFFFFFFu); }
    SECTION("single image RGBA budget") {
        set_word(bytes, 64 + 8, 8192);
        set_word(bytes, 64 + 12, 8192);
    }
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    auto options = dump_options("fbs_scan_corrupt_fixture");
    drivers::texture_pack_manager packs;
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs);
    CHECK(result.processed == 2);
    CHECK(result.skipped == 1);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 2);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS scan enforces count input and RGBA budgets", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    auto options = dump_options("fbs_scan_budget_fixture");
    drivers::texture_pack_manager packs;
    texture_resource_scan_limits limits;
    SECTION("bitmap count") { limits.max_bitmaps = 1; }
    SECTION("input total") { limits.max_input_bytes = 4; }
    SECTION("RGBA total") { limits.max_rgba_bytes = 4; }
    stream.seek(9, common::beg);
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs, limits);
    CHECK(result.processed == 1);
    CHECK(result.budget_exhausted);
    CHECK(result.input_bytes == 4);
    CHECK(result.rgba_bytes == 4);
    CHECK(stream.tell() == 9);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS scan skips an invalid unrequested offset without breaking the requested image", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    const std::size_t trailer = bytes.size() - 4 * sizeof(std::uint32_t);
    SECTION("zero offset") { set_word(bytes, trailer + 8, 0); }
    SECTION("offset past the file") { set_word(bytes, trailer + 8, 0xFFFFFFFFu); }
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    REQUIRE(requested.is_header_loaded(0));
    auto options = dump_options("fbs_scan_bad_offset_fixture");
    drivers::texture_pack_manager packs;
    stream.seek(11, common::beg);
    const auto result = export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs);
    CHECK(result.visited == 3);
    CHECK(result.processed == 2);
    CHECK(result.skipped == 1);
    CHECK(stream.tell() == 11);
    CHECK(requested.is_header_loaded(0));
    CHECK_FALSE(requested.is_header_loaded(1));
    CHECK_FALSE(requested.is_header_loaded(2));
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 2);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("FBS scan does no work when dumping is disabled or UID is missing", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    common::ro_buf_stream stream(bytes.data(), bytes.size());
    loader::mbm_file requested(&stream);
    requested.index_to_loads.push_back(0);
    REQUIRE(requested.do_read_headers());
    drivers::texture_pack_manager packs;
    drivers::texture_pack_options options;
    CHECK(export_texture_resource_table(nullptr, stream, 0, requested, 0xCAFE, options, packs).visited == 0);
    options.dump = true;
    CHECK(export_texture_resource_table(nullptr, stream, 0, requested, 0, options, packs).visited == 0);
}
