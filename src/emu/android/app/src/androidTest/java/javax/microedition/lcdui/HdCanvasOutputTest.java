package javax.microedition.lcdui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.File;
import java.lang.reflect.Constructor;

import javax.microedition.lcdui.graphics.CanvasWrapper;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

/** Run without a running MIDlet: exercises the actual Android Bitmap/Canvas HD path. */
@RunWith(AndroidJUnit4.class)
public class HdCanvasOutputTest {
    private void enableHd() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File work = new File(context.getCacheDir(), "hd-canvas-test-" + System.nanoTime());
        TextureResources.configure(work, "output-test");
        TextureResources.setOptions(false, true);
    }

    @After public void clearTextureSession() {
        TextureResources.configure(null, null);
    }

    private Image hdImage(Bitmap bitmap, int width, int height, int scale) throws Exception {
        Constructor<Image> ctor = Image.class.getDeclaredConstructor(Bitmap.class, boolean.class,
                int.class, int.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(bitmap, false, width, height, scale);
    }

    private void assertPixels(Bitmap expected, Bitmap actual) {
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        int[] wanted = new int[expected.getWidth() * expected.getHeight()];
        int[] got = new int[wanted.length];
        expected.getPixels(wanted, 0, expected.getWidth(), 0, 0, expected.getWidth(), expected.getHeight());
        actual.getPixels(got, 0, actual.getWidth(), 0, 0, actual.getWidth(), actual.getHeight());
        assertArrayEquals("Sub-logical-pixel detail must survive framebuffer and screen blit", wanted, got);
    }

    @Test public void twoXDetailSurvivesMutableDoubleBufferAndScreenBlit() throws Exception {
        enableHd();
        // All 16 backing pixels differ although the game sees a 2x2 image. A
        // temporary 2x2 bitmap anywhere in this path irreversibly loses detail.
        Bitmap source = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++)
            source.setPixel(x, y, Color.rgb(x * 61, y * 61, (x + y) * 31));
        Image texture = hdImage(source, 2, 2, 2);
        Image painted = Image.createImage(2, 2, 0);
        Image displayed = Image.createImage(2, 2, 0);
        assertEquals(2, painted.getWidth());
        assertEquals(4, painted.getRenderBitmap().getWidth());
        painted.getSingleGraphics().drawImage(texture, 0, 0, Graphics.TOP | Graphics.LEFT);
        painted.copyTo(displayed);
        assertPixels(source, displayed.getRenderBitmap());

        Bitmap screen = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        CanvasWrapper wrapper = new CanvasWrapper(false);
        wrapper.bind(new android.graphics.Canvas(screen));
        wrapper.drawImage(displayed, new RectF(0, 0, 4, 4));
        assertPixels(source, screen);
        assertArrayEquals(new float[]{1f, 1f}, Canvas.textureLimits(displayed), 0f);
    }

    @Test public void croppedBackingUsesPhysicalBoundsForScreenAndGlUv() throws Exception {
        enableHd();
        Image image = Image.createImage(3, 4, 0);
        assertEquals(6, image.getRenderBitmap().getWidth());
        assertEquals(8, image.getRenderBitmap().getHeight());
        image.getRenderBitmap().eraseColor(Color.BLUE);
        // Preserve allocation but reduce the active logical region, as happens
        // when the Canvas soft bar consumes rows from its maximum-height buffer.
        image.setSize(2, 3);
        assertEquals(new Rect(0, 0, 4, 6), image.getPhysicalBounds());
        assertArrayEquals(new float[]{4f / 6f, 6f / 8f}, Canvas.textureLimits(image), 0.00001f);
        Bitmap expected = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 6; y++) for (int x = 0; x < 4; x++) {
            int color = Color.rgb(30 + x * 40, 20 + y * 30, 15);
            image.getRenderBitmap().setPixel(x, y, color);
            expected.setPixel(x, y, color);
        }
        Bitmap screen = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888);
        CanvasWrapper wrapper = new CanvasWrapper(false);
        wrapper.bind(new android.graphics.Canvas(screen));
        wrapper.drawImage(image, new RectF(0, 0, 4, 6));
        assertPixels(expected, screen);
    }

    @Test public void partialGameCanvasFlushPreservesPhysicalSubpixels() throws Exception {
        enableHd();
        Image gameBuffer = Image.createImage(3, 3, 0);
        Image screenBuffer = Image.createImage(3, 3, 0);
        Bitmap gamePixels = gameBuffer.getRenderBitmap();
        for (int y = 0; y < 6; y++) for (int x = 0; x < 6; x++)
            gamePixels.setPixel(x, y, Color.rgb(x * 40, y * 40, 25));
        // Flush a nonzero logical subrectangle, not the complete framebuffer.
        screenBuffer.getSingleGraphics().flush(gameBuffer, 1, 1, 2, 2);
        Bitmap actual = screenBuffer.getRenderBitmap();
        for (int y = 0; y < 6; y++) for (int x = 0; x < 6; x++)
            assertEquals(x >= 2 && y >= 2 ? gamePixels.getPixel(x, y) : Color.TRANSPARENT,
                    actual.getPixel(x, y));
    }

    @Test public void copyAreaPreservesAllPhysicalSubpixelsAndOverlap() throws Exception {
        enableHd();
        Image image = Image.createImage(4, 4, 0);
        Bitmap backing = image.getRenderBitmap();
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++)
            backing.setPixel(x, y, Color.rgb(10 + x * 20, 15 + y * 20, 7 + x + y));
        int[] before = new int[8 * 8];
        backing.getPixels(before, 0, 8, 0, 0, 8, 8);
        image.getSingleGraphics().copyArea(0, 0, 2, 2, 1, 1, Graphics.TOP | Graphics.LEFT);
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
            int expectedPixel = (x >= 2 && x < 6 && y >= 2 && y < 6)
                    ? before[(y - 2) * 8 + (x - 2)] : before[y * 8 + x];
            assertEquals("copyArea must preserve each physical subpixel", expectedPixel, backing.getPixel(x, y));
        }
    }

    @Test public void vendorBitmapAccessKeepsLogicalContractAndRebindsDrawing() throws Exception {
        enableHd();
        Image image = Image.createImage(3, 4, 0);
        assertEquals(6, image.getRenderBitmap().getWidth());
        // Existing vendor/native clients read this API in logical coordinates.
        Graphics graphics = image.getSingleGraphics();
        Bitmap vendorBitmap = image.getBitmap();
        assertEquals(3, vendorBitmap.getWidth());
        assertEquals(4, vendorBitmap.getHeight());
        graphics.setColor(Color.RED);
        graphics.fillRect(2, 3, 1, 1);
        assertEquals(Color.RED, image.getRenderBitmap().getPixel(2, 3));
        assertEquals(new Rect(0, 0, 3, 4), image.getPhysicalBounds());
        assertArrayEquals(new float[]{1f, 1f}, Canvas.textureLimits(image), 0f);
    }

    @Test public void shrinkThenGrowUsesActiveBoundsForDrawingAndLogicalReads() throws Exception {
        enableHd();
        Image image = Image.createImage(4, 6, 0);
        image.getRenderBitmap().eraseColor(Color.MAGENTA);
        image.setSize(2, 2);
        image.setSize(3, 4);
        assertEquals(2, image.getPixelsPerUnit());
        assertEquals(new Rect(0, 0, 6, 8), image.getPhysicalBounds());
        // The backing remains larger than the active image in both directions.
        // Poison unused capacity so a whole-bitmap scale cannot pass by accident.
        assertEquals(8, image.getRenderBitmap().getWidth());
        assertEquals(12, image.getRenderBitmap().getHeight());
        assertArrayEquals(new float[]{6f / 8f, 8f / 12f}, Canvas.textureLimits(image), 0f);
        Bitmap expected = Bitmap.createBitmap(6, 8, Bitmap.Config.ARGB_8888);
        int[] logicalPixels = new int[3 * 4];
        for (int y = 0; y < 4; y++) for (int x = 0; x < 3; x++) {
            int color = Color.rgb(25 + x * 70, 20 + y * 55, 35);
            logicalPixels[y * 3 + x] = color;
            for (int py = y * 2; py < y * 2 + 2; py++) {
                for (int px = x * 2; px < x * 2 + 2; px++) {
                    image.getRenderBitmap().setPixel(px, py, color);
                    expected.setPixel(px, py, color);
                }
            }
        }
        Image drawn = Image.createImage(3, 4, 0);
        drawn.getSingleGraphics().drawImage(image, 0, 0, Graphics.TOP | Graphics.LEFT);
        assertPixels(expected, drawn.getRenderBitmap());

        int[] actualLogical = new int[logicalPixels.length];
        image.getRGB(actualLogical, 0, 3, 0, 0, 3, 4);
        assertArrayEquals("Logical reads must exclude unused backing capacity", logicalPixels, actualLogical);
        assertEquals("Logical reads must preserve HD backing", 2, image.getPixelsPerUnit());
        Bitmap vendorBitmap = image.getBitmap();
        assertEquals(3, vendorBitmap.getWidth());
        assertEquals(4, vendorBitmap.getHeight());
        vendorBitmap.getPixels(actualLogical, 0, 3, 0, 0, 3, 4);
        assertArrayEquals("Vendor fallback must crop active pixels before scaling", logicalPixels, actualLogical);
    }

    @Test public void fullscreenCopyBufferGrowthExpandsItsFullImageClip() throws Exception {
        enableHd();
        Image copyBuffer = Image.createImage(3, 320, 0);
        copyBuffer.setSize(3, 280);
        Image windowedFrame = Image.createImage(3, 280, Color.RED);
        // This creates the cached target Graphics while the soft bar hides 40 rows.
        windowedFrame.copyTo(copyBuffer);
        assertEquals(Color.RED, copyBuffer.getRenderBitmap().getPixel(0, 559));

        Image fullscreenFrame = Image.createImage(3, 320, Color.GREEN);
        for (int y = 560; y < 640; y++) for (int x = 0; x < 6; x++)
            fullscreenFrame.getRenderBitmap().setPixel(x, y, Color.BLUE);
        copyBuffer.setSize(3, 320);
        fullscreenFrame.copyTo(copyBuffer);
        assertEquals(2, copyBuffer.getPixelsPerUnit());
        assertEquals(new Rect(0, 0, 6, 640), copyBuffer.getPhysicalBounds());
        Bitmap copied = copyBuffer.getRenderBitmap();
        for (int y = 0; y < 640; y++) for (int x = 0; x < 6; x++)
            assertEquals("Fullscreen copy must include the newly exposed bottom 40 logical rows",
                    y < 560 ? Color.GREEN : Color.BLUE, copied.getPixel(x, y));
    }

    @Test public void translatedRebindKeepsImageBoundsInDeviceSpace() throws Exception {
        enableHd();
        Image image = Image.createImage(10, 4, 0);
        Graphics graphics = image.getSingleGraphics();
        graphics.translate(-5, -1);
        graphics.setClip(5, 1, 10, 4);
        graphics.setColor(Color.RED);
        graphics.fillRect(5, 1, 10, 4);
        Bitmap physical = image.getRenderBitmap();
        for (int y = 0; y < 8; y++) for (int x = 0; x < 20; x++)
            assertEquals("Translated setClip must reach every physical image pixel",
                    Color.RED, physical.getPixel(x, y));

        // Native bitmap access rebinds the same Graphics at 1x. The fixed image
        // clip must remain in device space, while the user's clip stays translated.
        Bitmap vendorBitmap = image.getBitmap();
        assertEquals(-5, graphics.getTranslateX());
        assertEquals(-1, graphics.getTranslateY());
        assertEquals(5, graphics.getClipX());
        assertEquals(1, graphics.getClipY());
        assertEquals(10, graphics.getClipWidth());
        assertEquals(4, graphics.getClipHeight());
        graphics.setColor(Color.GREEN);
        graphics.fillRect(5, 1, 10, 4);
        assertEquals(10, vendorBitmap.getWidth());
        assertEquals(4, vendorBitmap.getHeight());
        for (int y = 0; y < 4; y++) for (int x = 0; x < 10; x++)
            assertEquals("Translated Graphics must still reach the full image after rebind",
                    Color.GREEN, vendorBitmap.getPixel(x, y));
    }

    @Test public void repeatedClipResetTranslateRebindKeepsTwoXOutput() throws Exception {
        enableHd();
        Image image = Image.createImage(4, 3, 0);
        Graphics graphics = image.getSingleGraphics();

        // Exercise each state mutation around several Image-triggered rebinds.
        graphics.setClip(0, 0, 4, 3);
        graphics.translate(1, 1);
        image.setSize(4, 3);
        graphics.setClip(-1, -1, 4, 3);
        image.setSize(4, 3);
        graphics.reset(0, 0, 4, 3);
        graphics.translate(0, 0);
        image.setSize(4, 3);

        graphics.setColor(Color.CYAN);
        graphics.fillRect(0, 0, 4, 3);
        Bitmap physical = image.getRenderBitmap();
        assertEquals(2, image.getPixelsPerUnit());
        for (int y = 0; y < 6; y++) for (int x = 0; x < 8; x++) {
            assertEquals("Repeated rebinds must retain the 2x device matrix", Color.CYAN,
                    physical.getPixel(x, y));
        }
    }

    @Test public void replacementDisabledKeepsOneXFramebuffer() {
        TextureResources.configure(null, null);
        Image image = Image.createImage(3, 4, 0);
        assertEquals(new Rect(0, 0, 3, 4), image.getPhysicalBounds());
        assertEquals(3, image.getRenderBitmap().getWidth());
        assertEquals(4, image.getRenderBitmap().getHeight());
        assertArrayEquals(new float[]{1f, 1f}, Canvas.textureLimits(image), 0f);
    }
}
