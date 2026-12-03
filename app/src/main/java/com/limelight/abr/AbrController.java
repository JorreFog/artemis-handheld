package com.limelight.abr;

/**
 * Artemis Handheld: client-side adaptive bitrate decisions. Pure logic, no Android or network
 * code, so it can be unit tested. {@link AbrSession} feeds it one {@link Sample} per stats window
 * and sends the decisions to Vibepollo's {@code /bitrate} endpoint.
 *
 * Shape (docs/research/quality-codecs.md, section 4):
 * - Decrease fast: Vibepollo lowers the encoder bitrate seamlessly (nvEncReconfigureEncoder).
 * - Increase slowly and rarely: every raise makes Vibepollo reset the encoder and force an IDR
 *   (src/nvenc/nvenc_base.cpp), and the IDR burst can itself cause Wi-Fi loss. So a raise needs a
 *   long clean period, is a small step, and the wait between raises doubles when a raise is
 *   followed by a decrease within a few seconds.
 * - Never above the user's bitrate setting (the ceiling).
 *
 * Bitrates in this class are "wire" kbps, the unit of the bitrate setting. Vibepollo's
 * {@code /bitrate} sets the encoder bitrate directly (no FEC/audio carve-out), so
 * {@link #encoderKbpsForWire} converts with the same formula as Vibepollo's launch path
 * (src/rtsp.cpp: x * (100 - fec) / 100, minus audio, minus 500 kbps overhead).
 */
public final class AbrController {

    /** Tunables. Defaults are the values the controller was designed and tested with. */
    public static final class Config {
        /** The user's bitrate setting: the starting point and the ceiling. */
        public int ceilingKbps;
        /** Lowest wire bitrate the controller goes to. */
        public int floorKbps;
        /** Host fec_percentage (Vibepollo default 20; the host does not report it). */
        public int fecPercent = 20;
        /** Audio bitrate the host reserves (96 kbps per channel for normal-quality Opus). */
        public int audioKbps = 192;

        /** No decisions at all in the first seconds (startup IDR, ENet RTT starts at 500 ms). */
        public long startupGraceMs = 5000;
        /** RTT-based triggers wait longer: ENet's RTT estimate needs time to converge. */
        public long rttWarmupMs = 10000;
        /** Minimum time between two decreases, so the effect of one can be seen first. */
        public long minDecreaseIntervalMs = 2000;
        /** Time without any loss or delay trouble before a raise is allowed. */
        public long cleanBeforeIncreaseMs = 12000;
        /** Base wait between raises; doubled after a raise that failed. */
        public long baseIncreaseIntervalMs = 25000;
        public long maxIncreaseIntervalMs = 240000;
        /** A decrease this soon after a raise counts the raise as failed. */
        public long failedIncreaseWindowMs = 5000;

        /** Multipliers for a normal and a severe decrease. */
        public float decreaseFactor = 0.75f;
        public float severeDecreaseFactor = 0.6f;
        /** Raise step: max(current * increaseFraction, minIncreaseStepKbps). */
        public float increaseFraction = 0.10f;
        public int minIncreaseStepKbps = 2000;

        /** Loss: decrease at >= this many loss events in one sample... */
        public int lossEventsForDecrease = 2;
        /** ...or at >= this many lost frames that are also >= lossFractionForDecrease of the frames. */
        public int lostFramesForDecrease = 2;
        public float lossFractionForDecrease = 0.005f;
        /** Severe loss: a bigger step down. */
        public float severeLossFraction = 0.05f;
        public int severeLossEvents = 5;

        /** RTT above baseline by max(rttRiseMinMs, baseline) for rttBadSamples samples in a row. */
        public int rttRiseMinMs = 15;
        /** RTT variance above max(2 x baseline, baseline + rttVarRiseMinMs) for rttBadSamples in a row. */
        public int rttVarRiseMinMs = 10;
        public int rttBadSamples = 2;
        /** Keep the wire bitrate at or below this fraction of the Wi-Fi PHY rate. */
        public float linkFraction = 0.5f;
        public int linkBadSamples = 3;

        /** Floor rule: ceiling / 4, clamped to [5, 20] Mbit/s, never above the ceiling. */
        public static int defaultFloorKbps(int ceilingKbps) {
            int floor = Math.max(5000, Math.min(20000, ceilingKbps / 4));
            return Math.min(floor, ceilingKbps);
        }

        public static Config forCeiling(int ceilingKbps) {
            Config c = new Config();
            c.ceilingKbps = ceilingKbps;
            c.floorKbps = defaultFloorKbps(ceilingKbps);
            return c;
        }
    }

    /** One stats window. Counters are deltas for the window, not totals. */
    public static final class Sample {
        public long nowMs;
        /** Frames expected in the window, received + lost. */
        public int frames;
        public int framesLost;
        public int lossEvents;
        /** ENet RTT estimate and its variance in ms (LiGetEstimatedRttInfo); negative = unknown. */
        public int rttMs = -1;
        public int rttVarMs = -1;
        /** Wi-Fi PHY rate in Mbit/s; 0 or less = unknown (not on Wi-Fi). */
        public int linkMbps;

        public Sample() {}

        public Sample(long nowMs, int frames, int framesLost, int lossEvents, int rttMs, int rttVarMs, int linkMbps) {
            this.nowMs = nowMs;
            this.frames = frames;
            this.framesLost = framesLost;
            this.lossEvents = lossEvents;
            this.rttMs = rttMs;
            this.rttVarMs = rttVarMs;
            this.linkMbps = linkMbps;
        }
    }

    /** A change to send to the host. */
    public static final class Decision {
        public final int fromKbps;
        public final int wireKbps;
        public final int encoderKbps;
        public final boolean increase;
        public final String reason;

        Decision(int fromKbps, int wireKbps, int encoderKbps, boolean increase, String reason) {
            this.fromKbps = fromKbps;
            this.wireKbps = wireKbps;
            this.encoderKbps = encoderKbps;
            this.increase = increase;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return (increase ? "up " : "down ") + fromKbps + "->" + wireKbps + " kbps (encoder " + encoderKbps + ") " + reason;
        }
    }

    private final Config cfg;
    private int currentKbps;
    private long startMs = -1;
    private long lastDirtyMs;
    private long lastDecreaseMs = Long.MIN_VALUE / 2;
    private long lastIncreaseMs = Long.MIN_VALUE / 2;
    private long increaseIntervalMs;
    private boolean increaseFailed;

    private float baseRttMs = -1;
    private float baseRttVarMs = -1;
    private int rttBadRun;
    private int rttVarBadRun;
    private int linkBadRun;

    public AbrController(Config cfg) {
        if (cfg.ceilingKbps <= 0) {
            throw new IllegalArgumentException("ceiling must be positive");
        }
        this.cfg = cfg;
        if (cfg.floorKbps <= 0 || cfg.floorKbps > cfg.ceilingKbps) {
            cfg.floorKbps = Config.defaultFloorKbps(cfg.ceilingKbps);
        }
        this.currentKbps = cfg.ceilingKbps;
        this.increaseIntervalMs = cfg.baseIncreaseIntervalMs;
    }

    public int getCurrentKbps() { return currentKbps; }
    public int getCeilingKbps() { return cfg.ceilingKbps; }
    public int getFloorKbps() { return cfg.floorKbps; }
    public long getIncreaseIntervalMs() { return increaseIntervalMs; }
    public float getBaseRttMs() { return baseRttMs; }

    /** Encoder kbps for a wire budget, mirroring Vibepollo's launch-time carve-out (src/rtsp.cpp). */
    public static int encoderKbpsForWire(int wireKbps, int fecPercent, int audioKbps) {
        long x = wireKbps;
        if (fecPercent >= 0 && fecPercent <= 80) {
            x = x * (100 - fecPercent) / 100;
        }
        x -= Math.min(audioKbps, x / 5);
        x -= Math.min(500, x / 10);
        return (int) Math.max(1, x);
    }

    public int encoderKbps(int wireKbps) {
        return encoderKbpsForWire(wireKbps, cfg.fecPercent, cfg.audioKbps);
    }

    /**
     * The host did not apply the last decision (error or no reply): go back to the old value.
     * Timers stay as they are, so a failing host is not hammered.
     */
    public void revert(Decision d) {
        if (d != null && currentKbps == d.wireKbps) {
            currentKbps = d.fromKbps;
        }
    }

    /** The host clamped the encoder bitrate (its max_bitrate); remember the wire value it maps to. */
    public void onHostApplied(Decision d, int appliedEncoderKbps) {
        if (d == null || appliedEncoderKbps <= 0 || appliedEncoderKbps >= d.encoderKbps) {
            return;
        }
        // Find the wire value whose encoder value is the applied one (monotonic; small search).
        int lo = cfg.floorKbps, hi = d.wireKbps;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (encoderKbps(mid) <= appliedEncoderKbps) lo = mid; else hi = mid - 1;
        }
        lo = Math.max(cfg.floorKbps, lo / 100 * 100);
        if (currentKbps == d.wireKbps) {
            currentKbps = lo;
        }
    }

    /** Feed one window. Returns a change to send, or null. */
    public Decision onSample(Sample s) {
        if (startMs < 0) {
            startMs = s.nowMs;
            lastDirtyMs = s.nowMs;
        }
        long sinceStart = s.nowMs - startMs;

        // --- Delay signals (track baselines all the time, act only after the warm-up) ---
        boolean rttKnown = s.rttMs >= 0 && sinceStart >= cfg.rttWarmupMs;
        boolean rttBad = false, rttVarBad = false;
        if (rttKnown) {
            if (baseRttMs < 0 || s.rttMs < baseRttMs) {
                baseRttMs = s.rttMs;
            } else {
                baseRttMs += (s.rttMs - baseRttMs) / 32f; // slow drift up, instant drop down
            }
            if (s.rttVarMs >= 0) {
                if (baseRttVarMs < 0 || s.rttVarMs < baseRttVarMs) {
                    baseRttVarMs = s.rttVarMs;
                } else {
                    baseRttVarMs += (s.rttVarMs - baseRttVarMs) / 32f;
                }
            }
            rttBad = s.rttMs > baseRttMs + Math.max(cfg.rttRiseMinMs, baseRttMs);
            rttVarBad = baseRttVarMs >= 0 && s.rttVarMs >= 0
                    && s.rttVarMs > Math.max(2 * baseRttVarMs, baseRttVarMs + cfg.rttVarRiseMinMs);
        }
        rttBadRun = rttBad ? rttBadRun + 1 : 0;
        rttVarBadRun = rttVarBad ? rttVarBadRun + 1 : 0;

        // --- Link rate ---
        int linkCapKbps = s.linkMbps > 0 ? Math.round(s.linkMbps * 1000 * cfg.linkFraction) : Integer.MAX_VALUE;
        boolean linkBad = currentKbps > linkCapKbps;
        linkBadRun = linkBad ? linkBadRun + 1 : 0;

        // --- Loss ---
        int frames = Math.max(s.frames, 0);
        float lossFraction = frames > 0 ? (float) s.framesLost / frames : 0f;
        boolean lossBad = s.lossEvents >= cfg.lossEventsForDecrease
                || (s.framesLost >= cfg.lostFramesForDecrease && lossFraction >= cfg.lossFractionForDecrease);
        boolean severe = lossFraction >= cfg.severeLossFraction || s.lossEvents >= cfg.severeLossEvents;

        boolean anyTrouble = s.framesLost > 0 || s.lossEvents > 0 || rttBad || rttVarBad || linkBad;
        if (anyTrouble) {
            lastDirtyMs = s.nowMs;
        }

        if (sinceStart < cfg.startupGraceMs) {
            return null;
        }

        // --- Decrease ---
        String reason = null;
        if (lossBad) {
            reason = "loss lost=" + s.framesLost + "/" + frames + " events=" + s.lossEvents;
        } else if (rttBadRun >= cfg.rttBadSamples) {
            reason = "rtt " + s.rttMs + "ms base=" + Math.round(baseRttMs) + "ms";
        } else if (rttVarBadRun >= cfg.rttBadSamples) {
            reason = "rttvar " + s.rttVarMs + "ms base=" + Math.round(baseRttVarMs) + "ms";
        } else if (linkBadRun >= cfg.linkBadSamples) {
            reason = "link " + s.linkMbps + "Mbps";
        }
        if (reason != null) {
            if (currentKbps <= cfg.floorKbps || s.nowMs - lastDecreaseMs < cfg.minDecreaseIntervalMs) {
                return null;
            }
            float factor = (lossBad && severe) ? cfg.severeDecreaseFactor : cfg.decreaseFactor;
            // Always one multiplicative step, also for the link signal: the reported PHY rate is
            // noisy, so it must not drop the bitrate in one jump.
            int target = Math.round(currentKbps * factor);
            target = roundKbps(Math.max(cfg.floorKbps, target));
            if (target >= currentKbps) {
                return null;
            }
            if (s.nowMs - lastIncreaseMs <= cfg.failedIncreaseWindowMs) {
                increaseFailed = true;
                increaseIntervalMs = Math.min(cfg.maxIncreaseIntervalMs, increaseIntervalMs * 2);
                reason += " (raise failed, next raise wait " + increaseIntervalMs / 1000 + "s)";
            }
            lastDecreaseMs = s.nowMs;
            // Reset the runs so one long episode does not count twice.
            rttBadRun = rttVarBadRun = linkBadRun = 0;
            return change(target, false, reason);
        }

        // --- Increase ---
        if (currentKbps >= cfg.ceilingKbps
                || s.nowMs - lastDirtyMs < cfg.cleanBeforeIncreaseMs
                || s.nowMs - lastIncreaseMs < increaseIntervalMs) {
            return null;
        }
        int step = Math.max(Math.round(currentKbps * cfg.increaseFraction), cfg.minIncreaseStepKbps);
        int target = roundKbps(Math.min(cfg.ceilingKbps, currentKbps + step));
        if (target > linkCapKbps) {
            target = roundKbps(Math.max(currentKbps, linkCapKbps));
        }
        if (target <= currentKbps) {
            return null;
        }
        if (!increaseFailed) {
            increaseIntervalMs = Math.max(cfg.baseIncreaseIntervalMs, increaseIntervalMs / 2);
        }
        increaseFailed = false;
        lastIncreaseMs = s.nowMs;
        return change(target, true, "clean " + (s.nowMs - lastDirtyMs) / 1000 + "s");
    }

    private Decision change(int target, boolean increase, String reason) {
        Decision d = new Decision(currentKbps, target, encoderKbps(target), increase, reason);
        currentKbps = target;
        return d;
    }

    /** Whole 100 kbps steps, except the ceiling itself, which is kept exact. */
    private int roundKbps(int kbps) {
        if (kbps >= cfg.ceilingKbps) {
            return cfg.ceilingKbps;
        }
        return Math.max(cfg.floorKbps, Math.round(kbps / 100f) * 100);
    }
}
