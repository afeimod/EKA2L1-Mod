package com.github.eka2l1.phone;

/**
 * Pure geometry helpers for a user-editable game viewport. Coordinates are
 * normalized to the containing view (0..1), making layouts survive rotation,
 * density changes, and different display sizes.
 */
public final class ViewportGeometry {
    private ViewportGeometry() {}

    public static final float DEFAULT_MIN_WIDTH = 0.12f;
    public static final float DEFAULT_MIN_HEIGHT = 0.12f;

    public static final class Rect {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public Rect(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() { return right - left; }
        public float height() { return bottom - top; }
        public boolean isFinite() {
            return finite(left) && finite(top) && finite(right) && finite(bottom);
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Rect)) return false;
            Rect r = (Rect) other;
            return Float.compare(left, r.left) == 0 && Float.compare(top, r.top) == 0
                    && Float.compare(right, r.right) == 0 && Float.compare(bottom, r.bottom) == 0;
        }

        @Override public int hashCode() {
            int result = Float.floatToIntBits(left);
            result = 31 * result + Float.floatToIntBits(top);
            result = 31 * result + Float.floatToIntBits(right);
            return 31 * result + Float.floatToIntBits(bottom);
        }

        @Override public String toString() {
            return left + "," + top + "," + right + "," + bottom;
        }
    }

    public static boolean finite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** Returns a centered rectangle with the requested aspect ratio. */
    public static Rect fitInside(float aspect, float margin) {
        if (!finite(aspect) || aspect <= 0f) aspect = 1f;
        if (!finite(margin)) margin = 1f;
        margin = clamp(margin, 0.01f, 1f);
        float width = margin;
        float height = width / aspect;
        if (height > margin) {
            height = margin;
            width = height * aspect;
        }
        float left = (1f - width) * .5f;
        float top = (1f - height) * .5f;
        return new Rect(left, top, left + width, top + height);
    }

    /** Clamp all edges and enforce a minimum normalized size. NaN is rejected. */
    public static Rect clamp(Rect value, float minWidth, float minHeight) {
        if (value == null || !value.isFinite()) return null;
        minWidth = clampFinite(minWidth, DEFAULT_MIN_WIDTH);
        minHeight = clampFinite(minHeight, DEFAULT_MIN_HEIGHT);
        minWidth = clamp(minWidth, 0.01f, 1f);
        minHeight = clamp(minHeight, 0.01f, 1f);
        float width = Math.max(minWidth, value.width());
        float height = Math.max(minHeight, value.height());
        width = Math.min(width, 1f);
        height = Math.min(height, 1f);
        float left = clamp(value.left, 0f, 1f - width);
        float top = clamp(value.top, 0f, 1f - height);
        return new Rect(left, top, left + width, top + height);
    }

    /** Move an already-sized rectangle while keeping it within the unit box. */
    public static Rect move(Rect value, float dx, float dy, float minWidth, float minHeight) {
        Rect safe = clamp(value, minWidth, minHeight);
        if (safe == null || !finite(dx) || !finite(dy)) return safe;
        float left = clamp(safe.left + dx, 0f, 1f - safe.width());
        float top = clamp(safe.top + dy, 0f, 1f - safe.height());
        return new Rect(left, top, left + safe.width(), top + safe.height());
    }

    /** Resize one or more edges, then clamp the result. */
    public static Rect resize(Rect value, float dx, float dy, boolean left, boolean top,
                              boolean right, boolean bottom, float minWidth, float minHeight) {
        Rect safe = clamp(value, minWidth, minHeight);
        if (safe == null || !finite(dx) || !finite(dy)) return safe;
        float l = safe.left, t = safe.top, r = safe.right, b = safe.bottom;
        if (left) l += dx;
        if (right) r += dx;
        if (top) t += dy;
        if (bottom) b += dy;
        float minW = clamp(clampFinite(minWidth, DEFAULT_MIN_WIDTH), 0.01f, 1f);
        float minH = clamp(clampFinite(minHeight, DEFAULT_MIN_HEIGHT), 0.01f, 1f);
        if (left) l = clamp(l, 0f, r - minW);
        if (right) r = clamp(r, l + minW, 1f);
        if (top) t = clamp(t, 0f, b - minH);
        if (bottom) b = clamp(b, t + minH, 1f);
        return new Rect(l, t, r, b);
    }

    private static float clampFinite(float value, float fallback) {
        return finite(value) ? value : fallback;
    }
    public static float clamp(float value, float low, float high) {
        if (!finite(value)) return low;
        return Math.max(low, Math.min(high, value));
    }
}
