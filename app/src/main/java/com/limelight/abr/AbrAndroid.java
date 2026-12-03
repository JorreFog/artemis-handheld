package com.limelight.abr;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.jni.MoonBridge;

/**
 * Artemis Handheld: wires an {@link AbrSession} to the Android pieces (decoder stats, ENet RTT,
 * Wi-Fi rate, the pinned NvHTTP client), so Game only has to create, start and stop it.
 */
public final class AbrAndroid {
    private AbrAndroid() {}

    /** Mirrors Vibepollo's audio reserve: 96 kbps per channel, 256 for high-quality surround. */
    static int hostAudioReserveKbps(int channels, int wireKbps) {
        // moonlight-common-c asks for high-quality surround at >= 15 Mbit/s (HIGH_AUDIO_BITRATE_THRESHOLD)
        boolean highQuality = channels > 2 && wireKbps >= 15000;
        return (highQuality ? 256 : 96) * Math.max(1, channels);
    }

    /** Debug override for the host's fec_percentage: adb shell setprop debug.hh.abr.fec 30 */
    private static int fecPercent() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class).invoke(null, "debug.hh.abr.fec");
            if (v != null && !v.isEmpty()) {
                int f = Integer.parseInt(v.trim());
                if (f >= 0 && f <= 80) {
                    return f;
                }
            }
        } catch (Throwable ignored) {}
        return 20;
    }

    public static AbrSession create(Context context, NvHTTP http, final MediaCodecDecoderRenderer decoder,
                                    int ceilingKbps, int audioChannels, AbrSession.Listener listener) {
        AbrController.Config cfg = AbrController.Config.forCeiling(ceilingKbps);
        cfg.fecPercent = fecPercent();
        cfg.audioKbps = hostAudioReserveKbps(audioChannels, ceilingKbps);
        AbrController controller = new AbrController(cfg);

        final WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        AbrSession.LinkSource link = () -> {
            if (wifi == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return 0;
            }
            try {
                WifiInfo info = wifi.getConnectionInfo();
                if (info == null) {
                    return 0;
                }
                // Downlink is what the stream uses; fall back to the TX rate if RX is unknown.
                int rx = info.getRxLinkSpeedMbps();
                return rx > 0 ? rx : Math.max(0, info.getTxLinkSpeedMbps());
            } catch (Throwable t) {
                return 0;
            }
        };

        AbrSession.Transport transport = new AbrSession.Transport() {
            @Override
            public int setBitrate(int encoderKbps) throws Exception {
                return http.setRuntimeBitrate(encoderKbps);
            }

            @Override
            public String capabilities() throws Exception {
                return http.getAbrCapabilities();
            }
        };

        return new AbrSession(controller, decoder::getHandheldAbrCounters, MoonBridge::getEstimatedRttInfo,
                link, transport, listener);
    }
}
