package com.limelight.binding.video;

/**
 * Artemis Handheld: "slot pacing" for the Balanced frame pacing mode.
 *
 * Every decoded frame is released at once, but with a render timestamp aimed at one refresh slot of
 * the panel. Frames go out one per slot, or one per {@code stride} slots when the panel runs at a
 * whole multiple of the stream rate (60 fps on 120 Hz: every 2nd refresh, steady phase). Compared with
 * the old Balanced (a 2-frame queue drained by Choreographer) this keeps the even cadence without a
 * standing queue.
 *
 * Lead handling: a frame that cannot make its cadence slot moves to the earliest slot it can make
 * (the lead grows by itself). The lead shrinks by one refresh after a 1 s window in which at most 1 %
 * of frames had less than one refresh of slack (late frames count as tight).
 *
 * Not thread-safe by itself: onVsync() comes from the Choreographer thread and nextRenderTimeNs() from
 * the render thread, so both are synchronized.
 */
public final class SlotPacer {
    private static final long SHRINK_WINDOW_NS = 1_000_000_000L;
    // Give a refresh of lead back when at most this share of a window's frames had less than a refresh of slack
    private static final double SHRINK_MAX_TIGHT_SHARE = 0.01;
    private static final int MAX_LEAD_STRIDES = 2;
    // Never-drop modes (Smoothness, Cap FPS) let frames line up deeper before squeezing two into a slot
    private static final int MAX_LEAD_STRIDES_NEVER_DROP = 4;

    private final int stride;
    private final long marginNs;
    private final boolean neverDrop;

    private long periodNs;
    private long lastVsyncNs = -1;
    private long lastTargetNs = -1;
    // Phase of the real present after the frame-time grid, in [0, period) (API 33+); 0 when unknown
    private long presentOffsetNs;
    private boolean presentOffsetSeen;

    private long windowStartNs = -1;
    private int windowFrames;
    private int windowTight;

    // Counters for logging
    private int reanchors;
    private int shrinks;
    private int drops;
    private int squeezes;
    // Feedback: actual present minus the targeted slot, per frame (from OnFrameRenderedListener)
    private final android.util.LongSparseArray<Long> targetByPtsUs = new android.util.LongSparseArray<>();
    private long feedbackCount;
    private long feedbackSumNs;
    private long feedbackMaxNs = Long.MIN_VALUE;

    /**
     * @param refreshHz panel refresh rate
     * @param streamFps stream frame rate
     * @param marginNs  how long before a slot's vsync a frame must be released to make that slot
     */
    public SlotPacer(float refreshHz, int streamFps, long marginNs) {
        this(refreshHz, streamFps, marginNs, false);
    }

    /**
     * @param neverDrop never return -1: when frames bunch up past the deeper lead cap, the frame is
     *                  aimed at the same slot as the one before (the display then shows the newer one)
     */
    public SlotPacer(float refreshHz, int streamFps, long marginNs, boolean neverDrop) {
        this.neverDrop = neverDrop;
        float hz = refreshHz > 0 ? refreshHz : 60f;
        this.periodNs = (long) (1e9 / hz);
        this.stride = Math.max(1, Math.round(hz / Math.max(1, streamFps)));
        this.marginNs = Math.max(0, marginNs);
    }

    public synchronized void onVsync(long vsyncNs) {
        if (lastVsyncNs > 0) {
            long d = vsyncNs - lastVsyncNs;
            // Refine the period from consecutive callbacks (ignore missed callbacks and jumps)
            if (d > periodNs * 0.8 && d < periodNs * 1.2) {
                periodNs += (d - periodNs) / 16;
            }
        }
        lastVsyncNs = vsyncNs;
    }

    /**
     * The real present time for a vsync (Choreographer.FrameData, API 33+). Slots stay on the frame-time
     * grid, where the margin was measured; the render timestamp is moved onto the present grid so it
     * sits half a refresh before the slot's real present. On the AYN Thor the frame time runs ~4 ms ahead
     * of the present, which put the old timestamp on the boundary between two presents: SurfaceFlinger
     * showed some frames a refresh early (a short interval, then a long one).
     */
    public synchronized void onPresentTime(long frameTimeNs, long expectedPresentNs) {
        long ahead = expectedPresentNs - frameTimeNs;
        if (ahead < 0 || ahead > 8 * periodNs) {
            return;
        }
        // The expected present is whole refreshes of pipeline ahead plus a phase; only the phase moves
        // the timestamp (the slot choice already accounts for the pipeline through the margin).
        long phase = ahead % periodNs;
        if (!presentOffsetSeen) {
            presentOffsetNs = phase;
            presentOffsetSeen = true;
        } else {
            long d = phase - presentOffsetNs;
            if (d > periodNs / 2) d -= periodNs;
            if (d < -periodNs / 2) d += periodNs;
            presentOffsetNs = Math.floorMod(presentOffsetNs + d / 8, periodNs);
        }
    }

    /**
     * Measured on the AYN Thor (docs/PACING-MEASUREMENTS.md): with the stream below the panel rate
     * (stride 2), aiming at the first real present after the frame-time slot took evenly spaced frames
     * from 93.8 % to 98.3 % for one refresh more latency; reading the phase as the present just before
     * the slot made it worse (88 %). At stride 1 the frame-time grid was already 99.8 % even, so it stays.
     */
    private long timestampShiftNs() {
        return stride > 1 ? presentOffsetNs : 0;
    }

    public synchronized boolean hasVsync() {
        return lastVsyncNs > 0;
    }

    /** The first vsync on the grid that a frame released at nowNs can still make. */
    long earliestSlot(long nowNs) {
        long ready = nowNs + marginNs;
        if (ready <= lastVsyncNs) {
            return lastVsyncNs;
        }
        long k = (ready - lastVsyncNs + periodNs - 1) / periodNs;
        return lastVsyncNs + k * periodNs;
    }

    /**
     * Picks the slot for a frame released now and returns the render timestamp to pass to
     * MediaCodec.releaseOutputBuffer (half a refresh before the slot, so it lands on that vsync).
     * Returns nowNs if no vsync has been seen yet, and -1 if the frame should be dropped because the
     * queue on screen is already MAX_LEAD_STRIDES frames deep.
     */
    public synchronized long nextRenderTimeNs(long nowNs) {
        if (lastVsyncNs <= 0) {
            return nowNs;
        }
        long earliest = earliestSlot(nowNs);
        long target;
        if (lastTargetNs < 0) {
            target = earliest;
        } else {
            long cadence = lastTargetNs + stride * periodNs;
            if (neverDrop) {
                long cap = earliest + MAX_LEAD_STRIDES_NEVER_DROP * stride * periodNs;
                if (cadence > cap) {
                    // Too deep: don't let latency grow without bound
                    squeezes++;
                    lastTargetNs = cap;
                    return cap - periodNs / 2 + timestampShiftNs();
                }
            } else if (cadence - earliest > MAX_LEAD_STRIDES * stride * periodNs) {
                // Frames are bunching up far ahead of the screen: drop this one rather than queue it
                drops++;
                return -1;
            }
            if (windowStartNs < 0) {
                resetWindow(nowNs);
            }
            windowFrames++;
            if (cadence < earliest) {
                // Late: take the earliest slot we can make (a skipped refresh, the lead grows)
                target = earliest;
                reanchors++;
                windowTight++;
            } else {
                target = cadence;
                if (cadence - earliest < periodNs) {
                    windowTight++;
                }
                if (nowNs - windowStartNs >= SHRINK_WINDOW_NS) {
                    if (windowTight <= windowFrames * SHRINK_MAX_TIGHT_SHARE) {
                        // Nearly every frame in the window had a refresh to spare: give one back
                        target = cadence - periodNs;
                        shrinks++;
                    }
                    resetWindow(nowNs);
                }
            }
        }
        lastTargetNs = target;
        return target - periodNs / 2 + timestampShiftNs();
    }

    private void resetWindow(long nowNs) {
        windowStartNs = nowNs;
        windowFrames = 0;
        windowTight = 0;
    }

    /** Remember which slot the frame with this decoder PTS was aimed at. */
    public synchronized void rememberTarget(long ptsUs, long renderTimestampNs) {
        targetByPtsUs.put(ptsUs, renderTimestampNs + periodNs / 2);
        while (targetByPtsUs.size() > 64) {
            targetByPtsUs.removeAt(0);
        }
    }

    /** Actual present time for a frame, from MediaCodec.OnFrameRenderedListener. */
    public synchronized void onPresented(long ptsUs, long renderTimeNs) {
        int i = targetByPtsUs.indexOfKey(ptsUs);
        if (i < 0) {
            return;
        }
        long late = renderTimeNs - targetByPtsUs.valueAt(i);
        targetByPtsUs.removeAt(i);
        feedbackCount++;
        feedbackSumNs += late;
        feedbackMaxNs = Math.max(feedbackMaxNs, late);
    }

    public synchronized String statsAndReset() {
        String s = "slot pacing: stride " + stride + ", margin " + (marginNs / 1000) + " us, present offset "
                + (presentOffsetSeen ? (presentOffsetNs / 1000) + " us" : "n/a") + ", reanchors "
                + reanchors + ", shrinks " + shrinks + (neverDrop ? ", squeezes " + squeezes : ", drops " + drops)
                + (feedbackCount > 0 ? String.format(java.util.Locale.US, ", present-target avg %.1f ms max %.1f ms",
                        feedbackSumNs / 1e6 / feedbackCount, feedbackMaxNs / 1e6) : "");
        feedbackCount = 0;
        feedbackSumNs = 0;
        feedbackMaxNs = Long.MIN_VALUE;
        reanchors = 0;
        shrinks = 0;
        drops = 0;
        squeezes = 0;
        return s;
    }

    /** False only when the debug.hh.slotpacer system property is "0" (A/B tests against the old queue). */
    public static boolean enabledFromSystemProperty() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class).invoke(null, "debug.hh.slotpacer");
            return !"0".equals(v != null ? v.trim() : "");
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Lead margin from the debug.hh.slotmargin_us system property, or the default. */
    public static long marginFromSystemProperty(long defaultNs) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class).invoke(null, "debug.hh.slotmargin_us");
            if (v != null && !v.isEmpty()) {
                return Long.parseLong(v.trim()) * 1000L;
            }
        } catch (Throwable ignored) {
        }
        return defaultNs;
    }
}
