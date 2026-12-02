import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.microedition.lcdui.TextureResourcePolicy;
import javax.microedition.lcdui.TextureResourcePolicy.Budget;
import javax.microedition.lcdui.TextureResourcePolicy.ScanStoppedException;

/** Run with javac/java; no Android runtime or test framework is required. */
public final class TextureResourcePolicyTest {
    private static int checks;
    private interface Checked { void run() throws Exception; }
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("check " + checks); }
    private static void stopped(Checked action) throws Exception {
        try { action.run(); throw new AssertionError("Expected scan cancellation/limit"); }
        catch (ScanStoppedException expected) { checks++; }
    }
    private static Budget budget(long bytes, int entries, int images) {
        return new Budget(bytes, entries, images, 60000, () -> true);
    }

    private static void writeChunk(DataOutputStream out, String name, byte[] payload) throws IOException {
        byte[] type = name.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(payload);
        out.writeInt(payload.length);
        out.write(type);
        out.write(payload);
        out.writeInt((int) crc.getValue());
    }

    /** A real 2x1 RGBA image: filter zero, opaque red, half-transparent blue. */
    private static byte[] png(int width, int height, byte[] compressedPixels) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        DataOutputStream fields = new DataOutputStream(header);
        fields.writeInt(width);
        fields.writeInt(height);
        fields.write(new byte[]{8, 6, 0, 0, 0});
        writeChunk(out, "IHDR", header.toByteArray());
        if (compressedPixels != null) writeChunk(out, "IDAT", compressedPixels);
        writeChunk(out, "IEND", new byte[0]);
        return bytes.toByteArray();
    }

    private static boolean validPng(byte[] bytes, int width, int height) {
        return TextureResourcePolicy.isValidPng(bytes, width, height, 8192, 16L * 1024 * 1024);
    }

    private static void checkPngValidation() throws IOException {
        byte[] pixels = {0, (byte) 255, 0, 0, (byte) 255, 0, 0, (byte) 255, (byte) 128};
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream zlib = new DeflaterOutputStream(compressed)) { zlib.write(pixels); }
        byte[] idat = compressed.toByteArray();
        try (InflaterInputStream zlib = new InflaterInputStream(new ByteArrayInputStream(idat))) {
            check(Arrays.equals(pixels, TextureResourcePolicy.readBounded(zlib, 100, null)));
        }
        byte[] valid = png(2, 1, idat);
        check(validPng(valid, 2, 1));
        check(validPng(valid, -1, -1));
        check(!validPng(png(2, 1, null), 2, 1));
        byte[] badCrc = valid.clone();
        badCrc[29] ^= 1; // IHDR checksum, independent of dimension validity.
        check(!validPng(badCrc, 2, 1));
        byte[] badDataCrc = valid.clone();
        badDataCrc[41] ^= 1; // First compressed IDAT byte, checksum unchanged.
        check(!validPng(badDataCrc, 2, 1));
        check(!validPng(Arrays.copyOf(valid, valid.length - 1), 2, 1));
        check(!validPng(Arrays.copyOf(valid, 42), 2, 1));
        check(!validPng(png(0, 1, idat), -1, -1));
        check(!validPng(png(2, -1, idat), -1, -1));
        check(!validPng(png(8193, 1, idat), -1, -1));
        check(!validPng(png(8192, 8192, idat), -1, -1));
        check(!validPng(valid, 3, 1));
        check(!validPng(valid, 2, 2));
        check(!validPng(Arrays.copyOf(valid, valid.length + 1), 2, 1));
    }

    public static void main(String[] args) throws Exception {
        checkPngValidation();
        byte[] first = "abc".getBytes(StandardCharsets.UTF_8);
        String key = TextureResourcePolicy.contentFileName(first);
        check(key.equals("texture-ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad.png"));
        check(key.equals(TextureResourcePolicy.contentFileName(Arrays.copyOf(first, first.length))));
        check(!key.equals(TextureResourcePolicy.contentFileName(new byte[]{'a', 'b', 'd'})));
        check("assets/icon..png".equals(TextureResourcePolicy.normalizeName("///assets\\icon..png")));
        check("assets/icon.png".equals(TextureResourcePolicy.normalizeName("assets//icon.png")));
        check(TextureResourcePolicy.normalizeName("assets/../outside.png") == null);
        check(TextureResourcePolicy.normalizeName("./icon.png") == null);
        check(TextureResourcePolicy.normalizeName("a/\0b") == null);
        byte[] ihdr = new byte[33];
        byte[] signature = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
        System.arraycopy(signature, 0, ihdr, 0, signature.length);
        ihdr[11] = 13; ihdr[12] = 'I'; ihdr[13] = 'H'; ihdr[14] = 'D'; ihdr[15] = 'R';
        ihdr[19] = 2; ihdr[23] = 3;
        // Deliberately invalid CRC: dimensions must still reach the legacy repair decoder.
        ihdr[29] = (byte) 255;
        check(Arrays.equals(new int[]{2, 3}, TextureResourcePolicy.pngHeaderDimensions(ihdr)));
        check(TextureResourcePolicy.pngHeaderDimensions(Arrays.copyOf(ihdr, 32)) == null);
        ihdr[11] = 12;
        check(TextureResourcePolicy.pngHeaderDimensions(ihdr) == null);
        ihdr[11] = 13; ihdr[16] = (byte) 128;
        try {
            TextureResourcePolicy.pngHeaderDimensions(ihdr);
            throw new AssertionError("Expected signed/overflowing PNG dimensions to be rejected");
        } catch (IOException expected) { checks++; }

        Budget aggregate = budget(5, 100, 2);
        TextureResourcePolicy.readBounded(new ByteArrayInputStream(new byte[3]), 100, aggregate);
        stopped(() -> TextureResourcePolicy.readBounded(new ByteArrayInputStream(new byte[3]), 100, aggregate));
        check(aggregate.bytes() <= 5);

        Budget entries = budget(100, 2, 100);
        entries.entry(); entries.entry();
        stopped(entries::entry);
        check(entries.entries() == 2);
        Budget separateImageLimit = budget(100, 5000, 1);
        for (int i = 0; i < 4097; i++) separateImageLimit.entry();
        separateImageLimit.image();
        stopped(separateImageLimit::image);
        check(separateImageLimit.entries() == 4097);

        AtomicBoolean active = new AtomicBoolean(true);
        Budget cancelled = new Budget(20000, 10, 10, 60000, active::get);
        InputStream cancelsDuringRead = new ByteArrayInputStream(new byte[16000]) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                int result = super.read(b, off, len);
                active.set(false);
                return result;
            }
        };
        stopped(() -> TextureResourcePolicy.readBounded(cancelsDuringRead, 20000, cancelled));
        stopped(() -> new Budget(100, 10, 10, 0, () -> true).check());

        check(TextureResourcePolicy.readBounded(new ByteArrayInputStream(new byte[32]), 32, null).length == 32);
        try {
            TextureResourcePolicy.readBounded(new ByteArrayInputStream(new byte[33]), 32, null);
            throw new AssertionError("Expected per-resource limit");
        } catch (IOException expected) { checks++; }
        Budget exactTotal = budget(32, 1, 1);
        check(TextureResourcePolicy.readBounded(new ByteArrayInputStream(new byte[32]), 32, exactTotal).length == 32);
        check(exactTotal.bytes() == 32);

        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(encoded)) {
            zip.putNextEntry(new ZipEntry("not-an-image.dat"));
            zip.write(new byte[65536]);
            zip.closeEntry();
        }
        check(encoded.size() < 1024);
        Budget zipBudget = budget(1024, 10, 10);
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(encoded.toByteArray()))) {
            check(zip.getNextEntry() != null);
            zipBudget.entry();
            stopped(() -> TextureResourcePolicy.readBounded(zip, 65536, zipBudget));
        }
        check(zipBudget.bytes() <= 1024);
        System.out.println("TextureResourcePolicyTest: " + checks + " checks passed");
    }
}
