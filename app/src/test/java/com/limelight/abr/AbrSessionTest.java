package com.limelight.abr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.limelight.nvstream.http.HostHttpResponseException;

import org.junit.Before;
import org.junit.Test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class AbrSessionTest {
    private long[] counters;
    private final List<Integer> sent = new ArrayList<>();
    private final List<String> userMessages = new ArrayList<>();
    private Exception nextError;
    private String caps = "{\"supported\":false,\"version\":1,\"features\":[\"runtime_bitrate\"]}";
    private Exception capsError;
    private AbrController controller;
    private AbrSession session;

    @Before
    public void setUp() {
        AbrController.Config cfg = AbrController.Config.forCeiling(100000);
        cfg.startupGraceMs = 0;
        cfg.minDecreaseIntervalMs = 0;
        controller = new AbrController(cfg);
        counters = new long[] {0, 0, 0};
        session = new AbrSession(controller, () -> counters, () -> (4L << 32) | 1L, () -> 0,
                new AbrSession.Transport() {
                    @Override public int setBitrate(int kbps) throws Exception {
                        if (nextError != null) {
                            Exception e = nextError;
                            nextError = null;
                            throw e;
                        }
                        sent.add(kbps);
                        return kbps;
                    }
                    @Override public String capabilities() throws Exception {
                        if (capsError != null) throw capsError;
                        return caps;
                    }
                },
                userMessages::add);
    }

    /** Publish a new stats window (a new array, as the decoder does). */
    private void window(int frames, int lost, int events) {
        counters = new long[] {counters[0] + frames, counters[1] + lost, counters[2] + events};
        session.tickForTest();
    }

    @Test public void sameSnapshotIsNotCountedTwice() {
        window(120, 0, 0);       // first window only primes the counters
        window(120, 3, 2);       // decrease
        assertEquals(1, sent.size());
        session.tickForTest();   // no new window: nothing happens
        session.tickForTest();
        assertEquals(1, sent.size());
    }

    @Test public void sendsEncoderKbps() {
        window(120, 0, 0);
        window(120, 3, 2);
        assertEquals(AbrController.encoderKbpsForWire(75000, 20, 192), (int) sent.get(0));
        assertEquals("ABR 75.0 / 100 Mbps", session.getOverlayLine());
    }

    @Test public void forbiddenDisablesWithUserMessage() {
        window(120, 0, 0);
        nextError = new HostHttpResponseException(403, "Permission denied");
        window(120, 3, 2);
        assertTrue(session.isStopped());
        assertEquals(1, userMessages.size());
        assertTrue(userMessages.get(0).contains("View stream"));
        assertEquals(100000, controller.getCurrentKbps()); // reverted
        assertNull(session.getOverlayLine());
    }

    @Test public void noSessionDisablesQuietly() {
        window(120, 0, 0);
        nextError = new HostHttpResponseException(404, "No active session for this client");
        window(120, 3, 2);
        assertTrue(session.isStopped());
        assertTrue(userMessages.isEmpty());
    }

    @Test public void missingEndpointDisables() {
        window(120, 0, 0);
        nextError = new FileNotFoundException("https://host/bitrate");
        window(120, 3, 2);
        assertTrue(session.isStopped());
        assertEquals(1, userMessages.size());
    }

    @Test public void networkErrorRevertsAndRetries() {
        window(120, 0, 0);
        nextError = new IOException("timeout");
        window(120, 3, 2);
        assertFalse(session.isStopped());
        assertEquals(100000, controller.getCurrentKbps());
        window(120, 3, 2); // tries again
        assertEquals(1, sent.size());
        assertEquals(75000, controller.getCurrentKbps());
    }

    @Test public void threeNetworkErrorsDisable() {
        window(120, 0, 0);
        for (int i = 0; i < 3; i++) {
            nextError = new IOException("timeout");
            window(120, 3, 2);
        }
        assertTrue(session.isStopped());
    }

    @Test public void probeUnauthorizedDisables() {
        capsError = new HostHttpResponseException(401, "Unauthorized");
        session.probeForTest();
        assertTrue(session.isStopped());
        assertEquals(1, userMessages.size());
    }

    @Test public void probeWithoutRuntimeBitrateDisables() {
        caps = "{\"supported\":false,\"version\":1,\"features\":[]}";
        session.probeForTest();
        assertTrue(session.isStopped());
    }

    @Test public void probeMissingEndpointKeepsGoing() {
        capsError = new FileNotFoundException("https://host/api/abr/capabilities");
        session.probeForTest();
        assertFalse(session.isStopped());
    }

    @Test public void hostAudioReserve() {
        assertEquals(192, AbrAndroid.hostAudioReserveKbps(2, 100000));
        assertEquals(256 * 6, AbrAndroid.hostAudioReserveKbps(6, 100000));
        assertEquals(96 * 6, AbrAndroid.hostAudioReserveKbps(6, 10000));
    }
}
