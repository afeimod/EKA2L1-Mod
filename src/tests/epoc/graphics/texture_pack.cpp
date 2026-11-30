// Copyright (c) 2026 EKA2L1 Team.
// SPDX-License-Identifier: GPL-2.0-or-later

#include <catch2/catch.hpp>
#include <drivers/graphics/texture_pack.h>
#include <common/fileutils.h>

#include <fstream>
#include <iterator>
#include <string>
#include <vector>

namespace {
    using eka2l1::host_path;
    using eka2l1::common::dir_entry;

    std::vector<host_path> children(const host_path &directory) {
        std::vector<host_path> result;
        auto iterator = eka2l1::common::make_directory_iterator(directory, "");
        if (!iterator || !iterator->is_valid()) {
            return result;
        }
        dir_entry entry{};
        while (iterator->next_entry(entry) == 0) {
            if (entry.name != "." && entry.name != "..") {
                result.push_back(directory / entry.name);
            }
        }
        return result;
    }

    std::uint32_t png_crc32(const std::uint8_t *bytes, std::size_t size) {
        std::uint32_t crc = 0xFFFFFFFFu;
        for (std::size_t i = 0; i < size; ++i) {
            crc ^= bytes[i];
            for (int bit = 0; bit < 8; ++bit) {
                crc = (crc >> 1) ^ ((crc & 1) ? 0xEDB88320u : 0u);
            }
        }
        return ~crc;
    }

    void append_be32(std::vector<std::uint8_t> &bytes, std::uint32_t value) {
        bytes.push_back(static_cast<std::uint8_t>(value >> 24));
        bytes.push_back(static_cast<std::uint8_t>(value >> 16));
        bytes.push_back(static_cast<std::uint8_t>(value >> 8));
        bytes.push_back(static_cast<std::uint8_t>(value));
    }

    void append_chunk(std::vector<std::uint8_t> &png, const char type[4],
        const std::vector<std::uint8_t> &data) {
        append_be32(png, static_cast<std::uint32_t>(data.size()));
        const std::size_t crc_start = png.size();
        png.insert(png.end(), type, type + 4);
        png.insert(png.end(), data.begin(), data.end());
        append_be32(png, png_crc32(png.data() + crc_start, png.size() - crc_start));
    }

    std::uint32_t adler32(const std::vector<std::uint8_t> &data) {
        constexpr std::uint32_t modulus = 65521;
        std::uint32_t a = 1;
        std::uint32_t b = 0;
        for (const std::uint8_t byte : data) {
            a = (a + byte) % modulus;
            b = (b + a) % modulus;
        }
        return (b << 16) | a;
    }

    std::vector<std::uint8_t> png_header(int width, int height) {
        const std::uint8_t signature[]{ 137, 80, 78, 71, 13, 10, 26, 10 };
        std::vector<std::uint8_t> png(signature, signature + sizeof(signature));
        std::vector<std::uint8_t> ihdr;
        append_be32(ihdr, static_cast<std::uint32_t>(width));
        append_be32(ihdr, static_cast<std::uint32_t>(height));
        ihdr.insert(ihdr.end(), { 8, 6, 0, 0, 0 });
        append_chunk(png, "IHDR", ihdr);
        return png;
    }

    bool write_rgba_png(const host_path &path, int width, int height,
        const std::vector<std::uint8_t> &rgba) {
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192
            || rgba.size() != static_cast<std::size_t>(width) * height * 4
            || rgba.size() + static_cast<std::size_t>(height) > 65535) {
            return false;
        }
        std::vector<std::uint8_t> raw;
        raw.reserve(rgba.size() + static_cast<std::size_t>(height));
        for (int y = 0; y < height; ++y) {
            raw.push_back(0); // PNG filter: none
            const auto row = rgba.begin() + static_cast<std::size_t>(y) * width * 4;
            raw.insert(raw.end(), row, row + static_cast<std::size_t>(width) * 4);
        }

        // One final uncompressed DEFLATE block wrapped in a zlib stream.
        std::vector<std::uint8_t> compressed{ 0x78, 0x01, 0x01 };
        const auto length = static_cast<std::uint16_t>(raw.size());
        const auto inverse_length = static_cast<std::uint16_t>(~length);
        compressed.push_back(static_cast<std::uint8_t>(length));
        compressed.push_back(static_cast<std::uint8_t>(length >> 8));
        compressed.push_back(static_cast<std::uint8_t>(inverse_length));
        compressed.push_back(static_cast<std::uint8_t>(inverse_length >> 8));
        compressed.insert(compressed.end(), raw.begin(), raw.end());
        const auto adler = adler32(raw);
        append_be32(compressed, adler);

        auto png = png_header(width, height);
        append_chunk(png, "IDAT", compressed);
        append_chunk(png, "IEND", {});
        std::ofstream file(path.c_str(), std::ios::binary | std::ios::trunc);
        file.write(reinterpret_cast<const char *>(png.data()),
            static_cast<std::streamsize>(png.size()));
        return file.good();
    }

    bool write_header_only_png(const host_path &path, int width, int height) {
        auto png = png_header(width, height);
        append_chunk(png, "IEND", {});
        std::ofstream file(path.c_str(), std::ios::binary | std::ios::trunc);
        file.write(reinterpret_cast<const char *>(png.data()),
            static_cast<std::streamsize>(png.size()));
        return file.good();
    }
}

TEST_CASE("Texture pack filenames are stable and path-safe", "[graphics][texture_pack]") {
    CHECK(eka2l1::drivers::texture_pack_filename("gles/2d", 1, 2, 4,
        0x0123456789ABCDEFULL) == "gles_2d_2x4_m1_0123456789ABCDEF.png");
    CHECK(eka2l1::drivers::texture_pack_filename("", 0, 1, 1, 0).find("texture_") == 0);
}

TEST_CASE("Texture pack dump deduplicates and replacement decodes PNG", "[graphics][texture_pack]") {
    const host_path root("texture_pack_manager_fixture");
    eka2l1::common::delete_folder(root);

    const std::vector<std::uint8_t> rgba{ 255, 0, 17, 128 };
    eka2l1::drivers::texture_pack_manager manager;
    eka2l1::drivers::texture_pack_options dump_options;
    dump_options.dump = true;
    dump_options.root = root.utf8();

    CHECK_FALSE(manager.process(0, dump_options, "fbs", 0, 1, 1, rgba.data()));
    CHECK_FALSE(manager.process(0xCAFE, dump_options, "fbs", 0, 1, 1, nullptr));
    CHECK_FALSE(manager.process(0xCAFE, dump_options, "fbs", 0, 1, 1, rgba.data()));

    const host_path dump_directory = root / "0000CAFE" / "dump";
    const auto dumped = children(dump_directory);
    REQUIRE(dumped.size() == 1);
    CHECK(dumped.front().extension() == ".png");

    // A second identical call is a cache hit and cannot create another file.
    CHECK_FALSE(manager.process(0xCAFE, dump_options, "fbs", 0, 1, 1, rgba.data()));
    CHECK(children(dump_directory).size() == 1);

    const host_path replacement_directory = root / "0000CAFE" / "replacements";
    eka2l1::common::create_directories(replacement_directory);
    REQUIRE(eka2l1::common::copy_file(dumped.front(), replacement_directory / dumped.front().filename(), true));

    eka2l1::drivers::texture_pack_options replace_options = dump_options;
    replace_options.dump = false;
    replace_options.replace = true;
    const auto replacement = manager.process(0xCAFE, replace_options, "fbs", 0, 1, 1, rgba.data());
    REQUIRE(replacement);
    CHECK(replacement->width == 1);
    CHECK(replacement->height == 1);
    CHECK(replacement->rgba == rgba);

    // Corrupt files are safe misses and are negatively cached.
    {
        std::ofstream corrupt((replacement_directory / dumped.front().filename()).c_str(),
            std::ios::binary | std::ios::trunc);
        corrupt << "not a png";
    }
    manager.clear();
    CHECK_FALSE(manager.process(0xCAFE, replace_options, "fbs", 0, 1, 1, rgba.data()));

    {
        std::ofstream existing(dumped.front().c_str(), std::ios::binary | std::ios::trunc);
        existing << "keep-existing";
    }
    manager.clear();
    CHECK_FALSE(manager.process(0xCAFE, dump_options, "fbs", 0, 1, 1, rgba.data()));
    std::ifstream preserved_file(dumped.front().c_str(), std::ios::binary);
    const std::string preserved((std::istreambuf_iterator<char>(preserved_file)),
        std::istreambuf_iterator<char>());
    CHECK(preserved == "keep-existing");
    eka2l1::common::delete_folder(root);
}

TEST_CASE("Texture pack accepts exact integer scaling and rejects invalid PNG sizes", "[graphics][texture_pack]") {
    const host_path root("texture_pack_scale_fixture");
    eka2l1::common::delete_folder(root);
    const std::vector<std::uint8_t> source_rgba{
        1, 2, 3, 255, 4, 5, 6, 255,
        7, 8, 9, 255, 10, 11, 12, 255
    };
    eka2l1::drivers::texture_pack_manager manager;
    eka2l1::drivers::texture_pack_options options;
    options.root = root.utf8();
    options.dump = true;

    CHECK_FALSE(manager.process(0x10203040, options, "fbs", 0, 2, 2, source_rgba.data()));
    const auto dumped = children(root / "10203040" / "dump");
    REQUIRE(dumped.size() == 1);
    const host_path replacement_path = root / "10203040" / "replacements" / dumped.front().filename();
    eka2l1::common::create_directories(replacement_path.parent());
    options.dump = false;
    options.replace = true;

    std::vector<std::uint8_t> hd_pixels;
    for (int pixel = 0; pixel < 16; ++pixel) {
        hd_pixels.insert(hd_pixels.end(), { 31, 127, 223, 255 });
    }
    REQUIRE(write_rgba_png(replacement_path, 4, 4, hd_pixels));
    const auto replacement = manager.process(0x10203040, options, "fbs", 0, 2, 2,
        source_rgba.data());
    REQUIRE(replacement);
    CHECK(replacement->width == 4);
    CHECK(replacement->height == 4);
    CHECK(replacement->rgba == hd_pixels);

    const std::vector<std::pair<std::pair<int, int>, std::vector<std::uint8_t>>> invalid_sizes{
        { { 2, 4 }, std::vector<std::uint8_t>(2 * 4 * 4, 77) }, // aspect ratio mismatch
        { { 1, 1 }, std::vector<std::uint8_t>(1 * 1 * 4, 77) }, // downscale
        { { 3, 3 }, std::vector<std::uint8_t>(3 * 3 * 4, 77) }  // non-integer scale
    };
    for (const auto &candidate : invalid_sizes) {
        REQUIRE(write_rgba_png(replacement_path, candidate.first.first,
            candidate.first.second, candidate.second));
        manager.clear();
        CHECK_FALSE(manager.process(0x10203040, options, "fbs", 0, 2, 2,
            source_rgba.data()));
    }

    REQUIRE(write_header_only_png(replacement_path, 16384, 16384));
    manager.clear();
    CHECK_FALSE(manager.process(0x10203040, options, "fbs", 0, 2, 2,
        source_rgba.data()));

    const std::uint8_t gif[] = {
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x00, 0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00,
        0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3B
    };
    {
        std::ofstream disguised_gif(replacement_path.c_str(), std::ios::binary | std::ios::trunc);
        disguised_gif.write(reinterpret_cast<const char *>(gif), sizeof(gif));
    }
    manager.clear();
    CHECK_FALSE(manager.process(0x10203040, options, "fbs", 0, 2, 2,
        source_rgba.data()));
    eka2l1::common::delete_folder(root);
}

TEST_CASE("Texture pack settings and UID changes isolate cache entries", "[graphics][texture_pack]") {
    const host_path root("texture_pack_manager_isolation_fixture");
    const host_path other_root("texture_pack_manager_root_fixture");
    eka2l1::common::delete_folder(root);
    eka2l1::common::delete_folder(other_root);
    const std::vector<std::uint8_t> rgba{ 1, 2, 3, 4 };
    eka2l1::drivers::texture_pack_manager manager;
    eka2l1::drivers::texture_pack_options options;
    options.dump = true;
    options.root = root.utf8();

    manager.process(1, options, "gles2d", 2, 1, 1, rgba.data());
    manager.process(2, options, "gles2d", 2, 1, 1, rgba.data());
    CHECK(eka2l1::common::exists(root / "00000001" / "dump"));
    CHECK(eka2l1::common::exists(root / "00000002" / "dump"));

    // Switching roots creates an independent UID directory and invalidates
    // settings-dependent negative cache entries.
    options.root = other_root.utf8();
    manager.process(1, options, "gles2d", 2, 1, 1, rgba.data());
    const auto other_dump = children(other_root / "00000001" / "dump");
    REQUIRE(other_dump.size() == 1);
    const host_path other_replacement = other_root / "00000001" / "replacements" / other_dump.front().filename();
    eka2l1::common::create_directories(other_replacement.parent());
    REQUIRE(eka2l1::common::copy_file(other_dump.front(), other_replacement, true));

    options.dump = false;
    options.replace = true;
    REQUIRE(manager.process(1, options, "gles2d", 2, 1, 1, rgba.data()));

    options.root = root.utf8();
    CHECK_FALSE(manager.process(1, options, "gles2d", 2, 1, 1, rgba.data()));
    const auto root_dump = children(root / "00000001" / "dump");
    REQUIRE(root_dump.size() == 1);
    const host_path root_replacement = root / "00000001" / "replacements" / root_dump.front().filename();
    eka2l1::common::create_directories(root_replacement.parent());
    REQUIRE(eka2l1::common::copy_file(other_dump.front(), root_replacement, true));
    // Missing replacements are negative-cached until a configuration change.
    CHECK_FALSE(manager.process(1, options, "gles2d", 2, 1, 1, rgba.data()));
    options.root = other_root.utf8();
    REQUIRE(manager.process(1, options, "gles2d", 2, 1, 1, rgba.data()));
    options.root = root.utf8();
    REQUIRE(manager.process(1, options, "gles2d", 2, 1, 1, rgba.data()));

    manager.clear();
    eka2l1::common::delete_folder(root);
    eka2l1::common::delete_folder(other_root);
}
