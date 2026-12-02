package com.github.eka2l1.emu.overlay;

import org.junit.Test;

import static org.junit.Assert.*;

public class VirtualControlGeometryTest {
    @Test
    public void mapsCardinalAndDiagonalDirectionsClockwise() {
        assertEquals(0, VirtualControlGeometry.directionFromDelta(0f, -1f, 0.2f));
        assertEquals(1, VirtualControlGeometry.directionFromDelta(1f, -1f, 0.2f));
        assertEquals(2, VirtualControlGeometry.directionFromDelta(1f, 0f, 0.2f));
        assertEquals(3, VirtualControlGeometry.directionFromDelta(1f, 1f, 0.2f));
        assertEquals(4, VirtualControlGeometry.directionFromDelta(0f, 1f, 0.2f));
        assertEquals(5, VirtualControlGeometry.directionFromDelta(-1f, 1f, 0.2f));
        assertEquals(6, VirtualControlGeometry.directionFromDelta(-1f, 0f, 0.2f));
        assertEquals(7, VirtualControlGeometry.directionFromDelta(-1f, -1f, 0.2f));
    }

    @Test
    public void keepsDeadZoneNeutralAndSectorBoundariesStable() {
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(0.1f, -0.1f, 0.2f));
        assertEquals(0, VirtualControlGeometry.directionFromDelta(0.2f, -1f, 0f));
        assertEquals(1, VirtualControlGeometry.directionFromDelta(1f, -0.5f, 0f));
        assertEquals(VirtualControlGeometry.CENTER,
                VirtualControlGeometry.directionFromDelta(Float.NaN, 0f, 0.2f));
    }

    @Test
    public void clampsSizesAndPositionsToUsableScreenBounds() {
        assertEquals(0.5f, VirtualControlGeometry.clampScale(0.1f, 100f, 50f, 200f), 0.0001f);
        assertEquals(2f, VirtualControlGeometry.clampScale(4f, 100f, 50f, 200f), 0.0001f);
        assertEquals(0f, VirtualControlGeometry.clampPosition(-30f, 40f, 100f), 0.0001f);
        assertEquals(60f, VirtualControlGeometry.clampPosition(90f, 40f, 100f), 0.0001f);
    }
    @Test public void confirmationKeyMovesOutOfJoystickWithoutCoveringOtherButtons(){
        float[][] obstacles={{0,200,150,400},{150,300,300,400}};
        float[] position=VirtualControlGeometry.findFreePosition(50,250,50,50,300,400,obstacles);
        assertNotNull(position);
        assertTrue(position[0]>=0&&position[1]>=0&&position[0]+50<=300&&position[1]+50<=400);
        for(float[] box:obstacles)assertFalse(position[0]<box[2]&&position[0]+50>box[0]
                &&position[1]<box[3]&&position[1]+50>box[1]);
    }
    @Test public void freeButtonPositionIsPreservedAndExactEdgeSlotCanBeFound(){
        assertArrayEquals(new float[]{73,91},VirtualControlGeometry.findFreePosition(73,91,20,20,300,400,
                new float[][]{{200,200,300,400}}),0f);
        assertArrayEquals(new float[]{83,0},VirtualControlGeometry.findFreePosition(50,0,17,100,100,100,
                new float[][]{{0,0,83,100}}),0f);
    }
    @Test public void noFreeSpaceDoesNotReturnAnOverlappingButtonPosition(){
        assertNull(VirtualControlGeometry.findFreePosition(0,0,50,50,100,100,new float[][]{{0,0,100,100}}));
        assertNull(VirtualControlGeometry.findFreePosition(0,0,101,50,100,100,new float[0][]));
    }
}
