/* Copyright (c) 2026 EKA2L1 Team. SPDX-License-Identifier: GPL-2.0-or-later */
#include <catch2/catch.hpp>
#include <common/buffer.h>
#include <common/fileutils.h>
#include <drivers/graphics/texture_pack.h>
#include <loader/mbm.h>
#include <services/fbs/texture_resources.h>

#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include <stb_image_write.h>

#include <algorithm>
#include <fstream>
#include <iterator>
#include <stdexcept>
#include <cstring>
#include <string>
#include <vector>
#include <zlib.h>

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

namespace {
    struct observed_resource_stream : eka2l1::common::ro_buf_stream {
        std::size_t probes = 0, reads = 0;
        bool fail_read = false, short_read = false;
        observed_resource_stream(std::vector<std::uint8_t> &bytes)
            : ro_buf_stream(bytes.data(), bytes.size()) {}
        std::uint64_t size() override { ++probes; return ro_buf_stream::size(); }
        std::uint64_t tell() override { ++probes; return ro_buf_stream::tell(); }
        void seek(std::int64_t amount, common::seek_where where) override {
            ++probes;
            ro_buf_stream::seek(amount, where);
        }
        std::uint64_t read(void *dest, std::uint64_t bytes) override {
            ++probes;
            ++reads;
            if (fail_read) throw std::runtime_error("injected optional resource I/O failure");
            return ro_buf_stream::read(dest, short_read ? bytes / 2 : bytes);
        }
    };

    std::vector<std::uint8_t> encoded_resource_fixture(int format, std::uint8_t color = 127) {
        std::vector<std::uint8_t> data;
        const std::uint8_t rgba[]{color, 25, 200, 255};
        const auto append = [](void *context, void *bytes, int count) {
            auto &out = *static_cast<std::vector<std::uint8_t> *>(context);
            const auto *start = static_cast<const std::uint8_t *>(bytes);
            out.insert(out.end(), start, start + count);
        };
        if (format == 0) REQUIRE(stbi_write_png_to_func(append, &data, 1, 1, 4, rgba, 4));
        else REQUIRE(stbi_write_jpg_to_func(append, &data, 1, 1, 4, rgba, 90));
        return data;
    }
}

TEST_CASE("Native resource source filtering excludes only identified framework stores", "[graphics][texture_resources]") {
    for (auto path : {u"Z:\\Resource\\Apps\\Avkon.mbm", u"c:/system/data/EIKON.mbm",
            u"e:\\resource\\skins\\101f84b9\\skin.mbm", u"z:\\system\\fonts\\font.mbm",
            u"z:\\resource\\apps\\qgn_menu.mbm"}) {
        CHECK(is_shared_texture_resource_path(path));
    }
    for (auto path : {u"z:\\system\\apps\\MyGame\\game.mbm", u"z:\\resource\\apps\\MyGame.mbm",
            u"c:\\private\\20001234\\common.mbm", u"e:\\shared\\MyGame\\data.dat",
            u"c:\\private\\20001234\\resource\\skins\\game.png", u"z:\\games\\avkon.png"}) {
        CHECK_FALSE(is_shared_texture_resource_path(path));
    }
}

TEST_CASE("Native actual-read export finds encoded images inside unencrypted data", "[graphics][texture_resources]") {
    std::vector<std::uint8_t> bytes(17, 0xAA);
    for (int format = 0; format < 2; ++format) {
        const auto encoded = encoded_resource_fixture(format, static_cast<std::uint8_t>(100 + format * 50));
        bytes.insert(bytes.end(), encoded.begin(), encoded.end());
    }
    auto options = dump_options("native_read_encoded_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    stream.seek(9, common::beg);
    exporter.export_file(nullptr, stream, u"z:\\system\\apps\\MyGame\\data.dat", 0xCAFE, 7, options);
    CHECK(stream.tell() == 9);
    CHECK(stream.reads == 1);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 2);
    // The PNG uses the exact original RGBA pixels, independent of container path.
    const std::uint8_t expected[]{100, 25, 200, 255};
    drivers::texture_pack_manager replacements;
    const auto source_dir = host_path(options.root) / "0000CAFE" / "dump";
    const auto replacement_dir = host_path(options.root) / "0000CAFE" / "replacements";
    common::create_directories(replacement_dir);
    for (const auto &name : filenames(source_dir)) REQUIRE(common::copy_file(source_dir / name, replacement_dir / name, true));
    options.dump = false;
    options.replace = true;
    const auto image = replacements.process(0xCAFE, options, "file", 0, 1, 1, expected);
    REQUIRE(image);
    CHECK(image->rgba == std::vector<std::uint8_t>(expected, expected + 4));
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read export scans a complete MBM including a corrupt first index", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    SECTION("ordinary direct MBM") {}
    SECTION("AIF embedded MBM") { bytes.insert(bytes.begin(), 44, 0xDA); }
    SECTION("invalid unrequested first bitmap") { set_word(bytes, 20, 12); }
    auto options = dump_options("native_read_mbm_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    stream.seek(5, common::beg);
    exporter.export_file(nullptr, stream, u"e:\\shared\\MyGame\\data", 0xCAFE, 7, options);
    CHECK(stream.tell() == 5);
    const auto images = filenames(host_path(options.root) / "0000CAFE" / "dump");
    CHECK(images.size() == (bytes.size() == resource_fixture().size() && bytes[20] == 12 ? 2 : 3));
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read export uses the repository face MBM sample", "[graphics][texture_resources]") {
    std::ifstream input("loaderassets/face.mbm", std::ios::binary);
    REQUIRE(input);
    std::vector<std::uint8_t> bytes((std::istreambuf_iterator<char>(input)), std::istreambuf_iterator<char>());
    REQUIRE_FALSE(bytes.empty());
    auto options = dump_options("native_read_face_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    stream.seek(3, common::beg);
    exporter.export_file(nullptr, stream, u"z:\\resource\\apps\\MyGame.mbm", 0xCAFE, 7, options);
    CHECK(stream.tell() == 3);
    const auto images = filenames(host_path(options.root) / "0000CAFE" / "dump");
    REQUIRE(images.size() == 1);
    CHECK(images.front().find("fbs_") == 0);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read export isolates settings scopes and skips repeated shared loads", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    auto options = dump_options("native_read_scopes_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    exporter.export_file(nullptr, stream, u"e:\\game\\data.mbm", 0xCAFE, 7, options);
    REQUIRE(stream.reads == 1);
    exporter.export_file(nullptr, stream, u"E:/GAME/data.mbm", 0xCAFE, 7, options);
    CHECK(stream.reads == 1);
    exporter.export_file(nullptr, stream, u"e:\\game\\data.mbm", 0xBEEF, 7, options);
    CHECK(stream.reads == 2);
    CHECK(filenames(host_path(options.root) / "0000BEEF" / "dump").size() == 3);
    exporter.export_file(nullptr, stream, u"e:\\game\\data.mbm", 0xCAFE, 8, options);
    CHECK(stream.reads == 3);
    const auto original_root = options.root;
    options.root += "_changed";
    common::delete_folder(host_path(options.root));
    exporter.export_file(nullptr, stream, u"e:\\game\\data.mbm", 0xCAFE, 8, options);
    CHECK(stream.reads == 4);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 3);
    common::delete_folder(host_path(options.root));
    common::delete_folder(host_path(original_root));
}

TEST_CASE("Native resource export is inert when disabled and never propagates read errors", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    drivers::texture_pack_options options;
    exporter.export_file(nullptr, stream, u"e:\\game\\data", 0xCAFE, 7, options);
    CHECK(stream.probes == 0);
    options.dump = true;
    exporter.export_file(nullptr, stream, u"e:\\game\\data", 0, 7, options);
    CHECK(stream.probes == 0);
    exporter.export_file(nullptr, stream, u"z:\\resource\\apps\\avkon.mbm", 0xCAFE, 7, options);
    CHECK(stream.probes == 0);
    stream.seek(11, common::beg);
    SECTION("thrown I/O error") { stream.fail_read = true; }
    SECTION("short read") { stream.short_read = true; }
    options.root = "native_read_error_fixture";
    common::delete_folder(host_path(options.root));
    REQUIRE_NOTHROW(exporter.export_file(nullptr, stream, u"e:\\game\\data", 0xCAFE, 7, options));
    CHECK(stream.tell() == 11);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").empty());
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read candidate budget stops excessive encoded images", "[graphics][texture_resources]") {
    std::vector<std::uint8_t> bytes;
    for (unsigned i = 0; i < 130; ++i) {
        auto png = encoded_resource_fixture(0, static_cast<std::uint8_t>(i));
        bytes.insert(bytes.end(), png.begin(), png.end());
    }
    auto options = dump_options("native_read_candidates_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    exporter.export_file(nullptr, stream, u"c:\\private\\20001234\\pack", 0xCAFE, 7, options);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 128);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read full MBM scan is independent of encoded-image candidate count", "[graphics][texture_resources]") {
    std::vector<std::uint8_t> bytes;
    for (auto word : {0x10000037u, 0x10000042u, 0u, 0u, 0u}) append_word(bytes, word);
    std::vector<std::uint32_t> offsets;
    for (unsigned i = 0; i < 140; ++i) {
        offsets.push_back(static_cast<std::uint32_t>(bytes.size()));
        for (auto word : {44u, 40u, 1u, 1u, 0u, 0u, 24u, 1u, 0u, 0u}) append_word(bytes, word);
        bytes.insert(bytes.end(), {0, 0, static_cast<std::uint8_t>(i), 0});
    }
    set_word(bytes, 16, static_cast<std::uint32_t>(bytes.size()));
    append_word(bytes, static_cast<std::uint32_t>(offsets.size()));
    for (auto offset : offsets) append_word(bytes, offset);
    auto options = dump_options("native_read_full_table_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    exporter.export_file(nullptr, stream, u"e:\\game\\sprites.mbm", 0xCAFE, 7, options);
    CHECK(filenames(host_path(options.root) / "0000CAFE" / "dump").size() == 140);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Native actual-read export rejects oversized files before reading", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    struct oversized_stream : observed_resource_stream {
        using observed_resource_stream::observed_resource_stream;
        std::uint64_t size() override { return 32ull * 1024 * 1024 + 1; }
    } stream(bytes);
    texture_resource_file_exporter exporter;
    drivers::texture_pack_options options;
    options.dump = true;
    exporter.export_file(nullptr, stream, u"e:\\game\\huge.dat", 0xCAFE, 7, options);
    CHECK(stream.reads == 0);
}

TEST_CASE("Native MBM export skips colour256 when the actual FBS palette is unavailable", "[graphics][texture_resources]") {
    auto bytes = resource_fixture();
    set_word(bytes, 20 + 24, 8);
    auto options = dump_options("native_read_palette_fixture");
    texture_resource_file_exporter exporter;
    observed_resource_stream stream(bytes);
    exporter.export_file(nullptr, stream, u"e:\\game\\palette.mbm", 0xCAFE, 7, options);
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

TEST_CASE("Offline texture scan is inert when disabled or unresolved", "[graphics][texture_resources][offline]") {
    const auto encoded = encoded_resource_fixture(0, 143);
    auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\game\\data.png")}, nullptr, true);
    std::size_t reads = 0;
    const auto reader = [&](const guest_path &, std::size_t, std::vector<std::uint8_t> &out) {
        ++reads;
        out = encoded;
        return true;
    };
    drivers::texture_pack_options options;
    auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(reads == 0);
    CHECK(result.files_planned == 1);
    CHECK(result.files_read == 0);

    options.dump = true;
    plan.application_resolved = false;
    result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(reads == 0);
    CHECK(result.images_found == 0);
}

TEST_CASE("Offline texture scan decodes PNGs and verifies complete output files", "[graphics][texture_resources][offline]") {
    const auto encoded = encoded_resource_fixture(0, 143);
    const std::uint8_t rgba[]{143, 25, 200, 255};
    auto options = dump_options("offline_texture_png_fixture");
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\resource.bin")}, nullptr, true);
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (encoded.size() > max_bytes) return false;
        out = encoded;
        return true;
    };
    const auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(result.package_resolved);
    CHECK(result.files_considered == 1);
    CHECK(result.files_read == 1);
    CHECK(result.input_bytes == encoded.size());
    CHECK(result.candidates == 1);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.write_errors == 0);
    CHECK(result.compressed_streams == 0); // PNG's IDAT is not a nested game resource.
    CHECK(result.expanded_bytes == 0);
    const auto output_name = drivers::texture_pack_filename("file", 0, 1, 1,
        drivers::texture_pack_hash("file", 0, 1, 1, rgba, sizeof(rgba)));
    const auto output_path = host_path(options.root) / "0000CAFE" / "dump" / output_name;
    CHECK(common::get_file_type(output_path) == common::FILE_REGULAR);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline texture scan does not count same-name directories or truncated PNGs", "[graphics][texture_resources][offline]") {
    const auto encoded = encoded_resource_fixture(0, 143);
    const std::uint8_t rgba[]{143, 25, 200, 255};
    auto options = dump_options("offline_texture_bad_output_fixture");
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\data.png")});
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (encoded.size() > max_bytes) return false;
        out = encoded;
        return true;
    };
    const auto output_name = drivers::texture_pack_filename("file", 0, 1, 1,
        drivers::texture_pack_hash("file", 0, 1, 1, rgba, sizeof(rgba)));
    const auto output_path = host_path(options.root) / "0000CAFE" / "dump" / output_name;

    SECTION("same-name directory") {
        common::create_directories(output_path);
        REQUIRE(common::is_dir(output_path));
        const auto result = scan_offline_texture_resource_files(plan, reader, options);
        CHECK(result.images_found == 1);
        CHECK(result.outputs_verified == 0);
        CHECK(result.write_errors == 1);
    }
    SECTION("truncated existing PNG") {
        common::create_directories(output_path.parent());
        REQUIRE(common::is_dir(output_path.parent()));
        std::ofstream truncated(output_path.c_str(), std::ios::binary);
        REQUIRE(truncated);
        truncated.write(reinterpret_cast<const char *>(encoded.data()),
            static_cast<std::streamsize>(encoded.size() - 12));
        truncated.close();
        const auto result = scan_offline_texture_resource_files(plan, reader, options);
        CHECK(result.images_found == 1);
        CHECK(result.outputs_verified == 0);
        CHECK(result.write_errors == 1);
    }
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline texture scan reports output failures for an invalid root", "[graphics][texture_resources][offline]") {
    const auto encoded = encoded_resource_fixture(0, 143);
    auto options = dump_options("offline_texture_invalid_root_fixture");
    {
        std::ofstream blocker(options.root, std::ios::binary);
        REQUIRE(blocker);
        blocker.put('x');
    }
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\data.png")});
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (encoded.size() > max_bytes) return false;
        out = encoded;
        return true;
    };
    const auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 0);
    CHECK(result.write_errors == 1);
    common::remove(host_path(options.root));
}

TEST_CASE("Offline texture scan stops on cancellation and bounded plans", "[graphics][texture_resources][offline]") {
    const auto encoded = encoded_resource_fixture(0, 143);
    auto options = dump_options("offline_texture_limits_fixture");
    options.dump = true;
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\one.png"),
         guest_path::from_utf16(u"e:\\games\\game\\two.png")});
    std::size_t reads = 0;
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        ++reads;
        if (encoded.size() > max_bytes) return false;
        out = encoded;
        return true;
    };
    const auto cancelled_result = scan_offline_texture_resource_files(plan, reader, options, {}, [] { return true; });
    CHECK(cancelled_result.cancelled);
    CHECK(reads == 0);

    texture_resource_scan_limits limits;
    limits.max_files = 1;
    const auto bounded_result = scan_offline_texture_resource_files(plan, reader, options, limits);
    CHECK(bounded_result.files_read == 1);
    CHECK(bounded_result.budget_exhausted);
    CHECK(reads == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline texture scan polls cancellation in bounded chunks", "[graphics][texture_resources][offline]") {
    constexpr std::size_t input_size = 4 * 1024 * 1024;
    constexpr std::size_t poll_stride = 64 * 1024;
    const std::vector<std::uint8_t> noise(input_size, 0x5A);
    auto options = dump_options("offline_texture_cancel_poll_fixture");
    options.dump = true;
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\noise.bin")});
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (noise.size() > max_bytes) return false;
        out = noise;
        return true;
    };
    std::size_t cancellation_checks = 0;
    const auto result = scan_offline_texture_resource_files(plan, reader, options, {}, [&] {
        ++cancellation_checks;
        return false;
    });
    CHECK(result.files_read == 1);
    CHECK(result.unrecognized_files == 1);
    CHECK(cancellation_checks <= 1 + (input_size + poll_stride - 1) / poll_stride);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline texture scan rejects incidental DDS magic without spending image budgets", "[graphics][texture_resources][offline]") {
    std::vector<std::uint8_t> malformed_containers;
    for (int i = 0; i < 128; ++i) malformed_containers.insert(malformed_containers.end(), {'D', 'D', 'S', ' '});
    auto options = dump_options("offline_texture_unsupported_file_fixture");
    options.dump = true;
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\bad.dds")});
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (malformed_containers.size() > max_bytes) return false;
        out = malformed_containers;
        return true;
    };
    const auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(result.files_read == 1);
    CHECK(result.unsupported_files == 0);
    CHECK(result.images_skipped == 0);
    CHECK(result.rejected_signatures == 128);
    CHECK(result.candidates == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline texture scan decodes supported GLES container data", "[graphics][texture_resources][offline]") {
    std::vector<std::uint8_t> dds;
    dds.insert(dds.end(), {'D', 'D', 'S', ' '});
    append_word(dds, 124); // DDS_HEADER size
    append_word(dds, 0x81007); // caps, height, width, pixel format, linear size
    append_word(dds, 4); // height
    append_word(dds, 4); // width
    append_word(dds, 8); // DXT1 block size
    append_word(dds, 0); // depth
    append_word(dds, 0); // mip count
    for (int i = 0; i < 11; ++i) append_word(dds, 0);
    append_word(dds, 32); // pixel format size
    append_word(dds, 4); // FOURCC
    append_word(dds, 0x31545844); // DXT1
    append_word(dds, 0);
    append_word(dds, 0);
    append_word(dds, 0);
    append_word(dds, 0);
    append_word(dds, 0); // alpha bitmask completes the 32-byte pixel format
    append_word(dds, 0x1000); // caps
    append_word(dds, 0); // caps2
    append_word(dds, 0); // caps3
    append_word(dds, 0); // caps4
    append_word(dds, 0); // reserved2
    dds.insert(dds.end(), 8, 0); // one solid black DXT1 block
    REQUIRE(dds.size() == 136);

    auto options = dump_options("offline_texture_dds_fixture");
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\textures\\diffuse.dds")}, nullptr, true);
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (dds.size() > max_bytes) return false;
        out = dds;
        return true;
    };
    const auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(result.candidates == 1);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    std::vector<std::uint8_t> expected(64, 0);
    for (std::size_t pixel = 0; pixel < 16; ++pixel) expected[pixel * 4 + 3] = 255;
    const auto output_name = drivers::texture_pack_filename("gles", 0, 4, 4,
        drivers::texture_pack_hash("gles", 0, 4, 4, expected.data(), expected.size()));
    const auto output_path = host_path(options.root) / "0000CAFE" / "dump" / output_name;
    CHECK(common::get_file_type(output_path) == common::FILE_REGULAR);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline MBM scan uses its copied EColor256 palette", "[graphics][texture_resources][offline]") {
    auto bytes = resource_fixture();
    set_word(bytes, 20 + 24, 8); // EColor256
    set_word(bytes, 20 + 28, 1);
    bytes[60] = 5;
    auto palette = epoc::palette_256{};
    palette[5] = 0xFF0000FF; // opaque red in EKA's packed RGBA convention
    auto options = dump_options("offline_texture_palette_fixture");
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\games\\game\\resource\\palette.mbm")}, &palette, true);
    const auto reader = [&](const guest_path &, const std::size_t max_bytes, std::vector<std::uint8_t> &out) {
        if (bytes.size() > max_bytes) return false;
        out = bytes;
        return true;
    };
    const auto result = scan_offline_texture_resource_files(plan, reader, options);
    CHECK(result.images_found == 3);
    CHECK(result.outputs_verified == 3);
    const std::uint8_t expected[]{255, 0, 0, 255};
    const auto filename = drivers::texture_pack_filename("fbs", 0, 1, 1,
        drivers::texture_pack_hash("fbs", 0, 1, 1, expected, sizeof(expected)));
    const auto dump_path = host_path(options.root) / "0000CAFE" / "dump" / filename;
    REQUIRE(common::get_file_type(dump_path) == common::FILE_REGULAR);
    const auto replacement_dir = host_path(options.root) / "0000CAFE" / "replacements";
    common::create_directories(replacement_dir);
    REQUIRE(common::is_dir(replacement_dir));
    REQUIRE(common::copy_file(dump_path, replacement_dir / filename, true));
    drivers::texture_pack_options replacement_options;
    replacement_options.root = options.root;
    replacement_options.replace = true;
    drivers::texture_pack_manager replacement_packs;
    const auto decoded = replacement_packs.process(0xCAFE, replacement_options,
        "fbs", 0, 1, 1, expected);
    REQUIRE(decoded);
    CHECK(decoded->rgba == std::vector<std::uint8_t>(expected, expected + sizeof(expected)));
    common::delete_folder(host_path(options.root));
}
namespace {
    std::vector<std::uint8_t> compressed_resource_fixture(const std::vector<std::uint8_t> &input, int window_bits) {
        z_stream stream{};
        REQUIRE(deflateInit2(&stream, Z_BEST_SPEED, Z_DEFLATED, window_bits, 8, Z_DEFAULT_STRATEGY) == Z_OK);
        std::vector<std::uint8_t> output(compressBound(input.size()) + 32);
        stream.next_in = const_cast<Bytef *>(input.data());
        stream.avail_in = static_cast<uInt>(input.size());
        stream.next_out = output.data();
        stream.avail_out = static_cast<uInt>(output.size());
        const auto status = deflate(&stream, Z_FINISH);
        const auto bytes = stream.total_out;
        deflateEnd(&stream);
        REQUIRE(status == Z_STREAM_END);
        output.resize(bytes);
        return output;
    }

    struct resource_zip_entry {
        std::string name;
        std::vector<std::uint8_t> bytes;
        std::uint16_t method = Z_DEFLATED;
        std::uint16_t flags = 0;
        bool bad_crc = false;
        bool bad_local_offset = false;
    };

    std::vector<std::uint8_t> zip_resource_fixture(const std::vector<resource_zip_entry> &entries,
        const std::vector<std::uint8_t> &comment = {}) {
        std::vector<std::uint8_t> result, directory;
        const auto half = [](std::vector<std::uint8_t> &out, std::uint16_t value) {
            out.push_back(static_cast<std::uint8_t>(value));
            out.push_back(static_cast<std::uint8_t>(value >> 8));
        };
        for (const auto &entry : entries) {
            const auto offset = result.size();
            const auto compressed = entry.method == Z_DEFLATED
                ? compressed_resource_fixture(entry.bytes, -MAX_WBITS) : entry.bytes;
            const auto crc = static_cast<std::uint32_t>(crc32(0, entry.bytes.data(), entry.bytes.size()))
                ^ (entry.bad_crc ? 1u : 0u);
            append_word(result, 0x04034B50);
            half(result, 20);
            half(result, entry.flags);
            half(result, entry.method);
            append_word(result, 0); // time/date
            append_word(result, entry.flags & 8 ? 0 : crc);
            append_word(result, entry.flags & 8 ? 0 : compressed.size());
            append_word(result, entry.flags & 8 ? 0 : entry.bytes.size());
            half(result, entry.name.size());
            half(result, 0);
            result.insert(result.end(), entry.name.begin(), entry.name.end());
            result.insert(result.end(), compressed.begin(), compressed.end());
            if (entry.flags & 8) {
                append_word(result, 0x08074B50);
                append_word(result, crc);
                append_word(result, compressed.size());
                append_word(result, entry.bytes.size());
            }
            append_word(directory, 0x02014B50);
            half(directory, 20);
            half(directory, 20);
            half(directory, entry.flags);
            half(directory, entry.method);
            append_word(directory, 0);
            append_word(directory, crc);
            append_word(directory, compressed.size());
            append_word(directory, entry.bytes.size());
            half(directory, entry.name.size());
            half(directory, 0); // extra
            half(directory, 0); // comment
            half(directory, 0); // disk
            half(directory, 0); // internal attributes
            append_word(directory, 0); // external attributes
            append_word(directory, entry.bad_local_offset ? 0xFFFFFFFEu : offset);
            directory.insert(directory.end(), entry.name.begin(), entry.name.end());
        }
        const auto directory_offset = result.size();
        result.insert(result.end(), directory.begin(), directory.end());
        append_word(result, 0x06054B50);
        append_word(result, 0); // disk numbers
        half(result, entries.size());
        half(result, entries.size());
        append_word(result, directory.size());
        append_word(result, directory_offset);
        half(result, comment.size());
        result.insert(result.end(), comment.begin(), comment.end());
        return result;
    }

    texture_resource_offline_scan_result scan_resource_fixtures(
        const std::vector<std::vector<std::uint8_t>> &files, const drivers::texture_pack_options &options,
        const texture_resource_scan_limits &limits = {}, const texture_resource_cancel_check &cancelled = {}) {
        std::vector<guest_path> paths;
        for (std::size_t i = 0; i < files.size(); ++i)
            paths.push_back(guest_path::from_utf16(u"e:\\private\\ea6aeee1\\pack" + std::u16string(i + 1, u'x')));
        const auto plan = make_texture_resource_offline_scan_plan(0xEA6AEEE1, true, paths);
        std::size_t index = 0;
        return scan_offline_texture_resource_files(plan,
            [&](const guest_path &, std::size_t max_bytes, std::vector<std::uint8_t> &out) {
                const auto &file = files.at(index++);
                if (file.size() > max_bytes) return false;
                out = file;
                return true;
            }, options, limits, cancelled);
    }
}

TEST_CASE("Offline scan ignores 704 false image headers before real textures", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> data;
    for (int i = 0; i < 704; ++i) {
        data.insert(data.end(), {'D', 'D', 'S', ' '});
        for (const auto word : {0x10000041u, 0xFFFFFFFFu}) append_word(data, word);
        data.insert(data.end(), {255, 216, 255, 0});
    }
    const auto png = encoded_resource_fixture(0);
    data.insert(data.end(), png.begin(), png.end());
    texture_resource_scan_limits limits;
    limits.max_candidates_per_file = 1;
    const auto options = dump_options("offline_false_headers_fixture");
    const auto result = scan_resource_fixtures({data, png}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.candidates == 2);
    CHECK(result.images_found == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.images_skipped == 0);
    CHECK(result.rejected_signatures >= 704 * 3);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline candidate saturation stays local to one file", "[graphics][texture_resources][offline][archive]") {
    // A real fixed DDS header with an unsupported codec is a candidate.
    std::vector<std::uint8_t> header(128, 0);
    std::memcpy(header.data(), "DDS ", 4);
    set_word(header, 4, 124);
    set_word(header, 12, 4);
    set_word(header, 16, 4);
    set_word(header, 76, 32);
    set_word(header, 80, 4);
    set_word(header, 84, 0x32545844); // unsupported DXT2
    std::vector<std::uint8_t> bad;
    for (int i = 0; i < 8; ++i) bad.insert(bad.end(), header.begin(), header.end());
    texture_resource_scan_limits limits;
    limits.max_candidates_per_file = 2;
    const auto options = dump_options("offline_local_candidates_fixture");
    const auto result = scan_resource_fixtures({bad, encoded_resource_fixture(0)}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.candidates == 3);
    CHECK(result.images_skipped == 2);
    CHECK(result.unsupported_files == 1);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP scan handles stored deflated and nested resources without member path writes", "[graphics][texture_resources][offline][archive]") {
    const auto zipped = zip_resource_fixture({
        {"../../not-an-output.png", encoded_resource_fixture(0), 0},
        {"resources/sprites.mbm", resource_fixture()},
        {"resources/photo.z", compressed_resource_fixture(encoded_resource_fixture(1), MAX_WBITS)}
    });
    const auto options = dump_options("offline_zip_resources_fixture");
    const auto result = scan_resource_fixtures({zipped}, options);
    CHECK(result.files_read == 1);
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == 3);
    CHECK(result.compressed_streams == 3);
    CHECK(result.candidates == 3);
    CHECK(result.images_found == 5);
    CHECK(result.outputs_verified == 5);
    CHECK(result.archive_errors == 0);
    CHECK(result.expanded_bytes > resource_fixture().size());
    CHECK_FALSE(result.budget_exhausted);
    const auto names = filenames(host_path(options.root) / "EA6AEEE1" / "dump");
    CHECK(names.size() == 5);
    CHECK(std::all_of(names.begin(), names.end(), [](const std::string &name) {
        return name.rfind("file_", 0) == 0 || name.rfind("fbs_", 0) == 0;
    }));
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP scan uses directory sizes for streamed data descriptor entries", "[graphics][texture_resources][offline][archive]") {
    const auto zipped = zip_resource_fixture({{"sprite.png", encoded_resource_fixture(0), Z_DEFLATED, 8}});
    const auto options = dump_options("offline_zip_descriptor_fixture");
    const auto result = scan_resource_fixtures({zipped}, options);
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == 1);
    CHECK(result.compressed_streams == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.archive_errors == 0);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP comments cannot hide the real EOCD behind false records", "[graphics][texture_resources][offline][archive]") {
    const std::vector<resource_zip_entry> entries{
        {"one.png", encoded_resource_fixture(0, 1)}, {"two.png", encoded_resource_fixture(0, 2)}
    };
    const auto original = zip_resource_fixture(entries);
    std::vector<std::uint8_t> comment(original.end() - 22, original.end());
    bool embedded = false;
    const auto empty_decoy = [&] {
        comment.assign(22, 0);
        set_word(comment, 0, 0x06054B50);
        set_word(comment, 16, original.size()); // Self-consistent empty directory at the false EOCD.
    };
    SECTION("empty EOCD in the comment") { empty_decoy(); }
    SECTION("empty EOCD in an embedded archive with trailing data") { empty_decoy(); embedded = true; }
    SECTION("valid first directory record but unaccounted remaining records") {
        comment[8] = comment[10] = 1;
        set_word(comment, 12, 2 * (46 + 7) + 22); // Includes both records and the real EOCD.
    }
    SECTION("entry count exceeds the exact directory range") {
        comment[8] = comment[10] = 3;
        set_word(comment, 12, 2 * (46 + 7) + 22);
    }
    SECTION("invalid disk metadata must not terminate the EOCD search") { comment[4] = 1; }
    auto zipped = zip_resource_fixture(entries, comment);
    if (embedded) {
        zipped.insert(zipped.begin(), 17, 0xDA);
        zipped.insert(zipped.end(), 31, 0xCC);
    }
    const auto options = dump_options("offline_zip_comment_decoy_fixture");
    const auto result = scan_resource_fixtures({zipped}, options);
    CHECK(result.files_read == 1);
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == 2);
    CHECK(result.compressed_streams == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.archive_errors == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP EOCD validation preserves legitimate comments and empty archives", "[graphics][texture_resources][offline][archive]") {
    std::vector<resource_zip_entry> entries{{"texture.png", encoded_resource_fixture(0)}};
    std::vector<std::uint8_t> comment(97, 'x');
    SECTION("ordinary nonempty archive comment") {}
    SECTION("empty ZIP with a binary comment") { entries.clear(); comment.assign(22, 0); }
    const auto zipped = zip_resource_fixture(entries, comment);
    const auto options = dump_options("offline_zip_valid_comment_fixture");
    const auto result = scan_resource_fixtures({zipped}, options);
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == entries.size());
    CHECK(result.outputs_verified == entries.size());
    CHECK(result.unrecognized_files == 0);
    CHECK(result.archive_errors == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline overlapping ZIP directory probes have bounded validation work", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    const std::vector<resource_zip_entry> entries(32, {"same.png", png});
    const auto original = zip_resource_fixture(entries);
    std::vector<std::uint8_t> comment;
    for (std::size_t i = 0; i < 128; ++i) {
        std::vector<std::uint8_t> fake(original.end() - 22, original.end());
        set_word(fake, 12, 32 * (46 + 8) + 22 + comment.size());
        comment.insert(comment.end(), fake.begin(), fake.end());
    }
    const auto zipped = zip_resource_fixture(entries, comment);
    texture_resource_scan_limits limits;
    limits.max_file_input_bytes = zipped.size(); // Also bounds repeated directory-validation work.
    const auto options = dump_options("offline_zip_directory_work_fixture");
    const auto result = scan_resource_fixtures({zipped, png}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.outputs_verified == 1);
    CHECK(result.files_limited == 1);
    CHECK(result.budget_exhausted);
    CHECK(result.expanded_bytes == 0);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP scan isolates corrupt encrypted and unsupported members", "[graphics][texture_resources][offline][archive]") {
    resource_zip_entry bad{"first.png", encoded_resource_fixture(0, 1)};
    SECTION("CRC failure") { bad.bad_crc = true; }
    SECTION("stored CRC failure") { bad.method = 0; bad.bad_crc = true; }
    SECTION("encrypted stored entry") { bad.method = 0; bad.flags = 1; }
    SECTION("encrypted deflate entry") { bad.flags = 1; }
    SECTION("unsupported compression") { bad.method = 99; }
    SECTION("invalid member offset") { bad.bad_local_offset = true; }
    const auto zipped = zip_resource_fixture({bad, {"second.png", encoded_resource_fixture(0, 2)}});
    const auto options = dump_options("offline_zip_bad_member_fixture");
    const auto result = scan_resource_fixtures({zipped}, options);
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == 2);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.candidates == 1); // No unverified/partial member is scanned.
    CHECK(result.unsupported_files == 1);
    if (bad.flags & 1) {
        CHECK(result.encrypted_entries == 1);
        CHECK(result.archive_errors == 0);
    } else CHECK(result.archive_errors == 1);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline scan recognizes embedded concatenated zlib and gzip resources", "[graphics][texture_resources][offline][archive]") {
    auto png = compressed_resource_fixture(encoded_resource_fixture(0), MAX_WBITS);
    const auto jpeg = compressed_resource_fixture(encoded_resource_fixture(1), MAX_WBITS + 16);
    std::vector<std::uint8_t> bytes(17, 0xDA);
    bytes.insert(bytes.end(), png.begin(), png.end());
    bytes.insert(bytes.end(), jpeg.begin(), jpeg.end());
    const auto options = dump_options("offline_wrapped_resources_fixture");
    const auto result = scan_resource_fixtures({bytes}, options);
    CHECK(result.compressed_streams == 2);
    CHECK(result.images_found == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.archive_errors == 0);
    CHECK(result.candidates == 2);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP rejects oversized members before expansion and continues small members", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    const auto zipped = zip_resource_fixture({
        {"large.bin", std::vector<std::uint8_t>(1024 * 1024, 0x5A)}, {"small.png", png}
    });
    texture_resource_scan_limits limits;
    limits.max_archive_entry_bytes = 1024;
    const auto options = dump_options("offline_zip_entry_budget_fixture");
    const auto result = scan_resource_fixtures({zipped, png}, options, limits);
    CHECK(result.archive_entries == 2);
    CHECK(result.files_read == 2);
    CHECK(result.images_found == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.expanded_bytes == png.size());
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline expansion limits remain bounded without blocking later raw files", "[graphics][texture_resources][offline][archive]") {
    const auto bomb = compressed_resource_fixture(std::vector<std::uint8_t>(1024 * 1024, 0x5A), MAX_WBITS + 16);
    texture_resource_scan_limits limits;
    SECTION("per-file expansion") { limits.max_file_expanded_bytes = 4096; }
    SECTION("global expansion") { limits.max_expanded_bytes = 4096; }
    SECTION("single stream expansion") { limits.max_archive_entry_bytes = 4096; }
    const auto options = dump_options("offline_expansion_budget_fixture");
    const auto result = scan_resource_fixtures({bomb, encoded_resource_fixture(0)}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.expanded_bytes == 4096);
    CHECK(result.compressed_streams == 0);
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline archive entry and nesting limits preserve subsequent files", "[graphics][texture_resources][offline][archive]") {
    auto zipped = zip_resource_fixture({{"one.png", encoded_resource_fixture(0)}, {"two.png", encoded_resource_fixture(0)}});
    texture_resource_scan_limits limits;
    std::size_t packed_images = 1;
    SECTION("entry count") { limits.max_archive_entries_per_file = 1; }
    SECTION("nested depth") {
        limits.max_archive_depth = 1;
        zipped = zip_resource_fixture({{"inner.zip", zipped}});
        packed_images = 0;
    }
    const auto options = dump_options("offline_zip_local_limits_fixture");
    const auto result = scan_resource_fixtures({zipped, encoded_resource_fixture(0)}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.outputs_verified == 1 + packed_images);
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline inflate polls cancellation between bounded output chunks", "[graphics][texture_resources][offline][archive]") {
    const auto bytes = compressed_resource_fixture(std::vector<std::uint8_t>(1024 * 1024, 0x5A), MAX_WBITS);
    const auto options = dump_options("offline_inflate_cancel_fixture");
    std::size_t checks = 0;
    const auto result = scan_resource_fixtures({bytes, encoded_resource_fixture(0)}, options, {}, [&] { return ++checks >= 4; });
    CHECK(result.cancelled);
    CHECK(result.files_read == 1);
    CHECK(result.expanded_bytes <= 64 * 1024);
    CHECK(result.compressed_streams == 0);
    CHECK(result.images_found == 0);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline scan rejects partial checksum-failed zlib output", "[graphics][texture_resources][offline][archive]") {
    auto bytes = compressed_resource_fixture(encoded_resource_fixture(0), MAX_WBITS);
    bytes.back() ^= 1;
    const auto options = dump_options("offline_bad_wrapper_fixture");
    const auto result = scan_resource_fixtures({bytes, encoded_resource_fixture(0)}, options);
    CHECK(result.files_read == 2);
    CHECK(result.compressed_streams == 0);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.archive_errors == 1);
    CHECK(result.expanded_bytes == encoded_resource_fixture(0).size());
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline failed compression probe limits still allow later direct image discovery", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> bytes;
    for (int i = 0; i < 100; ++i) bytes.insert(bytes.end(), {0x78, 0x9C, 0xFF, 0xFF, 0xFF, 0xFF});
    const auto png = encoded_resource_fixture(0);
    bytes.insert(bytes.end(), png.begin(), png.end());
    texture_resource_scan_limits limits;
    limits.max_failed_compressed_probes_per_file = 4;
    const auto options = dump_options("offline_compression_probe_fixture");
    const auto result = scan_resource_fixtures({bytes, png}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.images_found == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.candidates == 2);
    CHECK(result.rejected_signatures == 4);
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline incidental compression headers cannot hide later real packed textures", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> bytes{0xA5};
    for (int i = 0; i < 1607; ++i) bytes.insert(bytes.end(), {0x78, 0x9C, 0xFF, 0xFF, 0xFF, 0xFF});
    const auto png = encoded_resource_fixture(0);
    std::vector<std::uint8_t> packed;
    SECTION("embedded zlib after 1607 false headers") { packed = compressed_resource_fixture(png, MAX_WBITS); }
    SECTION("embedded gzip after 1607 false headers") { packed = compressed_resource_fixture(png, MAX_WBITS + 16); }
    SECTION("ZIP after 1607 false headers") { packed = zip_resource_fixture({{"texture.png", png}}); }
    bytes.insert(bytes.end(), packed.begin(), packed.end());
    texture_resource_scan_limits limits;
    limits.max_compressed_probes_per_file = 1;
    const auto options = dump_options("offline_false_compression_then_texture_fixture");
    const auto result = scan_resource_fixtures({bytes}, options, limits);
    CHECK(result.files_read == 1);
    CHECK(result.images_found == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.rejected_signatures == 1607);
    CHECK(result.expanded_bytes == png.size());
    CHECK(result.files_limited == 0);
    CHECK(result.archive_errors == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline validated stream limits exclude trailing false headers", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    const auto packed = compressed_resource_fixture(png, MAX_WBITS);
    std::vector<std::uint8_t> bytes;
    bool over_limit = false;
    SECTION("exact stream quota then noise") {}
    SECTION("one extra valid stream") { over_limit = true; }
    for (int i = 0; i < (over_limit ? 3 : 2); ++i) bytes.insert(bytes.end(), packed.begin(), packed.end());
    for (int i = 0; i < 1607; ++i) bytes.insert(bytes.end(), {0x78, 0x9C, 0xFF, 0xFF, 0xFF, 0xFF});
    texture_resource_scan_limits limits;
    limits.max_compressed_probes_per_file = 2;
    const auto options = dump_options("offline_validated_compression_quota_fixture");
    const auto result = scan_resource_fixtures({bytes, png}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.compressed_streams == 2);
    CHECK(result.images_found == 3);
    CHECK(result.outputs_verified == 3);
    CHECK(result.rejected_signatures == 1607);
    CHECK(result.files_limited == (over_limit ? 1 : 0));
    CHECK(result.budget_exhausted == over_limit);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline false ZIP headers have bounded directory search work", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> bytes{0xA5};
    for (int i = 0; i < 100; ++i) bytes.insert(bytes.end(), {0x50, 0x4B, 0x03, 0x04});
    const auto png = encoded_resource_fixture(0);
    bytes.insert(bytes.end(), png.begin(), png.end());
    texture_resource_scan_limits limits;
    limits.max_file_input_bytes = bytes.size();
    const auto options = dump_options("offline_false_zip_search_work_fixture");
    const auto result = scan_resource_fixtures({bytes, png}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.images_found == 2);
    CHECK(result.outputs_verified == 2);
    CHECK(result.archives_opened == 0);
    CHECK(result.rejected_signatures > 0);
    CHECK(result.files_limited == 1);
    CHECK(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline ZIP directory search has a shared cross-file work limit", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> bytes{0xA5};
    for (int i = 0; i < 100; ++i) bytes.insert(bytes.end(), {0x50, 0x4B, 0x03, 0x04});
    const auto png = encoded_resource_fixture(0);
    bytes.insert(bytes.end(), png.begin(), png.end());
    texture_resource_scan_limits limits;
    limits.max_input_bytes = bytes.size() * 3;
    const auto options = dump_options("offline_global_zip_search_work_fixture");
    const auto result = scan_resource_fixtures({bytes, bytes, png}, options, limits);
    CHECK(result.files_read == 3);
    CHECK(result.input_bytes < limits.max_input_bytes);
    CHECK(result.images_found == 3);
    CHECK(result.outputs_verified == 3);
    CHECK(result.archives_opened == 0);
    CHECK(result.rejected_signatures > 0);
    CHECK(result.rejected_signatures < 10);
    CHECK(result.files_limited == 2);
    CHECK(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline failed compression probes have a shared cross-file limit", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    std::vector<std::vector<std::uint8_t>> files;
    for (int count : {2, 3, 2}) {
        std::vector<std::uint8_t> bytes{0xA5};
        for (int i = 0; i < count; ++i) bytes.insert(bytes.end(), {0x78, 0x9C, 0xFF, 0xFF, 0xFF, 0xFF});
        bytes.insert(bytes.end(), png.begin(), png.end());
        files.push_back(std::move(bytes));
    }
    files.push_back(png);
    texture_resource_scan_limits limits;
    limits.max_failed_compressed_probes_per_file = 8;
    limits.max_failed_compressed_probes = 5;
    const auto options = dump_options("offline_global_failed_compression_work_fixture");
    const auto result = scan_resource_fixtures(files, options, limits);
    CHECK(result.files_read == 4);
    CHECK(result.images_found == 4);
    CHECK(result.outputs_verified == 4);
    CHECK(result.rejected_signatures == 5);
    CHECK(result.files_limited == 1);
    CHECK(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline stored ZIP aliases consume bounded scan work", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    auto zipped = zip_resource_fixture({{"one.png", png, 0}, {"two.png", png, 0}, {"three.png", png, 0}});
    const std::uint8_t central[]{0x50, 0x4B, 0x01, 0x02};
    auto at = zipped.begin();
    for (int i = 0; i < 3; ++i) {
        at = std::search(at, zipped.end(), std::begin(central), std::end(central));
        REQUIRE(at != zipped.end());
        const auto index = static_cast<std::size_t>(at - zipped.begin());
        set_word(zipped, index + 42, 0); // all directory entries alias the first payload
        at += 4;
    }
    texture_resource_scan_limits limits;
    limits.max_file_expanded_bytes = png.size();
    const auto options = dump_options("offline_zip_alias_budget_fixture");
    const auto result = scan_resource_fixtures({zipped, png}, options, limits);
    CHECK(result.archive_entries == 3);
    CHECK(result.outputs_verified == 2);
    CHECK(result.images_found == 2);
    CHECK(result.expanded_bytes == png.size());
    CHECK(result.budget_exhausted);
    CHECK(result.files_limited == 1);
    CHECK(result.archive_errors == 0);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline failed inflate input work is bounded even without output", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> header{0x1F, 0x8B, 8, 8, 0, 0, 0, 0, 0, 0}; // gzip filename present
    header.insert(header.end(), 256 * 1024, 'x'); // no output while skipping this name
    header.insert(header.end(), {0, 0xFF, 0xFF, 0xFF, 0xFF});
    texture_resource_scan_limits limits;
    limits.max_file_expanded_bytes = 4096;
    const auto options = dump_options("offline_inflate_input_work_fixture");
    const auto result = scan_resource_fixtures({header, encoded_resource_fixture(0)}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.expanded_bytes == 0);
    CHECK(result.compressed_input_bytes == 4096);
    CHECK(result.compressed_streams == 0);
    CHECK(result.outputs_verified == 1);
    CHECK(result.budget_exhausted);
    CHECK(result.archive_errors == 0); // A work limit is distinct from a corrupt archive.
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline reader cap violations cannot block later files", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\game\\bad.bin"), guest_path::from_utf16(u"e:\\game\\good.png")});
    texture_resource_scan_limits limits;
    limits.max_file_input_bytes = 1024;
    std::size_t calls = 0;
    const auto options = dump_options("offline_bad_reader_fixture");
    const auto result = scan_offline_texture_resource_files(plan,
        [&](const guest_path &, std::size_t cap, std::vector<std::uint8_t> &out) {
            if (++calls == 1) out.assign(cap + 1, 0x5A);
            else out = png;
            return true;
        }, options, limits);
    CHECK(calls == 2);
    CHECK(result.read_errors == 1);
    CHECK(result.files_read == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.input_bytes == png.size());
    CHECK(result.files_limited == 1);
    CHECK(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline whole-file ZIP input above 32 MiB remains bounded and decodable", "[graphics][texture_resources][offline][archive]") {
    // Two individually bounded stored members make a real >32 MiB archive;
    // the final texture must remain reachable without relaxing expansion caps.
    const auto png = encoded_resource_fixture(0);
    std::vector<resource_zip_entry> entries;
    entries.push_back({"data0.bin", std::vector<std::uint8_t>(16 * 1024 * 1024, 0), 0});
    entries.push_back({"data1.bin", std::vector<std::uint8_t>(16 * 1024 * 1024, 0), 0});
    entries.push_back({"texture.png", png, 0});
    std::vector<std::vector<std::uint8_t>> files;
    files.push_back(zip_resource_fixture(entries));
    REQUIRE(files[0].size() > 32ull * 1024 * 1024);
    REQUIRE(files[0].size() <= texture_resource_scan_limits{}.max_file_input_bytes);
    const auto options = dump_options("offline_large_zip_fixture");
    const auto result = scan_resource_fixtures(files, options);
    CHECK(result.files_read == 1);
    CHECK(result.input_bytes == files[0].size());
    CHECK(result.archives_opened == 1);
    CHECK(result.archive_entries == 3);
    CHECK(result.outputs_verified == 1);
    CHECK(result.expanded_bytes == 32ull * 1024 * 1024 + png.size());
    CHECK(result.read_errors == 0);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline reader refuses input above 128 MiB without blocking a later texture", "[graphics][texture_resources][offline][archive]") {
    const auto png = encoded_resource_fixture(0);
    const auto plan = make_texture_resource_offline_scan_plan(0xCAFE, true,
        {guest_path::from_utf16(u"e:\\game\\oversized.pak"), guest_path::from_utf16(u"e:\\game\\good.png")});
    const texture_resource_scan_limits limits;
    CHECK(limits.max_file_input_bytes == 128ull * 1024 * 1024);
    CHECK(limits.max_input_bytes == 256ull * 1024 * 1024);
    std::size_t calls = 0, input_limit_refusals = 0;
    const auto options = dump_options("offline_oversized_input_fixture");
    const auto result = scan_offline_texture_resource_files(plan,
        [&](const guest_path &, std::size_t cap, std::vector<std::uint8_t> &out) {
            ++calls;
            // Simulate the VFS size query; never allocate the refused 129 MiB.
            const auto source_size = calls == 1 ? 129ull * 1024 * 1024 : png.size();
            if (source_size > cap) {
                ++input_limit_refusals; // The JNI adapter adds this to files_limited.
                CHECK(out.empty());
                return false;
            }
            out = png;
            return true;
        }, options, limits);
    CHECK(calls == 2);
    CHECK(input_limit_refusals == 1);
    CHECK(result.read_errors == 1);
    CHECK(result.files_read == 1);
    CHECK(result.input_bytes == png.size());
    CHECK(result.outputs_verified == 1);
    common::delete_folder(host_path(options.root));
}

TEST_CASE("Offline malformed container decode attempts consume the RGBA work budget", "[graphics][texture_resources][offline][archive]") {
    std::vector<std::uint8_t> header(128, 0);
    std::memcpy(header.data(), "DDS ", 4);
    set_word(header, 4, 124);
    set_word(header, 12, 4);
    set_word(header, 16, 4);
    set_word(header, 76, 32);
    set_word(header, 80, 4);
    set_word(header, 84, 0x31545844); // supported DXT1, but the required block is absent
    texture_resource_scan_limits limits;
    limits.max_rgba_bytes = 68; // 64-byte declared DDS decode + one 1x1 PNG
    const auto options = dump_options("offline_container_attempt_budget_fixture");
    const auto result = scan_resource_fixtures({header, encoded_resource_fixture(0)}, options, limits);
    CHECK(result.files_read == 2);
    CHECK(result.images_skipped == 1);
    CHECK(result.outputs_verified == 1);
    CHECK(result.rgba_bytes == 68);
    CHECK_FALSE(result.budget_exhausted);
    common::delete_folder(host_path(options.root));
}
