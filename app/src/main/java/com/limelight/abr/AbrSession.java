package com.limelight.abr;

import com.limelight.LimeLog;
import com.limelight.nvstream.http.HostHttpResponseException;

import java.io.FileNotFoundException;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Artemis Handheld: runs an {@link AbrController} during a stream. Once per video stats window (1 s) it reads the
 * video stats, the ENet RTT and the Wi-Fi rate, and when the controller decides on a change it
 * calls Vibepollo's {@code /bitrate} on its own thread (never on the decoder or UI thread).
 * Every decision and host reply is logged with the prefix HHABR.
 */
public final class AbrSession {

    /** Cumulative video counters: {frames expected, frames lost, loss events}, or null if none yet. */
    public interface StatsSource { long[] cumulativeCounters(); }

    /** RTT in the top 32 bits, variance in the bottom 32 (MoonBridge.getEstimatedRttInfo()). */
    public interface RttSource { long rttInfo(); }

    /** Wi-Fi PHY rate in Mbit/s, 0 if unknown. */
    public interface LinkSource { int linkMbps(); }

    public interface Transport {
        /** Returns the encoder kbps the host applied. */
        int setBitrate(int encoderKbps) throws Exception;
        String capabilities() throws Exception;
    }

    public interface Listener {
        /** ABR turned itself off; message is for the user. */
        void onAbrDisabled(String message);
    }

    // Poll faster than the decoder's 1 s stats window and act only on a new window, so each
    // sample is exactly one window (no aliasing of two windows into one sample).
    private static final long TICK_MS = 250;
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final AbrController controller;
    private final StatsSource stats;
    private final RttSource rtt;
    private final LinkSource link;
    private final Transport transport;
    private final Listener listener;
    private ScheduledExecutorService executor;
    private long[] lastCounters;
    private long[] lastSnapshotRef;
    private int consecutiveFailures;
    private int ticks;
    private volatile boolean stopped;
    private volatile String overlayLine;

    public AbrSession(AbrController controller, StatsSource stats, RttSource rtt, LinkSource link,
                      Transport transport, Listener listener) {
        this.controller = controller;
        this.stats = stats;
        this.rtt = rtt;
        this.link = link;
        this.transport = transport;
        this.listener = listener;
        this.overlayLine = formatOverlay();
    }

    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HH-ABR");
            t.setDaemon(true);
            return t;
        });
        LimeLog.info("HHABR start ceiling=" + controller.getCeilingKbps() + " floor=" + controller.getFloorKbps()
                + " kbps (wire; encoder at ceiling " + controller.encoderKbps(controller.getCeilingKbps()) + ")");
        executor.execute(this::probe);
        executor.scheduleWithFixedDelay(this::tickSafe, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        stopped = true;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
            LimeLog.info("HHABR stop at " + controller.getCurrentKbps() + " kbps");
        }
    }

    /** One line for the performance overlay: "ABR 72.5 / 100 Mbps". */
    public String getOverlayLine() {
        return overlayLine;
    }

    private String formatOverlay() {
        return String.format(Locale.US, "ABR %.1f / %.0f Mbps", controller.getCurrentKbps() / 1000f,
                controller.getCeilingKbps() / 1000f);
    }

    private void probe() {
        try {
            String caps = transport.capabilities();
            LimeLog.info("HHABR host capabilities " + caps);
            if (caps != null && !caps.contains("runtime_bitrate")) {
                disable("ABR: the host does not support changing the bitrate during a stream", "no runtime_bitrate");
            }
        } catch (HostHttpResponseException e) {
            // 401 = no "View stream" permission (the same permission /bitrate needs)
            if (e.getErrorCode() == 401 || e.getErrorCode() == 403) {
                disable("ABR: allow \"View stream\" for this device in the host's Client Management", "capabilities " + e.getErrorCode());
            } else {
                LimeLog.warning("HHABR capabilities probe failed: " + e.getMessage() + " (trying /bitrate anyway)");
            }
        } catch (FileNotFoundException e) {
            // Older Apollo/Sunshine: no ABR endpoints. /bitrate may still exist (Apollo has it).
            LimeLog.warning("HHABR host has no /api/abr/capabilities (trying /bitrate anyway)");
        } catch (Exception e) {
            LimeLog.warning("HHABR capabilities probe failed: " + e);
        }
    }

    private void tickSafe() {
        try {
            tick();
        } catch (Throwable t) {
            LimeLog.warning("HHABR tick failed: " + t);
        }
    }

    private void tick() {
        if (stopped) {
            return;
        }
        long[] counters = stats.cumulativeCounters();
        if (counters == null || counters == lastSnapshotRef) {
            return; // no new stats window yet
        }
        lastSnapshotRef = counters;
        long[] prev = lastCounters;
        lastCounters = counters.clone();
        if (prev == null) {
            return;
        }

        long rttInfo = rtt.rttInfo();
        int rttMs = (int) (rttInfo >>> 32);
        int rttVarMs = (int) (rttInfo & 0xFFFFFFFFL);
        if (rttInfo == 0) {
            rttMs = rttVarMs = -1; // no ENet peer yet
        }
        AbrController.Sample s = new AbrController.Sample(
                System.nanoTime() / 1_000_000L,
                (int) (counters[0] - prev[0]),
                (int) (counters[1] - prev[1]),
                (int) (counters[2] - prev[2]),
                rttMs, rttVarMs, link.linkMbps());

        AbrController.Decision d = controller.onSample(s);
        if (++ticks % 10 == 0) {
            LimeLog.info("HHABR state wire=" + controller.getCurrentKbps() + " frames=" + s.frames
                    + " lost=" + s.framesLost + " ev=" + s.lossEvents + " rtt=" + rttMs + "/" + rttVarMs
                    + " base=" + Math.round(controller.getBaseRttMs()) + " link=" + s.linkMbps
                    + " raiseWait=" + controller.getIncreaseIntervalMs() / 1000 + "s");
        }
        if (d == null) {
            return;
        }
        LimeLog.info("HHABR " + d);
        apply(d);
        if (!stopped) {
            overlayLine = formatOverlay();
        }
    }

    private void apply(AbrController.Decision d) {
        try {
            int applied = transport.setBitrate(d.encoderKbps);
            consecutiveFailures = 0;
            LimeLog.info("HHABR host applied " + applied + " kbps (asked " + d.encoderKbps + ")");
            controller.onHostApplied(d, applied);
        } catch (HostHttpResponseException e) {
            controller.revert(d);
            int code = e.getErrorCode();
            LimeLog.warning("HHABR host refused " + d.encoderKbps + " kbps: " + code + " " + e.getErrorMessage());
            if (code == 403 || code == 401) {
                disable("ABR: allow \"View stream\" for this device in the host's Client Management", "bitrate " + code);
            } else if (code == 404) {
                // XML 404: no active session for this client (stream ending, or another client's).
                disable(null, "no active session");
            } else if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                disable(null, consecutiveFailures + " failures");
            }
        } catch (FileNotFoundException e) {
            // HTTP 404: the host has no /bitrate endpoint (not Vibepollo/Apollo)
            controller.revert(d);
            disable("ABR: this host can't change the bitrate during a stream", "no /bitrate endpoint");
        } catch (Exception e) {
            controller.revert(d);
            LimeLog.warning("HHABR /bitrate failed: " + e);
            if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                disable(null, consecutiveFailures + " failures");
            }
        }
    }

    private void disable(String userMessage, String why) {
        LimeLog.warning("HHABR disabled: " + why);
        stopped = true;
        overlayLine = null;
        ScheduledExecutorService ex;
        synchronized (this) {
            ex = executor;
        }
        if (ex != null) {
            ex.shutdown(); // from inside a task: let it return, run nothing more
        }
        if (userMessage != null && listener != null) {
            listener.onAbrDisabled(userMessage);
        }
    }

    /** Test hook: run one tick on the caller's thread. */
    void tickForTest() {
        tick();
    }

    /** Test hook. */
    void probeForTest() {
        probe();
    }

    boolean isStopped() {
        return stopped;
    }
}
