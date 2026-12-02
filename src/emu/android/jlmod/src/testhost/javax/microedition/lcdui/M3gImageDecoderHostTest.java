package javax.microedition.lcdui;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Adler32;
import java.util.zip.Deflater;

/** Standalone host-only regression fixtures for M3gImageDecoder; no Android/JNI dependencies. */
public final class M3gImageDecoderHostTest {
    private static final byte[] MAGIC = new byte[] {
            (byte) 0xab, 0x4a, 0x53, 0x52, 0x31, 0x38, 0x34, (byte) 0xbb,
            0x0d, 0x0a, 0x1a, 0x0a
    };
    private static final int ALPHA = 96, LUMINANCE = 97, LUMINANCE_ALPHA = 98, RGB = 99, RGBA = 100;

    private M3gImageDecoderHostTest() { }

    public static void main(String[] args) throws Exception {
        testManualLittleEndianFixture();
        testPixelFormatsAndBasePrefix();
        testPalettes();
        testZlibSection();
        testMutableAndUnsupported();
        testRecoverImageLengthAndPaletteErrors();
        testRecoverAcrossBadSections();
        testLimitsAndCancellation();
        testNonM3gAndTruncation();
        System.out.println("M3gImageDecoderHostTest: all checks passed");
    }

    private static void testManualLittleEndianFixture() {
        // Literal native-layout bytes: sectionLength=30, inflatedLength=17,
        // Object3D type 0/length 12, version 1.0, fileSize=42, empty authoring string.
        byte[] bytes = new byte[] {
                (byte) 0xab, 0x4a, 0x53, 0x52, 0x31, 0x38, 0x34, (byte) 0xbb,
                0x0d, 0x0a, 0x1a, 0x0a,
                0x00, 0x1e, 0x00, 0x00, 0x00, 0x11, 0x00, 0x00, 0x00,
                0x00, 0x0c, 0x00, 0x00, 0x00,
                0x01, 0x00, 0x00, 0x2a, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00
        };
        patchAdler(bytes, MAGIC.length);
        Capture capture = decode(bytes, M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.NO_IMAGES, capture.result.status, "manual LE header");
        eq(1, capture.result.sectionsRead, "manual LE section count");
    }

    private static void testPixelFormatsAndBasePrefix() {
        assertOnePixel(ALPHA, new byte[] {(byte) 0x7f}, 0x7fffffff);
        assertOnePixel(LUMINANCE, new byte[] {0x25}, 0xff252525);
        assertOnePixel(LUMINANCE_ALPHA, new byte[] {0x33, (byte) 0x80}, 0x80333333);
        assertOnePixel(RGB, new byte[] {0x12, 0x34, 0x56}, 0xff123456);
        assertOnePixel(RGBA, new byte[] {0x12, 0x34, 0x56, 0x78}, 0x78123456);

        // Non-empty Object3D animation references and user data precede the Image2D fields.
        byte[] data = image(RGBA, false, 1, 1, null,
                new byte[] {1, 2, 3, 4}, -1, richObject3D());
        Capture cap = decode(file(new byte[][] {object(10, data)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.OK, cap.result.status, "prefixed Object3D status");
        eq(0x04010203, cap.images.get(0).argb[0], "prefixed Object3D pixel");
    }

    private static void assertOnePixel(int format, byte[] raw, int expected) {
        byte[] data = image(format, false, 1, 1, null, raw, -1, emptyObject3D());
        Capture cap = decode(file(new byte[][] {object(10, data)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.OK, cap.result.status, "format " + format + " status");
        eq(1, cap.images.size(), "format " + format + " image count");
        eq(expected, cap.images.get(0).argb[0], "format " + format + " pixel");
    }

    private static void testPalettes() {
        byte[] rgbPalette = new byte[] {
                (byte) 0xff, 0, 0, 0, (byte) 0xff, 0
        };
        byte[] rgbImage = image(RGB, false, 1, 1, rgbPalette, new byte[] {1}, -1, emptyObject3D());
        Capture rgb = decode(file(new byte[][] {object(10, rgbImage)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(0xff00ff00, rgb.images.get(0).argb[0], "RGB palette index");

        byte[] rgbaPalette = new byte[] {
                1, 2, 3, 4, 0x11, 0x22, 0x33, 0x44
        };
        byte[] rgbaImage = image(RGBA, false, 1, 1, rgbaPalette, new byte[] {1}, -1, emptyObject3D());
        Capture rgba = decode(file(new byte[][] {object(10, rgbaImage)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(0x44112233, rgba.images.get(0).argb[0], "RGBA palette index");
    }

    private static void testZlibSection() {
        byte[] image = image(RGB, false, 1, 1, null, new byte[] {7, 8, 9}, -1, emptyObject3D());
        Section compressed = new Section(new byte[][] {object(10, image)}, true, false);
        Capture cap = decode(file(new byte[0][], new Section[] {compressed}),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.OK, cap.result.status, "compressed section status");
        eq(0xff070809, cap.images.get(0).argb[0], "compressed section pixel");
    }

    private static void testMutableAndUnsupported() {
        byte[] mutable = image(RGB, true, 64, 64, null, null, -1, emptyObject3D());
        Capture blank = decode(file(new byte[][] {object(10, mutable)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.NO_IMAGES, blank.result.status, "mutable status");
        eq(1, blank.result.mutableImages, "mutable count");
        eq(0, blank.images.size(), "mutable not exported");

        byte[] unsupported = image(101, false, 1, 1, null, new byte[] {1}, -1, emptyObject3D());
        Capture unsupportedCap = decode(file(new byte[][] {object(10, unsupported)}, new Section[0]),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.UNSUPPORTED, unsupportedCap.result.status, "unsupported format");
        eq(1, unsupportedCap.result.unsupportedImages, "unsupported count");
    }

    private static void testRecoverImageLengthAndPaletteErrors() {
        byte[] malformedLength = image(RGB, false, 1, 1, null,
                new byte[] {1, 2, 3}, 2, emptyObject3D());
        byte[] valid = image(RGB, false, 1, 1, null,
                new byte[] {9, 8, 7}, -1, emptyObject3D());
        Capture cap = decode(file(new byte[][] {
                object(10, malformedLength), object(10, valid)
        }, new Section[0]), M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.PARTIAL, cap.result.status, "bad pixel length recovery status");
        eq(1, cap.result.corruptImages, "bad pixel length count");
        eq(1, cap.result.decodedImages, "valid following image count");
        eq(0xff090807, cap.images.get(0).argb[0], "valid following image pixel");

        byte[] oneColor = new byte[] {0x11, 0x22, 0x33};
        byte[] badPaletteIndex = image(RGB, false, 1, 1, oneColor, new byte[] {1}, -1,
                emptyObject3D());
        Capture paletteCap = decode(file(new byte[][] {
                object(10, badPaletteIndex), object(10, valid)
        }, new Section[0]), M3gImageDecoder.Limits.defaults(), null);
        eq(1, paletteCap.result.corruptImages, "bad palette index count");
        eq(1, paletteCap.result.decodedImages, "palette error recovery");
    }

    private static void testRecoverAcrossBadSections() {
        byte[] badImage = image(RGBA, false, 1, 1, null, new byte[] {1, 2, 3, 4}, -1,
                emptyObject3D());
        byte[] goodImage = image(RGBA, false, 1, 1, null, new byte[] {5, 6, 7, 8}, -1,
                emptyObject3D());
        Section badChecksum = new Section(new byte[][] {object(10, badImage)}, true, true);
        Section goodSection = new Section(new byte[][] {object(10, goodImage)}, true, false);
        Capture cap = decode(file(new byte[0][], new Section[] {badChecksum, goodSection}),
                M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.PARTIAL, cap.result.status, "bad section recovery status");
        eq(1, cap.result.corruptSections, "bad section checksum count");
        eq(1, cap.result.decodedImages, "later section image count");
        eq(0x08050607, cap.images.get(0).argb[0], "later section image");

        byte[] streamFile = file(new byte[0][], new Section[] {
                new Section(new byte[][] {object(10, badImage)}, true, false), goodSection
        });
        int firstSectionLength = readInt(streamFile, MAGIC.length + 1);
        int compressedSectionStart = MAGIC.length + firstSectionLength;
        streamFile[compressedSectionStart + 9] ^= (byte) 0xff; // damage zlib stream, retain outer checksum
        patchAdler(streamFile, compressedSectionStart);
        Capture badStream = decode(streamFile, M3gImageDecoder.Limits.defaults(), null);
        eq(1, badStream.result.corruptSections, "invalid zlib stream count");
        eq(1, badStream.result.decodedImages, "continue after invalid zlib stream");
        eq(0x08050607, badStream.images.get(0).argb[0], "image after invalid zlib stream");
    }

    private static void testLimitsAndCancellation() {
        byte[] expansionBombPayload = object(77, new byte[2 * 1024 * 1024]);
        Section oversized = new Section(new byte[][] {expansionBombPayload}, true, false);
        byte[] tiny = image(RGB, false, 1, 1, null, new byte[] {1, 1, 1}, -1, emptyObject3D());
        Capture boundedSection = decode(file(new byte[0][], new Section[] {
                oversized, new Section(new byte[][] {object(10, tiny)}, false, false)
        }), new M3gImageDecoder.Limits(4 * 1024 * 1024, 10, 128, 100, 20,
                32, 32, 1024, 2048), null);
        eq(1, boundedSection.result.limitedSections, "oversized section count");
        eq(1, boundedSection.result.decodedImages, "continue after oversized section");
        eq(M3gImageDecoder.Status.PARTIAL, boundedSection.result.status, "bounded section status");

        Section[] aggregateSections = new Section[4];
        byte[] thousandByteObject = object(77, new byte[995]);
        for (int i = 0; i < aggregateSections.length; i++) {
            aggregateSections[i] = new Section(new byte[][] {thousandByteObject}, true, false);
        }
        M3gImageDecoder.Limits aggregateLimits = new M3gImageDecoder.Limits(1003, 10, 2048,
                100, 20, 32, 32, 1024, 1024);
        eq(4012L, aggregateLimits.maxTotalSectionBytes, "derived aggregate section budget");
        byte[] aggregateFile = file(new byte[0][], aggregateSections);
        check(aggregateFile.length < aggregateLimits.maxInputBytes,
                "compressed aggregate fixture stays under input limit");
        Capture aggregateLimit = decode(aggregateFile, aggregateLimits, null);
        eq(M3gImageDecoder.Status.LIMIT_EXCEEDED, aggregateLimit.result.status,
                "aggregate inflated section limit");
        eq(5, aggregateLimit.result.sectionsRead, "aggregate limit stops before fifth section");

        byte[] fourPixels = image(RGB, false, 2, 2, null,
                new byte[] {1, 1, 1, 2, 2, 2, 3, 3, 3, 4, 4, 4}, -1, emptyObject3D());
        Capture pixelLimit = decode(file(new byte[][] {object(10, fourPixels), object(10, tiny)},
                        new Section[0]), new M3gImageDecoder.Limits(1024 * 1024, 10, 4096,
                        100, 20, 32, 32, 2, 100), null);
        eq(1, pixelLimit.result.limitedImages, "per-image pixel limit");
        eq(1, pixelLimit.result.decodedImages, "decode after oversized image");
        eq(1, pixelLimit.images.get(0).index, "image ordinal retained after skip");

        byte[] file = file(new byte[][] {object(10, tiny)}, new Section[0]);
        Capture inputLimit = decode(file, new M3gImageDecoder.Limits(file.length - 1,
                10, 4096, 100, 20, 32, 32, 1024, 1024), null);
        eq(M3gImageDecoder.Status.LIMIT_EXCEEDED, inputLimit.result.status, "input limit");

        Capture cancelled = decode(file, M3gImageDecoder.Limits.defaults(),
                new M3gImageDecoder.Cancellation() {
                    public boolean isCancelled() { return true; }
                });
        eq(M3gImageDecoder.Status.CANCELLED, cancelled.result.status, "cancellation");
    }

    private static void testNonM3gAndTruncation() {
        Capture notM3g = decode(new byte[] {1, 2, 3}, M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.NOT_M3G, notM3g.result.status, "non-M3G classification");
        byte[] valid = file(new byte[0][], new Section[0]);
        byte[] truncated = new byte[valid.length - 2];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        Capture corrupt = decode(truncated, M3gImageDecoder.Limits.defaults(), null);
        eq(M3gImageDecoder.Status.CORRUPT, corrupt.result.status, "truncated file classification");
    }

    private static Capture decode(byte[] bytes, M3gImageDecoder.Limits limits,
                                  M3gImageDecoder.Cancellation cancellation) {
        final Capture capture = new Capture();
        capture.result = M3gImageDecoder.decode(bytes, limits, cancellation,
                new M3gImageDecoder.ImageConsumer() {
                    public void onImage(int index, int width, int height, int[] argb) {
                        capture.images.add(new Image(index, width, height, argb));
                    }
                });
        return capture;
    }

    private static byte[] file(byte[][] firstSectionObjects, Section[] laterSections) {
        ByteArrayOutputStream firstPayload = new ByteArrayOutputStream();
        write(firstPayload, object(0, headerData(0)));
        for (int i = 0; i < firstSectionObjects.length; i++) write(firstPayload, firstSectionObjects[i]);
        byte[] firstSection = encodeSection(firstPayload.toByteArray(), false, false);
        byte[][] encodedLater = new byte[laterSections.length][];
        int totalLength = MAGIC.length + firstSection.length;
        for (int i = 0; i < laterSections.length; i++) {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            for (int j = 0; j < laterSections[i].objects.length; j++) {
                write(payload, laterSections[i].objects[j]);
            }
            encodedLater[i] = encodeSection(payload.toByteArray(), laterSections[i].compressed,
                    laterSections[i].badChecksum);
            totalLength += encodedLater[i].length;
        }

        firstPayload.reset();
        write(firstPayload, object(0, headerData(totalLength)));
        for (int i = 0; i < firstSectionObjects.length; i++) write(firstPayload, firstSectionObjects[i]);
        firstSection = encodeSection(firstPayload.toByteArray(), false, false);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        write(all, MAGIC);
        write(all, firstSection);
        for (int i = 0; i < encodedLater.length; i++) write(all, encodedLater[i]);
        byte[] result = all.toByteArray();
        check(result.length == totalLength, "fixture length stable");
        return result;
    }

    private static byte[] headerData(int fileSize) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(1); out.write(0); out.write(0);
        writeInt(out, fileSize);
        writeInt(out, 0); // contentSize is not interpreted by this native loader's completion path.
        out.write(0); // empty authoring string
        return out.toByteArray();
    }

    private static byte[] image(int format, boolean mutable, int width, int height,
                                byte[] palette, byte[] pixels, int declaredPixelLength,
                                byte[] object3D) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, object3D); // Native m3gLoadImage skips the Object3D base before image fields.
        out.write(format); out.write(mutable ? 1 : 0);
        writeInt(out, width); writeInt(out, height);
        if (!mutable) {
            int paletteLength = palette == null ? 0 : palette.length;
            writeInt(out, paletteLength);
            if (palette != null) write(out, palette);
            int actual = pixels == null ? 0 : pixels.length;
            writeInt(out, declaredPixelLength >= 0 ? declaredPixelLength : actual);
            if (pixels != null) write(out, pixels);
        }
        return out.toByteArray();
    }

    private static byte[] emptyObject3D() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeInt(out, 0); // userID
        writeInt(out, 0); // animation tracks
        writeInt(out, 0); // user parameters
        return out.toByteArray();
    }

    private static byte[] richObject3D() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeInt(out, 0x11223344); // userID
        writeInt(out, 1); // one animation track reference
        writeInt(out, 0x01020304); // reference index; decoder must not follow it
        writeInt(out, 1); // one user parameter
        writeInt(out, 0x55667788); // parameter ID
        writeInt(out, 3); // payload length
        out.write(0x21); out.write(0x22); out.write(0x23);
        return out.toByteArray();
    }

    private static byte[] object(int type, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(type);
        writeInt(out, payload.length);
        write(out, payload);
        return out.toByteArray();
    }

    private static byte[] encodeSection(byte[] raw, boolean compressed, boolean corruptChecksum) {
        byte[] stored = compressed ? deflate(raw) : raw;
        int length = 9 + stored.length + 4;
        byte[] section = new byte[length];
        section[0] = (byte) (compressed ? 1 : 0);
        putInt(section, 1, length);
        putInt(section, 5, raw.length);
        System.arraycopy(stored, 0, section, 9, stored.length);
        Adler32 adler = new Adler32();
        adler.update(section, 0, 9);
        adler.update(stored, 0, stored.length);
        putInt(section, length - 4, (int) adler.getValue());
        if (corruptChecksum) section[length - 1] ^= 1;
        return section;
    }

    private static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater();
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[256];
        while (!deflater.finished()) {
            int count = deflater.deflate(buffer);
            if (count == 0 && !deflater.finished()) throw new AssertionError("deflater stalled");
            out.write(buffer, 0, count);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static void patchAdler(byte[] file, int sectionStart) {
        int sectionLength = readInt(file, sectionStart + 1);
        int checksumAt = sectionStart + sectionLength - 4;
        Adler32 adler = new Adler32();
        adler.update(file, sectionStart, checksumAt - sectionStart);
        putInt(file, checksumAt, (int) adler.getValue());
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >>> 8) & 0xff);
        out.write((value >>> 16) & 0xff);
        out.write((value >>> 24) & 0xff);
    }

    private static void putInt(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xff);
        out[offset + 1] = (byte) ((value >>> 8) & 0xff);
        out[offset + 2] = (byte) ((value >>> 16) & 0xff);
        out[offset + 3] = (byte) ((value >>> 24) & 0xff);
    }

    private static int readInt(byte[] in, int offset) {
        return (in[offset] & 0xff) | ((in[offset + 1] & 0xff) << 8)
                | ((in[offset + 2] & 0xff) << 16) | ((in[offset + 3] & 0xff) << 24);
    }

    private static void write(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void eq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void eq(int expected, int actual, String label) {
        if (expected != actual) throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }

    private static void eq(long expected, long actual, String label) {
        if (expected != actual) throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }

    private static final class Section {
        final byte[][] objects;
        final boolean compressed;
        final boolean badChecksum;
        Section(byte[][] objects, boolean compressed, boolean badChecksum) {
            this.objects = objects;
            this.compressed = compressed;
            this.badChecksum = badChecksum;
        }
    }

    private static final class Image {
        final int index, width, height;
        final int[] argb;
        Image(int index, int width, int height, int[] argb) {
            this.index = index; this.width = width; this.height = height; this.argb = argb;
        }
    }

    private static final class Capture {
        M3gImageDecoder.Result result;
        final List<Image> images = new ArrayList<Image>();
    }
}
