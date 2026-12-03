package com.limelight.binding.video;

import java.util.Locale;

/**
 * Artemis Handheld: frame pacing measurements.
 *
 * Two inputs:
 * - the host's per-frame timestamp (RTP time in ms), which shows whether the source cadence is even;
 * - the render time of each frame from MediaCodec.OnFrameRenderedListener, classified in panel
 *   refresh periods (1 = next refresh, 2 = one refresh skipped, 0 = two frames in one refresh).
 *
 * CAUTION (measured on an Odin 2 Portal, Snapdragon 8 Gen 2, Android 13): the Qualcomm decoder reports
 * the render timestamp the app asked for, not when SurfaceFlinger showed the frame. These numbers
 * describe the app's release cadence. For what the panel showed, use `dumpsys SurfaceFlinger --latency`
 * (docs/PACING-MEASUREMENTS.md).
 *
 * Missing render callbacks are not counted as drops (the listener is best-effort and batched); the
 * "coverage" field says how many received frames reported a present time.
 *
 * Thread-safe: callers are the JNI receive thread, the codec callback thread and the stats thread.
 */
public final class PacingTelemetry {
    private final float refreshHz;
    private final int streamFps;

    // Source (host) cadence, current window
    private long lastHostMs = -1;
    private int srcCount;
    private double srcSum;
    private double srcSumSq;
    private int srcGaps; // intervals > 1.5x the expected frame time

    // Present cadence, current window
    private long lastPresentNs = -1;
    private final int[] presentBuckets = new int[4]; // 0, 1, 2, 3+ refreshes
    private int presentOnCadence;
    private int presentCount;
    private int framesIn;
    // Receive (frame complete in moonlight-common-c) -> requested render time, in ms, current window
    private final float[] latencyMs = new float[1024];
    private int latencyCount;
    private int callbacks;

    // Session totals
    private long sessionPresent;
    private long sessionOnCadence;

    public PacingTelemetry(float refreshHz, int streamFps) {
        this.refreshHz = refreshHz > 0 ? refreshHz : 60f;
        this.streamFps = streamFps > 0 ? streamFps : 60;
    }

    /** Refreshes per stream frame when the cadence is perfect (2 for 60 fps on 120 Hz). */
    public int expectedRefreshesPerFrame() {
        return Math.max(1, Math.round(refreshHz / streamFps));
    }

    public synchronized void onHostFrame(long hostPresentationMs) {
        framesIn++;
        if (lastHostMs >= 0) {
            long d = hostPresentationMs - lastHostMs;
            if (d > 0 && d < 1000) {
                srcCount++;
                srcSum += d;
                srcSumSq += (double) d * d;
                if (d > 1.5 * 1000.0 / streamFps) {
                    srcGaps++;
                }
            }
        }
        lastHostMs = hostPresentationMs;
    }

    /**
     * @param presentationTimeUs the decoder PTS, which this client sets to the frame's enqueue time
     *                           (CLOCK_MONOTONIC ms * 1000, the same clock as renderTimeNanos)
     */
    public synchronized void onFramePresented(long renderTimeNanos, long presentationTimeUs) {
        if (presentationTimeUs > 0) {
            float ms = renderTimeNanos / 1e6f - presentationTimeUs / 1000f;
            if (ms >= 0 && ms < 1000 && latencyCount < latencyMs.length) {
                latencyMs[latencyCount++] = ms;
            }
        }
        onFramePresented(renderTimeNanos);
    }

    public synchronized void onFramePresented(long renderTimeNanos) {
        callbacks++;
        if (lastPresentNs >= 0 && renderTimeNanos > lastPresentNs) {
            double periodNs = 1e9 / refreshHz;
            long refreshes = Math.round((renderTimeNanos - lastPresentNs) / periodNs);
            presentBuckets[(int) Math.min(3, refreshes)]++;
            presentCount++;
            sessionPresent++;
            if (refreshes == expectedRefreshesPerFrame()) {
                presentOnCadence++;
                sessionOnCadence++;
            }
        }
        lastPresentNs = renderTimeNanos;
    }

    /** One window summary (then starts a new window). Null-safe to show in the overlay. */
    public synchronized String summaryAndReset() {
        StringBuilder sb = new StringBuilder();
        if (srcCount > 0) {
            double mean = srcSum / srcCount;
            double var = Math.max(0, srcSumSq / srcCount - mean * mean);
            sb.append(String.format(Locale.US, "Source: %.1f fps, jitter %.2f ms, gaps %d",
                    1000.0 / mean, Math.sqrt(var), srcGaps));
        } else {
            sb.append("Source: no host timestamps");
        }
        sb.append('\n');
        if (presentCount > 0) {
            sb.append(String.format(Locale.US,
                    "Release: on cadence %.1f%% (0x %d, 1x %d, 2x %d, 3x+ %d), coverage %d%%",
                    100.0 * presentOnCadence / presentCount,
                    presentBuckets[0], presentBuckets[1], presentBuckets[2], presentBuckets[3],
                    framesIn > 0 ? Math.min(100, Math.round(100f * callbacks / framesIn)) : 0));
        } else {
            sb.append("Release: no render callbacks");
        }
        if (latencyCount > 0) {
            java.util.Arrays.sort(latencyMs, 0, latencyCount);
            sb.append('\n').append(String.format(Locale.US, "Receive to release: p50 %.1f ms, p95 %.1f ms",
                    latencyMs[(latencyCount - 1) / 2], latencyMs[(int) ((latencyCount - 1) * 0.95)]));
        }
        latencyCount = 0;

        srcCount = 0;
        srcSum = 0;
        srcSumSq = 0;
        srcGaps = 0;
        presentBuckets[0] = presentBuckets[1] = presentBuckets[2] = presentBuckets[3] = 0;
        presentOnCadence = 0;
        presentCount = 0;
        framesIn = 0;
        callbacks = 0;
        return sb.toString();
    }

    public synchronized String sessionSummary() {
        return String.format(Locale.US, "session on-cadence %.2f%% of %d presents (%.0f Hz panel, %d fps stream)",
                sessionPresent > 0 ? 100.0 * sessionOnCadence / sessionPresent : 0.0,
                sessionPresent, refreshHz, streamFps);
    }
}
