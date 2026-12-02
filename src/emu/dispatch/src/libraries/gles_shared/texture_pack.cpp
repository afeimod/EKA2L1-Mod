/* Copyright (c) 2026 EKA2L1 Team. SPDX-License-Identifier: GPL-3.0-or-later */
#include <dispatch/libraries/gles_shared/def.h>
#include <dispatch/libraries/gles_shared/texture_pixels.h>
#include <dispatch/libraries/gles_shared/utils.h>
#include <config/app_settings.h>
#include <config/config.h>
#include <kernel/kernel.h>
#include <kernel/process.h>
#include <system/epoc.h>
#include <drivers/graphics/graphics.h>
#include <common/log.h>

#include <atomic>
#include <cstring>
#include <new>

// The decoders are already linked by the graphics backend on all supported platforms.
void decompressBlockETC2(unsigned int, unsigned int, std::uint8_t *, int, int, int, int);
std::uint32_t PVRTDecompressPVRTC(const void *, std::uint32_t, std::uint32_t, std::uint32_t, std::uint32_t, std::uint8_t *);

namespace eka2l1::dispatch {
    namespace {
        constexpr std::size_t source_budget = 64 * 1024 * 1024;
        std::atomic<std::size_t> source_bytes{0};

        bool cube_face_target(std::uint32_t target) {
            return target >= GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU
                && target <= GL_TEXTURE_CUBE_MAP_NEGATIVE_Z_EMU;
        }

        const char *texture_source_name(std::uint32_t target) {
            switch (target) {
            case GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU: return "gles_cube_px";
            case GL_TEXTURE_CUBE_MAP_NEGATIVE_X_EMU: return "gles_cube_nx";
            case GL_TEXTURE_CUBE_MAP_POSITIVE_Y_EMU: return "gles_cube_py";
            case GL_TEXTURE_CUBE_MAP_NEGATIVE_Y_EMU: return "gles_cube_ny";
            case GL_TEXTURE_CUBE_MAP_POSITIVE_Z_EMU: return "gles_cube_pz";
            case GL_TEXTURE_CUBE_MAP_NEGATIVE_Z_EMU: return "gles_cube_nz";
            default: return "gles";
            }
        }

        std::shared_ptr<std::vector<std::uint8_t>> retain_source_coverage(int width, int height) {
            if (width <= 0 || height <= 0) return {};
            const std::size_t pixels = static_cast<std::size_t>(width) * height;
            const std::size_t bytes = pixels / 8 + ((pixels % 8) != 0);
            if (!bytes || bytes > source_budget) return {};
            const auto previous = source_bytes.fetch_add(bytes);
            if (previous > source_budget - bytes) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
            try {
                auto *storage = new std::vector<std::uint8_t>(bytes, 0);
                return std::shared_ptr<std::vector<std::uint8_t>>(storage, [bytes](auto *ptr) {
                    delete ptr;
                    source_bytes.fetch_sub(bytes);
                });
            } catch (...) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
        }

        bool mark_source_coverage(std::vector<std::uint8_t> &coverage, int image_width,
            int image_height, int x, int y, int width, int height) {
            if (image_width <= 0 || image_height <= 0 || x < 0 || y < 0 || width <= 0 || height <= 0
                || x > image_width || y > image_height || width > image_width - x
                || height > image_height - y) return false;
            for (int row = 0; row < height; ++row) {
                const std::size_t first = static_cast<std::size_t>(y + row) * image_width + x;
                for (int col = 0; col < width; ++col) {
                    const std::size_t pixel = first + col;
                    coverage[pixel / 8] |= static_cast<std::uint8_t>(1u << (pixel & 7));
                }
            }
            const std::size_t pixels = static_cast<std::size_t>(image_width) * image_height;
            for (std::size_t pixel = 0; pixel < pixels; ++pixel) {
                if (!(coverage[pixel / 8] & (1u << (pixel & 7)))) return false;
            }
            return true;
        }

        bool texture_binding_target(std::uint32_t target, std::uint32_t &binding_target) {
            if (cube_face_target(target)) {
                binding_target = GL_TEXTURE_CUBE_MAP_EMU;
                return true;
            }
            if (target == GL_TEXTURE_2D_EMU) {
                binding_target = target;
                return true;
            }
            return false;
        }

        bool pack_options(eka2l1::system *sys, std::uint32_t &uid, drivers::texture_pack_options &options) {
            auto *kern = sys->get_kernel_system();
            auto *process = kern->crr_process();
            if (!process || !kern->get_app_settings()) return false;
            uid = process->get_final_setting_process()->get_uid();
            const auto *setting = kern->get_app_settings()->get_setting(uid);
            if (!uid || !setting || (!setting->texture_dump && !setting->texture_replace)) return false;
            options.dump = setting->texture_dump;
            options.replace = setting->texture_replace;
            options.root = setting->texture_pack_path.empty()
                ? sys->get_config()->storage.join("textures").utf8() : setting->texture_pack_path;
            return true;
        }

        std::shared_ptr<drivers::texture_pack_image> retain_source(int width, int height) {
            const auto bytes = static_cast<std::size_t>(width) * height * 4;
            if (!bytes || bytes > source_budget) return {};
            const auto previous = source_bytes.fetch_add(bytes);
            if (previous > source_budget - bytes) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
            auto *image = new (std::nothrow) drivers::texture_pack_image;
            if (!image) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
            std::shared_ptr<drivers::texture_pack_image> result(image, [bytes](drivers::texture_pack_image *ptr) {
                delete ptr;
                source_bytes.fetch_sub(bytes);
            });
            result->width = width;
            result->height = height;
            result->rgba.resize(bytes, 0);
            return result;
        }

        std::shared_ptr<std::vector<std::uint8_t>> retain_compressed_source(const void *pixels, std::size_t bytes) {
            if (!pixels || !bytes || bytes > source_budget) return {};
            const auto previous = source_bytes.fetch_add(bytes);
            if (previous > source_budget - bytes) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
            auto *storage = new (std::nothrow) std::vector<std::uint8_t>;
            if (!storage) {
                source_bytes.fetch_sub(bytes);
                return {};
            }
            std::shared_ptr<std::vector<std::uint8_t>> result(storage, [bytes](auto *ptr) {
                delete ptr;
                source_bytes.fetch_sub(bytes);
            });
            const auto *data = static_cast<const std::uint8_t *>(pixels);
            result->assign(data, data + bytes);
            return result;
        }

        std::uint32_t upload_type(drivers::texture_data_type type) {
            switch (type) {
            case drivers::texture_data_type::ushort_5_6_5: return GL_UNSIGNED_SHORT_5_6_5_EMU;
            case drivers::texture_data_type::ushort_4_4_4_4: return GL_UNSIGNED_SHORT_4_4_4_4_EMU;
            case drivers::texture_data_type::ushort_5_5_5_1: return GL_UNSIGNED_SHORT_5_5_5_1_EMU;
            default: return GL_UNSIGNED_BYTE_EMU;
            }
        }
    }

    bool gles_driver_texture::get_image_info(std::uint32_t target, std::int32_t level, eka2l1::vec2 &size,
        std::uint32_t &format, bool &compressed, drivers::texture_format &native_format,
        drivers::texture_data_type &native_type) const {
        const auto found = images_.find({target, level});
        if (found == images_.end()) return false;
        size = found->second.size;
        format = found->second.format;
        compressed = found->second.compressed;
        native_format = found->second.native_format;
        native_type = found->second.native_type;
        return true;
    }

    bool gles_driver_texture::prepare_texture_pack_upload(std::uint32_t target, std::int32_t level) {
        if (target != GL_TEXTURE_2D_EMU || render_target_) return false;
        const auto base = images_.find({target, 0});
        if (level > 0) return base != images_.end() && base->second.pack_replaced;
        // Redefining the base does not redefine authored guest mips. Preserve their restoration data.
        if (level == 0) restore_texture_pack_images(false);
        return false;
    }

    void gles_driver_texture::set_texture_pack_native_format(std::uint32_t target, std::int32_t level,
        drivers::texture_format internal_format, drivers::texture_format format,
        drivers::texture_data_type type, const drivers::channel_swizzles &swizzles) {
        auto &image = images_.at({target, level});
        image.native_internal_format = internal_format;
        image.native_format = format;
        image.native_type = type;
        image.native_swizzles = swizzles;
    }

    bool gles_driver_texture::upload_texture_pack_image(eka2l1::system *sys, std::uint32_t target,
        std::int32_t level, image_info &image) {
        if (!image.source || render_target_ || texture_type_ != GLES_DRIVER_TEXTURE_TYPE_2D) return false;
        std::uint32_t uid = 0;
        drivers::texture_pack_options options;
        const bool enabled = pack_options(sys, uid, options);
        // Only a base replacement can define a complete, consistently sized HD mip chain.
        auto replacement = enabled ? namespace_.texture_packs_.process(uid, options, "gles", level,
            image.size.x, image.size.y, image.source->rgba.data()) : nullptr;
        const auto max_size = sys->get_graphics_driver()->max_texture_size();
        const bool usable = level == 0 && replacement && replacement->width <= static_cast<int>(max_size)
            && replacement->height <= static_cast<int>(max_size)
            && (image.native_type != drivers::texture_data_type::compressed || image.native_compressed);
        if (!usable) {
            // Dumping and misses must retain the native backing and channel interpretation.
            if (image.pack_replaced) restore_texture_pack_images();
            return false;
        }
        image.pack_replaced = true;
        image.scale = static_cast<float>(replacement->width) / image.size.x;
        current_scale_ = image.scale;
        set_mipmap_generated(false);
        context().cmd_builder_.recreate_texture(driver_handle_, 2, level, drivers::texture_format::rgba,
            drivers::texture_format::rgba, drivers::texture_data_type::ubyte,
            replacement->rgba.data(), replacement->rgba.size(),
            eka2l1::vec3(replacement->width, replacement->height, 0), 0, 1);
        context().cmd_builder_.set_swizzle(driver_handle_, drivers::channel_swizzle::red,
            drivers::channel_swizzle::green, drivers::channel_swizzle::blue, drivers::channel_swizzle::alpha);
        context().cmd_builder_.regenerate_mips(driver_handle_);
        // Do not overwrite guest mip snapshots/metadata merely because the HD backing has mips.
        return true;
    }

    bool gles_driver_texture::capture_texture_pack(eka2l1::system *sys, std::uint32_t target, std::int32_t level,
        std::uint32_t format, std::uint32_t type, const void *pixels, std::size_t bytes,
        std::uint32_t alignment, bool subimage, int x, int y, int width, int height) {
        const bool cube_face = cube_face_target(target);
        if (render_target_ || (target != GL_TEXTURE_2D_EMU && !cube_face)
            || (target == GL_TEXTURE_2D_EMU && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_2D)
            || (cube_face && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_CUBE)) return false;
        const auto found = images_.find({target, level});
        if (found == images_.end() || found->second.size.x <= 0 || found->second.size.y <= 0) return false;
        auto &image = found->second;
        const auto base = images_.find({target, 0});
        const bool protected_mip = !cube_face && level > 0
            && base != images_.end() && base->second.pack_replaced;
        std::uint32_t uid = 0;
        drivers::texture_pack_options options;
        const bool enabled = pack_options(sys, uid, options);
        if (cube_face) options.replace = false; // Keep six-face filtering and mip sampling native.
        if (protected_mip && (!enabled || !options.replace)) {
            restore_texture_pack_images();
            return false;
        }
        if (!enabled && !image.source && !protected_mip) return false;
        if (enabled && !options.dump && !options.replace && !protected_mip) return false;
        try {
            if (!subimage) {
                x = y = 0;
                width = image.size.x;
                height = image.size.y;
            }
            const bool complete_write = !subimage || (x == 0 && y == 0
                && width == image.size.x && height == image.size.y);
            if (!pixels) {
                if (subimage) return false;
                if (enabled && (options.dump || options.replace)) {
                    if (image.pack_replaced) restore_texture_pack_images(false);
                    image.source.reset();
                    image.source_coverage.reset();
                    image.source_pending = true;
                    image.source_format = format;
                }
                if (protected_mip || image.pack_replaced) restore_texture_pack_images();
                return false;
            }
            if (subimage && !image.source && !complete_write && !image.source_pending) {
                // Do not infer pixels from generated or otherwise uncaptured GL content.
                if (protected_mip) restore_texture_pack_images();
                return false;
            }
            std::vector<std::uint8_t> rgba;
            if (!texture_pixels_to_rgba(rgba, width, height, format, type, alignment, pixels, bytes)) {
                if (image.pack_replaced || protected_mip) restore_texture_pack_images();
                return false;
            }
            if (image.pack_replaced && !options.replace && !cube_face) restore_texture_pack_images(false);
            if (complete_write) {
                if (!image.source) image.source = retain_source(image.size.x, image.size.y);
                if (!image.source) return false;
                image.source->rgba.swap(rgba);
                image.source_format = format;
                image.source_coverage.reset();
                image.source_pending = false;
            } else {
                if (!image.source) image.source = retain_source(image.size.x, image.size.y);
                if (!image.source) return false;
                if (image.source_pending && !image.source_coverage)
                    image.source_coverage = retain_source_coverage(image.size.x, image.size.y);
                if (image.source_pending && !image.source_coverage) {
                    image.source.reset();
                    return false;
                }
                if (!patch_texture_rgba(image.source->rgba, image.size.x, image.size.y,
                        x, y, width, height, rgba)) {
                    image.source.reset();
                    image.source_coverage.reset();
                    image.source_pending = false;
                    if (protected_mip || image.pack_replaced) restore_texture_pack_images();
                    return false;
                }
                if (image.source_coverage) {
                    const bool covered = mark_source_coverage(*image.source_coverage,
                        image.size.x, image.size.y, x, y, width, height);
                    if (!covered) return false;
                    image.source_coverage.reset();
                    image.source_pending = false;
                }
            }
            const char *source_name = texture_source_name(target);
            if (enabled && options.dump) {
                namespace_.texture_packs_.process(uid, options, source_name, level,
                    image.size.x, image.size.y, image.source->rgba.data());
            }
            if (protected_mip) {
                namespace_.texture_packs_.process(uid, options, source_name, level,
                    image.size.x, image.size.y, image.source->rgba.data());
                return true;
            }
            if (subimage) set_mipmap_generated(false);
            const bool handled = cube_face ? false : upload_texture_pack_image(sys, target, level, image);
            if (!enabled) {
                image.source.reset();
                image.source_coverage.reset();
                image.source_pending = false;
            }
            return handled;
        } catch (const std::exception &error) {
            LOG_WARN(HLE_DISPATCHER, "Texture pack upload skipped: {}", error.what());
            if (protected_mip || image.pack_replaced) restore_texture_pack_images();
            return false;
        }
    }

    void gles_driver_texture::restore_texture_pack_image(std::int32_t level, image_info &image) {
        if (!image.source) return;
        std::vector<std::uint8_t> native_pixels;
        const void *data;
        std::size_t bytes;
        auto type = drivers::texture_data_type::ubyte;
        if (image.native_type == drivers::texture_data_type::compressed) {
            if (!image.native_compressed) return;
            data = image.native_compressed->data();
            bytes = image.native_compressed->size();
            type = image.native_type;
        } else {
            if (!texture_pixels_from_rgba(native_pixels, image.source->rgba, image.source_format)) return;
            data = native_pixels.data();
            bytes = native_pixels.size();
        }
        context().cmd_builder_.recreate_texture(driver_handle_, 2, level, image.native_internal_format,
            image.native_format, type, data, bytes, eka2l1::vec3(image.size.x, image.size.y, 0), 0, 1);
        const auto &swizzles = image.native_swizzles;
        context().cmd_builder_.set_swizzle(driver_handle_, swizzles[0], swizzles[1], swizzles[2], swizzles[3]);
        image.scale = 1.0f;
    }

    void gles_driver_texture::restore_texture_pack_images(bool discard_sources) {
        const auto base = images_.find({GL_TEXTURE_2D_EMU, 0});
        const bool restored = base != images_.end() && base->second.pack_replaced && base->second.source;
        if (restored) {
            restore_texture_pack_image(0, base->second);
            current_scale_ = 1.0f;
            // HD-generated levels must first regain native size/format. Authored levels then win.
            context().cmd_builder_.regenerate_mips(driver_handle_);
            for (auto &[key, image] : images_) {
                if (key.first == GL_TEXTURE_2D_EMU && key.second > 0 && image.source)
                    restore_texture_pack_image(key.second, image);
            }
            const auto &swizzles = base->second.native_swizzles;
            context().cmd_builder_.set_swizzle(driver_handle_, swizzles[0], swizzles[1], swizzles[2], swizzles[3]);
            set_mipmap_generated(false);
        }
        for (auto &[key, image] : images_) {
            image.pack_replaced = false;
            if (discard_sources) {
                image.source.reset();
                image.source_coverage.reset();
                image.source_pending = false;
                image.native_compressed.reset();
            }
        }
    }

    bool gles_driver_texture::capture_compressed_texture_pack_subimage(eka2l1::system *sys,
        std::uint32_t target, std::int32_t level, std::uint32_t format, const void *pixels,
        std::size_t bytes, int x, int y, int width, int height) {
        constexpr std::uint32_t etc1 = GL_ETC1_RGB8_OES_EMU;
        const auto found = images_.find({target, level});
        const bool cube_face = cube_face_target(target);
        if ((target != GL_TEXTURE_2D_EMU && !cube_face)
            || (cube_face && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_CUBE)
            || (target == GL_TEXTURE_2D_EMU && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_2D)
            || format != etc1 || !pixels || found == images_.end()) return false;
        const auto base = images_.find({target, 0});
        const bool protected_mip = !cube_face && level > 0 && base != images_.end() && base->second.pack_replaced;
        std::uint32_t uid = 0;
        drivers::texture_pack_options options;
        const bool enabled = pack_options(sys, uid, options);
        if (protected_mip && (!enabled || !options.replace)) {
            restore_texture_pack_images();
            return false;
        }
        if (!enabled && !protected_mip) return false;
        const int image_width = found->second.size.x;
        const int image_height = found->second.size.y;
        if (!etc1_compressed_subimage_layout(image_width, image_height, x, y, width, height, bytes)) return false;
        const int blocks_x = width / 4 + (width % 4 != 0);
        const int blocks_y = height / 4 + (height % 4 != 0);

        try {
            std::vector<std::uint8_t> rgba(static_cast<std::size_t>(width) * height * 4, 255);
            const auto *source = static_cast<const std::uint8_t *>(pixels);
            for (int by = 0; by < blocks_y; ++by) for (int bx = 0; bx < blocks_x; ++bx) {
                const auto *block = source + (static_cast<std::size_t>(by) * blocks_x + bx) * 8;
                const auto word = [](const std::uint8_t *p) {
                    return (std::uint32_t(p[0]) << 24) | (std::uint32_t(p[1]) << 16)
                        | (std::uint32_t(p[2]) << 8) | p[3];
                };
                std::uint8_t rgb[4 * 4 * 3]{};
                decompressBlockETC2(word(block), word(block + 4), rgb, 4, 4, 0, 0);
                for (int py = 0; py < 4 && by * 4 + py < height; ++py)
                    for (int px = 0; px < 4 && bx * 4 + px < width; ++px)
                        std::copy_n(rgb + (py * 4 + px) * 3, 3,
                            rgba.data() + (static_cast<std::size_t>(by * 4 + py) * width + bx * 4 + px) * 4);
            }
            return capture_texture_pack(sys, target, level, GL_RGBA_EMU, GL_UNSIGNED_BYTE_EMU,
                rgba.data(), rgba.size(), 1, true, x, y, width, height);
        } catch (const std::exception &error) {
            LOG_WARN(HLE_DISPATCHER, "Compressed texture subimage pack skipped: {}", error.what());
            if (protected_mip || found->second.pack_replaced) restore_texture_pack_images();
            return false;
        }
    }

    bool gles_driver_texture::capture_compressed_texture_pack(eka2l1::system *sys, std::uint32_t target,
        std::int32_t level, std::uint32_t format, const void *pixels, std::size_t bytes) {
        const bool cube_face = cube_face_target(target);
        const auto base = images_.find({target, 0});
        const bool protected_mip = !cube_face && level > 0
            && base != images_.end() && base->second.pack_replaced;
        const auto failed = [&]() {
            if (protected_mip) restore_texture_pack_images();
            return false;
        };

        std::uint32_t uid = 0;
        drivers::texture_pack_options options;
        if (!pixels || render_target_ || (target != GL_TEXTURE_2D_EMU && !cube_face)
            || (cube_face && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_CUBE)
            || (target == GL_TEXTURE_2D_EMU && texture_type_ != GLES_DRIVER_TEXTURE_TYPE_2D)) return failed();
        const bool enabled = pack_options(sys, uid, options);
        if (cube_face) options.replace = false;
        if (!enabled && !protected_mip) return false;
        if (protected_mip && (!enabled || !options.replace)) {
            restore_texture_pack_images();
            return false;
        }
        try {
            if (format >= GL_PALETTE4_RGB8_OES_EMU && format <= GL_PALETTE8_RGB5_A1_OES_EMU) {
                if (base == images_.end()) return failed();
                std::vector<std::uint8_t> decoded;
                std::vector<std::size_t> sizes;
                drivers::texture_format driver_format;
                drivers::texture_data_type type;
                std::uint32_t gl_format;
                if (!decompress_palette_data(decoded, sizes, static_cast<const std::uint8_t *>(pixels), bytes,
                        base->second.size.x, base->second.size.y, format, 1 - level, driver_format, type, gl_format)) {
                    return failed();
                }
                std::size_t offset = 0;
                bool protected_mip_captured = false;
                int width = base->second.size.x;
                int height = base->second.size.y;
                for (std::size_t mip = 0; mip < sizes.size(); ++mip) {
                    if (mip > 0) {
                        width = width ? std::max(1, width / 2) : 0;
                        height = height ? std::max(1, height / 2) : 0;
                    }
                    const bool captured = capture_texture_pack(sys, target, static_cast<int>(mip), gl_format,
                        upload_type(type), decoded.data() + offset, sizes[mip], 1);
                    if (protected_mip && static_cast<int>(mip) == level) protected_mip_captured = captured;
                    offset += sizes[mip];
                }
                return protected_mip ? protected_mip_captured : false;
            }
            const auto found = images_.find({target, level});
            if (found == images_.end()) return failed();
            const int width = found->second.size.x, height = found->second.size.y;
            if (width <= 0 || height <= 0 || width > GLES_EMU_MAX_TEXTURE_SIZE || height > GLES_EMU_MAX_TEXTURE_SIZE) return failed();
            std::vector<std::uint8_t> rgba(static_cast<std::size_t>(width) * height * 4, 255);
            if (format == GL_ETC1_RGB8_OES_EMU) {
                const int blocks_x = (width + 3) / 4, blocks_y = (height + 3) / 4;
                if (bytes != static_cast<std::size_t>(blocks_x) * blocks_y * 8) return failed();
                const auto *source = static_cast<const std::uint8_t *>(pixels);
                for (int by = 0; by < blocks_y; ++by) for (int bx = 0; bx < blocks_x; ++bx) {
                    const auto *block = source + (static_cast<std::size_t>(by) * blocks_x + bx) * 8;
                    const auto word = [](const std::uint8_t *p) {
                        return (std::uint32_t(p[0]) << 24) | (std::uint32_t(p[1]) << 16) | (std::uint32_t(p[2]) << 8) | p[3];
                    };
                    std::uint8_t rgb[4 * 4 * 3]{};
                    decompressBlockETC2(word(block), word(block + 4), rgb, 4, 4, 0, 0);
                    for (int y = 0; y < 4 && by * 4 + y < height; ++y)
                        for (int x = 0; x < 4 && bx * 4 + x < width; ++x)
                            std::copy_n(rgb + (y * 4 + x) * 3, 3,
                                rgba.data() + (static_cast<std::size_t>(by * 4 + y) * width + bx * 4 + x) * 4);
                }
            } else {
                const bool two_bit = format == GL_COMPRESSED_RGB_PVRTC_2BPPV1_EMU || format == GL_COMPRESSED_RGBA_PVRTC_2BPPV1_EMU;
                const bool rgb = format == GL_COMPRESSED_RGB_PVRTC_2BPPV1_EMU || format == GL_COMPRESSED_RGB_PVRTC_4BPPV1_EMU;
                if (!two_bit && format != GL_COMPRESSED_RGB_PVRTC_4BPPV1_EMU && format != GL_COMPRESSED_RGBA_PVRTC_4BPPV1_EMU) return failed();
                // PVRTC's decoder requires complete power-of-two twiddled block grids.
                if ((width & (width - 1)) || (height & (height - 1))) return failed();
                const int block_width = std::max(width, two_bit ? 16 : 8);
                const int block_height = std::max(height, 8);
                if (bytes != static_cast<std::size_t>(block_width) * block_height * (two_bit ? 2 : 4) / 8) return failed();
                PVRTDecompressPVRTC(pixels, two_bit ? 1 : 0, width, height, 0, rgba.data());
                if (rgb) for (std::size_t i = 3; i < rgba.size(); i += 4) rgba[i] = 255;
            }
            const bool needs_compressed_restore = protected_mip || (level == 0 && !cube_face && options.replace);
            found->second.native_compressed = needs_compressed_restore
                ? retain_compressed_source(pixels, bytes) : nullptr;
            // A protected mip must be restorable before capture can suppress its
            // guest upload. Base replacement separately checks retained native
            // compressed backing; dump-only capture does not need to keep it.
            if (!found->second.native_compressed && protected_mip) return failed();
            const bool captured = capture_texture_pack(sys, target, level, GL_RGBA_EMU, GL_UNSIGNED_BYTE_EMU,
                rgba.data(), rgba.size(), 1);
            if (!found->second.pack_replaced && level == 0) found->second.native_compressed.reset();
            return captured;
        } catch (const std::exception &error) {
            LOG_WARN(HLE_DISPATCHER, "Compressed texture pack skipped: {}", error.what());
            return failed();
        }
    }
}
