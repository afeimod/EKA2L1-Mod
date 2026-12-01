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

#include <common/path_types.h>
#include <common/bitmap.h>
#include <common/buffer.h>
#include <common/log.h>
#include <common/runlen.h>
#include <common/virtualmem.h>

#include <loader/mbm.h>

namespace eka2l1::loader {
    static constexpr std::uint32_t ROM_BITMAP_COMPRESSION_BASE = 50;

    namespace {
        constexpr std::uint64_t SBM_HEADER_WIRE_SIZE = 10 * sizeof(std::uint32_t);

        bool bitmap_payload_size(const sbm_header &header, std::size_t &payload_size) {
            if (header.bitmap_size < header.header_len || header.header_len < SBM_HEADER_WIRE_SIZE) {
                return false;
            }

            payload_size = static_cast<std::size_t>(header.bitmap_size - header.header_len);
            return true;
        }

        bool bitmap_data_bounds(const mbm_file &file, const std::size_t index,
            std::uint64_t &data_offset, std::size_t &payload_size) {
            if (!file.stream || index >= file.trailer.sbm_offsets.size()
                || index >= file.sbm_headers.size()
                || !bitmap_payload_size(file.sbm_headers[index], payload_size)) {
                return false;
            }

            const std::uint64_t file_size = file.stream->size();
            const std::uint64_t bitmap_offset = file.trailer.sbm_offsets[index];

            if (bitmap_offset >= file_size) {
                return false;
            }

            if (file.is_rom_version) {
                const std::uint64_t bitmap_end = (index + 1 < file.trailer.sbm_offsets.size())
                    ? file.trailer.sbm_offsets[index + 1] : file_size;

                if (bitmap_end < bitmap_offset || bitmap_end > file_size
                    || payload_size > bitmap_end) {
                    return false;
                }

                data_offset = (bitmap_end - payload_size) & ~std::uint64_t(3);
            } else {
                const std::uint64_t bitmap_end = file.header.trailer_off;

                if (bitmap_end < bitmap_offset || bitmap_end > file_size
                    || file.sbm_headers[index].header_len > bitmap_end - bitmap_offset) {
                    return false;
                }

                data_offset = bitmap_offset + file.sbm_headers[index].header_len;
                if (payload_size > bitmap_end - data_offset) {
                    return false;
                }
            }

            if (data_offset > file_size || payload_size > file_size - data_offset) {
                return false;
            }

            return true;
        }
    }

    bool sbm_header::internalize(common::ro_stream &stream) {
        std::uint64_t total_read = 0;
        total_read += stream.read(&bitmap_size, sizeof(std::uint32_t));
        total_read += stream.read(&header_len, sizeof(std::uint32_t));
        total_read += stream.read(&size_pixels.x, sizeof(std::int32_t));
        total_read += stream.read(&size_pixels.y, sizeof(std::int32_t));
        total_read += stream.read(&size_twips.x, sizeof(std::int32_t));
        total_read += stream.read(&size_twips.y, sizeof(std::int32_t));
        total_read += stream.read(&bit_per_pixels, sizeof(std::uint32_t));
        total_read += stream.read(&color, sizeof(std::uint32_t));
        total_read += stream.read(&palette_size, sizeof(std::uint32_t));
        total_read += stream.read(&compression, sizeof(std::uint32_t));

        return (total_read == SBM_HEADER_WIRE_SIZE);
    }

    bool mbm_file::valid() {
        return header.uids.uid1 == 0x10000041
			|| (header.uids.uid1 == 0x10000037 && header.uids.uid2 == 0x10000042);
    }

    bool mbm_file::is_header_loaded(const std::size_t index) const {
        return (index < sbm_headers_loaded.size()) && sbm_headers_loaded[index];
    }

    bool mbm_file::do_read_headers() {
        if (stream->read(&header, sizeof(uint32_t)) != sizeof(uint32_t)) {
            return false;
        }
        if (header.uids.uid1 == 0x10000041) {
            is_rom_version = true;
            header.trailer_off = 4;
        } else {
            is_rom_version = false;

            stream->seek(0, common::seek_where::beg);
            if (stream->read(&header, sizeof(header)) != sizeof(header)) {
                return false;
            }
        }

        stream->seek(header.trailer_off, common::seek_where::beg);

        const std::uint64_t file_size = stream->size();
        if ((!is_rom_version && header.trailer_off < sizeof(mbm_header))
            || header.trailer_off > file_size || file_size - header.trailer_off < sizeof(trailer.count)) {
            return false;
        }

        // Go to trailer, let's grab all those single bitmap header offsets
        if (stream->read(&trailer.count, sizeof(trailer.count)) != sizeof(trailer.count)) {
            return false;
        }

        if (trailer.count > 0xFFFF) {
            return false;
        }

        const std::uint64_t offset_table_size = sizeof(trailer.count)
            + static_cast<std::uint64_t>(trailer.count) * sizeof(std::uint32_t);
        if (offset_table_size > file_size - header.trailer_off) {
            return false;
        }

        trailer.sbm_offsets.resize(trailer.count);
        std::fill(trailer.sbm_offsets.begin(), trailer.sbm_offsets.end(), 0);

        sbm_headers.resize(trailer.count);
        sbm_headers_loaded.assign(trailer.count, false);

        const std::uint64_t bitmap_table_end = header.trailer_off + offset_table_size;
        for (std::size_t i = 0; i < trailer.sbm_offsets.size(); ++i) {
            stream->seek(header.trailer_off + (i + 1) * sizeof(std::uint32_t), common::seek_where::beg);
            if (stream->read(&trailer.sbm_offsets[i], sizeof(std::uint32_t)) != sizeof(std::uint32_t)) {
                return false;
            }
        }

        auto do_load_header = [this, file_size, bitmap_table_end](const std::size_t index) {
            const std::uint64_t bitmap_offset = trailer.sbm_offsets[index];
            const std::uint64_t minimum_bitmap_offset = is_rom_version
                ? bitmap_table_end : sizeof(mbm_header);
            const std::uint64_t maximum_bitmap_offset = is_rom_version
                ? file_size : header.trailer_off;
            if (bitmap_offset < minimum_bitmap_offset || bitmap_offset >= maximum_bitmap_offset) {
                return false;
            }

            if (is_rom_version && (index + 1) < trailer.sbm_offsets.size()
                && trailer.sbm_offsets[index + 1] <= trailer.sbm_offsets[index]) {
                return false;
            }

            // Remember the current offset first. ROM bitmaps have a five-word
            // CBitwiseBitmap prefix before the SEpocBitmapHeader.
            const std::uint64_t header_offset = is_rom_version
                ? bitmap_offset + 5 * sizeof(std::uint32_t) : bitmap_offset;
            const std::uint64_t header_end = is_rom_version ? file_size : header.trailer_off;
            if (header_offset > header_end || header_end - header_offset < SBM_HEADER_WIRE_SIZE) {
                return false;
            }

            stream->seek(header_offset, common::seek_where::beg);

            if (!sbm_headers[index].internalize(*stream)) {
                return false;
            }

            std::size_t payload_size = 0;
            if (!bitmap_payload_size(sbm_headers[index], payload_size)) {
                return false;
            }

            // Reject a declared payload which cannot fit in this bitmap's
            // bounded file span before any read or allocation can use it.
            std::uint64_t data_offset = 0;
            if (!bitmap_data_bounds(*this, index, data_offset, payload_size)) {
                return false;
            }

            // ROM bitmaps are stored as in-memory CBitwiseBitmaps, whose RLE types are offset by 50.
            if (is_rom_version && (sbm_headers[index].compression >= ROM_BITMAP_COMPRESSION_BASE)) {
                sbm_headers[index].compression -= ROM_BITMAP_COMPRESSION_BASE;
            }

            sbm_headers_loaded[index] = true;
            return true;
        };

        if (index_to_loads.empty()) {
            for (std::size_t i = 0; i < trailer.sbm_offsets.size(); i++) {
                if (!do_load_header(i))
                    return false;
            }
        } else {
            for (const std::size_t i : index_to_loads) {
                // A client may ask for a bitmap index this MBM does not have — the
                // FBS client passes whatever the guest requested. Skip it instead of
                // indexing the trailer out of bounds; the caller checks the result
                // with is_header_loaded() and reports not-found. The out-of-bounds
                // read is silent undefined behaviour with an unhardened libc++ and
                // an abort with a hardened one.
                if (i >= trailer.sbm_offsets.size()) {
                    continue;
                }

                if (!do_load_header(i))
                    return false;
            }

            index_to_loads.clear();
        }

        return valid();
    }

    bool mbm_file::read_single_bitmap_raw(const std::size_t index, std::uint8_t *dest,
        std::size_t &dest_max) {
        if (!is_header_loaded(index)) {
            return false;
        }

        std::uint64_t data_offset = 0;
        std::size_t payload_size = 0;
        if (!bitmap_data_bounds(*this, index, data_offset, payload_size)) {
            return false;
        }

        // If the dest pointer is null or the size is not sufficient, dest_max
        // contains the required size without performing a stream read.
        if (dest == nullptr || dest_max < payload_size) {
            dest_max = payload_size;
            return (dest == nullptr);
        }

        const auto crr_pos = stream->tell();
        stream->seek(static_cast<std::int64_t>(data_offset), common::beg);

        dest_max = stream->read(dest, payload_size);
        const bool result = (dest_max == payload_size);

        stream->seek(crr_pos, common::beg);
        return result;
    }

    bool mbm_file::read_single_bitmap(const std::size_t index, std::uint8_t *dest, std::size_t &dest_max) {
        if (!is_header_loaded(index)) {
            return false;
        }

        std::uint64_t data_offset = 0;
        std::size_t payload_size = 0;
        if (!bitmap_data_bounds(*this, index, data_offset, payload_size)) {
            return false;
        }

        sbm_header &single_bm_header = sbm_headers[index];

        const auto crr_pos = stream->tell();
        stream->seek(static_cast<std::int64_t>(data_offset), common::beg);

        bool success = true;

        std::size_t compressed_size = common::min<std::size_t>(static_cast<std::size_t>(stream->left()),
            payload_size);

        if (single_bm_header.compression == 0) {
            if (!dest) {
                dest_max = compressed_size;
            } else if (dest_max < compressed_size) {
                dest_max = compressed_size;
                success = false;
            } else {
                dest_max = stream->read(dest, compressed_size);
                success = (dest_max == compressed_size);
            }
        } else {
            if (compressed_size < common::MB(5)) {
                std::vector<std::uint8_t> source_data(compressed_size);
                if (stream->read(source_data.data(), source_data.size()) != source_data.size()) {
                    stream->seek(crr_pos, common::beg);
                    return false;
                }

                switch (single_bm_header.compression) {
                case 1: {
                    eka2l1::decompress_rle_fast_route<8>(source_data.data(), source_data.size(), dest, dest_max);
                    break;
                }

                case 2: {
                    eka2l1::decompress_rle_fast_route<12>(source_data.data(), source_data.size(), dest, dest_max);
                    break;
                }

                case 3: {
                    eka2l1::decompress_rle_fast_route<16>(source_data.data(), source_data.size(), dest, dest_max);
                    break;
                }

                case 4: {
                    eka2l1::decompress_rle_fast_route<24>(source_data.data(), source_data.size(), dest, dest_max);
                    break;
                }

                default: {
                    LOG_ERROR(LOADER, "Unsupport RLE compression type {}", single_bm_header.compression);
                    stream->seek(crr_pos, common::beg);

                    return false;
                }
                }
            } else {
                common::wo_buf_stream dest_stream(dest, dest_max ? dest_max : 0xFFFFFFFF);

                switch (single_bm_header.compression) {
                case 1: {
                    eka2l1::decompress_rle<8>(stream, reinterpret_cast<common::wo_stream *>(&dest_stream));
                    dest_max = dest_stream.tell();

                    break;
                }

                case 2: {
                    eka2l1::decompress_rle<12>(stream, reinterpret_cast<common::wo_stream *>(&dest_stream));
                    dest_max = dest_stream.tell();

                    break;
                }

                case 3: {
                    eka2l1::decompress_rle<16>(stream, reinterpret_cast<common::wo_stream *>(&dest_stream));
                    dest_max = dest_stream.tell();

                    break;
                }

                case 4: {
                    eka2l1::decompress_rle<24>(stream, reinterpret_cast<common::wo_stream *>(&dest_stream));
                    dest_max = dest_stream.tell();

                    break;
                }

                default: {
                    LOG_ERROR(LOADER, "Unsupport RLE compression type {}", single_bm_header.compression);
                    stream->seek(crr_pos, common::beg);

                    return false;
                }
                }
            }
        }

        stream->seek(crr_pos, common::beg);
        return success;
    }

    bool mbm_file::save_bitmap_to_file(const std::size_t index, const host_path &name) {
        if (!is_header_loaded(index)) {
            return false;
        }

        std::size_t uncompressed_size = 0;

        if (!read_single_bitmap(index, nullptr, uncompressed_size)) {
            return false;
        }

        // Calculate uncompressed size first
        std::size_t bitmap_file_size = sizeof(common::bmp_header) + sizeof(common::dib_header_v1)
            + uncompressed_size;

        std::uint8_t *buf = reinterpret_cast<std::uint8_t *>(
            common::map_file(name, prot_read_write, bitmap_file_size));

        if (!buf) {
            return false;
        }

        common::bmp_header header;
        header.file_size = static_cast<std::uint32_t>(bitmap_file_size);
        header.pixel_array_offset = static_cast<std::uint32_t>(bitmap_file_size - uncompressed_size);

        common::wo_buf_stream stream(buf);
        stream.write(&header, sizeof(header));

        sbm_header &single_bm_header = sbm_headers[index];

        common::dib_header_v1 dib_header;
        dib_header.bit_per_pixels = single_bm_header.bit_per_pixels;
        dib_header.color_plane_count = 1;
        dib_header.comp = 0;
        dib_header.important_color_count = 0;
        dib_header.palette_count = single_bm_header.palette_size;
        dib_header.size = single_bm_header.size_pixels;
        dib_header.print_res = single_bm_header.size_twips;
        dib_header.uncompressed_size = static_cast<std::uint32_t>(uncompressed_size);

        // BMP are stored upside-down, use this to force them displays normally
        dib_header.size.y = -dib_header.size.y;
        dib_header.print_res.y = -dib_header.print_res.y;

        stream.write(&dib_header, dib_header.header_size);

        if (!read_single_bitmap(index, stream.get_current(), uncompressed_size)) {
            return false;
        }

        common::unmap_file(buf);

        return true;
    }

    std::size_t mbm_file::bitmap_data_offset(const std::size_t index) {
        if (!is_header_loaded(index)) {
            return 0;
        }

        std::uint64_t data_offset = 0;
        std::size_t payload_size = 0;
        if (!bitmap_data_bounds(*this, index, data_offset, payload_size)) {
            return 0;
        }

        return static_cast<std::size_t>(data_offset);
    }
}
