package com.limelight;

/**
 * Small, testable helpers added by the Artemis Handheld fork.
 */
public final class HandheldTuning {
    private HandheldTuning() {}

    /**
     * Value for the RTSP clientRefreshRateX100 attribute.
     *
     * Vibepollo throws the value away unless round(x100 / 100) equals the stream's fps
     * (src/rtsp.cpp, "clientRefreshRateX100 disagrees with maxFPS"). Upstream Artemis sent the
     * panel refresh, so a 60 fps stream on a 120 Hz panel lost its exact-refresh hint.
     *
     * When the panel runs at a whole multiple of the stream fps, send the panel refresh divided by
     * that multiple (119.88 Hz panel, 60 fps stream: 5994). Otherwise send the stream fps itself.
     */
    public static int clientRefreshRateX100(float panelHz, int streamFps) {
        if (streamFps <= 0) {
            return Math.round(panelHz * 100);
        }
        if (panelHz <= 0) {
            return streamFps * 100;
        }
        int multiple = Math.max(1, Math.round(panelHz / streamFps));
        float perFrameHz = panelHz / multiple;
        // Only trust it when it is within 1.5 % of the stream fps (59.94 vs 60 is 0.1 %).
        if (Math.abs(perFrameHz - streamFps) <= streamFps * 0.015f) {
            int x100 = Math.round(perFrameHz * 100);
            if (Math.round(x100 / 100.0) == streamFps) {
                return x100;
            }
        }
        return streamFps * 100;
    }
}
