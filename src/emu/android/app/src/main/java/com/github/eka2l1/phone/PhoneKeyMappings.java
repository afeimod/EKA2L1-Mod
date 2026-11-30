package com.github.eka2l1.phone;

import com.github.eka2l1.emu.Keycode;
import com.github.eka2l1.settings.AppDataStore;

import java.util.HashMap;
import java.util.Map;

/** Persistent per-handset mappings for every physical and navigation key. */
public final class PhoneKeyMappings {
    private static final String STORE_KEY = "phone-key-mappings";
    private static Map<String, String> cachedMappings;
    private static final String[] KEY_LABELS = {
            "上", "下", "左", "右", "中键", "左软键", "右软键", "拨号", "挂断", "菜单", "清除",
            "发送", "编辑", "音量+", "音量-", "播放 / 暂停", "停止", "A", "B", "*", "#",
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9"
    };
    private static final int[] KEY_CODES = {
            Keycode.KEY_UP, Keycode.KEY_DOWN, Keycode.KEY_LEFT, Keycode.KEY_RIGHT, Keycode.KEY_FIRE,
            Keycode.KEY_SOFT_LEFT, Keycode.KEY_SOFT_RIGHT, Keycode.KEY_CALL, Keycode.KEY_END,
            Keycode.KEY_MENU, Keycode.KEY_CLEAR, Keycode.KEY_SEND, Keycode.KEY_EDIT,
            Keycode.KEY_VOLUME_UP, Keycode.KEY_VOLUME_DOWN, Keycode.KEY_MEDIA_PLAY, Keycode.KEY_MEDIA_STOP,
            Keycode.KEY_A, Keycode.KEY_B,
            Keycode.KEY_STAR, Keycode.KEY_POUND, Keycode.KEY_NUM0, Keycode.KEY_NUM1,
            Keycode.KEY_NUM2, Keycode.KEY_NUM3, Keycode.KEY_NUM4, Keycode.KEY_NUM5,
            Keycode.KEY_NUM6, Keycode.KEY_NUM7, Keycode.KEY_NUM8, Keycode.KEY_NUM9
    };

    private PhoneKeyMappings() {}

    public static int get(String asset, String control, int fallback, boolean ngageGame) {
        String key = asset + ":" + control;
        Map<String, String> mappings = mappings();
        String saved = mappings.get(key);
        if (saved != null) {
            try {
                return Integer.decode(saved);
            } catch (NumberFormatException ignored) {
                // An invalid stored entry falls back to the handset default.
            }
        }
        if ("n86".equals(asset) && ngageGame) {
            if ("key:7".equals(control)) return Keycode.KEY_A;
            if ("key:8".equals(control)) return Keycode.KEY_B;
        }
        if ("n86".equals(asset)) {
            switch (control) {
                case "key:6": return Keycode.KEY_STAR;
                case "key:7": return Keycode.KEY_NUM5;
                case "key:8": return Keycode.KEY_NUM8;
                case "key:9": return Keycode.KEY_POUND;
            }
        }
        return fallback;
    }

    public static void put(String asset, String control, int value) {
        AppDataStore store = AppDataStore.getAndroidStore();
        Map<String, String> mappings = mappings();
        mappings.put(asset + ":" + control, Integer.toString(value));
        cachedMappings = mappings;
        store.putStringMap(STORE_KEY, mappings);
        store.save();
    }

    public static void reset(String asset, String control) {
        AppDataStore store = AppDataStore.getAndroidStore();
        Map<String, String> mappings = mappings();
        mappings.remove(asset + ":" + control);
        cachedMappings = mappings;
        store.putStringMap(STORE_KEY, mappings);
        store.save();
    }

    private static synchronized Map<String, String> mappings() {
        if (cachedMappings == null) {
            cachedMappings = AppDataStore.getAndroidStore().getStringMap(STORE_KEY);
        }
        return new HashMap<>(cachedMappings);
    }

    public static int defaultValue(String asset, String control) {
        if ("n86".equals(asset)) {
            switch (control) {
                case "key:6": return Keycode.KEY_STAR;
                case "key:7": return Keycode.KEY_NUM5;
                case "key:8": return Keycode.KEY_NUM8;
                case "key:9": return Keycode.KEY_POUND;
                case "nav:up": return Keycode.KEY_UP;
                case "nav:down": return Keycode.KEY_DOWN;
                case "nav:left": return Keycode.KEY_LEFT;
                case "nav:right": return Keycode.KEY_RIGHT;
            }
        }
        switch (control) {
            case "nav:up": return Keycode.KEY_UP;
            case "nav:down": return Keycode.KEY_DOWN;
            case "nav:left": return Keycode.KEY_LEFT;
            case "nav:right": return Keycode.KEY_RIGHT;
            case "nav:center": return Keycode.KEY_FIRE;
            default: return 0;
        }
    }

    public static String[] optionLabels(int currentCode) {
        int currentIndex = optionIndex(currentCode);
        if (currentIndex >= 0) return KEY_LABELS.clone();
        String[] labels = new String[KEY_LABELS.length + 1];
        labels[0] = "保留当前按键";
        System.arraycopy(KEY_LABELS, 0, labels, 1, KEY_LABELS.length);
        return labels;
    }

    public static int optionCode(int index, int currentCode) {
        if (optionIndex(currentCode) < 0) {
            if (index == 0) return currentCode;
            index--;
        }
        return KEY_CODES[index];
    }

    public static int optionIndex(int code) {
        for (int i = 0; i < KEY_CODES.length; i++) if (KEY_CODES[i] == code) return i;
        return -1;
    }

    public static String label(int code) {
        for (int i = 0; i < KEY_CODES.length; i++) if (KEY_CODES[i] == code) return KEY_LABELS[i];
        return "未知键";
    }
}
