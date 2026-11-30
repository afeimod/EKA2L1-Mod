package com.github.eka2l1.phone;

import java.util.Locale;

/** Shells are independent of ROM availability; an absent ROM never borrows another device's apps. */
public enum PhoneModel {
    N73("Nokia N73", "S60V3", "n73", 430, 932, 47, 85, 332, 436),
    ULTRA("N-Gage Ultra", "S60V3", "ultra", 430, 932, 57, 106, 316, 414),
    ULTRA_LANDSCAPE("N-Gage Ultra 横屏", "S60V3", "ultra", 932, 430, 412, 57, 414, 316),
    N5320("Nokia 5320 XpressMusic", "S60V3", "5320", 430, 932, 56.5f, 85.3f, 321, 427.4f),
    N5320_LANDSCAPE("Nokia 5320 XpressMusic 横屏", "S60V3", "5320", 932, 430, 419.3f, 56.5f, 427.4f, 321),
    QD("N-Gage QD", "S60V1 / V2", "qd", 1000, 579, 354, 96, 312, 369),
    N86("Nokia N86", "S60V3 FP2", "n86", 430, 990, 48, 118, 334, 445),
    N86_MEDIA("N86 横屏", "S60V3", "n86", 1060, 490, 315, 49, 506, 381),
    N8("Nokia N8", "S60V5 / Symbian^3", "n8", 430, 850, 53, 132, 324, 586),
    N8_LANDSCAPE("Nokia N8 横屏", "S60V5 / Symbian^3", "n8", 850, 430, 132, 53, 586, 324);

    public static final String PREF = "phone-shell";
    private static final String DEFAULT_MIGRATION = "phone-shell-ultra-default-v2";
    public final String title, platform;
    public final float width, height;
    public final android.graphics.RectF screen;
    public final String asset;

    PhoneModel(String title, String platform, String asset, float width, float height,
               float x, float y, float w, float h) {
        this.title = title;
        this.platform = platform;
        this.width = width;
        this.height = height;
        this.asset = asset;
        screen = new android.graphics.RectF(x, y, x + w, y + h);
    }

    public static PhoneModel parse(String name) {
        try { return valueOf(name); } catch (Exception ignored) { return N73; }
    }

    /** Promote the previous first-run shell default while preserving other saved handset choices. */
    public static void migrateDefaultShell() {
        com.github.eka2l1.settings.AppDataStore store=com.github.eka2l1.settings.AppDataStore.getAndroidStore();
        if(store.getBoolean(DEFAULT_MIGRATION,false))return;
        String selected=store.getString(PREF,null);
        if(selected==null||selected.equals("N73")||selected.equals("N5320"))store.putString(PREF,"ULTRA");
        store.putBoolean(DEFAULT_MIGRATION,true);
        store.save();
    }

    public static PhoneModel forDevice(String name, String code, boolean touch) {
        String value = (name + " " + code).toLowerCase(Locale.ROOT);
        if (value.contains("gage") || value.contains("rh-29")) return QD;
        if (value.contains("5320") || value.contains("rm-409")) return N5320;
        if (touch) return N8;
        try {
            java.io.File file = new java.io.File(com.github.eka2l1.emu.Emulator.getEmulatorDir(), "data/devices.yml");
            try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
                java.util.Map<?, ?> devices = new org.yaml.snakeyaml.Yaml().load(input);
                for (java.util.Map.Entry<?, ?> entry : devices.entrySet()) if (entry.getKey().toString().equalsIgnoreCase(code)) {
                    String version = String.valueOf(((java.util.Map<?, ?>)entry.getValue()).get("platver"));
                    if (version.startsWith("epoc6") || version.startsWith("epoc7") || version.startsWith("epoc8")) return QD;
                }
            }
        } catch (Exception ignored) {}
        if (value.contains("rm-99") || value.contains("n70")) return QD;
        return N73;
    }

    public PhoneModel oriented(boolean landscape) {
        if (this == QD) return QD;
        if (this == ULTRA || this == ULTRA_LANDSCAPE) return landscape ? ULTRA_LANDSCAPE : ULTRA;
        if (this == N5320 || this == N5320_LANDSCAPE) return landscape ? N5320_LANDSCAPE : N5320;
        if (this == N8 || this == N8_LANDSCAPE) return landscape ? N8_LANDSCAPE : N8;
        if (this == N86 || this == N86_MEDIA) return landscape ? N86_MEDIA : N86;
        return landscape ? N86_MEDIA : N73;
    }

    public PhoneModel family(){return this == ULTRA_LANDSCAPE ? ULTRA : this == N8_LANDSCAPE ? N8 : this == N5320_LANDSCAPE ? N5320 : this == N86 || this == N86_MEDIA ? N73 : this;}

    public static void applyOrientation(android.app.Activity activity){
        com.github.eka2l1.settings.AppDataStore store=com.github.eka2l1.settings.AppDataStore.getAndroidStore();
        PhoneModel family=parse(store.getString(PREF,"ULTRA")).family();
        String mode=store.getString("phone-orientation","auto");
        boolean landscape=family==QD||mode.equals("landscape");
        activity.setRequestedOrientation(landscape
            ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    public int findDevice(String[] names, String[] codes, boolean[] touch) {
        PhoneModel wanted=family();
        if (wanted == ULTRA) for (int i = 0; i < names.length; i++)
            if (codes[i].equalsIgnoreCase("RM-132") || codes[i].equalsIgnoreCase("RM-133")
                    || names[i].toLowerCase(Locale.ROOT).contains("n73")) return i;
        if (this == N73) for (int i = 0; i < names.length; i++)
            if (codes[i].equalsIgnoreCase("RM-132") || codes[i].equalsIgnoreCase("RM-133")
                    || names[i].toLowerCase(Locale.ROOT).contains("n73")) return i;
        if (this == N5320) for (int i = 0; i < names.length; i++)
            if (codes[i].equalsIgnoreCase("RM-409") || names[i].contains("5320")) return i;
        for (int i = 0; i < names.length; i++) {
            PhoneModel candidate = forDevice(names[i], codes[i], touch[i]);
            if (candidate == wanted) return i;
        }
        if (wanted == N73 || wanted == N5320) {
            PhoneModel sibling = wanted == N73 ? N5320 : N73;
            for (int i = 0; i < names.length; i++)
                if (forDevice(names[i], codes[i], touch[i]) == sibling) return i;
        }
        // N73 is the visual shell for the installed S60V3 devices, including 5320.
        return -1;
    }
}
