package com.limelight.abr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

public class AbrControllerTest {
    private static final int CEIL = 100000;
    private AbrController c;
    private long now;

    @Before
    public void setUp() {
        c = new AbrController(AbrController.Config.forCeiling(CEIL));
        now = 0;
    }

    /** One 1 s window at 120 fps with the given loss, RTT 4/1 ms, link unknown. */
    private AbrController.Decision win(int lost, int events) {
        return win(lost, events, 4, 1, 0);
    }

    private AbrController.Decision win(int lost, int events, int rtt, int var, int link) {
        AbrController.Decision d = c.onSample(new AbrController.Sample(now, 120, lost, events, rtt, var, link));
        now += 1000;
        return d;
    }

    private void clean(int seconds) {
        for (int i = 0; i < seconds; i++) {
            AbrController.Decision d = win(0, 0);
            if (d != null) {
                throw new AssertionError("unexpected decision at " + now + ": " + d);
            }
        }
    }

    @Test public void encoderMatchesVibepolloCarveOut() {
        // 100000 * 0.8 = 80000; - min(192, 16000) = 79808; - min(500, 7980) = 79308
        assertEquals(79308, AbrController.encoderKbpsForWire(100000, 20, 192));
        // Small budgets: audio capped at x/5 and overhead at x/10
        // 1000 * 0.8 = 800; - min(192, 160) = 640; - min(500, 64) = 576
        assertEquals(576, AbrController.encoderKbpsForWire(1000, 20, 192));
        // FEC above 80 % is ignored by the host
        assertEquals(AbrController.encoderKbpsForWire(1000, 0, 192), AbrController.encoderKbpsForWire(1000, 90, 192));
    }

    @Test public void floorRule() {
        assertEquals(20000, AbrController.Config.defaultFloorKbps(150000));
        assertEquals(15000, AbrController.Config.defaultFloorKbps(60000));
        assertEquals(5000, AbrController.Config.defaultFloorKbps(10000));
        assertEquals(3000, AbrController.Config.defaultFloorKbps(3000));
    }

    @Test public void startsAtCeilingAndNeverRaisesAboveIt() {
        assertEquals(CEIL, c.getCurrentKbps());
        clean(300);
        assertEquals(CEIL, c.getCurrentKbps());
    }

    @Test public void noDecisionDuringStartupGrace() {
        for (int i = 0; i < 5; i++) {
            assertNull(win(30, 6));
        }
        assertNotNull(win(30, 6));
    }

    @Test public void lossDecreasesImmediately() {
        clean(6);
        AbrController.Decision d = win(3, 2);
        assertNotNull(d);
        assertFalse(d.increase);
        assertEquals(CEIL, d.fromKbps);
        assertEquals(75000, d.wireKbps);
        assertEquals(AbrController.encoderKbpsForWire(75000, 20, 192), d.encoderKbps);
        assertEquals(75000, c.getCurrentKbps());
    }

    @Test public void singleLostFrameIsNotEnoughToDecrease() {
        clean(6);
        assertNull(win(1, 1));
    }

    @Test public void severeLossTakesBiggerStep() {
        clean(6);
        AbrController.Decision d = win(12, 3); // 10 %
        assertEquals(60000, d.wireKbps);
    }

    @Test public void decreasesAreRateLimitedAndStopAtFloor() {
        clean(6);
        assertNotNull(win(3, 2));      // 75000
        assertNull(win(3, 2));         // within 2 s of the last decrease
        assertNotNull(win(3, 2));      // 56300
        int guard = 0;
        while (c.getCurrentKbps() > c.getFloorKbps() && guard++ < 50) {
            win(3, 2);
        }
        assertEquals(c.getFloorKbps(), c.getCurrentKbps());
        assertNull(win(3, 2));
        assertNull(win(3, 2));
    }

    @Test public void raisesOnlyAfterCleanPeriodInSmallSteps() {
        clean(6);
        win(3, 2); // -> 75000 at t=6s
        // Needs 12 s clean after the last trouble
        clean(11);
        AbrController.Decision d = win(0, 0);
        assertNotNull(d);
        assertTrue(d.increase);
        assertEquals(82500, d.wireKbps); // +10 %
        // Next raise waits the raise interval (25 s)
        clean(24);
        d = win(0, 0);
        assertNotNull(d);
        assertEquals(90800, d.wireKbps);
    }

    @Test public void troubleResetsTheCleanTimer() {
        clean(6);
        win(3, 2);
        clean(8);
        assertNull(win(1, 1)); // dirty, but not enough to decrease
        clean(11);
        assertNotNull(win(0, 0));
    }

    @Test public void failedRaiseDoublesTheWait() {
        clean(6);
        win(3, 2);                         // 75000
        clean(11);
        assertTrue(win(0, 0).increase);    // 82500
        clean(2);
        AbrController.Decision d = win(3, 2);
        assertNotNull(d);
        assertFalse(d.increase);           // decrease within 5 s of the raise
        assertEquals(50000, c.getIncreaseIntervalMs());
        // Clean period (12 s) passes but the raise interval (50 s since the last raise) does not
        clean(30);
        assertEquals(d.wireKbps, c.getCurrentKbps());
        clean(16);
        assertTrue(win(0, 0).increase);    // 50 s after the failed raise
    }

    @Test public void rttRiseNeedsTwoWindows() {
        clean(12); // past RTT warm-up, baseline 4 ms
        assertNull(win(0, 0, 40, 1, 0));
        AbrController.Decision d = win(0, 0, 40, 1, 0);
        assertNotNull(d);
        assertTrue(d.reason.startsWith("rtt "));
    }

    @Test public void rttIgnoredDuringWarmup() {
        // ENet starts with a 500 ms RTT guess
        for (int i = 0; i < 10; i++) {
            assertNull(win(0, 0, 500, 250, 0));
        }
    }

    @Test public void rttVarianceSpike() {
        clean(12);
        assertNull(win(0, 0, 4, 20, 0));
        AbrController.Decision d = win(0, 0, 4, 20, 0);
        assertNotNull(d);
        assertTrue(d.reason.startsWith("rttvar"));
    }

    @Test public void lowLinkRateStepsDownGradually() {
        clean(6);
        // 120 Mbit/s PHY: cap 60000. Needs 3 windows, then one 25 % step at a time.
        assertNull(win(0, 0, 4, 1, 120));
        assertNull(win(0, 0, 4, 1, 120));
        AbrController.Decision d = win(0, 0, 4, 1, 120);
        assertNotNull(d);
        assertEquals(75000, d.wireKbps);
        assertTrue(d.reason.startsWith("link"));
    }

    @Test public void raiseRespectsLinkCap() {
        clean(6);
        win(3, 2);                       // 75000
        // 156 Mbit/s PHY: cap 78000. 75000 is under it, so no decrease; the raise is clipped.
        AbrController.Decision d = null;
        for (int i = 0; i < 20 && d == null; i++) {
            d = win(0, 0, 4, 1, 156);
        }
        assertNotNull(d);
        assertTrue(d.increase);
        assertEquals(78000, d.wireKbps);
    }

    @Test public void revertRestoresOldValue() {
        clean(6);
        AbrController.Decision d = win(3, 2);
        c.revert(d);
        assertEquals(CEIL, c.getCurrentKbps());
    }

    @Test public void hostClampIsRemembered() {
        clean(6);
        win(3, 2);
        clean(11);
        AbrController.Decision d = win(0, 0);
        assertTrue(d.increase);
        int clampedEncoder = AbrController.encoderKbpsForWire(78000, 20, 192);
        c.onHostApplied(d, clampedEncoder);
        assertEquals(78000, c.getCurrentKbps());
    }

    @Test public void zeroFrameWindowsAreHarmless() {
        clean(6);
        for (int i = 0; i < 30; i++) {
            assertNull(c.onSample(new AbrController.Sample(now, 0, 0, 0, 4, 1, 0)));
            now += 1000;
        }
        assertEquals(CEIL, c.getCurrentKbps());
    }
}
