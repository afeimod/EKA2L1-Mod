package javax.microedition.lcdui;

import java.util.zip.Adler32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Bounded CPU-only extractor for immutable Image2D objects in native JL-Mod M3G files.
 * It deliberately does not instantiate M3G objects, follow references, or use a graphics API.
 */
public final class M3gImageDecoder {
    private static final byte[] FILE_ID = new byte[] {
            (byte) 0xab, 0x4a, 0x53, 0x52, 0x31, 0x38, 0x34, (byte) 0xbb,
            0x0d, 0x0a, 0x1a, 0x0a
    };
    private static final int FORMAT_ALPHA = 96;
    private static final int FORMAT_LUMINANCE = 97;
    private static final int FORMAT_LUMINANCE_ALPHA = 98;
    private static final int FORMAT_RGB = 99;
    private static final int FORMAT_RGBA = 100;
    private static final int SECTION_HEADER_SIZE = 9;
    private static final int SECTION_TRAILER_SIZE = 4;

    private M3gImageDecoder() { }

    public interface ImageConsumer {
        /** Pixels are packed 0xAARRGGBB; the array is owned by the consumer after return. */
        void onImage(int imageIndex, int width, int height, int[] argb);
    }

    public interface Cancellation {
        boolean isCancelled();
    }

    public enum Status {
        NOT_M3G,
        NO_IMAGES,
        OK,
        PARTIAL,
        UNSUPPORTED,
        CORRUPT,
        LIMIT_EXCEEDED,
        CANCELLED
    }

    /** Explicit allocation and work ceilings; all lengths/counts must be positive. */
    public static final class Limits {
        public final int maxInputBytes;
        public final int maxSections;
        public final int maxSectionBytes;
        /** Aggregate inflated (or raw section) byte ceiling, derived from input limits. */
        public final long maxTotalSectionBytes;
        public final int maxObjects;
        public final int maxImages;
        public final int maxWidth;
        public final int maxHeight;
        public final int maxPixelsPerImage;
        public final long maxTotalPixels;

        public Limits(int maxInputBytes, int maxSections, int maxSectionBytes,
                      int maxObjects, int maxImages, int maxWidth, int maxHeight,
                      int maxPixelsPerImage, long maxTotalPixels) {
            if (maxInputBytes <= 0 || maxSections <= 0 || maxSectionBytes <= 0
                    || maxObjects <= 0 || maxImages <= 0 || maxWidth <= 0
                    || maxHeight <= 0 || maxPixelsPerImage <= 0 || maxTotalPixels <= 0) {
                throw new IllegalArgumentException("all M3G decoder limits must be positive");
            }
            this.maxInputBytes = maxInputBytes;
            this.maxSections = maxSections;
            this.maxSectionBytes = maxSectionBytes;
            this.maxTotalSectionBytes = Math.max((long) maxSectionBytes,
                    4L * (long) maxInputBytes);
            this.maxObjects = maxObjects;
            this.maxImages = maxImages;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
            this.maxPixelsPerImage = maxPixelsPerImage;
            this.maxTotalPixels = maxTotalPixels;
        }

        /** Defaults: 32 MiB input, 8 MiB/section, 128 MiB aggregate sections, 64 MiB pixels. */
        public static Limits defaults() {
            return new Limits(32 * 1024 * 1024, 4096, 8 * 1024 * 1024,
                    100000, 2048, 4096, 4096, 4 * 1024 * 1024,
                    16L * 1024L * 1024L);
        }
    }

    public static final class Result {
        public final Status status;
        public final int decodedImages;
        public final int mutableImages;
        public final int unsupportedImages;
        public final int corruptImages;
        public final int corruptSections;
        public final int limitedImages;
        public final int limitedSections;
        public final int sectionsRead;
        public final int objectsRead;
        public final long decodedPixels;

        private Result(Status status, Counters c) {
            this.status = status;
            this.decodedImages = c.decodedImages;
            this.mutableImages = c.mutableImages;
            this.unsupportedImages = c.unsupportedImages;
            this.corruptImages = c.corruptImages;
            this.corruptSections = c.corruptSections;
            this.limitedImages = c.limitedImages;
            this.limitedSections = c.limitedSections;
            this.sectionsRead = c.sectionsRead;
            this.objectsRead = c.objectsRead;
            this.decodedPixels = c.decodedPixels;
        }
    }

    /** Decode M3G file bytes and deliver each successfully decoded immutable Image2D. */
    public static Result decode(byte[] bytes, Limits limits, Cancellation cancellation,
                                ImageConsumer consumer) {
        if (limits == null) limits = Limits.defaults();
        Counters c = new Counters();
        if (bytes == null || consumer == null) return result(Status.CORRUPT, c);
        if (!hasMagicPrefix(bytes)) return result(Status.NOT_M3G, c);
        if (bytes.length < FILE_ID.length) return result(Status.CORRUPT, c);
        if (bytes.length > limits.maxInputBytes) return result(Status.LIMIT_EXCEEDED, c);
        if (cancelled(cancellation)) return result(Status.CANCELLED, c);

        int offset = FILE_ID.length;
        int fileLimit = bytes.length;
        boolean headerSeen = false;
        int imageOrdinal = 0;
        long totalSectionBytes = 0L;
        while (offset < fileLimit) {
            if (cancelled(cancellation)) return result(Status.CANCELLED, c);
            if (c.sectionsRead >= limits.maxSections) return result(Status.LIMIT_EXCEEDED, c);
            if (fileLimit - offset < SECTION_HEADER_SIZE + SECTION_TRAILER_SIZE) {
                c.corruptSections++;
                break;
            }

            int sectionStart = offset;
            int compression = bytes[offset] & 0xff;
            int sectionLength = readInt(bytes, offset + 1);
            int inflatedLength = readInt(bytes, offset + 5);
            if (compression > 1 || sectionLength < SECTION_HEADER_SIZE + SECTION_TRAILER_SIZE
                    || inflatedLength < 0) {
                c.corruptSections++;
                break;
            }
            long sectionEndLong = (long) sectionStart + (long) sectionLength;
            if (sectionEndLong > fileLimit || sectionEndLong > bytes.length) {
                c.corruptSections++;
                break;
            }
            int sectionEnd = (int) sectionEndLong;
            int storedLength = sectionLength - SECTION_HEADER_SIZE - SECTION_TRAILER_SIZE;
            int storedStart = sectionStart + SECTION_HEADER_SIZE;
            int checksumAt = sectionEnd - SECTION_TRAILER_SIZE;
            c.sectionsRead++;

            if (sectionLength > limits.maxSectionBytes || inflatedLength > limits.maxSectionBytes
                    || storedLength > limits.maxSectionBytes) {
                c.limitedSections++;
                offset = sectionEnd;
                continue;
            }
            if (!validSectionAdler(bytes, sectionStart, storedStart, storedLength, checksumAt)) {
                c.corruptSections++;
                offset = sectionEnd;
                continue;
            }

            if (compression == 0 && inflatedLength != storedLength) {
                c.corruptSections++;
                offset = sectionEnd;
                continue;
            }
            if ((long) inflatedLength > limits.maxTotalSectionBytes - totalSectionBytes) {
                return result(Status.LIMIT_EXCEEDED, c);
            }
            totalSectionBytes += inflatedLength;

            byte[] inflated = null;
            int dataOffset = storedStart;
            int dataLength = storedLength;
            if (compression == 1) {
                inflated = inflate(bytes, storedStart, storedLength, inflatedLength, cancellation);
                if (inflated == null) {
                    if (cancelled(cancellation)) return result(Status.CANCELLED, c);
                    c.corruptSections++;
                    offset = sectionEnd;
                    continue;
                }
                dataOffset = 0;
                dataLength = inflated.length;
            }

            int p = dataOffset;
            int dataEnd = dataOffset + dataLength;
            boolean framingBroken = false;
            while (p < dataEnd) {
                if (cancelled(cancellation)) return result(Status.CANCELLED, c);
                if (dataEnd - p < 5) {
                    c.corruptSections++;
                    framingBroken = true;
                    break;
                }
                if (c.objectsRead >= limits.maxObjects) return result(Status.LIMIT_EXCEEDED, c);
                int type = inflated == null ? (bytes[p] & 0xff) : (inflated[p] & 0xff);
                int objectLength = readInt(inflated == null ? bytes : inflated, p + 1);
                int objectStart = p + 5;
                if (objectLength < 0 || (long) objectStart + (long) objectLength > dataEnd) {
                    c.corruptSections++;
                    if (headerSeen && type == 10) c.corruptImages++;
                    framingBroken = true;
                    break;
                }
                int objectEnd = objectStart + objectLength;
                c.objectsRead++;
                if (!headerSeen) {
                    if (c.sectionsRead != 1 || type != 0) {
                        c.corruptSections++;
                        return result(Status.CORRUPT, c);
                    }
                    HeaderInfo header = parseHeader(inflated == null ? bytes : inflated,
                            objectStart, objectEnd);
                    if (header == null) {
                        c.corruptSections++;
                        return result(Status.CORRUPT, c);
                    }
                    headerSeen = true;
                    if (header.fileSize < sectionEnd) {
                        c.corruptSections++;
                        return result(Status.CORRUPT, c);
                    }
                    if (header.fileSize < fileLimit) fileLimit = header.fileSize;
                    if (header.fileSize > bytes.length) {
                        c.corruptSections++;
                        return result(Status.CORRUPT, c);
                    }
                } else if (type == 0) {
                    c.corruptSections++;
                } else if (type == 10) {
                    if (imageOrdinal >= limits.maxImages) return result(Status.LIMIT_EXCEEDED, c);
                    int currentIndex = imageOrdinal++;
                    ImageResult image = decodeImage(inflated == null ? bytes : inflated,
                            objectStart, objectEnd, currentIndex, limits,
                            c.decodedPixels, consumer, cancellation);
                    if (image.outcome == ImageOutcome.CANCELLED) return result(Status.CANCELLED, c);
                    if (image.outcome == ImageOutcome.CORRUPT) c.corruptImages++;
                    else if (image.outcome == ImageOutcome.UNSUPPORTED) c.unsupportedImages++;
                    else if (image.outcome == ImageOutcome.MUTABLE) c.mutableImages++;
                    else if (image.outcome == ImageOutcome.LIMITED) c.limitedImages++;
                    else if (image.outcome == ImageOutcome.DECODED) {
                        c.decodedImages++;
                        c.decodedPixels += image.pixelCount;
                    }
                }
                p = objectEnd;
            }
            offset = sectionEnd;
            if (framingBroken) continue;
        }
        if (!headerSeen) {
            c.corruptSections++;
            return result(Status.CORRUPT, c);
        }
        return result(selectStatus(c), c);
    }

    private static boolean hasMagicPrefix(byte[] bytes) {
        int n = Math.min(bytes.length, FILE_ID.length);
        for (int i = 0; i < n; i++) if (bytes[i] != FILE_ID[i]) return false;
        return bytes.length > 0;
    }

    private static boolean cancelled(Cancellation cancellation) {
        return cancellation != null && cancellation.isCancelled();
    }

    private static boolean validSectionAdler(byte[] bytes, int sectionStart, int payloadStart,
                                             int payloadLength, int checksumAt) {
        Adler32 adler = new Adler32();
        adler.update(bytes, sectionStart, SECTION_HEADER_SIZE);
        if (payloadLength > 0) adler.update(bytes, payloadStart, payloadLength);
        long expected = ((long) readInt(bytes, checksumAt)) & 0xffffffffL;
        return adler.getValue() == expected;
    }

    private static byte[] inflate(byte[] source, int offset, int length, int expectedLength,
                                  Cancellation cancellation) {
        Inflater inflater = new Inflater();
        byte[] output = new byte[expectedLength];
        try {
            inflater.setInput(source, offset, length);
            int written = 0;
            byte[] overflowProbe = new byte[1];
            while (!inflater.finished()) {
                if (cancelled(cancellation)) return null;
                int count;
                if (written < expectedLength) {
                    count = inflater.inflate(output, written, expectedLength - written);
                    written += count;
                } else {
                    count = inflater.inflate(overflowProbe, 0, 1);
                    if (count != 0) return null;
                }
                if (count == 0 && !inflater.finished()) return null;
            }
            if (written != expectedLength || inflater.getRemaining() != 0) return null;
            return output;
        } catch (DataFormatException ex) {
            return null;
        } finally {
            inflater.end();
        }
    }

    private static HeaderInfo parseHeader(byte[] data, int start, int end) {
        if (end - start < 12) return null;
        if ((data[start] & 0xff) != 1 || (data[start + 1] & 0xff) != 0) return null;
        int refs = data[start + 2] & 0xff;
        if (refs > 1) return null;
        int fileSize = readInt(data, start + 3);
        int contentSize = readInt(data, start + 7);
        if (fileSize <= 0 || contentSize < 0) return null;
        int z = start + 11;
        while (z < end && data[z] != 0) z++;
        if (z != end - 1 || data[z] != 0) return null;
        return new HeaderInfo(fileSize);
    }

    private static ImageResult decodeImage(byte[] data, int start, int end, int index,
                                             Limits limits, long usedPixels,
                                             ImageConsumer consumer, Cancellation cancellation) {
        int baseEnd = parseObject3DEnd(data, start, end, cancellation);
        if (baseEnd == -2) return imageResult(ImageOutcome.CANCELLED, 0);
        if (baseEnd < 0 || end - baseEnd < 10) return imageResult(ImageOutcome.CORRUPT, 0);
        int format = data[baseEnd] & 0xff;
        int mutable = data[baseEnd + 1] & 0xff;
        int width = readInt(data, baseEnd + 2);
        int height = readInt(data, baseEnd + 6);
        if (mutable > 1 || width <= 0 || height <= 0) return imageResult(ImageOutcome.CORRUPT, 0);
        int p = baseEnd + 10;
        if (mutable != 0) {
            if (p != end) return imageResult(ImageOutcome.CORRUPT, 0);
            return imageResult(ImageOutcome.MUTABLE, 0);
        }

        if (end - p < 4) return imageResult(ImageOutcome.CORRUPT, 0);
        int paletteLength = readInt(data, p);
        p += 4;
        if (paletteLength < 0 || (long) p + (long) paletteLength > end) {
            return imageResult(ImageOutcome.CORRUPT, 0);
        }
        int paletteOffset = p;
        p += paletteLength;
        if (end - p < 4) return imageResult(ImageOutcome.CORRUPT, 0);
        int pixelsLength = readInt(data, p);
        p += 4;
        if (pixelsLength < 0 || (long) p + (long) pixelsLength != end) {
            return imageResult(ImageOutcome.CORRUPT, 0);
        }
        int pixelsOffset = p;
        int bpp = bytesPerPixel(format);
        boolean supported = bpp != 0;
        long pixelCount = (long) width * (long) height;
        if (pixelCount <= 0) return imageResult(ImageOutcome.CORRUPT, 0);
        if (supported) {
            if (paletteLength == 0) {
                if (pixelsLength % bpp != 0 || pixelCount != (long) pixelsLength / (long) bpp) {
                    return imageResult(ImageOutcome.CORRUPT, 0);
                }
            } else {
                if (paletteLength % bpp != 0 || paletteLength / bpp < 1
                        || paletteLength / bpp > 256 || pixelCount != pixelsLength) {
                    return imageResult(ImageOutcome.CORRUPT, 0);
                }
                int entries = paletteLength / bpp;
                for (int i = 0; i < pixelsLength; i++) {
                    if ((i & 4095) == 0 && cancelled(cancellation)) {
                        return imageResult(ImageOutcome.CANCELLED, 0);
                    }
                    if ((data[pixelsOffset + i] & 0xff) >= entries) {
                        return imageResult(ImageOutcome.CORRUPT, 0);
                    }
                }
            }
        }
        if (!supported) return imageResult(ImageOutcome.UNSUPPORTED, 0);
        if (width > limits.maxWidth || height > limits.maxHeight
                || pixelCount > limits.maxPixelsPerImage
                || pixelCount > limits.maxTotalPixels - usedPixels) {
            return imageResult(ImageOutcome.LIMITED, 0);
        }
        if (cancelled(cancellation)) return imageResult(ImageOutcome.CANCELLED, 0);
        int count = (int) pixelCount;
        int[] argb = new int[count];
        if (paletteLength == 0) {
            convertPixels(data, pixelsOffset, count, format, argb, cancellation);
        } else {
            int entries = paletteLength / bpp;
            int[] colors = new int[entries];
            for (int i = 0; i < entries; i++) {
                colors[i] = convertPixel(data, paletteOffset + i * bpp, format);
            }
            for (int i = 0; i < count; i++) {
                if ((i & 4095) == 0 && cancelled(cancellation)) {
                    return imageResult(ImageOutcome.CANCELLED, 0);
                }
                argb[i] = colors[data[pixelsOffset + i] & 0xff];
            }
        }
        if (cancelled(cancellation)) return imageResult(ImageOutcome.CANCELLED, 0);
        consumer.onImage(index, width, height, argb);
        return imageResult(ImageOutcome.DECODED, pixelCount);
    }

    /** Reads Object3D first, exactly as m3gSkipObject3DData does in the native loader. */
    private static int parseObject3DEnd(byte[] data, int p, int end,
                                        Cancellation cancellation) {
        if (end - p < 12) return -1;
        p += 4; // userID
        int animationCount = readInt(data, p);
        p += 4;
        if (animationCount < 0 || (long) p + (long) animationCount * 4L + 4L > end) return -1;
        p += animationCount * 4;
        int userParameterCount = readInt(data, p);
        p += 4;
        if (userParameterCount < 0) return -1;
        for (int i = 0; i < userParameterCount; i++) {
            if ((i & 255) == 0 && cancelled(cancellation)) return -2;
            if (end - p < 8) return -1;
            p += 4; // parameter ID
            int length = readInt(data, p);
            p += 4;
            if (length < 0 || (long) p + (long) length > end) return -1;
            p += length;
        }
        return p;
    }

    private static ImageResult imageResult(ImageOutcome outcome, long pixels) {
        return new ImageResult(outcome, pixels);
    }

    private static void convertPixels(byte[] source, int offset, int count, int format,
                                      int[] output, Cancellation cancellation) {
        int bpp = bytesPerPixel(format);
        for (int i = 0; i < count; i++) {
            if ((i & 4095) == 0 && cancelled(cancellation)) return;
            output[i] = convertPixel(source, offset + i * bpp, format);
        }
    }

    private static int convertPixel(byte[] data, int p, int format) {
        int a = 255, r, g, b;
        switch (format) {
            case FORMAT_ALPHA:
                a = data[p] & 0xff; r = 255; g = 255; b = 255;
                break;
            case FORMAT_LUMINANCE:
                r = g = b = data[p] & 0xff;
                break;
            case FORMAT_LUMINANCE_ALPHA:
                r = g = b = data[p] & 0xff; a = data[p + 1] & 0xff;
                break;
            case FORMAT_RGB:
                r = data[p] & 0xff; g = data[p + 1] & 0xff; b = data[p + 2] & 0xff;
                break;
            case FORMAT_RGBA:
                r = data[p] & 0xff; g = data[p + 1] & 0xff;
                b = data[p + 2] & 0xff; a = data[p + 3] & 0xff;
                break;
            default:
                throw new IllegalArgumentException("unsupported M3G image format");
        }
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int bytesPerPixel(int format) {
        switch (format) {
            case FORMAT_ALPHA:
            case FORMAT_LUMINANCE:
                return 1;
            case FORMAT_LUMINANCE_ALPHA:
                return 2;
            case FORMAT_RGB:
                return 3;
            case FORMAT_RGBA:
                return 4;
            default:
                return 0;
        }
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset + 3] & 0xff) << 24)
                | ((data[offset + 2] & 0xff) << 16)
                | ((data[offset + 1] & 0xff) << 8)
                | (data[offset] & 0xff);
    }

    private static Status selectStatus(Counters c) {
        int problems = c.unsupportedImages + c.corruptImages
                + c.corruptSections + c.limitedImages + c.limitedSections;
        if (c.decodedImages > 0) return problems == 0 ? Status.OK : Status.PARTIAL;
        if (c.limitedImages > 0 || c.limitedSections > 0) return Status.LIMIT_EXCEEDED;
        if (c.corruptImages > 0 || c.corruptSections > 0) return Status.CORRUPT;
        if (c.unsupportedImages > 0) return Status.UNSUPPORTED;
        return Status.NO_IMAGES;
    }

    private static Result result(Status status, Counters c) {
        return new Result(status, c);
    }

    private static final class HeaderInfo {
        final int fileSize;
        HeaderInfo(int fileSize) { this.fileSize = fileSize; }
    }

    private static final class ImageResult {
        final ImageOutcome outcome;
        final long pixelCount;
        ImageResult(ImageOutcome outcome, long pixelCount) {
            this.outcome = outcome;
            this.pixelCount = pixelCount;
        }
    }

    private enum ImageOutcome { DECODED, MUTABLE, UNSUPPORTED, CORRUPT, LIMITED, CANCELLED }

    private static final class Counters {
        int decodedImages;
        int mutableImages;
        int unsupportedImages;
        int corruptImages;
        int corruptSections;
        int limitedImages;
        int limitedSections;
        int sectionsRead;
        int objectsRead;
        long decodedPixels;
    }
}
