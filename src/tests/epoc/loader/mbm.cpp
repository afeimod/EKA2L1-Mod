/*
 * Copyright (c) 2019 EKA2L1 Team.
 * 
 * This file is part of EKA2L1 project 
 * (see bentokun.github.com/EKA2L1).
 * 
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

#include <catch2/catch.hpp>
#include <loader/mbm.h>

#include <common/buffer.h>

#include <cstring>
#include <fstream>
#include <sstream>
#include <vector>

using namespace eka2l1;

namespace {
    void put_u32(std::vector<std::uint8_t> &data, const std::size_t offset, const std::uint32_t value) {
        if (data.size() < offset + sizeof(value)) {
            data.resize(offset + sizeof(value), 0);
        }

        std::memcpy(data.data() + offset, &value, sizeof(value));
    }

    std::vector<std::uint8_t> make_two_bitmap_mbm() {
        // Direct-file MBM: 20-byte MBM header, two 44-byte bitmaps, then the
        // count/offset trailer at the end of the file.
        constexpr std::size_t first_offset = 20;
        constexpr std::size_t second_offset = first_offset + 40 + 4;
        constexpr std::size_t trailer_offset = second_offset + 40 + 4;
        constexpr std::size_t file_size = trailer_offset + 4 + 2 * 4;
        std::vector<std::uint8_t> data(file_size, 0);

        put_u32(data, 0, 0x10000037);
        put_u32(data, 4, 0x10000042);
        put_u32(data, 8, 0);
        put_u32(data, 12, 0);
        put_u32(data, 16, static_cast<std::uint32_t>(trailer_offset));
        put_u32(data, trailer_offset, 2);
        put_u32(data, trailer_offset + 4, static_cast<std::uint32_t>(first_offset));
        put_u32(data, trailer_offset + 8, static_cast<std::uint32_t>(second_offset));

        for (const std::size_t offset : { first_offset, second_offset }) {
            put_u32(data, offset + 0, 44); // Header plus four payload bytes.
            put_u32(data, offset + 4, 40);
            put_u32(data, offset + 24, 8); // bpp
        }

        const std::uint8_t first_payload[] = { 0x10, 0x11, 0x12, 0x13 };
        const std::uint8_t second_payload[] = { 0x20, 0x21, 0x22, 0x23 };
        std::memcpy(data.data() + first_offset + 40, first_payload, sizeof(first_payload));
        std::memcpy(data.data() + second_offset + 40, second_payload, sizeof(second_payload));
        return data;
    }

    std::vector<std::uint8_t> make_rom_with_bad_neighbor() {
        constexpr std::size_t first_offset = 16;
        constexpr std::size_t second_offset = 84;
        constexpr std::size_t file_size = 152;
        std::vector<std::uint8_t> data(file_size, 0);

        put_u32(data, 0, 0x10000041);
        put_u32(data, 4, 2);
        put_u32(data, 8, first_offset);
        put_u32(data, 12, second_offset);

        // CBitwiseBitmap prefix followed by a valid 40-byte bitmap header.
        put_u32(data, first_offset + 0, 0x10000040);
        put_u32(data, first_offset + 4, 1);
        put_u32(data, first_offset + 16, 8);
        put_u32(data, first_offset + 20, 45);
        put_u32(data, first_offset + 24, 40);
        put_u32(data, first_offset + 44, 8);
        const std::uint8_t first_payload[] = { 0x31, 0x32, 0x33, 0x34, 0x35 };
        std::memcpy(data.data() + 76, first_payload, sizeof(first_payload));

        // The second header is intentionally malformed; it is not requested.
        put_u32(data, second_offset + 0, 0x10000040);
        put_u32(data, second_offset + 20, 4);
        put_u32(data, second_offset + 24, 40);
        return data;
    }

    std::vector<std::uint8_t> make_single_bitmap_mbm(const std::uint32_t bitmap_size,
        const std::uint32_t header_len, const std::size_t file_size = 72) {
        constexpr std::size_t bitmap_offset = 20;
        constexpr std::size_t trailer_offset = 64;
        std::vector<std::uint8_t> data(file_size, 0);
        put_u32(data, 0, 0x10000037);
        put_u32(data, 4, 0x10000042);
        put_u32(data, 12, 0);
        put_u32(data, 16, trailer_offset);
        put_u32(data, trailer_offset, 1);
        put_u32(data, trailer_offset + 4, bitmap_offset);
        put_u32(data, bitmap_offset + 0, bitmap_size);
        put_u32(data, bitmap_offset + 4, header_len);
        return data;
    }
}

/**
 * Try to read headers from a MBM file. Test its results. 
 */
TEST_CASE("mbm_header_trailer_and_single_headers", "mbm_file") {
    std::ifstream fi("loaderassets/face.mbm", std::ios::binary);
    REQUIRE(!fi.bad());
    REQUIRE(!fi.fail());

    std::vector<std::uint8_t> data;

    fi.seekg(0, std::ios::end);
    const std::uint64_t fsize = fi.tellg();

    data.resize(fsize);
    fi.seekg(0, std::ios::beg);

    fi.read(reinterpret_cast<char *>(&data[0]), data.size());

    common::ro_buf_stream stream(&data[0], data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(mbmf.trailer.count == 1);
    REQUIRE(mbmf.trailer.sbm_offsets[0] == 20);

    REQUIRE(mbmf.sbm_headers[0].bitmap_size == 3545);
    REQUIRE(mbmf.sbm_headers[0].bit_per_pixels == 24);
}

/**
 * A client can ask for a bitmap index the file does not have. The header read
 * must skip it rather than index the trailer out of bounds.
 */
TEST_CASE("mbm_out_of_range_index_is_skipped", "mbm_file") {
    std::ifstream fi("loaderassets/face.mbm", std::ios::binary);
    REQUIRE(!fi.bad());
    REQUIRE(!fi.fail());

    std::vector<std::uint8_t> data;

    fi.seekg(0, std::ios::end);
    const std::uint64_t fsize = fi.tellg();

    data.resize(fsize);
    fi.seekg(0, std::ios::beg);

    fi.read(reinterpret_cast<char *>(&data[0]), data.size());

    common::ro_buf_stream stream(&data[0], data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));

    // face.mbm holds a single bitmap, so index 1 is one past the end.
    mbmf.index_to_loads = { 1 };

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(mbmf.trailer.count == 1);
    REQUIRE(!mbmf.is_header_loaded(1));
}


TEST_CASE("mbm_rejects_bitmap_size_smaller_than_header", "mbm_file") {
    std::vector<std::uint8_t> data = make_single_bitmap_mbm(4, 40);
    common::ro_buf_stream stream(data.data(), data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));

    REQUIRE(!mbmf.do_read_headers());
}

TEST_CASE("mbm_rejects_trailer_count_and_offsets_outside_file", "mbm_file") {
    {
        std::vector<std::uint8_t> data = make_single_bitmap_mbm(44, 40);
        put_u32(data, 16, 0x10000);
        common::ro_buf_stream stream(data.data(), data.size());
        loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));
        REQUIRE(!mbmf.do_read_headers());
    }

    {
        std::vector<std::uint8_t> data = make_single_bitmap_mbm(44, 40);
        put_u32(data, 20, 0xFFFFFFFFu);
        common::ro_buf_stream stream(data.data(), data.size());
        loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));
        REQUIRE(!mbmf.do_read_headers());
    }
}

TEST_CASE("mbm_selected_multi_index_raw_reads_are_bounded", "mbm_file") {
    std::vector<std::uint8_t> data = make_two_bitmap_mbm();
    common::ro_buf_stream stream(data.data(), data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));
    mbmf.index_to_loads = { 1 };

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(!mbmf.is_header_loaded(0));
    REQUIRE(mbmf.is_header_loaded(1));

    std::uint8_t pixels[4] = {};
    std::size_t pixels_size = sizeof(pixels);
    REQUIRE(mbmf.read_single_bitmap_raw(1, pixels, pixels_size));
    REQUIRE(pixels_size == sizeof(pixels));
    const std::uint8_t expected[] = { 0x20, 0x21, 0x22, 0x23 };
    REQUIRE(std::memcmp(pixels, expected, sizeof(expected)) == 0);

    std::size_t required_size = 0;
    REQUIRE(mbmf.read_single_bitmap_raw(1, nullptr, required_size));
    REQUIRE(required_size == sizeof(expected));
    REQUIRE(!mbmf.read_single_bitmap_raw(0, pixels, pixels_size));
}

TEST_CASE("mbm_requested_index_ignores_bad_unrequested_offset", "mbm_file") {
    std::vector<std::uint8_t> data = make_two_bitmap_mbm();
    // Keep index zero valid while making the unrequested neighbor unusable.
    put_u32(data, 116, 0xFFFFFFFFu);

    common::ro_buf_stream stream(data.data(), data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));
    mbmf.index_to_loads = { 0 };

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(mbmf.is_header_loaded(0));
    REQUIRE(!mbmf.is_header_loaded(1));

    std::uint8_t pixels[4] = {};
    std::size_t pixels_size = sizeof(pixels);
    REQUIRE(mbmf.read_single_bitmap_raw(0, pixels, pixels_size));
    const std::uint8_t expected[] = { 0x10, 0x11, 0x12, 0x13 };
    REQUIRE(std::memcmp(pixels, expected, sizeof(expected)) == 0);
}

TEST_CASE("mbm_selected_rom_index_ignores_bad_neighbor_header", "mbm_file") {
    std::vector<std::uint8_t> data = make_rom_with_bad_neighbor();
    common::ro_buf_stream stream(data.data(), data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));
    mbmf.index_to_loads = { 0 };

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(mbmf.is_header_loaded(0));
    REQUIRE(!mbmf.is_header_loaded(1));

    std::uint8_t pixels[5] = {};
    std::size_t pixels_size = sizeof(pixels);
    REQUIRE(mbmf.read_single_bitmap_raw(0, pixels, pixels_size));
    const std::uint8_t expected[] = { 0x31, 0x32, 0x33, 0x34, 0x35 };
    REQUIRE(std::memcmp(pixels, expected, sizeof(expected)) == 0);
}

TEST_CASE("mbm_rom_image_rle_bitmap", "mbm_file") {
    const std::uint8_t rle[] = { 0x02, 0xAB, 0xFE, 0x12, 0x34 };

    std::vector<std::uint32_t> words = {
        0x10000041, 1, 12,                                       // UID, count, bitmap offset
        0x10000040, 1, 0, 0, 8,                                  // CBitwiseBitmap prefix, byte width 8
        0x28 + sizeof(rle), 0x28, 5, 1, 0, 0, 8, 1, 0, 51,       // SEpocBitmapHeader
        0xFFFFFFFF, 0x44                                         // spare, data offset
    };

    std::vector<std::uint8_t> data(words.size() * 4 + sizeof(rle));
    std::memcpy(data.data(), words.data(), words.size() * 4);
    std::memcpy(data.data() + words.size() * 4, rle, sizeof(rle));

    common::ro_buf_stream stream(&data[0], data.size());
    loader::mbm_file mbmf(reinterpret_cast<common::ro_stream *>(&stream));

    REQUIRE(mbmf.do_read_headers());
    REQUIRE(mbmf.sbm_headers[0].compression == 1);

    std::uint8_t pixels[5] = {};
    std::size_t pixels_size = sizeof(pixels);

    REQUIRE(mbmf.read_single_bitmap(0, pixels, pixels_size));
    REQUIRE(pixels_size == 5);

    const std::uint8_t expected[] = { 0xAB, 0xAB, 0xAB, 0x12, 0x34 };
    REQUIRE(std::memcmp(pixels, expected, sizeof(expected)) == 0);
}
