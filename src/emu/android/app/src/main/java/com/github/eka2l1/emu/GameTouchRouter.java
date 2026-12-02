package com.github.eka2l1.emu;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Routes overlay pointer events to game touch or on-screen controls. */
public final class GameTouchRouter {
    public interface Controls {
        boolean press(int id, float x, float y);

        void move(int id, float x, float y);

        void release(int id, float x, float y);

        void cancel();
    }

    public interface Sink {
        void touch(int action, int id, int x, int y, int pressure);
    }

    private enum Owner {
        KEY,
        GAME,
        IGNORED
    }

    private static final class Pointer {
        final int id;
        final Owner owner;
        float x;
        float y;
        float pressure;

        Pointer(int id, Owner owner, float x, float y, float pressure) {
            this.id = id;
            this.owner = owner;
            this.x = x;
            this.y = y;
            this.pressure = pressure;
        }
    }

    private final Controls controls;
    private final Sink sink;
    private final Map<Integer, Pointer> pointers = new LinkedHashMap<>();

    private float left;
    private float top;
    private float width;
    private float height;
    private int pixelWidth;
    private int pixelHeight;
    private boolean touchEnabled;
    private boolean controlsEnabled;
    private boolean editingControls;

    public GameTouchRouter(Controls controls, Sink sink) {
        this.controls = Objects.requireNonNull(controls, "controls");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Updates the overlay-to-surface mapping and routing flags. Any actual
     * configuration change first cancels active pointers using the old mapping.
     */
    public void configure(float left, float top, float width, float height,
                          int pixelWidth, int pixelHeight, boolean touchEnabled,
                          boolean controlsEnabled, boolean editingControls) {
        if (sameConfiguration(left, top, width, height, pixelWidth, pixelHeight,
                touchEnabled, controlsEnabled, editingControls)) {
            return;
        }

        cancel();
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
        this.pixelWidth = pixelWidth;
        this.pixelHeight = pixelHeight;
        this.touchEnabled = touchEnabled;
        this.controlsEnabled = controlsEnabled;
        this.editingControls = editingControls;
    }

    /** Starts a pointer and fixes its owner until it is released or cancelled. */
    public void press(int id, float x, float y, float pressure) {
        Pointer previous = pointers.remove(id);
        if (previous != null) {
            finish(previous, previous.x, previous.y);
        }

        if (editingControls) {
            controls.press(id, x, y);
            pointers.put(id, new Pointer(id, Owner.KEY, x, y, pressure));
            return;
        }

        if (controlsEnabled && controls.press(id, x, y)) {
            pointers.put(id, new Pointer(id, Owner.KEY, x, y, pressure));
            return;
        }

        if (touchEnabled && isInside(x, y)) {
            Pointer pointer = new Pointer(id, Owner.GAME, x, y, pressure);
            pointers.put(id, pointer);
            sendGameTouch(0, pointer, pressure);
            return;
        }

        pointers.put(id, new Pointer(id, Owner.IGNORED, x, y, pressure));
    }

    /** Preserves pressure when the caller only supplies a position. */
    public void move(int id, float x, float y) {
        Pointer pointer = pointers.get(id);
        if (pointer != null) move(id, x, y, pointer.pressure);
    }

    /** Routes movement only to the owner selected when this pointer went down. */
    public void move(int id, float x, float y, float pressure) {
        Pointer pointer = pointers.get(id);
        if (pointer == null) {
            return;
        }

        pointer.x = x;
        pointer.y = y;
        pointer.pressure = pressure;
        switch (pointer.owner) {
            case KEY:
                controls.move(id, x, y);
                break;
            case GAME:
                sendGameTouch(1, pointer, pressure);
                break;
            case IGNORED:
                break;
            default:
                throw new AssertionError("Unhandled pointer owner: " + pointer.owner);
        }
    }

    /** Releases a pointer, sending its up event only to its original owner. */
    public void release(int id, float x, float y) {
        Pointer pointer = pointers.remove(id);
        if (pointer != null) {
            finish(pointer, x, y);
        }
    }

    /** Cancels every held pointer, for example when focus is lost. */
    public void cancel() {
        List<Pointer> held = new ArrayList<>(pointers.values());
        pointers.clear();
        for (Pointer pointer : held) {
            if (pointer.owner == Owner.GAME) {
                sendGameTouch(2, pointer, 0.0f);
            }
        }
        controls.cancel();
    }

    private void finish(Pointer pointer, float x, float y) {
        switch (pointer.owner) {
            case KEY:
                controls.release(pointer.id, x, y);
                break;
            case GAME:
                pointer.x = x;
                pointer.y = y;
                sendGameTouch(2, pointer, 0.0f);
                break;
            case IGNORED:
                break;
            default:
                throw new AssertionError("Unhandled pointer owner: " + pointer.owner);
        }
    }

    private void sendGameTouch(int action, Pointer pointer, float pressure) {
        sink.touch(action, pointer.id, mapX(pointer.x), mapY(pointer.y), toPressure(pressure));
    }

    private boolean isInside(float x, float y) {
        if (!hasValidSurfaceMapping() || Float.isNaN(x) || Float.isNaN(y)
                || Float.isInfinite(x) || Float.isInfinite(y)) {
            return false;
        }
        double right = (double) left + width;
        double bottom = (double) top + height;
        return x >= left && y >= top && x < right && y < bottom;
    }

    private boolean hasValidSurfaceMapping() {
        return isFinite(left) && isFinite(top) && isFinite(width) && isFinite(height)
                && width > 0.0f && height > 0.0f && pixelWidth > 0 && pixelHeight > 0;
    }

    private int mapX(float x) {
        return mapCoordinate(x, left, width, pixelWidth);
    }

    private int mapY(float y) {
        return mapCoordinate(y, top, height, pixelHeight);
    }

    private static int mapCoordinate(float value, float origin, float extent, int pixels) {
        if (pixels <= 1) {
            return 0;
        }
        double mapped = ((double) value - origin) * pixels / extent;
        if (Double.isNaN(mapped) || mapped <= 0.0) {
            return 0;
        }
        if (mapped >= pixels - 1.0) {
            return pixels - 1;
        }
        return (int) mapped;
    }

    private static int toPressure(float pressure) {
        if (Float.isNaN(pressure) || pressure <= 0.0f) {
            return 0;
        }
        if (pressure >= 1.0f) {
            return Integer.MAX_VALUE;
        }
        return (int) ((double) pressure * Integer.MAX_VALUE);
    }

    private boolean sameConfiguration(float newLeft, float newTop, float newWidth,
                                      float newHeight, int newPixelWidth, int newPixelHeight,
                                      boolean newTouchEnabled, boolean newControlsEnabled,
                                      boolean newEditingControls) {
        return sameFloat(left, newLeft)
                && sameFloat(top, newTop)
                && sameFloat(width, newWidth)
                && sameFloat(height, newHeight)
                && pixelWidth == newPixelWidth
                && pixelHeight == newPixelHeight
                && touchEnabled == newTouchEnabled
                && controlsEnabled == newControlsEnabled
                && editingControls == newEditingControls;
    }

    private static boolean sameFloat(float first, float second) {
        return first == second || (Float.isNaN(first) && Float.isNaN(second));
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }
}
