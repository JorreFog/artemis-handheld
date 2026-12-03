package com.limelight.ui;

/**
 * Artemis Handheld: touchpad gestures for the bottom screen of a two-screen handheld (AYN Thor).
 * Pure logic (no Android types) so it can be unit tested; BottomScreen feeds it touch events.
 *
 * - one finger moves the mouse (relative, scaled by {@code sensitivity});
 * - a one-finger tap is a left click; tap, then touch again within {@link #DRAG_WINDOW_MS} and move:
 *   drag with the left button held;
 * - a two-finger tap is a right click; two fingers moving up or down scroll.
 */
public final class TouchpadGestures {
    public interface Mouse {
        void move(int dx, int dy);
        void button(boolean down, boolean right);
        /** Scroll in high-resolution units (120 = one wheel notch); positive scrolls up. */
        void scroll(int amount);
    }

    static final long TAP_MAX_MS = 220;
    static final long DRAG_WINDOW_MS = 260;

    private final Mouse mouse;
    private final float tapSlopPx;
    private final float sensitivity;

    private long downMs;
    private float lastX, lastY;
    private float travel;
    private int maxPointers;
    private float scrollRemainder;
    private float moveRemX, moveRemY;
    private long lastTapUpMs = -10_000;
    private boolean dragging;
    private boolean scrolled;

    public TouchpadGestures(Mouse mouse, float tapSlopPx, float sensitivity) {
        this.mouse = mouse;
        this.tapSlopPx = tapSlopPx;
        this.sensitivity = sensitivity;
    }

    public void down(float x, float y, long timeMs) {
        downMs = timeMs;
        lastX = x;
        lastY = y;
        travel = 0;
        maxPointers = 1;
        scrolled = false;
        moveRemX = moveRemY = 0;
        if (timeMs - lastTapUpMs <= DRAG_WINDOW_MS) {
            dragging = true;
            mouse.button(true, false);
        }
    }

    /** A second (or further) finger touched; x/y are the new centroid. */
    public void pointerDown(int count, float x, float y) {
        maxPointers = Math.max(maxPointers, count);
        lastX = x;
        lastY = y;
    }

    /** Remaining fingers after one lifted; x/y are their centroid (so the move doesn't jump). */
    public void pointerUp(float x, float y) {
        lastX = x;
        lastY = y;
    }

    public void move(int count, float x, float y) {
        float dx = x - lastX, dy = y - lastY;
        lastX = x;
        lastY = y;
        travel += Math.abs(dx) + Math.abs(dy);
        if (count >= 2) {
            // Natural scrolling: fingers up -> content moves up (scroll down)
            scrollRemainder += dy * 4f;
            int notches = (int) scrollRemainder;
            if (notches != 0) {
                scrollRemainder -= notches;
                mouse.scroll(notches);
                scrolled = true;
            }
            return;
        }
        if (maxPointers >= 2) {
            return; // the end of a two-finger gesture: don't turn it into a mouse move
        }
        moveRemX += dx * sensitivity;
        moveRemY += dy * sensitivity;
        int mx = (int) moveRemX, my = (int) moveRemY;
        if (mx != 0 || my != 0) {
            moveRemX -= mx;
            moveRemY -= my;
            mouse.move(mx, my);
        }
    }

    public void up(long timeMs) {
        boolean tap = timeMs - downMs <= TAP_MAX_MS && travel <= tapSlopPx && !scrolled;
        if (dragging) {
            dragging = false;
            mouse.button(false, false);
            lastTapUpMs = -10_000;
            return;
        }
        if (tap && maxPointers >= 2) {
            mouse.button(true, true);
            mouse.button(false, true);
            lastTapUpMs = -10_000;
        } else if (tap) {
            mouse.button(true, false);
            mouse.button(false, false);
            lastTapUpMs = timeMs;
        } else {
            lastTapUpMs = -10_000;
        }
    }

    /** Touch cancelled (e.g. window lost): release a held button. */
    public void cancel() {
        if (dragging) {
            dragging = false;
            mouse.button(false, false);
        }
    }
}
