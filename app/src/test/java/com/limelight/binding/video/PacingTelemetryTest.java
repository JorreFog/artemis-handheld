package com.limelight.binding.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PacingTelemetryTest {
    private static final long P120 = 8_333_333L;

    @Test public void evenCadence120On120() {
        PacingTelemetry t = new PacingTelemetry(120f, 120);
        for (int i = 0; i < 120; i++) { t.onHostFrame(i * 8L + (i % 3 == 0 ? 1 : 0)); t.onFramePresented(1_000_000_000L + i * P120); }
        String s = t.summaryAndReset();
        assertTrue(s, s.contains("on cadence 100.0%"));
        assertTrue(s, s.contains("1x 119"));
        assertTrue(s, s.contains("coverage 100%"));
    }

    @Test public void sixtyOn120ExpectsTwoRefreshes() {
        PacingTelemetry t = new PacingTelemetry(120f, 60);
        assertEquals(2, t.expectedRefreshesPerFrame());
        // judder: alternating 1 and 3 refreshes
        long ns = 0;
        for (int i = 0; i < 60; i++) { ns += (i % 2 == 0 ? 1 : 3) * P120; t.onFramePresented(ns); }
        String s = t.summaryAndReset();
        assertTrue(s, s.contains("on cadence 0.0%"));
    }

    @Test public void sourceGapsCounted() {
        PacingTelemetry t = new PacingTelemetry(120f, 60);
        long ms = 0;
        for (int i = 0; i < 10; i++) { t.onHostFrame(ms); ms += (i == 5 ? 50 : 17); }
        String s = t.summaryAndReset();
        assertTrue(s, s.contains("gaps 1"));
    }

    @Test public void windowResets() {
        PacingTelemetry t = new PacingTelemetry(120f, 120);
        t.onFramePresented(0); t.onFramePresented(P120);
        t.summaryAndReset();
        assertTrue(t.summaryAndReset().contains("Present: no render callbacks"));
    }
}
