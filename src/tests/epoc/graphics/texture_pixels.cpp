/* Copyright (c) 2026 EKA2L1 Team. SPDX-License-Identifier: GPL-3.0-or-later */
#include <catch2/catch.hpp>
#include <dispatch/libraries/gles_shared/texture_pixels.h>

using namespace eka2l1::dispatch;

TEST_CASE("Texture pack canonical pixels ignore row padding", "[graphics][texture-pack]") {
    const std::uint8_t rgb[] = {1, 2, 3, 0xAA, 4, 5, 6};
    std::vector<std::uint8_t> rgba;
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 2, 0x1907, 0x1401, 4, rgb, sizeof(rgb)));
    REQUIRE(rgba == std::vector<std::uint8_t>{1, 2, 3, 255, 4, 5, 6, 255});
    REQUIRE_FALSE(texture_pixels_to_rgba(rgba, 1, 2, 0x1907, 0x1401, 4, rgb, sizeof(rgb) - 1));
    REQUIRE_FALSE(texture_pixels_to_rgba(rgba, 1, 2, 0x1907, 0x1401, 3, rgb, sizeof(rgb)));
}

TEST_CASE("Texture pack preserves BGRA and legacy channel semantics", "[graphics][texture-pack]") {
    const std::uint8_t pixel[] = {10, 20, 30, 40};
    std::vector<std::uint8_t> rgba;
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x80E1, 0x1401, 1, pixel, 4));
    REQUIRE(rgba == std::vector<std::uint8_t>{30, 20, 10, 40});
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x1906, 0x1401, 1, pixel, 1));
    REQUIRE(rgba == std::vector<std::uint8_t>{0, 0, 0, 10});
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x1909, 0x1401, 1, pixel, 1));
    REQUIRE(rgba == std::vector<std::uint8_t>{10, 10, 10, 255});
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x190A, 0x1401, 1, pixel, 2));
    REQUIRE(rgba == std::vector<std::uint8_t>{10, 10, 10, 20});
}

TEST_CASE("Texture pack decodes guest packed sixteen bit texels", "[graphics][texture-pack]") {
    const std::uint8_t red565[] = {0, 0xF8};
    const std::uint8_t rgba4444[] = {0x3F, 0x12};
    const std::uint8_t red5551[] = {1, 0xF8};
    std::vector<std::uint8_t> rgba;
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x1907, 0x8363, 1, red565, 2));
    REQUIRE(rgba == std::vector<std::uint8_t>{255, 0, 0, 255});
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x1908, 0x8033, 1, rgba4444, 2));
    REQUIRE(rgba == std::vector<std::uint8_t>{17, 34, 51, 255});
    REQUIRE(texture_pixels_to_rgba(rgba, 1, 1, 0x1908, 0x8034, 1, red5551, 2));
    REQUIRE(rgba == std::vector<std::uint8_t>{255, 0, 0, 255});
    REQUIRE_FALSE(texture_pixels_to_rgba(rgba, 1, 1, 0x1907, 0x8033, 1, rgba4444, 2));
}

TEST_CASE("ETC1 compressed subimage validation enforces block bounds and payload size", "[graphics][texture-pack]") {
    REQUIRE(etc1_compressed_subimage_layout(8, 8, 0, 0, 4, 4, 8));
    REQUIRE(etc1_compressed_subimage_layout(6, 5, 4, 4, 2, 1, 8)); // edge blocks may be partial
    REQUIRE(etc1_compressed_subimage_layout(8, 8, 4, 0, 4, 8, 16));
    REQUIRE_FALSE(etc1_compressed_subimage_layout(8, 8, 2, 0, 4, 4, 8)); // offset must be block-aligned
    REQUIRE_FALSE(etc1_compressed_subimage_layout(8, 8, 0, 0, 2, 4, 8)); // partial blocks only at edge
    REQUIRE_FALSE(etc1_compressed_subimage_layout(8, 8, 0, 0, 4, 4, 16)); // exact data size required
    REQUIRE_FALSE(etc1_compressed_subimage_layout(8, 8, 4, 4, 8, 4, 16)); // out of bounds
    REQUIRE_FALSE(etc1_compressed_subimage_layout(0, 8, 0, 0, 4, 4, 8));
}

TEST_CASE("Texture pack subimage updates preserve complete atlas contents", "[graphics][texture-pack]") {
    std::vector<std::uint8_t> image(3 * 2 * 4, 0);
    const std::vector<std::uint8_t> patch{1, 2, 3, 4, 5, 6, 7, 8};
    REQUIRE(patch_texture_rgba(image, 3, 2, 1, 0, 1, 2, patch));
    REQUIRE(std::vector<std::uint8_t>(image.begin() + 4, image.begin() + 8)
        == std::vector<std::uint8_t>{1, 2, 3, 4});
    REQUIRE(std::vector<std::uint8_t>(image.begin() + 16, image.begin() + 20)
        == std::vector<std::uint8_t>{5, 6, 7, 8});
    REQUIRE(image[0] == 0);
    REQUIRE(image[23] == 0);
    REQUIRE_FALSE(patch_texture_rgba(image, 3, 2, 3, 0, 1, 2, patch));
    REQUIRE_FALSE(patch_texture_rgba(image, 3, 2, -1, 0, 1, 2, patch));
    REQUIRE_FALSE(texture_pixels_to_rgba(image, -1, 2, 0x1908, 0x1401, 1, patch.data(), patch.size()));
}

TEST_CASE("Texture pack native byte restoration preserves texels across padded rows", "[graphics][texture-pack]") {
    struct fixture {
        const char *name;
        std::uint32_t format;
        std::vector<std::uint8_t> native;
        std::vector<std::uint8_t> expected_rgba;
    };
    const fixture fixtures[] = {
        {"alpha", 0x1906, {0, 1, 127, 128, 254, 255},
            {0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 127, 0, 0, 0, 128, 0, 0, 0, 254, 0, 0, 0, 255}},
        {"luminance", 0x1909, {0, 1, 127, 128, 254, 255},
            {0, 0, 0, 255, 1, 1, 1, 255, 127, 127, 127, 255,
                128, 128, 128, 255, 254, 254, 254, 255, 255, 255, 255, 255}},
        {"luminance alpha", 0x190A, {0, 255, 17, 0, 64, 128, 127, 1, 254, 63, 255, 254},
            {0, 0, 0, 255, 17, 17, 17, 0, 64, 64, 64, 128,
                127, 127, 127, 1, 254, 254, 254, 63, 255, 255, 255, 254}},
        {"rgb", 0x1907, {0, 255, 17, 64, 128, 3, 255, 1, 127, 254, 63, 0, 5, 11, 241, 42, 99, 150},
            {0, 255, 17, 255, 64, 128, 3, 255, 255, 1, 127, 255,
                254, 63, 0, 255, 5, 11, 241, 255, 42, 99, 150, 255}},
        {"rgba", 0x1908, {0, 255, 17, 0, 64, 128, 3, 255, 255, 1, 127, 63,
                254, 63, 0, 128, 5, 11, 241, 1, 42, 99, 150, 254},
            {0, 255, 17, 0, 64, 128, 3, 255, 255, 1, 127, 63,
                254, 63, 0, 128, 5, 11, 241, 1, 42, 99, 150, 254}},
        {"bgra", 0x80E1, {17, 255, 0, 0, 3, 128, 64, 255, 127, 1, 255, 63,
                0, 63, 254, 128, 241, 11, 5, 1, 150, 99, 42, 254},
            {0, 255, 17, 0, 64, 128, 3, 255, 255, 1, 127, 63,
                254, 63, 0, 128, 5, 11, 241, 1, 42, 99, 150, 254}}
    };
    for (const auto &sample : fixtures) {
        for (const std::uint32_t alignment : {1u, 2u, 4u, 8u}) {
            CAPTURE(sample.name, alignment);
            // Three texels per row force different padding for A/L/LA/RGB/RGBA.
            const auto row_bytes = sample.native.size() / 2;
            const auto stride = (row_bytes + alignment - 1) / alignment * alignment;
            std::vector<std::uint8_t> padded(stride + row_bytes, 0xDA);
            std::copy_n(sample.native.data(), row_bytes, padded.data());
            std::copy_n(sample.native.data() + row_bytes, row_bytes, padded.data() + stride);
            std::vector<std::uint8_t> canonical, restored, sampled;
            REQUIRE(texture_pixels_to_rgba(canonical, 3, 2, sample.format, 0x1401,
                alignment, padded.data(), padded.size()));
            REQUIRE(canonical == sample.expected_rgba);
            REQUIRE(texture_pixels_from_rgba(restored, canonical, sample.format));
            REQUIRE(restored == sample.native);
            REQUIRE(texture_pixels_to_rgba(sampled, 3, 2, sample.format, 0x1401,
                1, restored.data(), restored.size()));
            REQUIRE(sampled == sample.expected_rgba);
        }
    }
}

TEST_CASE("Texture pack native restoration preserves packed guest expansion exactly", "[graphics][texture-pack]") {
    struct fixture {
        const char *name;
        std::uint32_t format;
        std::uint32_t type;
        std::vector<std::uint16_t> packed;
        std::vector<std::uint8_t> expected_native_bytes;
        std::vector<std::uint8_t> expected_rgba;
    };
    const fixture fixtures[] = {
        {"rgb565", 0x1907, 0x8363, {0x0000, 0xFFFF, 0xF800, 0x07E0, 0x001F, 0x8C71},
            {0, 0, 0, 255, 255, 255, 255, 0, 0, 0, 255, 0, 0, 0, 255, 140, 142, 140},
            {0, 0, 0, 255, 255, 255, 255, 255, 255, 0, 0, 255,
                0, 255, 0, 255, 0, 0, 255, 255, 140, 142, 140, 255}},
        {"rgba4444", 0x1908, 0x8033, {0x0000, 0xFFFF, 0x1234, 0xA5F0, 0xFEDC, 0x8001},
            {0, 0, 0, 0, 255, 255, 255, 255, 17, 34, 51, 68,
                170, 85, 255, 0, 255, 238, 221, 204, 136, 0, 0, 17},
            {0, 0, 0, 0, 255, 255, 255, 255, 17, 34, 51, 68,
                170, 85, 255, 0, 255, 238, 221, 204, 136, 0, 0, 17}},
        {"rgba5551", 0x1908, 0x8034, {0x0000, 0xFFFF, 0xF801, 0x07C0, 0x003F, 0x8C63},
            {0, 0, 0, 0, 255, 255, 255, 255, 255, 0, 0, 255,
                0, 255, 0, 0, 0, 0, 255, 255, 140, 140, 140, 255},
            {0, 0, 0, 0, 255, 255, 255, 255, 255, 0, 0, 255,
                0, 255, 0, 0, 0, 0, 255, 255, 140, 140, 140, 255}}
    };
    for (const auto &sample : fixtures) {
        CAPTURE(sample.name);
        // Guest words are little endian, including on hosts with a different native byte order.
        // Two padded rows also catch an accidental interpretation of the restored bytes as packed words.
        std::vector<std::uint8_t> guest(14, 0xDA);
        for (std::size_t pixel = 0; pixel < sample.packed.size(); ++pixel) {
            const auto offset = (pixel / 3) * 8 + (pixel % 3) * 2;
            guest[offset] = static_cast<std::uint8_t>(sample.packed[pixel]);
            guest[offset + 1] = static_cast<std::uint8_t>(sample.packed[pixel] >> 8);
        }
        std::vector<std::uint8_t> canonical, restored, sampled;
        REQUIRE(texture_pixels_to_rgba(canonical, 3, 2, sample.format, sample.type,
            8, guest.data(), guest.size()));
        REQUIRE(canonical == sample.expected_rgba);
        REQUIRE(texture_pixels_from_rgba(restored, canonical, sample.format));
        REQUIRE(restored == sample.expected_native_bytes);
        // Native recovery uploads expanded values as bytes; the sampled RGBA values must be unchanged.
        REQUIRE(texture_pixels_to_rgba(sampled, 3, 2, sample.format, 0x1401,
            1, restored.data(), restored.size()));
        REQUIRE(sampled == sample.expected_rgba);
    }
}

TEST_CASE("Texture pack native restoration retains untouched luminance alpha texels after a patch", "[graphics][texture-pack]") {
    const std::uint8_t original[] = {10, 255, 20, 0, 30, 64, 40, 128};
    const std::uint8_t update[] = {99, 17};
    std::vector<std::uint8_t> canonical, patch, restored, sampled;
    REQUIRE(texture_pixels_to_rgba(canonical, 2, 2, 0x190A, 0x1401, 1, original, sizeof(original)));
    REQUIRE(texture_pixels_to_rgba(patch, 1, 1, 0x190A, 0x1401, 1, update, sizeof(update)));
    REQUIRE(patch_texture_rgba(canonical, 2, 2, 1, 0, 1, 1, patch));
    REQUIRE(texture_pixels_from_rgba(restored, canonical, 0x190A));
    REQUIRE(restored == std::vector<std::uint8_t>{10, 255, 99, 17, 30, 64, 40, 128});
    REQUIRE(texture_pixels_to_rgba(sampled, 2, 2, 0x190A, 0x1401, 1, restored.data(), restored.size()));
    REQUIRE(sampled == std::vector<std::uint8_t>{10, 10, 10, 255, 99, 99, 99, 17,
        30, 30, 30, 64, 40, 40, 40, 128});
}

TEST_CASE("Texture pack native restoration rejects incomplete canonical texels and unsupported formats", "[graphics][texture-pack]") {
    std::vector<std::uint8_t> restored;
    for (const auto size : {0u, 1u, 2u, 3u, 5u, 6u, 7u}) {
        CAPTURE(size);
        REQUIRE_FALSE(texture_pixels_from_rgba(restored, std::vector<std::uint8_t>(size, 42), 0x1908));
    }
    const std::vector<std::uint8_t> rgba{1, 2, 3, 4};
    REQUIRE_FALSE(texture_pixels_from_rgba(restored, rgba, 0));
    REQUIRE_FALSE(texture_pixels_from_rgba(restored, rgba, 0x1902)); // GL_DEPTH_COMPONENT
}
