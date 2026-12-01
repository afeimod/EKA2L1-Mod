package javax.microedition.lcdui;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Android-independent identity and work limits shared by runtime loads and archive scans. */
public final class TextureResourcePolicy {
    private TextureResourcePolicy() {}

    public static String contentFileName(byte[] encoded) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(encoded);
            char[] hex = new char[digest.length * 2];
            char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                hex[i * 2] = digits[(digest[i] & 255) >>> 4];
                hex[i * 2 + 1] = digits[digest[i] & 15];
            }
            return "texture-" + new String(hex) + ".png";
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 unavailable", e);
        }
    }

    /** Accept historical slash variants, rejecting path traversal components rather than '..' in a leaf. */
    public static String normalizeName(String name) {
        if (name == null || name.indexOf('\0') >= 0) return null;
        String normalized = name.replace('\\', '/').replaceAll("/+", "/");
        if (normalized.startsWith("/")) normalized = normalized.substring(1);
        if (normalized.isEmpty()) return null;
        for (String component : normalized.split("/", -1)) {
            if (component.isEmpty() || component.equals(".") || component.equals("..")) return null;
        }
        return normalized;
    }

    public static final class ScanStoppedException extends IOException {
        public ScanStoppedException(String reason) { super(reason); }
    }

    /** IHDR dimensions do not depend on CRC validity; the existing PNG repair decoder ignores CRCs. */
    public static int[] pngHeaderDimensions(byte[] data) throws IOException {
        int[] signature = {137, 80, 78, 71, 13, 10, 26, 10};
        if (data.length < 33) return null;
        for (int i = 0; i < signature.length; i++) if ((data[i] & 255) != signature[i]) return null;
        if (data[8] != 0 || data[9] != 0 || data[10] != 0 || data[11] != 13
                || data[12] != 'I' || data[13] != 'H' || data[14] != 'D' || data[15] != 'R') return null;
        int width = bigEndianInt(data, 16), height = bigEndianInt(data, 20);
        if (width <= 0 || height <= 0) throw new IOException("Invalid PNG dimensions");
        return new int[]{width, height};
    }

    private static int bigEndianInt(byte[] data, int offset) {
        return (data[offset] & 255) << 24 | (data[offset + 1] & 255) << 16
                | (data[offset + 2] & 255) << 8 | data[offset + 3] & 255;
    }

    /** Avoid java.util.function, which is absent on supported Android API 21-23 devices. */
    public interface Active { boolean isActive(); }

    /** One budget spans outer resources, nested archives and non-image entries alike. */
    public static final class Budget {
        private final long maxBytes;
        private final int maxEntries;
        private final int maxImages;
        private final long deadlineNanos;
        private final Active active;
        private long bytes;
        private int entries;
        private int images;

        public Budget(long maxBytes, int maxEntries, int maxImages, long maxMillis, Active active) {
            if (maxBytes < 0 || maxEntries < 0 || maxImages < 0 || maxMillis < 0 || active == null)
                throw new IllegalArgumentException("Invalid scan budget");
            this.maxBytes = maxBytes;
            this.maxEntries = maxEntries;
            this.maxImages = maxImages;
            this.active = active;
            this.deadlineNanos = System.nanoTime() + maxMillis * 1_000_000L;
        }

        public void check() throws ScanStoppedException {
            if (!active.isActive() || Thread.currentThread().isInterrupted())
                throw new ScanStoppedException("Scan cancelled");
            if (System.nanoTime() - deadlineNanos >= 0) throw new ScanStoppedException("Scan time limit reached");
        }

        public void entry() throws ScanStoppedException {
            check();
            if (entries >= maxEntries) throw new ScanStoppedException("Scan entry limit reached");
            entries++;
        }

        public void image() throws ScanStoppedException {
            check();
            if (images >= maxImages) throw new ScanStoppedException("Scan image limit reached");
            images++;
        }

        public void consume(int count) throws ScanStoppedException {
            check();
            if (count < 0 || count > maxBytes - bytes)
                throw new ScanStoppedException("Scan decompressed byte limit reached");
            bytes += count;
        }

        public long bytes() { return bytes; }
        public int entries() { return entries; }
        public int images() { return images; }
        public int readAllowance(int requested) throws ScanStoppedException {
            check();
            // Allow one extra byte to distinguish an exactly-full stream from one exceeding the budget.
            return (int) Math.min(requested, Math.min(Integer.MAX_VALUE, maxBytes - bytes + 1));
        }
    }

    public static byte[] readBounded(InputStream in, int maxBytes, Budget budget) throws IOException {
        if (maxBytes <= 0) throw new IllegalArgumentException("Invalid resource limit");
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        while (true) {
            int allowance = (int) Math.min(buffer.length, (long) maxBytes - total + 1);
            if (budget != null) allowance = budget.readAllowance(allowance);
            int count = in.read(buffer, 0, allowance);
            if (count < 0) break;
            if (count == 0) continue;
            if (budget != null) budget.consume(count);
            if (count > maxBytes - total) throw new IOException("Resource exceeds size limit");
            total += count;
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
