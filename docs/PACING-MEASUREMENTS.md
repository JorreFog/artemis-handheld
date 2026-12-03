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
| **Smoothness, slot pacing (never drop)** | 120 | **99.9 %** | 29.0 / 45.4 ms |
| **Smoothness, slot pacing (never drop)** | 60 | **99.6 %** | 27.1 / 33.7 ms |
| **Cap FPS, slot pacing (stream 119 fps)** | 120 | **99.4 %** (1 empty refresh in 120 is inherent) | 19.2 / 33.4 ms |

Slot pacing margin: SurfaceFlinger needs about 1.4 refreshes between a buffer and its present on
this device. Margins of 0–8 ms aimed at slots that were already gone (no better than lowest latency);
10 ms dropped frames; 12.5 ms and 14 ms gave 99.9–100 % even spacing. Default: 12.5 ms.

Smoothness and Cap FPS: upstream dropped every frame older than ~1.05–1.2 refreshes counted from
arrival. With ~7 ms decode on a 8.3 ms refresh that hit good frames (the 10 % skipped refreshes above).
They now use the slot pacer without drops: frames may line up to 4 refreshes ahead, and only beyond
that does a frame share a slot (logged as "squeezes"; 0 in these runs).

Host refresh hint: Vibepollo logs `client_display_refresh_millihz=0` at launch by design; it adopts the
client's exact rate later only when it differs from the launch mode. The Odin panel runs at 120.00 Hz,
the same as the virtual display, so nothing changes. Not a bug.

## Reproduce

`tools/pacing-bench/pacing-run.sh <latency|balanced|smoothness> <seconds> [fps]` with `HOST_UUID` and
`DESKTOP_APPID` set, a debug build installed and "use virtual display" on. It puts the test pattern on
Vibepollo's virtual display only (KWin script), closes it before the stream stops, and samples
SurfaceFlinger. Then `sfstats.py run.sf` and `e2e.py run` (needs `adb shell setprop debug.hh.framelog 1`).

Debug switches: `debug.hh.slotpacer=0` (upstream Balanced queue), `debug.hh.slotmargin_us=<µs>`.
