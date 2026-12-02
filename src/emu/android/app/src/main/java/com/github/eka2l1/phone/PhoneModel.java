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
        // S60v3 shells share the N86 landscape chassis; keep the selected portrait shell.
        if (this == ULTRA || this == ULTRA_LANDSCAPE) return landscape ? N86_MEDIA : ULTRA;
        if (this == N5320 || this == N5320_LANDSCAPE) return landscape ? N86_MEDIA : N5320;
        if (this == N8 || this == N8_LANDSCAPE) return landscape ? N8_LANDSCAPE : N8;
        if (this == N86 || this == N86_MEDIA) return landscape ? N86_MEDIA : N86;
        return landscape ? N86_MEDIA : N73;
    }

    public PhoneModel family(){return this == ULTRA || this == ULTRA_LANDSCAPE ? N73 : this == N8_LANDSCAPE ? N8 : this == N5320_LANDSCAPE ? N5320 : this == N86 || this == N86_MEDIA ? N73 : this;}

    /** Compatible S60v3 ROMs do not replace a user's visual shell selection. */
    public boolean isCompatibleWith(PhoneModel device) {
        PhoneModel selectedFamily = family(), deviceFamily = device.family();
        if (selectedFamily == deviceFamily) return true;
        return (selectedFamily == N73 || selectedFamily == N5320)
                && (deviceFamily == N73 || deviceFamily == N5320);
    }

    public static void applyOrientation(android.app.Activity activity){
        com.github.eka2l1.settings.AppDataStore store=com.github.eka2l1.settings.AppDataStore.getAndroidStore();
        PhoneModel model=parse(store.getString(PREF,"ULTRA"));
        String mode=store.getString("phone-orientation","auto");
        if(!PhoneUi.isFrameEnabled()&&mode.equals("auto")){
            activity.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            return;
        }
        boolean landscape=mode.equals("landscape")||(mode.equals("auto")&&model.family()==QD);
        activity.setRequestedOrientation(landscape
            ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    public int findDevice(String[] names, String[] codes, boolean[] touch) {
        return findDevice(names, codes, touch, -1);
    }

    /**
     * Finds a ROM for this visual model while preserving an already selected
     * compatible device. A model change within the S60v3 family must not jump
     * from the user's current ROM to the first N73 entry in the device list.
     */
    public int findDevice(String[] names, String[] codes, boolean[] touch, int currentDevice) {
        PhoneModel wanted = family();
        if (currentDevice >= 0 && currentDevice < names.length
                && currentDevice < codes.length && currentDevice < touch.length
                && isCompatibleWith(forDevice(names[currentDevice], codes[currentDevice], touch[currentDevice]))) {
            return currentDevice;
        }
        if (wanted == N73) for (int i = 0; i < names.length; i++)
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
