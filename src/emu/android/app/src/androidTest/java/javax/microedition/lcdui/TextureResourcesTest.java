package javax.microedition.lcdui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.system.Os;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.microedition.shell.AppClassLoader.ResourceReader;
import javax.microedition.shell.AppClassLoader.StaticResources;

import static org.junit.Assert.*;

/** Integration checks use real Android decoding, files, Image factories and scan traversal. */
@RunWith(AndroidJUnit4.class)
public class TextureResourcesTest {
    private File work;
    private File resources;

    @Before public void configureSession() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        work = new File(cache, "texture-session-test-" + System.nanoTime());
        resources = new File(work, "source-a");
        assertTrue(resources.mkdirs());
        TextureResources.configure(work, "session-a");
        TextureResources.onResourcesReady(StaticResources.forDirectory(resources));
    }

    @After public void cancelSession() { TextureResources.configure(null, null); }

    private byte[] png(int color, int width, int height) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        bitmap.recycle();
        return out.toByteArray();
    }

    private void write(File file, byte[] bytes) throws Exception {
        File parent = file.getParentFile();
        if (!parent.isDirectory()) assertTrue(parent.mkdirs());
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); }
    }

    private List<String> dumpNames(File dump) {
        String[] names = dump.list((dir, name) -> name.endsWith(".png"));
        List<String> result = new ArrayList<>();
        if (names != null) Collections.addAll(result, names);
        Collections.sort(result);
        return result;
    }

    private void awaitFile(File file) throws Exception {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!file.isFile() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue("Missing scan output: " + file, file.isFile());
    }

    private String map() throws Exception {
        try (FileInputStream in = new FileInputStream(new File(TextureResources.currentSession().root, "resource-map.tsv"))) {
            return new String(TextureResourcePolicy.readBounded(in, 1024 * 1024, null), StandardCharsets.UTF_8);
        }
    }

    private TextureResourcePolicy.Budget budget(long bytes, int entries) {
        return new TextureResourcePolicy.Budget(bytes, entries, 4096, 60000, () -> true);
    }

    @Test public void namedStreamAndBytesShareContentKeyAndReplacement() throws Exception {
        byte[] encoded = png(Color.RED, 2, 2);
        write(new File(resources, "sprites/logo..png"), encoded);
        TextureResources.setOptions(true, false);
        Image named = Image.createImage("///sprites//logo..png");
        Image stream = Image.createImage(new ByteArrayInputStream(encoded));
        Image bytes = Image.createImage(encoded, 0, encoded.length);
        Image.createImage(new ByteArrayInputStream(encoded));
        String key = TextureResourcePolicy.contentFileName(encoded);
        assertEquals(Collections.singletonList(key), dumpNames(new File(TextureResources.getDumpPath())));
        assertEquals(Color.RED, named.getRenderBitmap().getPixel(0, 0));
        assertEquals(Color.RED, stream.getRenderBitmap().getPixel(0, 0));
        assertEquals(Color.RED, bytes.getRenderBitmap().getPixel(0, 0));
        String aliases = map();
        assertTrue(aliases.contains(key + "\tsprites/logo..png\n"));
        assertTrue(aliases.contains(key + "\truntime-stream\n"));
        assertTrue(aliases.contains(key + "\truntime-bytes\n"));
        assertEquals(3, aliases.split("\n").length);

        write(new File(TextureResources.getReplacementPath(), key), png(Color.BLUE, 4, 4));
        TextureResources.setOptions(false, true);
        Image[] replaced = {Image.createImage("sprites/logo..png"),
                Image.createImage(new ByteArrayInputStream(encoded)), Image.createImage(encoded, 0, encoded.length)};
        for (Image image : replaced) {
            assertEquals(2, image.getWidth());
            assertEquals(2, image.getHeight());
            assertEquals(2, image.getPixelsPerUnit());
            assertEquals(4, image.getRenderBitmap().getWidth());
            assertEquals(Color.BLUE, image.getRenderBitmap().getPixel(3, 3));
        }
    }

    @Test public void badPngCrcStillUsesLegacyRepairDecoder() throws Exception {
        byte[] badCrc = png(Color.RED, 2, 2);
        for (int i = 29; i < 33; i++) badCrc[i] ^= (byte) 255;
        write(new File(resources, "bad-crc.png"), badCrc);
        TextureResources.setOptions(true, false);
        Image named = Image.createImage("bad-crc.png");
        Image stream = Image.createImage(new ByteArrayInputStream(badCrc));
        Image bytes = Image.createImage(badCrc, 0, badCrc.length);
        for (Image image : new Image[]{named, stream, bytes}) {
            assertEquals(2, image.getWidth());
            assertEquals(Color.RED, image.getRenderBitmap().getPixel(0, 0));
        }
        assertEquals(Collections.singletonList(TextureResourcePolicy.contentFileName(badCrc)),
                dumpNames(new File(TextureResources.getDumpPath())));
    }

    @Test public void differentRuntimeImagesNeverOverwriteEachOther() throws Exception {
        byte[] red = png(Color.RED, 2, 2), green = png(Color.GREEN, 2, 2);
        TextureResources.setOptions(true, false);
        Image first = Image.createImage(new ByteArrayInputStream(red));
        Image second = Image.createImage(new ByteArrayInputStream(green));
        Image.createImage(red, 0, red.length);
        Image.createImage(green, 0, green.length);
        File dump = new File(TextureResources.getDumpPath());
        assertEquals(2, dumpNames(dump).size());
        assertNotEquals(TextureResourcePolicy.contentFileName(red), TextureResourcePolicy.contentFileName(green));
        assertEquals(Color.RED, BitmapFactory.decodeFile(new File(dump, TextureResourcePolicy.contentFileName(red)).toString()).getPixel(0, 0));
        assertEquals(Color.GREEN, BitmapFactory.decodeFile(new File(dump, TextureResourcePolicy.contentFileName(green)).toString()).getPixel(0, 0));
        assertFalse(first.getRenderBitmap().isRecycled());
        assertFalse(second.getRenderBitmap().isRecycled());
    }

    @Test public void prelaunchOptionsForAnotherGameDoNotSwitchActiveSession() throws Exception {
        TextureResources.Session active = TextureResources.currentSession();
        String activePath = TextureResources.getDumpPath();
        TextureOptions other = TextureOptions.load(work, "session-b").save(true, true);
        assertSame(active, TextureResources.currentSession());
        assertEquals(activePath, TextureResources.getDumpPath());
        assertFalse(TextureResources.isDumpEnabled());
        assertFalse(TextureResources.isReplaceEnabled());
        TextureResources.configure(work, "session-b");
        assertTrue(TextureResources.isDumpEnabled());
        assertTrue(TextureResources.isReplaceEnabled());
        assertEquals(other.getDumpPath(), TextureResources.getDumpPath());
        TextureResources.configure(work, "session-a");
        assertFalse(TextureResources.isDumpEnabled());
        assertFalse(TextureResources.isReplaceEnabled());
    }

    @Test public void oldSessionCannotCommitAfterRootSwitchOrDumpDisable() throws Exception {
        TextureResources.setOptions(true, false);
        TextureResources.Session old = TextureResources.currentSession();
        File oldDump = new File(TextureResources.getDumpPath());
        byte[] red = png(Color.RED, 2, 2);
        Bitmap bitmap = BitmapFactory.decodeByteArray(red, 0, red.length);
        String key = TextureResourcePolicy.contentFileName(red);
        TextureResources.configure(work, "session-b");
        TextureResources.onResourcesReady(StaticResources.forDirectory(resources));
        TextureResources.setOptions(true, false);
        File newDump = new File(TextureResources.getDumpPath());
        assertNotEquals(oldDump, newDump);
        TextureResources.dumpOriginal(old, bitmap, "late-old-resource", key);
        assertTrue(dumpNames(oldDump).isEmpty());
        assertTrue(dumpNames(newDump).isEmpty());
        assertFalse(new File(TextureResources.currentSession().root, "resource-map.tsv").exists());

        TextureResources.Session beforeDisable = TextureResources.currentSession();
        TextureResources.setOptions(false, false);
        TextureResources.dumpOriginal(beforeDisable, bitmap, "late-disabled-resource", key);
        assertTrue(dumpNames(newDump).isEmpty());
        bitmap.recycle();
    }

    @Test public void savedDumpOptionStartsScanWhenResourcesBecomeReady() throws Exception {
        TextureResources.setOptions(true, false);
        TextureResources.configure(work, "session-a");
        assertTrue(TextureResources.isDumpEnabled());
        assertNull(TextureResources.currentSession().resources);
        byte[] red = png(Color.RED, 2, 2);
        write(new File(resources, "hidden/unused-by-game.png"), red);
        TextureResources.onResourcesReady(StaticResources.forDirectory(resources));
        awaitFile(new File(TextureResources.getDumpPath(), TextureResourcePolicy.contentFileName(red)));
    }

    @Test public void sourceSnapshotAndNamedLoadingStayBoundToTheirOwnDirectory() throws Exception {
        byte[] red = png(Color.RED, 2, 2), green = png(Color.GREEN, 2, 2);
        write(new File(resources, "same-name.png"), red);
        StaticResources originalSource = StaticResources.forDirectory(resources);
        File other = new File(work, "source-b");
        write(new File(other, "same-name.png"), green);
        try (ResourceReader oldReader = originalSource.open()) {
            TextureResources.configure(work, "session-b");
            TextureResources.onResourcesReady(StaticResources.forDirectory(other));
            assertArrayEquals(red, oldReader.read("same-name.png", 1024 * 1024, null));
            assertEquals(Color.GREEN, Image.createImage("same-name.png").getRenderBitmap().getPixel(0, 0));
        }
    }

    @Test public void legacyTraversalAllowsDoubleDotLeafAndRejectsSymlinkEscapeAndCycle() throws Exception {
        byte[] red = png(Color.RED, 2, 2);
        write(new File(resources, "assets/icon..png"), red);
        File outside = new File(work, "outside");
        write(new File(outside, "stolen.png"), red);
        Os.symlink(outside.getAbsolutePath(), new File(resources, "escape").getAbsolutePath());
        Os.symlink(resources.getAbsolutePath(), new File(resources, "cycle").getAbsolutePath());
        Os.symlink(new File(resources, "assets").getAbsolutePath(), new File(resources, "alias").getAbsolutePath());
        List<String> names = new ArrayList<>();
        try (ResourceReader reader = StaticResources.forDirectory(resources).open()) {
            reader.forEach((name, ignored) -> names.add(name), budget(100000, 100));
            assertEquals(Collections.singletonList("assets/icon..png"), names);
            assertArrayEquals(red, reader.read("//assets//icon..png", 100000, null));
            assertNull(reader.read("../outside/stolen.png", 100000, null));
            assertNull(reader.read("escape/stolen.png", 100000, null));
        }
    }

    @Test public void archiveImageAfter4096NonImagesIsScanned() throws Exception {
        byte[] red = png(Color.RED, 2, 2);
        File archive = new File(work, "many-resources.jar");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(archive))) {
            for (int i = 0; i < 4100; i++) { zip.putNextEntry(new ZipEntry("data/" + i + ".dat")); zip.closeEntry(); }
            zip.putNextEntry(new ZipEntry("late/icon..png")); zip.write(red); zip.closeEntry();
        }
        TextureResources.onResourcesReady(StaticResources.forArchive(archive));
        TextureResources.setOptions(true, false);
        awaitFile(new File(TextureResources.getDumpPath(), TextureResourcePolicy.contentFileName(red)));
    }

    @Test public void scanExportsOriginalEvenWhenHdReplacementIsEnabled() throws Exception {
        byte[] red = png(Color.RED, 2, 2);
        String key = TextureResourcePolicy.contentFileName(red);
        write(new File(resources, "texture.png"), red);
        write(new File(TextureResources.getReplacementPath(), key), png(Color.BLUE, 4, 4));
        TextureResources.setOptions(true, true);
        File exported = new File(TextureResources.getDumpPath(), key);
        awaitFile(exported);
        Bitmap dumped = BitmapFactory.decodeFile(exported.toString());
        assertEquals(2, dumped.getWidth());
        assertEquals(Color.RED, dumped.getPixel(0, 0));
        dumped.recycle();
        Image live = Image.createImage("texture.png");
        assertEquals(4, live.getRenderBitmap().getWidth());
        assertEquals(Color.BLUE, live.getRenderBitmap().getPixel(3, 3));
        assertFalse(live.getRenderBitmap().isRecycled());
    }

    private byte[] zip(String[] names, byte[][] values) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < names.length; i++) {
                zip.putNextEntry(new ZipEntry(names[i])); zip.write(values[i]); zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test public void nestedZipDirectoryPayloadCannotBypassDecompressedBudget() throws Exception {
        byte[] bytes = zip(new String[]{"hidden/", "later.dat"}, new byte[][]{new byte[65536], new byte[1]});
        TextureResourcePolicy.Budget budget = budget(1024, 10);
        try {
            TextureResources.scanNestedZip(TextureResources.currentSession(), bytes, "container.zip", 1, budget);
            fail("Expected directory payload to exhaust decompressed byte budget");
        } catch (TextureResourcePolicy.ScanStoppedException expected) { }
        assertEquals(1, budget.entries());
        assertEquals(0, budget.images());
        assertTrue(budget.bytes() <= 1024);
    }

    @Test public void nestedZipNonImagesConsumeSharedBytesAndEntryBudgets() throws Exception {
        byte[] bytes = zip(new String[]{"first.dat", "second.dat"}, new byte[][]{new byte[700], new byte[700]});
        TextureResourcePolicy.Budget bytesBudget = budget(1000, 10);
        try {
            TextureResources.scanNestedZip(TextureResources.currentSession(), bytes, "container.zip", 1, bytesBudget);
            fail("Expected aggregate non-image byte limit");
        } catch (TextureResourcePolicy.ScanStoppedException expected) { }
        assertTrue(bytesBudget.bytes() <= 1000);
        assertEquals(2, bytesBudget.entries());
        TextureResourcePolicy.Budget entryBudget = budget(10000, 1);
        try {
            TextureResources.scanNestedZip(TextureResources.currentSession(), bytes, "container.zip", 1, entryBudget);
            fail("Expected non-image entry limit");
        } catch (TextureResourcePolicy.ScanStoppedException expected) { }
        assertEquals(1, entryBudget.entries());
    }
}
