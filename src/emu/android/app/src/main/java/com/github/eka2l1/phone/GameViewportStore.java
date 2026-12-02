package com.github.eka2l1.phone;

import com.github.eka2l1.settings.AppDataStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Persists game viewport rectangles independently from handset/ROM settings. */
final class GameViewportStore {
    private static final String PREFIX = "game-viewport-";
    private final AppDataStore store;
    private final String key;

    private GameViewportStore(AppDataStore store, String key) {
        this.store = store;
        this.key = key;
    }

    static GameViewportStore forKey(String gameKey) {
        String safe = gameKey == null ? "default" : gameKey.trim();
        if (safe.length() == 0) safe = "default";
        return new GameViewportStore(AppDataStore.getAndroidStore(), PREFIX + digest(safe));
    }

    private static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) {
            return Integer.toHexString(value.hashCode());
        }
    }

    ViewportGeometry.Rect read() {
        String value = store.getString(key, "");
        if (value == null || value.length() == 0) return null;
        String[] parts = value.split(",");
        if (parts.length != 4) return null;
        try {
            ViewportGeometry.Rect rect = new ViewportGeometry.Rect(Float.parseFloat(parts[0]),
                    Float.parseFloat(parts[1]), Float.parseFloat(parts[2]), Float.parseFloat(parts[3]));
            return ViewportGeometry.clamp(rect, ViewportGeometry.DEFAULT_MIN_WIDTH, ViewportGeometry.DEFAULT_MIN_HEIGHT);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    void write(ViewportGeometry.Rect rect) {
        if (rect == null || !rect.isFinite()) return;
        store.putString(key, rect.toString());
        store.save();
    }

    void clear() {
        store.putString(key, null);
        store.save();
    }
}
