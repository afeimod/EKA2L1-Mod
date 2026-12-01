package com.github.eka2l1.settings;

import android.content.Context;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Constructor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Regression coverage for settings stores that outlive a fragment or native reload. */
@RunWith(AndroidJUnit4.class)
public class AppDataStoreTest {
    private AppDataStore open(File file) throws Exception {
        Constructor<AppDataStore> constructor = AppDataStore.class.getDeclaredConstructor(File.class);
        constructor.setAccessible(true);
        return constructor.newInstance(file);
    }

    private File config(String content) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File file = File.createTempFile("app-data-store-", ".yml", context.getCacheDir());
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(content);
        }
        return file;
    }

    @Test public void interleavedStoresMergeOnlyTheirDirtyKeys() throws Exception {
        File file = config("device: 1\nunknown: keep\n");
        AppDataStore first = open(file);
        AppDataStore second = open(file);

        first.putString("phone-shell", "N73");
        assertTrue(first.save());
        second.putString("phone-orientation", "landscape");
        assertTrue(second.save());

        AppDataStore latest = open(file);
        assertEquals("1", latest.getString("device", null));
        assertEquals("keep", latest.getString("unknown", null));
        assertEquals("N73", latest.getString("phone-shell", null));
        assertEquals("landscape", latest.getString("phone-orientation", null));
        assertTrue(file.delete());
    }

    @Test public void staleStorePreservesNativeDeviceUpdateAndSupportsDelete() throws Exception {
        File file = config("device: 1\nphone-orientation: portrait\nunknown: old\n");
        AppDataStore stale = open(file);

        // Simulate launcher/native config serialization after this store was opened.
        try (FileWriter writer = new FileWriter(file)) {
            writer.write("device: 9\nphone-orientation: portrait\nunknown: native\n");
        }
        stale.putString("phone-shell", "N8");
        assertTrue(stale.save());

        AppDataStore latest = open(file);
        assertEquals("9", latest.getString("device", null));
        assertEquals("native", latest.getString("unknown", null));
        assertEquals("N8", latest.getString("phone-shell", null));

        latest.putString("phone-orientation", null);
        assertTrue(latest.save());
        assertNull(open(file).getString("phone-orientation", null));
        assertTrue(file.delete());
    }
}
