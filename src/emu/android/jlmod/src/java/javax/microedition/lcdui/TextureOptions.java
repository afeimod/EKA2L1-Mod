package javax.microedition.lcdui;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;

/** Per-game options usable before a MIDlet or Android activity has started. */
public final class TextureOptions {
    private final File root;
    private final boolean dump;
    private final boolean replace;

    private TextureOptions(File root, boolean dump, boolean replace) {
        this.root = root;
        this.dump = dump;
        this.replace = replace;
    }

    public static TextureOptions load(File workDir, String appId) {
        File root = workDir == null ? null : new File(new File(workDir, "textures"), safeAppId(appId));
        Properties settings = new Properties();
        if (root != null) {
            File file = new File(root, "settings.properties");
            try (FileInputStream in = new FileInputStream(file)) {
                if (file.length() <= 65536) settings.load(in);
            } catch (IOException ignored) { }
        }
        return new TextureOptions(root, Boolean.parseBoolean(settings.getProperty("dump", "false")),
                Boolean.parseBoolean(settings.getProperty("replace", "false")));
    }

    File root() { return root; }
    public boolean isDumpEnabled() { return dump; }
    public boolean isReplaceEnabled() { return replace; }
    public String getDumpPath() { return path("dump"); }
    public String getReplacementPath() { return path("replacements"); }
    private String path(String child) { return root == null ? "Unavailable" : new File(root, child).getAbsolutePath(); }

    public TextureOptions save(boolean dump, boolean replace) throws IOException {
        save(root, dump, replace);
        return new TextureOptions(root, dump, replace);
    }

    static synchronized void save(File root, boolean dump, boolean replace) throws IOException {
        if (root == null) throw new IOException("Game texture directory unavailable");
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory())
            throw new IOException("Can't create " + root);
        Properties settings = new Properties();
        settings.setProperty("dump", Boolean.toString(dump));
        settings.setProperty("replace", Boolean.toString(replace));
        File temp = File.createTempFile("settings-", ".tmp", root);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                settings.store(out, "JL-Mod per-game texture options");
                out.getFD().sync();
            }
            if (!temp.renameTo(new File(root, "settings.properties")))
                throw new IOException("Can't commit texture options");
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    static String safeAppId(String value) {
        if (value == null || value.trim().isEmpty()) return "app";
        String raw = value.trim();
        String safe = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        while (safe.startsWith(".")) safe = safe.substring(1);
        if (safe.isEmpty()) safe = "app";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder suffix = new StringBuilder();
            for (int i = 0; i < 4; i++) suffix.append(String.format(Locale.ROOT, "%02x", digest[i]));
            safe = (safe.length() > 80 ? safe.substring(0, 80) : safe) + "-" + suffix;
        } catch (Exception ignored) { }
        return safe.length() > 96 ? safe.substring(0, 96) : safe;
    }
}
