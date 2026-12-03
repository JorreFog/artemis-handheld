package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SlotPacerTest {
    private static final long P = 8_333_333L; // 120 Hz
    private static final long BASE = 1_000_000_000L;

    /** Slot (vsync time) a render timestamp aims at. */
    private static long slot(long renderTs) { return renderTs + P / 2; }

    private static SlotPacer pacer(int fps, long marginNs) {
        SlotPacer p = new SlotPacer(120f, fps, marginNs);
        p.onVsync(BASE - P);
        p.onVsync(BASE);
        return p;
    }

    @Test public void immediateBeforeFirstVsync() {
        SlotPacer p = new SlotPacer(120f, 120, 0);
        assertEquals(42L, p.nextRenderTimeNs(42L));
    }

    @Test public void evenArrivalsOneFramePerSlot() {
        SlotPacer p = pacer(120, 2_000_000);
        long prev = -1;
        for (int i = 0; i < 50; i++) {
            long now = BASE + i * P + 3_000_000; // decoded 3 ms after each vsync
            long s = slot(p.nextRenderTimeNs(now));
            assertTrue("slot must be after release + margin", s >= now + 2_000_000);
            if (prev >= 0) assertEquals(P, s - prev);
            prev = s;
        }
    }

    @Test public void bunchedPairGoesToConsecutiveSlots() {
        SlotPacer p = pacer(120, 2_000_000);
        long a = slot(p.nextRenderTimeNs(BASE + 1_000_000));
        long b = slot(p.nextRenderTimeNs(BASE + 1_200_000)); // second frame right behind the first
        assertEquals(P, b - a);
    }

    @Test public void sixtyOn120KeepsStrideTwo() {
        SlotPacer p = pacer(60, 2_000_000);
        long prev = -1;
        for (int i = 0; i < 40; i++) {
            long jitter = (i % 3 == 0) ? 1_500_000 : 0;
            long now = BASE + i * 2 * P + 2_000_000 + jitter;
            long s = slot(p.nextRenderTimeNs(now));
            if (prev >= 0) assertEquals("60 fps on 120 Hz must stay on every 2nd refresh", 2 * P, s - prev);
            prev = s;
        }
    }

    @Test public void lateFrameReanchors() {
        SlotPacer p = pacer(120, 2_000_000);
        long a = slot(p.nextRenderTimeNs(BASE + 1_000_000));
        long late = BASE + 3 * P + 1_000_000; // two frames' worth late
        long b = slot(p.nextRenderTimeNs(late));
        assertTrue(b >= late + 2_000_000);
        assertTrue(b > a + P);
    }

    @Test public void deepBacklogDrops() {
        SlotPacer p = pacer(120, 0);
        long now = BASE + 100_000;
        int dropped = 0;
        for (int i = 0; i < 6; i++) if (p.nextRenderTimeNs(now) == -1) dropped++;
        assertTrue("frames beyond the lead cap are dropped", dropped >= 3);
    }

    @Test public void leadShrinksAfterSlackWindow() {
        SlotPacer p = pacer(120, 0);
        // A burst makes the lead 1 refresh: frame 2 aims one slot after frame 1
        p.nextRenderTimeNs(BASE + 100_000);
        p.nextRenderTimeNs(BASE + 200_000);
        long lastSlot = 0;
        // Then 3 s of even arrivals right after each vsync: slack stays >= 1 refresh, so it shrinks once
        // (after the first 1 s window; later windows have no slack left)
        for (int i = 1; i < 360; i++) {
            long now = BASE + i * P + 100_000;
            lastSlot = slot(p.nextRenderTimeNs(now));
            if (i == 359) {
                assertEquals("lead back to the next vsync", now - 100_000 + P, lastSlot);
            }
        }
        assertTrue(p.statsAndReset().contains("shrinks 1"));
    }

    @Test public void neverDropModeNeverReturnsMinusOne() {
        SlotPacer p = new SlotPacer(120f, 120, 0, true);
        p.onVsync(BASE - P);
        p.onVsync(BASE);
        long now = BASE + 100_000;
        long last = -1;
        for (int i = 0; i < 10; i++) {
            long ts = p.nextRenderTimeNs(now);
            assertTrue(ts >= 0);
            assertTrue("never more than 4 refreshes ahead", slot(ts) <= BASE + 4 * P + P);
            last = ts;
        }
        assertTrue(p.statsAndReset().contains("squeezes"));
    }

    @Test public void neverDropAbsorbsLateBurst() {
        SlotPacer p = new SlotPacer(120f, 120, 2_000_000, true);
        p.onVsync(BASE - P);
        p.onVsync(BASE);
        long prev = slot(p.nextRenderTimeNs(BASE + 1_000_000));
        // Network hiccup: 3 frames arrive together; each still gets its own consecutive slot
        for (int i = 0; i < 3; i++) {
            long s2 = slot(p.nextRenderTimeNs(BASE + 2 * P + 1_000_000));
            if (i > 0) assertEquals(P, s2 - prev);
            prev = s2;
        }
    }

    /**
     * On the AYN Thor, Choreographer's frame time runs ~4 ms ahead of the panel's real present, so a
     * render timestamp half a refresh before the frame-time slot sat on the boundary between two
     * present vsyncs and SurfaceFlinger sometimes showed the frame a refresh early. With the expected
     * present time known, the timestamp is centred between two real presents.
     */
    @Test public void renderTimestampCentredOnPresentGrid() {
        SlotPacer p = pacer(60, 2_000_000);
        long off = 3_000_000;
        for (int i = 0; i < 40; i++) p.onPresentTime(BASE + i * P, BASE + i * P + off);
        long now = BASE + 3_000_000;
        long ts = p.nextRenderTimeNs(now);
        long frameSlot = p.earliestSlot(now);
        // half a refresh before the slot's real present
        long d = Math.abs(ts - (frameSlot + off - P / 2));
        assertTrue("render ts off by " + d, d < 200_000);
    }

    /** FrameData's expected present includes whole refreshes of pipeline; only the phase counts. */
    @Test public void pipelineRefreshesIgnoredOnlyPhaseUsed() {
        SlotPacer p = pacer(60, 2_000_000);
        long off = 3_000_000;
        for (int i = 0; i < 40; i++) p.onPresentTime(BASE + i * P, BASE + i * P + 3 * P + off);
        long now = BASE + 3_000_000;
        long d = Math.abs(p.nextRenderTimeNs(now) - (p.earliestSlot(now) + off - P / 2));
        assertTrue("render ts off by " + d, d < 200_000);
    }

    /** At the panel rate (stride 1) the frame-time grid is kept: the measured phase is not applied. */
    @Test public void strideOneKeepsFrameTimeGrid() {
        SlotPacer p = pacer(120, 2_000_000);
        for (int i = 0; i < 40; i++) p.onPresentTime(BASE + i * P, BASE + i * P + 2 * P + 7_170_000);
        long now = BASE + 3_000_000;
        assertEquals(p.earliestSlot(now) - P / 2, p.nextRenderTimeNs(now));
    }

    @Test public void implausiblePresentOffsetIgnored() {
        SlotPacer p = pacer(120, 2_000_000);
        p.onPresentTime(BASE, BASE + 12 * P);   // implausibly far ahead
        p.onPresentTime(BASE, BASE - 1_000_000); // before the frame time
        long now = BASE + 3_000_000;
        assertEquals(p.earliestSlot(now) - P / 2, p.nextRenderTimeNs(now));
    }
}
