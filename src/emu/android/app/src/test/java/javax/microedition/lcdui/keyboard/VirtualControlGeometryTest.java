package javax.microedition.lcdui.keyboard;

import org.junit.Test;

import static org.junit.Assert.*;

public class VirtualControlGeometryTest {
    @Test
    public void mapsAllEightDirectionsInClockwiseOrder() {
        float[][] deltas = {
                {0f, -3f}, {2f, -2f}, {3f, 0f}, {2f, 2f},
                {0f, 3f}, {-2f, 2f}, {-3f, 0f}, {-2f, -2f}
        };
        for (int direction = 0; direction < deltas.length; direction++) {
            assertEquals("direction for sample " + direction, direction,
                    VirtualControlGeometry.directionFromDelta(
                            deltas[direction][0], deltas[direction][1], 0.1f));
        }
    }

    @Test
    public void deadZoneIncludesItsBoundaryAndInvalidInputsStayNeutral() {
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(0.375f, 0.5f, 0.625f));
        assertEquals(0, VirtualControlGeometry.directionFromDelta(0f, -0.51f, 0.5f));
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(Float.NaN, 1f, 0.1f));
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(1f, Float.POSITIVE_INFINITY, 0.1f));
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(1f, 0f, Float.NaN));
    }

    @Test
    public void clampsPositionWithinNonzeroScreenOriginAndAvailableExtent() {
        assertEquals(37f, VirtualControlGeometry.clampPosition(2f, 24f, 37f, 151f), 0f);
        assertEquals(127f, VirtualControlGeometry.clampPosition(140f, 24f, 37f, 151f), 0f);
        assertEquals(82f, VirtualControlGeometry.clampPosition(82f, 24f, 37f, 151f), 0f);
        assertEquals(37f,
                VirtualControlGeometry.clampPosition(Float.NaN, 24f, 37f, 151f), 0f);
    }

    @Test
    public void groupScaleHonorsMinimumAndBothScreenDimensions() {
        float minimum = VirtualControlGeometry.clampGroupScale(0.2f, 0.75f,
                140f, 120f, 300f, 200f);
        assertEquals(0.75f, minimum, 0.0001f);

        float screenLimited = VirtualControlGeometry.clampGroupScale(3f, 0.5f,
                140f, 120f, 300f, 200f);
        assertEquals(200f, screenLimited * 120f, 0.0001f);
        assertTrue(screenLimited * 140f <= 300f);
    }

    @Test
    public void relocatesButtonAwayFromSeveralObstacles() {
        float[][] obstacles = {
                {0f, 0f, 100f, 100f},
                {80f, 40f, 160f, 140f},
                {160f, 0f, 220f, 70f}
        };
        float[] position = VirtualControlGeometry.findFreePosition(
                30f, 30f, 50f, 40f, 220f, 160f, obstacles);

        assertNotNull(position);
        assertFalse("the requested placement is obstructed",
                position[0] == 30f && position[1] == 30f);
        assertFreeAndInBounds(position, 50f, 40f, 220f, 160f, obstacles);
    }

    @Test
    public void canUseAnExactWidthSlotAtTheScreenEdge() {
        float[] position = VirtualControlGeometry.findFreePosition(
                0f, 0f, 10f, 40f, 90f, 40f,
                new float[][]{{0f, 0f, 80f, 40f}});

        assertArrayEquals(new float[]{80f, 0f}, position, 0f);
    }

    @Test
    public void returnsNoPositionWhenEveryLocationIsBlockedOrTooSmall() {
        assertNull(VirtualControlGeometry.findFreePosition(0f, 0f, 20f, 20f,
                90f, 40f, new float[][]{{0f, 0f, 90f, 40f}}));
        assertNull(VirtualControlGeometry.findFreePosition(0f, 0f, 91f, 20f,
                90f, 40f, new float[0][]));
    }

    private static void assertFreeAndInBounds(float[] position, float width, float height,
            float screenWidth, float screenHeight, float[][] obstacles) {
        assertTrue("left edge", position[0] >= 0f);
        assertTrue("top edge", position[1] >= 0f);
        assertTrue("right edge", position[0] + width <= screenWidth);
        assertTrue("bottom edge", position[1] + height <= screenHeight);
        for (float[] obstacle : obstacles) {
            boolean overlaps = position[0] < obstacle[2]
                    && position[0] + width > obstacle[0]
                    && position[1] < obstacle[3]
                    && position[1] + height > obstacle[1];
            assertFalse("button overlaps an obstacle", overlaps);
        }
    }
}
