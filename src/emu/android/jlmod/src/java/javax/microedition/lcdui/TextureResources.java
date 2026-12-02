package javax.microedition.lcdui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.microedition.shell.AppClassLoader.ResourceReader;
import javax.microedition.shell.AppClassLoader.StaticResources;

import ru.playsoftware.j2meloader.util.PNGUtils;

/** Content-addressed static and runtime image resources; never captures the framebuffer. */
public final class TextureResources {
    private static final String TAG = "JLModTextures";
    public static final int MAX_EDGE = 8192;
    public static final long MAX_PIXELS = 16L * 1024L * 1024L;
    public static final int MAX_RESOURCE_BYTES = 32 * 1024 * 1024;
    private static final long MAX_SCAN_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_SCAN_ENTRIES = 65536;
    private static final int MAX_SCAN_IMAGES = 4096;
    private static final long MAX_SCAN_MILLIS = 60000;
    private static volatile Session activeSession = new Session(null, null, false, false);
    // One decoder plus at most the latest pending session, even during rapid option/game changes.
    private static final ThreadPoolExecutor scanner = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), runnable -> {
                Thread thread = new Thread(runnable, "jlmod-texture-scan");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final ThreadPoolExecutor preExtractor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), runnable -> {
                Thread thread = new Thread(runnable, "jlmod-texture-preextract");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    /** Explicit scan for a configured game; it never changes activeSession. */
    public static final class ScanHandle {
        private final Session session;
        private volatile String status = "queued";
        private ScanHandle(Session session) { this.session = session; }
        public void cancel() { session.cancelled = true; }
        public boolean isDone() { return session.finished; }
        public boolean isCancelled() { return session.cancelled; }
        public String getStatus() { return status; }
        public int getEntries() { return session.scanEntries; }
        public int getImages() { return session.scanImages; }
        public int getExported() { return session.exported; }
        public int getSkipped() { return session.skipped; }
        public long getBytes() { return session.scannedBytes; }
    }

    public static ScanHandle startPreExtraction(File workDir, String appId, File appDir) throws IOException {
        TextureOptions options = TextureOptions.load(workDir, appId);
        if (options.root() == null) throw new IOException("Game texture directory unavailable");
        StaticResources resources = javax.microedition.shell.AppClassLoader.resourcesForGame(appDir);
        if (resources == null) throw new IOException("Game res.jar or res/ directory unavailable");
        Session session = new Session(options.root(), resources, true, false, true);
        ScanHandle handle = new ScanHandle(session);
        try {
            preExtractor.execute(() -> {
                handle.status = "scanning";
                try {
                    scan(session);
                } catch (OutOfMemoryError e) {
                    session.skipped++;
                    session.terminalStatus = "failed";
                    Log.e(TAG, "Static texture scan ran out of memory", e);
                } finally {
                    handle.status = session.terminalStatus;
                    session.finished = true;
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw new IOException("Another configured-game scan is already queued", e);
        }
        return handle;
    }

    /** Immutable source/root/options; identity itself is the cancellation token. */
    static final class Session {
        final File root;
        final StaticResources resources;
        final boolean dump;
        final boolean replace;
        final boolean independent;
        volatile boolean cancelled;
        volatile boolean finished;
        volatile int exported;
        volatile int skipped;
        volatile int scanEntries;
        volatile int scanImages;
        volatile long scannedBytes;
        volatile String terminalStatus = "queued";
        final Set<String> aliases = new HashSet<>(); // guarded by TextureResources.class
        boolean scanStarted; // guarded by TextureResources.class

        Session(File root, StaticResources resources, boolean dump, boolean replace) {
            this(root, resources, dump, replace, false);
        }

        Session(File root, StaticResources resources, boolean dump, boolean replace, boolean independent) {
            this.root = root;
            this.resources = resources;
            this.dump = dump;
            this.replace = replace;
            this.independent = independent;
        }
    }

    private TextureResources() {}
    static Session currentSession() { return activeSession; }

    public static synchronized void configure(File workDir, String rawAppId) {
        TextureOptions options = TextureOptions.load(workDir, rawAppId);
        // Resources from the previous game must not be reused before the next loader is ready.
        activeSession = new Session(options.root(), null, options.isDumpEnabled(), options.isReplaceEnabled());
    }

    /** Called after AppClassLoader has installed this MIDlet's resource source, including on restart. */
    public static synchronized void onResourcesReady(StaticResources resources) {
        Session old = activeSession;
        activeSession = new Session(old.root, resources, old.dump, old.replace);
        startScanLocked(activeSession);
    }

    /** Restricts ids to one safe directory component. Kept pure for independent verification. */
    public static String safeAppId(String value) {
        return TextureOptions.safeAppId(value);
    }

    public static boolean isDumpEnabled() { return activeSession.dump; }
    public static boolean isReplaceEnabled() { return activeSession.replace; }
    public static int renderScale() { return activeSession.replace ? 2 : 1; }
    public static String getDumpPath() { return path("dump"); }
    public static String getReplacementPath() { return path("replacements"); }
    private static String path(String child) {
        File root = activeSession.root;
        return root == null ? "Unavailable" : new File(root, child).getAbsolutePath();
    }

    public static synchronized void setOptions(boolean dump, boolean replace) throws IOException {
        Session old = activeSession;
        if (old.root == null) throw new IOException("Game texture directory unavailable");
        TextureOptions.save(old.root, dump, replace);
        activeSession = new Session(old.root, old.resources, dump, replace);
        startScanLocked(activeSession);
    }

    private static void startScanLocked(Session session) {
        if (!session.dump || session.root == null || session.resources == null || session.scanStarted) return;
        session.scanStarted = true;
        scanner.execute(() -> scan(session));
    }

    /** Synchronous entry point, sharing the same once-per-session guard as automatic scans. */
    public static void scanStaticResources() {
        Session session;
        synchronized (TextureResources.class) {
            session = activeSession;
            if (!session.dump || session.root == null || session.resources == null || session.scanStarted) return;
            session.scanStarted = true;
        }
        scan(session);
    }

    private static void scan(Session session) {
        TextureResourcePolicy.Budget budget = new TextureResourcePolicy.Budget(MAX_SCAN_BYTES,
                MAX_SCAN_ENTRIES, MAX_SCAN_IMAGES, MAX_SCAN_MILLIS, () -> sessionActive(session));
        session.terminalStatus = "scanning";
        try (ResourceReader reader = session.resources.open()) {
            reader.forEach((name, source) -> {
                budget.check();
                try {
                    byte[] bytes = source.read(name, MAX_RESOURCE_BYTES, budget);
                    if (bytes != null) scanPayload(session, bytes, name, 0, budget);
                    session.scanEntries = budget.entries();
                    session.scanImages = budget.images();
                    session.scannedBytes = budget.bytes();
                } catch (TextureResourcePolicy.ScanStoppedException e) {
                    throw e;
                } catch (IOException | RuntimeException e) {
                    session.skipped++;
                    if (!"limited".equals(session.terminalStatus)) session.terminalStatus = "partial";
                    Log.w(TAG, "Skipping static resource " + name, e);
                }
            }, budget);
            if (session.terminalStatus.equals("scanning")) {
                session.terminalStatus = session.skipped == 0 ? "complete" : "partial";
            }
        } catch (TextureResourcePolicy.ScanStoppedException e) {
            session.terminalStatus = session.cancelled || e.getMessage().contains("cancel")
                    ? "cancelled" : "limited";
            Log.i(TAG, e.getMessage() + "; entries=" + budget.entries() + ", images=" + budget.images()
                    + ", bytes=" + budget.bytes());
        } catch (IOException | RuntimeException e) {
            session.terminalStatus = "failed";
            session.skipped++;
            Log.w(TAG, "Unable to scan static texture resources", e);
        } catch (OutOfMemoryError e) {
            session.terminalStatus = "failed";
            session.skipped++;
            Log.e(TAG, "Static texture scan ran out of memory", e);
        } finally {
            session.scanEntries = budget.entries();
            session.scanImages = budget.images();
            session.scannedBytes = budget.bytes();
            if (session.cancelled) session.terminalStatus = "cancelled";
            else if (session.terminalStatus.equals("scanning"))
                session.terminalStatus = session.skipped == 0 ? "complete" : "partial";
        }
    }

    private static boolean sessionActive(Session session) {
        return session.independent ? !session.cancelled : activeSession == session && session.dump;
    }

    private static void scanPayload(Session session, byte[] bytes, String name, int depth,
            TextureResourcePolicy.Budget budget) throws IOException {
        budget.check();
        if (bytes.length == 0) return;
        if (looksLikeBitmap(bytes)) {
            budget.image();
            if (exportEncoded(session, name, bytes) && sessionActive(session)) session.exported++;
            else session.skipped++;
        } else if (isM3gCandidate(bytes)) {
            scanM3gPayload(session, bytes, name, budget);
        } else if (isZip(bytes) && depth < 2) {
            scanNestedZip(session, bytes, name, depth + 1, budget);
        }
    }

    private static final class M3gScanStopped extends RuntimeException {
        final TextureResourcePolicy.ScanStoppedException stop;
        M3gScanStopped(TextureResourcePolicy.ScanStoppedException stop) { this.stop = stop; }
    }

    private static boolean isM3gCandidate(byte[] bytes) {
        return bytes.length >= 4 && (bytes[0] & 255) == 0xab && bytes[1] == 0x4a
                && bytes[2] == 0x53 && bytes[3] == 0x52;
    }

    private static void scanM3gPayload(Session session, byte[] bytes, String name,
            TextureResourcePolicy.Budget budget) throws IOException {
        M3gImageDecoder.Limits defaults = M3gImageDecoder.Limits.defaults();
        M3gImageDecoder.Limits limits = new M3gImageDecoder.Limits(
                Math.min(MAX_RESOURCE_BYTES, defaults.maxInputBytes),
                defaults.maxSections, defaults.maxSectionBytes, defaults.maxObjects,
                Math.min(MAX_SCAN_IMAGES, defaults.maxImages), Math.min(MAX_EDGE, defaults.maxWidth),
                Math.min(MAX_EDGE, defaults.maxHeight), (int) Math.min(MAX_PIXELS, defaults.maxPixelsPerImage),
                Math.min(MAX_PIXELS, defaults.maxTotalPixels));
        try {
            M3gImageDecoder.Result result = M3gImageDecoder.decode(bytes, limits,
                    () -> {
                        try {
                            budget.check();
                            return false;
                        } catch (TextureResourcePolicy.ScanStoppedException e) {
                            throw new M3gScanStopped(e);
                        }
                    },
                    (imageIndex, width, height, argb) -> {
                        try {
                            budget.image();
                            budget.consume(argb.length * 4);
                        } catch (TextureResourcePolicy.ScanStoppedException e) {
                            throw new M3gScanStopped(e);
                        }
                        if (exportArgbPixels(session, width, height, argb,
                                name + "!m3g-image2d-" + imageIndex)
                                && sessionActive(session)) session.exported++;
                        else session.skipped++;
                    });
            int failures = result.mutableImages + result.unsupportedImages + result.corruptImages
                    + result.corruptSections + result.limitedImages + result.limitedSections;
            if (result.status == M3gImageDecoder.Status.LIMIT_EXCEEDED) {
                session.skipped += Math.max(1, result.limitedImages + result.limitedSections);
                session.terminalStatus = "limited";
            } else if (result.status == M3gImageDecoder.Status.PARTIAL
                    || result.status == M3gImageDecoder.Status.UNSUPPORTED
                    || result.status == M3gImageDecoder.Status.CORRUPT) {
                session.skipped += Math.max(1, failures);
                if (session.terminalStatus.equals("scanning")) session.terminalStatus = "partial";
            }
            if (result.status != M3gImageDecoder.Status.NOT_M3G
                    && result.status != M3gImageDecoder.Status.NO_IMAGES
                    && result.status != M3gImageDecoder.Status.OK) {
                Log.i(TAG, "M3G scan " + result.status + " for " + name + "; decoded="
                        + result.decodedImages + ", mutable=" + result.mutableImages
                        + ", unsupported=" + result.unsupportedImages + ", corrupt=" + result.corruptImages
                        + ", limited=" + result.limitedImages);
            }
        } catch (M3gScanStopped e) {
            throw e.stop;
        }
    }

    static void scanNestedZip(Session session, byte[] bytes, String prefix, int depth,
            TextureResourcePolicy.Budget budget) throws IOException {
        if (depth > 2) return;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while (true) {
                budget.check();
                entry = zip.getNextEntry();
                if (entry == null) break;
                budget.entry();
                // Even directory entries can carry data; never let getNextEntry drain unmetered bytes.
                // Abort this container on an oversized entry instead of advancing to the next entry.
                if (entry.getSize() > MAX_RESOURCE_BYTES) throw new IOException("Nested ZIP entry exceeds limit");
                byte[] item = TextureResourcePolicy.readBounded(zip, MAX_RESOURCE_BYTES, budget);
                if (!entry.isDirectory()) scanPayload(session, item, prefix + "!" + entry.getName(), depth, budget);
            }
        }
    }

    private static boolean isZip(byte[] bytes) {
        return bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
                && ((bytes[2] == 3 && bytes[3] == 4) || (bytes[2] == 5 && bytes[3] == 6)
                || (bytes[2] == 7 && bytes[3] == 8));
    }

    private static boolean looksLikeBitmap(byte[] bytes) {
        try { BitmapFactory.Options options = bounds(bytes); checkDimensions(options.outWidth, options.outHeight); return true; }
        catch (IOException | RuntimeException ignored) { return false; }
    }

    static final class LoadedResource {
        final Bitmap bitmap;
        final int logicalWidth;
        final int logicalHeight;
        final int pixelsPerUnit;

        LoadedResource(Bitmap bitmap, int logicalWidth, int logicalHeight, int pixelsPerUnit) {
            this.bitmap = bitmap;
            this.logicalWidth = logicalWidth;
            this.logicalHeight = logicalHeight;
            this.pixelsPerUnit = pixelsPerUnit;
        }
    }

    static LoadedResource loadNamedResource(String resourceName) throws IOException {
        String normalized = TextureResourcePolicy.normalizeName(resourceName);
        if (normalized == null) throw new IOException("Invalid resource name");
        Session session = currentSession();
        StaticResources resources = session.resources;
        if (resources == null) throw new IOException("MIDlet resources are not ready");
        byte[] original;
        try (ResourceReader reader = resources.open()) { original = reader.read(normalized, MAX_RESOURCE_BYTES, null); }
        if (original == null) throw new IOException("Can't read static MIDlet resource: " + resourceName);
        return loadEncoded(session, normalized, original);
    }

    static LoadedResource loadEncodedResource(byte[] encoded, String sourceHint) throws IOException {
        return loadEncoded(currentSession(), sourceHint == null ? "runtime" : sourceHint, encoded);
    }

    private static LoadedResource loadEncoded(Session session, String resourceName, byte[] original) throws IOException {
        if (original == null || original.length == 0 || original.length > MAX_RESOURCE_BYTES)
            throw new IOException("Encoded image exceeds safety limit");
        BitmapFactory.Options originalBounds = bounds(original);
        checkDimensions(originalBounds.outWidth, originalBounds.outHeight);
        String fileName = session.dump || session.replace ? TextureResourcePolicy.contentFileName(original) : null;
        Bitmap replacement = null;
        if (session.replace) {
            File file = childFile(session, "replacements", fileName);
            if (file != null && file.isFile()) {
                try {
                    byte[] bytes = readBounded(file, MAX_RESOURCE_BYTES);
                    BitmapFactory.Options replacementBounds = bounds(bytes);
                    checkDimensions(replacementBounds.outWidth, replacementBounds.outHeight);
                    if (isIntegerUpscale(originalBounds.outWidth, originalBounds.outHeight,
                            replacementBounds.outWidth, replacementBounds.outHeight)) {
                        replacement = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    } else Log.w(TAG, "Ignoring replacement with invalid scale/aspect: " + file);
                } catch (IOException | RuntimeException e) { Log.w(TAG, "Ignoring invalid replacement: " + file, e); }
            }
        }
        Bitmap originalBitmap = null;
        try {
            if (replacement == null || session.dump) {
                originalBitmap = PNGUtils.getFixedBitmap(original, 0, original.length);
                if (originalBitmap == null) throw new IOException("Can't decode MIDlet image: " + resourceName);
                if (session.dump) {
                    try { dumpOriginal(session, originalBitmap, resourceName, fileName); }
                    catch (IOException e) { Log.w(TAG, "Could not export texture " + resourceName, e); }
                }
            }
        } catch (IOException | RuntimeException e) {
            if (replacement != null) replacement.recycle();
            throw e;
        }
        if (replacement != null && originalBitmap != null) originalBitmap.recycle();
        Bitmap selected = replacement == null ? originalBitmap : replacement;
        int scale = replacement == null ? 1 : selected.getWidth() / originalBounds.outWidth;
        return new LoadedResource(selected, originalBounds.outWidth, originalBounds.outHeight, scale);
    }

    /** Exports immutable 3D texture source pixels; never accepts a render target or screenshot. */
    public static void exportArgbPixels(int width, int height, int[] pixels, String source) {
        exportArgbPixels(activeSession, width, height, pixels, source);
    }

    private static boolean exportArgbPixels(Session session, int width, int height, int[] pixels, String source) {
        if (session == null || !session.dump || pixels == null || width <= 0 || height <= 0
                || width > MAX_EDGE || height > MAX_EDGE || (long) width * height > MAX_PIXELS
                || pixels.length != width * height || !sessionActive(session)) return false;
        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
            java.io.ByteArrayOutputStream encoded = new java.io.ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)) return false;
            return exportEncoded(session, source == null ? "3d-texture" : source, encoded.toByteArray());
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "Could not export 3D texture source", e);
            return false;
        } catch (OutOfMemoryError e) {
            Log.e(TAG, "Could not export 3D texture source: out of memory", e);
            return false;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    /** Converts original M3G Image2D byte pixels to an image; blank mutable Image2D has no byte source. */
    public static void exportImage2DPixels(int format, int width, int height, byte[] data) {
        if (!isDumpEnabled()) return;
        if (data == null || width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE
                || (long) width * height > MAX_PIXELS) return;
        int bpp = format == 96 || format == 97 ? 1 : format == 98 ? 2 : format == 99 ? 3 : format == 100 ? 4 : 0;
        if (bpp == 0 || data.length != (long) width * height * bpp) return;
        int[] pixels = new int[width * height];
        int p = 0;
        for (int i = 0; i < pixels.length; i++) {
            int a = 255, r, g, b;
            if (format == 96) { r = 255; g = 255; b = 255; a = data[p++] & 255; }
            else if (format == 97) { r = g = b = data[p++] & 255; }
            else if (format == 98) { r = g = b = data[p++] & 255; a = data[p++] & 255; }
            else if (format == 99) { r = data[p++] & 255; g = data[p++] & 255; b = data[p++] & 255; }
            else { r = data[p++] & 255; g = data[p++] & 255; b = data[p++] & 255; a = data[p++] & 255; }
            pixels[i] = a << 24 | r << 16 | g << 8 | b;
        }
        exportArgbPixels(width, height, pixels, "m3g-image2d-" + format + "-" + width + "x" + height);
    }

    /** Expands immutable paletted Image2D source pixels through the same ARGB export path. */
    public static void exportImage2DPalettePixels(int format, int width, int height,
            byte[] indices, byte[] palette) {
        if (!isDumpEnabled() || indices == null || palette == null || width <= 0 || height <= 0
                || width > MAX_EDGE || height > MAX_EDGE || (long) width * height > MAX_PIXELS
                || indices.length != (long) width * height) return;
        int bpp = format == 96 || format == 97 ? 1 : format == 98 ? 2 : format == 99 ? 3 : format == 100 ? 4 : 0;
        if (bpp == 0 || palette.length == 0 || palette.length % bpp != 0) return;
        int entries = Math.min(256, palette.length / bpp);
        int[] argb = new int[indices.length];
        for (int i = 0; i < indices.length; i++) {
            int entry = indices[i] & 255;
            if (entry >= entries) return;
            int p = entry * bpp;
            int a = 255, r, g, b;
            if (format == 96) { r = 255; g = 255; b = 255; a = palette[p] & 255; }
            else if (format == 97) { r = g = b = palette[p] & 255; }
            else if (format == 98) { r = g = b = palette[p] & 255; a = palette[p + 1] & 255; }
            else if (format == 99) { r = palette[p] & 255; g = palette[p + 1] & 255; b = palette[p + 2] & 255; }
            else { r = palette[p] & 255; g = palette[p + 1] & 255; b = palette[p + 2] & 255; a = palette[p + 3] & 255; }
            argb[i] = a << 24 | r << 16 | g << 8 | b;
        }
        exportArgbPixels(width, height, argb, "m3g-image2d-palette-" + format + "-" + width + "x" + height);
    }

    /** Scan-only decoding neither loads replacements nor shares a bitmap with live Image instances. */
    private static boolean exportEncoded(Session session, String name, byte[] encoded) throws IOException {
        BitmapFactory.Options sourceBounds = bounds(encoded);
        int expectedWidth = sourceBounds.outWidth;
        int expectedHeight = sourceBounds.outHeight;
        String fileName = TextureResourcePolicy.contentFileName(encoded);
        synchronized (TextureResources.class) {
            if (!sessionActive(session) || !session.dump) return false;
            File file = childFile(session, "dump", fileName);
            if (file != null && file.isFile()) {
                if (isValidPngFile(file, expectedWidth, expectedHeight)) {
                    dumpOriginal(session, null, name, fileName);
                    return true;
                }
                if (!file.delete()) throw new IOException("Can't remove invalid dump PNG: " + file);
            }
        }
        Bitmap bitmap = PNGUtils.getFixedBitmap(encoded, 0, encoded.length);
        if (bitmap == null) throw new IOException("Can't decode scan image: " + name);
        try {
            dumpOriginal(session, bitmap, name, fileName);
            File file = childFile(session, "dump", fileName);
            return file != null && isValidPngFile(file, expectedWidth, expectedHeight);
        } finally { bitmap.recycle(); }
    }

    private static BitmapFactory.Options bounds(byte[] data) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        int[] png = TextureResourcePolicy.pngHeaderDimensions(data);
        if (png != null) {
            checkDimensions(png[0], png[1]);
            options.outWidth = png[0];
            options.outHeight = png[1];
        } else {
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("Not a decodable bitmap");
        return options;
    }

    private static void checkDimensions(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE
                || (long) width * height > MAX_PIXELS) throw new IOException("Texture dimensions exceed safety limit");
    }

    public static boolean isIntegerUpscale(int width, int height, int replacementWidth, int replacementHeight) {
        if (width <= 0 || height <= 0 || replacementWidth < width || replacementHeight < height
                || replacementWidth > MAX_EDGE || replacementHeight > MAX_EDGE
                || (long) replacementWidth * replacementHeight > MAX_PIXELS) return false;
        if (replacementWidth % width != 0 || replacementHeight % height != 0) return false;
        int sx = replacementWidth / width;
        return sx >= 1 && sx == replacementHeight / height;
    }

    private static File childFile(Session session, String child, String name) {
        if (session.root == null) return null;
        try {
            File base = session.root.getCanonicalFile();
            File result = new File(new File(base, child), name).getCanonicalFile();
            return result.getPath().startsWith(base.getPath() + File.separator) ? result : null;
        } catch (IOException e) { return null; }
    }

    /** Validates a complete PNG file before reusing a content-addressed dump. */
    private static boolean isValidPngFile(File file) {
        return isValidPngFile(file, -1, -1);
    }

    private static boolean isValidPngFile(File file, int expectedWidth, int expectedHeight) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > MAX_RESOURCE_BYTES) return false;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = TextureResourcePolicy.readBounded(in, MAX_RESOURCE_BYTES, null);
            return TextureResourcePolicy.isValidPng(bytes, expectedWidth, expectedHeight, MAX_EDGE, MAX_PIXELS);
        } catch (IOException e) { return false; }
    }

    private static byte[] readBounded(File file, int maxBytes) throws IOException {
        if (file.length() <= 0 || file.length() > maxBytes) throw new IOException("Replacement file size exceeds safety limit");
        try (FileInputStream in = new FileInputStream(file)) { return TextureResourcePolicy.readBounded(in, maxBytes, null); }
    }

    /** Compression runs outside the lifecycle lock; only a still-active session may commit it. */
    static void dumpOriginal(Session session, Bitmap bitmap, String resourceName, String fileName) throws IOException {
        File file;
        File mapFile;
        File temp;
        synchronized (TextureResources.class) {
            if (!sessionActive(session) || !session.dump) return;
            file = childFile(session, "dump", fileName);
            mapFile = childFile(session, "", "resource-map.tsv");
            if (file == null || mapFile == null) throw new IOException("Invalid dump path");
            File parent = file.getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Can't create " + parent);
            if (file.isFile()) { recordAlias(session, mapFile, resourceName, fileName); return; }
            if (bitmap == null) throw new IOException("Missing source bitmap");
            temp = File.createTempFile("texture-", ".tmp", parent);
        }
        try {
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(temp))) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("PNG compression failed");
            }
            synchronized (TextureResources.class) {
                if (!sessionActive(session) || !session.dump) return;
                if (!file.isFile() && !temp.renameTo(file)) throw new IOException("Can't commit texture PNG: " + file);
                recordAlias(session, mapFile, resourceName, fileName);
            }
        } finally {
            if (temp.exists() && !temp.delete()) Log.w(TAG, "Can't remove temporary texture file");
        }
    }

    /** Called only while holding the lifecycle/commit lock. */
    private static void recordAlias(Session session, File mapFile, String resourceName, String fileName) throws IOException {
        String source = resourceName.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        if (source.length() > 1024) source = source.substring(0, 1024);
        String alias = fileName + "\t" + source;
        if (session.aliases.size() < 8192 && !session.aliases.contains(alias)) {
            try (java.io.FileWriter writer = new java.io.FileWriter(mapFile, true)) { writer.write(alias + "\n"); }
            session.aliases.add(alias);
        }
    }
}
