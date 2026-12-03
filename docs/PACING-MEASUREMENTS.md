# Frame pacing measurements

Device: AYN Odin 2 Portal (Snapdragon 8 Gen 2, Android 13, 1080p 120 Hz panel), Wi-Fi.
Host: Vibepollo nightly on Linux (KDE, NVENC), private virtual display at 1920x1080.
Stream: 1080p HEVC (`c2.qti.hevc.decoder.low_latency`), 60 Mbit/s, synthetic moving test pattern
(`ffplay testsrc2`), 30–60 s per run. Host frame timing was even in every run (jitter about 0.5 ms).

## Ground truth comes from SurfaceFlinger

`MediaCodec.OnFrameRenderedListener` on this Qualcomm decoder reports the render timestamp the app
asked for, not when the frame was shown (present minus target was a constant −½ refresh). The app's
own telemetry therefore describes the *release* cadence only. The numbers below come from
`dumpsys SurfaceFlinger --latency` on the stream's BLAST layer (actual present times), matched to a
per-frame debug log (`debug.hh.framelog=1`) for decode-to-screen latency.

## Results (2026-12-03)

| Mode | fps | Even spacing (actual presents) | Decode done → on screen, p50 / p95 |
|---|---|---|---|
| Lowest latency | 120 | 91.8 % (8 % skipped refreshes) | ~15 ms (SurfaceFlinger ready → present) |
| Balanced, upstream queue | 120 | 99.7–99.9 % | 26.2 / 30.2 ms |
| **Balanced, slot pacing** | 120 | **99.8 %** | **22.5 / 26.6 ms** |
| Lowest latency | 60 | 94.0 % | ~18 ms (ready → present) |
| Balanced, upstream queue | 60 | 99.8 % | 39.4 / 46.7 ms |
| **Balanced, slot pacing** | 60 | **99.6 %** | **31.0 / 37.4 ms** |
| Smoothness (upstream) | 120 | 88.2 % (app-side) | — |

Slot pacing margin: SurfaceFlinger needs about 1.4 refreshes between a buffer and its present on
this device. Margins of 0–8 ms aimed at slots that were already gone (no better than lowest latency);
10 ms dropped frames; 12.5 ms and 14 ms gave 99.9–100 % even spacing. Default: 12.5 ms.

## Reproduce

`tools/pacing-bench/pacing-run.sh <latency|balanced|smoothness> <seconds> [fps]` with `HOST_UUID` and
`DESKTOP_APPID` set, a debug build installed and "use virtual display" on. It puts the test pattern on
Vibepollo's virtual display only (KWin script), closes it before the stream stops, and samples
SurfaceFlinger. Then `sfstats.py run.sf` and `e2e.py run` (needs `adb shell setprop debug.hh.framelog 1`).

Debug switches: `debug.hh.slotpacer=0` (upstream Balanced queue), `debug.hh.slotmargin_us=<µs>`.
