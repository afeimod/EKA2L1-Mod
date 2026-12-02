package com.github.eka2l1.emu;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GameTouchRouterTest {
    private static final class FakeControls implements GameTouchRouter.Controls {
        final Set<Integer> hitIds = new HashSet<>();
        final List<String> events = new ArrayList<>();

        @Override
        public boolean press(int id, float x, float y) {
            events.add("press:" + id + ":" + x + ":" + y);
            return hitIds.contains(id);
        }

        @Override
        public void move(int id, float x, float y) {
            events.add("move:" + id + ":" + x + ":" + y);
        }

        @Override
        public void release(int id, float x, float y) {
            events.add("release:" + id + ":" + x + ":" + y);
        }

        @Override
        public void cancel() {
            events.add("cancel");
        }

        void clearEvents() {
            events.clear();
        }
    }

    private static final class Touch {
        final int action;
        final int id;
        final int x;
        final int y;
        final int pressure;

        Touch(int action, int id, int x, int y, int pressure) {
            this.action = action;
            this.id = id;
            this.x = x;
            this.y = y;
            this.pressure = pressure;
        }
    }

    private static final class FakeSink implements GameTouchRouter.Sink {
        final List<Touch> events = new ArrayList<>();

        @Override
        public void touch(int action, int id, int x, int y, int pressure) {
            events.add(new Touch(action, id, x, y, pressure));
        }
    }

    @Test
    public void gameCoordinatesScaleAndClampAcrossTheWholeGesture() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 10, 20, 100, 50, 200, 100, true, false, false);
        controls.clearEvents();

        router.press(7, 60, 45, 0.5f);
        router.move(7, 200, 10, 0.75f);
        router.release(7, 10, 20);

        assertEquals(3, sink.events.size());
        assertTouch(sink.events.get(0), 0, 7, 100, 50, 1073741823);
        assertTouch(sink.events.get(1), 1, 7, 199, 0, 1610612735);
        assertTouch(sink.events.get(2), 2, 7, 0, 0, 0);
        assertTrue(controls.events.isEmpty());
    }

    @Test
    public void outsideDownRemainsIgnoredAfterMovingInside() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, false, false);
        controls.clearEvents();

        router.press(1, 100, 50, 1.0f); // Right edge is outside.
        router.move(1, 50, 50);
        router.release(1, 50, 50);

        assertTrue(sink.events.isEmpty());
        assertTrue(controls.events.isEmpty());
    }

    @Test
    public void keyOwnerNeverLeaksIntoGameWhenDraggedAway() {
        FakeControls controls = new FakeControls();
        controls.hitIds.add(4);
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, true, false);
        controls.clearEvents();

        router.press(4, 10, 10, 1.0f);
        controls.hitIds.remove(4);
        router.move(4, 50, 50);
        router.release(4, 110, 110);

        assertEquals(0, sink.events.size());
        assertEquals(3, controls.events.size());
        assertEquals("press:4:10.0:10.0", controls.events.get(0));
        assertEquals("move:4:50.0:50.0", controls.events.get(1));
        assertEquals("release:4:110.0:110.0", controls.events.get(2));
    }

    @Test
    public void gameOwnerDoesNotActivateAControlWhenDraggedOntoIt() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, true, false);
        controls.clearEvents();

        router.press(2, 20, 20, 0.25f); // Not a control hit at down.
        controls.hitIds.add(2);
        router.move(2, 30, 30);
        router.release(2, 40, 40);

        assertEquals(1, controls.events.size());
        assertEquals("press:2:20.0:20.0", controls.events.get(0));
        assertEquals(3, sink.events.size());
        assertEquals(0, sink.events.get(0).action);
        assertEquals(1, sink.events.get(1).action);
        assertEquals(2, sink.events.get(2).action);
    }

    @Test
    public void editingRoutesEveryDownToControlsEvenOnMissAndNeverToGame() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, false, true);
        controls.clearEvents();

        router.press(8, 500, 500, 1.0f); // Outside and deliberately not a hit.
        router.move(8, 40, 40);
        router.release(8, 50, 50);

        assertEquals(0, sink.events.size());
        assertEquals(3, controls.events.size());
        assertTrue(controls.events.get(0).startsWith("press:8:"));
        assertTrue(controls.events.get(1).startsWith("move:8:"));
        assertTrue(controls.events.get(2).startsWith("release:8:"));
    }

    @Test
    public void configureCancelsOnlyWhenConfigurationActuallyChanges() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, false, false);
        controls.clearEvents();

        router.press(3, 25, 25, 1.0f);
        router.configure(0, 0, 100, 100, 100, 100, true, false, false);
        assertEquals(0, controls.events.size());
        assertEquals(1, sink.events.size());

        router.configure(0, 0, 100, 100, 200, 100, true, false, false);
        assertEquals(1, controls.events.size());
        assertEquals("cancel", controls.events.get(0));
        assertEquals(2, sink.events.size());
        assertEquals(2, sink.events.get(1).action);
        assertEquals(25, sink.events.get(1).x);

        router.move(3, 50, 50);
        router.release(3, 50, 50);
        assertEquals("Configuration cancellation clears held pointers", 2, sink.events.size());
    }

    @Test
    public void cancelReleasesAllGamePointersAndClearsAllOwnership() {
        FakeControls controls = new FakeControls();
        controls.hitIds.add(10);
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 100, 100, 100, 100, true, true, false);
        controls.clearEvents();

        router.press(10, 10, 10, 1.0f); // Control pointer.
        router.press(11, 20, 30, 0.75f); // Game pointer.
        router.cancel();
        router.move(11, 50, 50);
        router.release(10, 10, 10);

        assertEquals(2, sink.events.size());
        assertTouch(sink.events.get(1), 2, 11, 20, 30, 0);
        assertEquals(1, count(controls.events, "cancel"));
        assertFalse(controls.events.contains("release:10:10.0:10.0"));
    }

    @Test
    public void pressureIsClampedToTheNonnegativeIntegerRange() {
        FakeControls controls = new FakeControls();
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(controls, sink);
        configure(router, 0, 0, 10, 10, 10, 10, true, false, false);
        controls.clearEvents();

        router.press(1, 1, 1, -0.5f);
        router.release(1, 1, 1);
        router.press(2, 2, 2, 2.0f);
        router.release(2, 2, 2);
        router.press(3, 3, 3, Float.NaN);

        assertEquals(0, sink.events.get(0).pressure);
        assertEquals(Integer.MAX_VALUE, sink.events.get(2).pressure);
        assertEquals(0, sink.events.get(4).pressure);
    }

    @Test
    public void movementPressureIsPreservedAndClamped() {
        FakeSink sink = new FakeSink();
        GameTouchRouter router = new GameTouchRouter(new FakeControls(), sink);
        router.configure(0, 0, 10, 10, 10, 10, true, false, false);
        router.press(1, 1, 1, 0.5f);
        router.move(1, 2, 2);
        router.move(1, 3, 3, Float.POSITIVE_INFINITY);
        router.move(1, 4, 4, Float.NaN);
        router.move(1, 5, 5, -1);
        assertEquals(1073741823, sink.events.get(1).pressure);
        assertEquals(Integer.MAX_VALUE, sink.events.get(2).pressure);
        assertEquals(0, sink.events.get(3).pressure);
        assertEquals(0, sink.events.get(4).pressure);
    }

    private static void configure(GameTouchRouter router, float left, float top,
                                  float width, float height, int pixelWidth, int pixelHeight,
                                  boolean touchEnabled, boolean controlsEnabled,
                                  boolean editingControls) {
        router.configure(left, top, width, height, pixelWidth, pixelHeight,
                touchEnabled, controlsEnabled, editingControls);
    }

    private static void assertTouch(Touch actual, int action, int id, int x, int y, int pressure) {
        assertEquals(action, actual.action);
        assertEquals(id, actual.id);
        assertEquals(x, actual.x);
        assertEquals(y, actual.y);
        assertEquals(pressure, actual.pressure);
    }

    private static int count(List<String> values, String target) {
        int count = 0;
        for (String value : values) {
            if (target.equals(value)) {
                count++;
            }
        }
        return count;
    }
}
