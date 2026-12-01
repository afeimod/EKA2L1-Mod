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
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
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

    /** Immutable source/root/options; identity itself is the cancellation token. */
    static final class Session {
        final File root;
        final StaticResources resources;
        final boolean dump;
        final boolean replace;
        final Set<String> aliases = new HashSet<>(); // guarded by TextureResources.class
        boolean scanStarted; // guarded by TextureResources.class

        Session(File root, StaticResources resources, boolean dump, boolean replace) {
            this.root = root;
            this.resources = resources;
            this.dump = dump;
            this.replace = replace;
        }
    }

    private TextureResources() {}
    static Session currentSession() { return activeSession; }

    public static synchronized void configure(File workDir, String rawAppId) {
        File root = workDir == null ? null : new File(new File(workDir, "textures"), safeAppId(rawAppId));
        Properties settings = new Properties();
        if (root != null) {
            try (FileInputStream in = new FileInputStream(new File(root, "settings.properties"))) {
                settings.load(in);
            } catch (IOException ignored) { }
        }
        // Resources from the previous game must not be reused before the next loader is ready.
        activeSession = new Session(root, null, Boolean.parseBoolean(settings.getProperty("dump", "false")),
                Boolean.parseBoolean(settings.getProperty("replace", "false")));
    }

    /** Called after AppClassLoader has installed this MIDlet's resource source, including on restart. */
    public static synchronized void onResourcesReady(StaticResources resources) {
        Session old = activeSession;
        activeSession = new Session(old.root, resources, old.dump, old.replace);
        startScanLocked(activeSession);
    }

    /** Restricts ids to one safe directory component. Kept pure for independent verification. */
    public static String safeAppId(String value) {
        if (value == null || value.trim().isEmpty()) return "app";
        String raw = value.trim();
        String safe = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        while (safe.startsWith(".")) safe = safe.substring(1);
        if (safe.isEmpty()) safe = "app";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder suffix = new StringBuilder();
            for (int i = 0; i < 4; i++) suffix.append(String.format(Locale.ROOT, "%02x", digest[i]));
            safe = (safe.length() > 80 ? safe.substring(0, 80) : safe) + "-" + suffix;
        } catch (Exception ignored) { }
        return safe.length() > 96 ? safe.substring(0, 96) : safe;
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
        if (!old.root.isDirectory() && !old.root.mkdirs()) throw new IOException("Can't create " + old.root);
        Properties settings = new Properties();
        settings.setProperty("dump", Boolean.toString(dump));
        settings.setProperty("replace", Boolean.toString(replace));
        File temp = File.createTempFile("settings-", ".tmp", old.root);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                settings.store(out, "JL-Mod per-game texture options");
                out.getFD().sync();
            }
            if (!temp.renameTo(new File(old.root, "settings.properties")))
                throw new IOException("Can't commit texture options");
        } finally {
            if (temp.exists() && !temp.delete()) Log.w(TAG, "Can't remove temporary settings file");
        }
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
                MAX_SCAN_ENTRIES, MAX_SCAN_IMAGES, MAX_SCAN_MILLIS, () -> activeSession == session && session.dump);
        try (ResourceReader reader = session.resources.open()) {
            reader.forEach((name, source) -> {
                budget.check();
                try {
                    byte[] bytes = source.read(name, MAX_RESOURCE_BYTES, budget);
                    if (bytes != null) scanPayload(session, bytes, name, 0, budget);
                } catch (TextureResourcePolicy.ScanStoppedException e) {
                    throw e;
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "Skipping static resource " + name, e);
                }
            }, budget);
        } catch (TextureResourcePolicy.ScanStoppedException e) {
            Log.i(TAG, e.getMessage() + "; entries=" + budget.entries() + ", images=" + budget.images()
                    + ", bytes=" + budget.bytes());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Static texture scan stopped", e);
        }
    }

    private static void scanPayload(Session session, byte[] bytes, String name, int depth,
            TextureResourcePolicy.Budget budget) throws IOException {
        budget.check();
        if (bytes.length == 0) return;
        if (looksLikeBitmap(bytes)) {
            budget.image();
            exportEncoded(session, name, bytes);
        } else if (isZip(bytes) && depth < 2) {
            scanNestedZip(session, bytes, name, depth + 1, budget);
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

    /** Scan-only decoding neither loads replacements nor shares a bitmap with live Image instances. */
    private static void exportEncoded(Session session, String name, byte[] encoded) throws IOException {
        String fileName = TextureResourcePolicy.contentFileName(encoded);
        synchronized (TextureResources.class) {
            if (activeSession != session || !session.dump) return;
            File file = childFile(session, "dump", fileName);
            if (file != null && file.isFile()) { dumpOriginal(session, null, name, fileName); return; }
        }
        Bitmap bitmap = PNGUtils.getFixedBitmap(encoded, 0, encoded.length);
        if (bitmap == null) throw new IOException("Can't decode scan image: " + name);
        try { dumpOriginal(session, bitmap, name, fileName); }
        finally { bitmap.recycle(); }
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
            if (activeSession != session || !session.dump) return;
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
                if (activeSession != session || !session.dump) return;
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
