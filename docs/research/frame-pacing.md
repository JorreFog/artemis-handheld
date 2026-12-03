# Frame pacing and display latency: Artemis Handheld (Odin 2 Portal / AYN Thor, SD 8 Gen 2, Android 13)

Research only, 2026-12-03. Nothing was built, installed or measured. Code references point to the trees under
`the research workspace (checkouts of Vibepollo, this fork, nonary-common-c and nonary-moonlight-qt)/` at these commits: vibepollo-master `1f9ea16`, artemis `handheld` at
`3c0b43e3`, and the current checkouts of nonary-common-c (`f0de13c`) and nonary-moonlight-qt (`0feb43f9`).
**[inferred]** marks a claim I reasoned out but did not verify in code, docs or on a device.

---

## TL;DR: ranked recommendations

| # | Recommendation | Effort | Risk | Expected win |
|---|---|---|---|---|
| 1 | Carry the host RTP timestamp (90 kHz) through JNI and into MediaCodec as the PTS, in place of `enqueueTimeMs*1000` | S | Low | Unlocks everything below: the client can see the host cadence |
| 2 | Measure first: `OnFrameRenderedListener` present log, a present-interval histogram in the stats overlay, and the `dumpsys SurfaceFlinger --latency` / Perfetto FrameTimeline procedure | S | Low | Turns "feels smoother" into numbers. Today the listener is compiled out |
| 3 | Rewrite Balanced as **slot pacing** on API 33 `Choreographer.postVsyncCallback` + `FrameData`: one frame per refresh slot, `releaseOutputBuffer(idx, slotTime)` aimed at a chosen expected present time | M | Medium | Even cadence with an adaptive lead of 0–1 refresh, against today's fixed queue of up to 2 frames |
| 4 | Make the playout lead adaptive with RefreshSlots-style logic (Nonary): learn the refresh grid and cutoff, hold a whole refresh of lead only while the p99 readiness needs it, release it by dropping one frame | M | Medium | Typically saves 4–8 ms over a fixed 1-frame buffer at 120 fps |
| 5 | 60 fps streams: keep the panel at 120 Hz and pick the odd/even vsync phase that minimises lead | S (on top of #3) | Low | Up to 8.3 ms less latency than a 60 Hz panel mode or a fixed phase |
| 6 | Fix the current Smoothness / Cap-FPS paths: they present immediately and still drop frames, so they are not smooth | S | Low | Removes a mislabelled mode |
| 7 | Host: frame limiter = stream fps (MangoHUD `early` for Smooth, `late` for Latency); do **not** send `clientVrrRequested` | S | Low | Even source cadence. VRR changes nothing for this Linux host and fixed-refresh panels |
| 8 | Later: host capture-timing support (protocol already in nonary-common-c) for true capture-to-photon numbers | L (host work) | Medium | Measurement only; pacing works without it |
| 9 | Not recommended now: MediaCodec tunneled mode; an `ImageReader` + `ASurfaceTransaction` present path | L | High | Unproven on Qualcomm phones. Keep as a research spike only if #3 hits a wall |

---

## 1. Host side (Vibepollo): what exists, and what a client can use

### 1.1 Where the RTP timestamp comes from (the cadence signal)

- The RTP timestamp is `frame_timestamp - video_epoch` in 90 kHz ticks: `vibepollo-master/src/stream.cpp:2877-2878`.
  The epoch is `steady_clock::now()` at the start of the video thread (`stream.cpp:2361`). This means the timestamp is
  **host-relative, not in the client clock**. It is good for intervals and cadence, not for absolute latency.
- The comment at `stream.cpp:2860-2863` says the RTP time is the *paced presentation timestamp*. Other timeline points
  record the real send times.
- Duplicate or "minimum FPS" repeat frames get a synthetic timestamp at the rate-control slot
  (`stream.cpp:2865-2868`, `frame_is_dupe`). When the game is static the client still receives frames on a regular grid.
  The minimum-FPS target is `encodingFramerate/5`, at least 10 fps (`video.cpp:5348-5352`).
- **Snapping to a grid:** in the encode loop, a capture timestamp within ±¼ period of the expected grid point is
  replaced by the grid point. Otherwise the grid re-anchors (`video.cpp:5350-5351`, `5682-5695`). This gives clients
  a clean cadence when the game is near the stream rate, and keeps real gaps visible when it is not.
- Linux capture timestamp sources, which decide how faithful the cadence is:
  - kmsgrab with the Vibepollo DRM / KWin presentation export: the **compositor presentation timestamp** of the frame,
    validated (`platform/linux/kmsgrab.cpp:1570-1584`, used at `1388`). This is the best source because it follows
    the game's real present cadence.
  - kmsgrab plane fallback: `steady_clock::now()` at grab (`kmsgrab.cpp:1399`).
  - wlr-screencopy: the compositor "ready" time (`wayland.cpp:481`).
  - PipeWire and X11: `now()` at callback (`pipewire.cpp:330`, `x11grab.cpp:519/650`). These are noisier.
- Windows-only refinement from ETW present timing (`stream.cpp:2870-2876`) does not apply to this host.
- Host diagnostics: debug loggers "Frame capture interval" and "Frame processing latency" (`stream.cpp:2372-2373`,
  `2458-2462`, `2505-2507`), plus a per-frame wire-timeline trace with `timestamp_source=drm|synthetic|frame_fallback`
  (`stream.cpp:3118-3145`). **Use these to confirm the source cadence is even before blaming the client.**

### 1.2 Per-frame metadata already on the wire

- Short frame header `headerType 0x01` with `frame_processing_latency` in 0.1 ms units (`stream.cpp:331-341`,
  `2488-2510`). This is host capture→send time, already surfaced to Moonlight clients as
  `frameHostProcessingLatency`.

### 1.3 clientVrrRequested

- Parsed from the launch URL (`nvhttp.cpp:3387`) into `config.monitor.vrr_low_latency` (`rtsp.cpp:2421`) and logged
  at `rtsp.cpp:2549-2550`.
- Effects: a fixed 1000 Hz virtual display in "Automatic" mode (`config.h:419-428`, used at `stream.cpp:4354`),
  smaller WGC buffers (`platform/windows/wgc_capture_policy.h:327-328`) and the AMD input queue
  (`platform/windows/display_vram.cpp:2315-2320`). **All of this is Windows / virtual-display machinery.**
- **[inferred]** On this Linux host it changes nothing useful. Android 13 apps also cannot drive panel VRR (only
  60/90/120 modes via `setFrameRate`). **Do not send it.** Nonary's client sends it only when VRR is active
  (`nonary-moonlight-qt/app/backend/nvhttp.cpp:353-390`).

### 1.4 clientRefreshRateX100

- `rtsp.cpp:2411` reads it. `rtsp.cpp:2430-2441` **ignores it if `round(x100/100) != maxFPS`**, because it
  "unconditionally overrides capture pacing". `video.cpp:4182-4183` turns it into the encoder rational rate.
- The fork's per-frame-rate value is fine as long as it rounds to the requested fps (for example 11988 → 120).
  Check the host log for the "disagrees with maxFPS" warning.

### 1.5 Frame limiter and frame generation

- `frame_limiter_t` (`config.h:362-429`): providers auto/mangohud/proton/...; `fps_limit_millihz` (0 = stream fps);
  `mangohud_limiter_method` "early" (smooth pacing) or "late" (latency) (`config.h:385-386`). The MangoHUD config
  is built in `platform/linux/mangohud_policy.h:119-205`, and fractional limits pass through `MANGOHUD_CONFIG`
  (`:186-195`).
- Frame-gen policy (`framegen_policy.h`, `display_device_policy.cpp:77-79`) mostly drives virtual-display refresh
  and capture on Windows. It is not relevant to pacing on this Linux host. **[inferred]**
- **Recommendation:** for steady 120 fps games, enable the limiter at the stream fps. Use `early` with the
  Smooth/Balanced client modes (even game cadence means a smaller client buffer) and `late` with Lowest latency.
  A game that cannot hold 120 should be limited to 60 and streamed at 60; see section 2.6.

### 1.6 Capture timing ("x-ml-video.captureTiming"): client-ready, host missing

- nonary-common-c offers it in the SDP: `x-ml-video.captureTiming=1` (`SdpGenerator.c:271-272`). It enables only if
  the host answers with `a=x-ss-video.captureTiming:` **and** reports Sunshine ≥ 7.1.431
  (`RtspConnection.c:979-986`, `1269-1271`).
- With timing negotiated, the frame header carries an extra 8-byte host-monotonic capture start
  (`VideoDepacketizer.c:1077-1088`). A control-stream clock probe (`0x5510`/`0x5511`, `ControlStream.c:350-380`,
  `1656-1659`, `1838-1840`) estimates the host↔client offset with an uncertainty bound (`CaptureClock.h`).
  The result reaches `DECODE_UNIT.captureStartHostUs` (`Limelight.h:226-227`) and
  `LiGetCaptureClockEstimate()` (`Limelight.h:1067-1068`).
- **vibepollo-master at `1f9ea16` has none of this:** there are no `captureTiming`, `0x5510` or capture-clock symbols
  anywhere in `src/`. Capture-to-photon latency is **not available** with the current host. Ask Nonary whether host
  support is on a branch. Pacing does not need it (see 3.2); it is a measurement nicety.

### 1.7 Other host features worth knowing

- RTP first-packet data in nonary-common-c: `presentationTimeUs` (µs) and `rtpTimestamp` (90 kHz) on every decode
  unit (`Limelight.h:192-200`, set at `VideoDepacketizer.c:925-946`). Two optional callbacks support deadline-aware
  reassembly: `LiSetVideoReassemblyDeadlineCallback` and `LiSetVideoFrameStartCallback` (`Limelight.h:1079-1087`,
  `RtpVideoQueue.c:41-45`; used by Nonary at `session.cpp:2213-2214`).
- **Artemis's bundled common-c** (`artemis/app/src/main/jni/moonlight-core/moonlight-common-c`, ClassicOldSong fork)
  has only `presentationTimeMs` (`Limelight.h:165-168`). The JNI bridge passes only `receiveTimeMs` and
  `enqueueTimeMs` (`callbacks.c:168-192`). The client currently **throws the host cadence away**.

---

## 2. Client side on Android 13 (API 33): present-path options

### 2.1 What the fork does today (`MediaCodecDecoderRenderer.java`)

- The PTS given to the decoder is `enqueueTimeMs*1000` (`:2137-2143`): ms resolution, client arrival time.
- Balanced: `doFrame` gates on `0.8 × 1e9/refreshRate` with `refreshRate = redrawRate` (the stream fps, `:805`,
  `:1084-1086`). It releases `releaseOutputBuffer(idx, frameTimeNanos - appVsyncOffset)` (`:1076-1099`), a
  timestamp already in the past, so it means "next possible vsync". The output queue limit is 2 (`:186`,
  `:1442-1452`): up to 2 frames of standing latency, never released by policy.
- Smoothness and Cap FPS (`:1298-1352`): present `releaseOutputBuffer(idx, nowNs)` (immediate), and **drop** any frame
  older than 1.05–1.2× the period. The comment says "never drop frames". These paths have no pacing; Smoothness is
  mislabelled.
- Latency (`:1216-1240` plus `:1355-1426`): newest-frame-only, immediate. This matches its purpose.
- `USE_FRAME_RENDER_TIME = false` (`:103`), so the `OnFrameRenderedListener` (`:782-795`) is never installed.
  There is no true-present data.
- `Game.java:904-931` calls `SurfaceView.setFrameRate` through reflection. **[inferred]** That method does not
  exist in API 33 (`View.setRequestedFrameRate` arrives in API 35), so the call silently does nothing. Harmless,
  but delete it to avoid confusion.

### 2.2 `releaseOutputBuffer(index, renderTimestampNs)` vs immediate

From the MediaCodec docs ([releaseOutputBuffer](https://developer.android.com/reference/android/media/MediaCodec#releaseOutputBuffer(int,%20long))):

- "render the buffer at a specific time (at the VSYNC at or after the buffer timestamp)", only if within **1 s** of
  `System.nanoTime()`.
- "if multiple buffers are sent to the Surface to be rendered at the same VSYNC, the last one will be shown, and the
  other ones will be dropped". The platform does one-frame-per-slot dropping for you.
- "the buffer will not be returned to the codec until the timestamp has passed". Holding future timestamps ties up
  output buffers, so keep the lead at 1–2 refreshes.
- "call this method when you are about two VSYNCs' time before the desired render time".
- `releaseOutputBuffer(idx, true)` uses the buffer PTS as the timestamp (since API 23). **This matters:** once we feed
  RTP-derived PTS (#1), `render=true` would schedule against host time. Always pass an explicit client-clock
  timestamp.

**Verdict:** the timestamped release is the right primitive. It is the only way to name a target vsync on the
MediaCodec→SurfaceView path, and SurfaceFlinger (BLAST, Android 12+) holds the buffer until that vsync.
**[inferred]** Aim the timestamp at the **middle** of the target refresh window
(`expectedPresent - period/2`), not at the vsync edge. That way ±1 ms of clock or scheduling error cannot move the
frame by a whole refresh.

### 2.3 Choreographer.FrameData / FrameTimeline (API 33)

- `Choreographer.postVsyncCallback(VsyncCallback)` delivers `FrameData` with `getFrameTimelines()` (sorted) and
  `getPreferredFrameTimeline()`. Each `FrameTimeline` has `getVsyncId()`, `getExpectedPresentationTimeNanos()` (in the
  `System.nanoTime()` base) and `getDeadlineNanos()`
  ([FrameData](https://developer.android.com/reference/android/view/Choreographer.FrameData),
  [FrameTimeline](https://developer.android.com/reference/android/view/Choreographer.FrameTimeline)).
- Why it is better than `doFrame(frameTimeNanos)`: it gives the **future** present times of the next several slots
  directly, including SurfaceFlinger's own pipeline offset, so you can pick a slot for each frame. Today's code works
  from a past vsync time minus `appVsyncOffset`, which is a heuristic.
- `vsyncId` can only be attached with `SurfaceControl.Transaction.setFrameTimeline` /
  `ASurfaceTransaction_setFrameTimeline`. The NDK version is API 33. The Java SDK method was hidden at API 33
  ([AOSP commit mirror](https://gitlab.e.foundation/e/os/android_frameworks_base/-/commit/67199f70512fdbadfce1a896a3268be1a9014403)).
  MediaCodec→Surface has no vsyncId hook, so on our path use the **expected present time** as the
  `renderTimestampNs`.

### 2.4 ASurfaceControl / SurfaceControl.Transaction with desired present time

- The full-control path: decode into an `ImageReader` (`PRIVATE` format with composer-overlay usage), take
  `Image.getHardwareBuffer()`, then `ASurfaceTransaction_setBuffer`, plus `setDesiredPresentTime` (API 29) or
  `setFrameTimeline(vsyncId)` (API 33), plus an `OnComplete` callback for the present fence and latch time.
- Gains over 2.2: an explicit vsyncId, per-frame present fences (exact present time without the batched listener),
  and the ability to cancel or replace a queued frame.
- **[inferred]** Costs and risks: it needs an NDK/JNI rewrite of the present path. Qualcomm UBWC buffers must stay in
  PRIVATE format, or you lose overlay composition and pay a copy. Buffer-count tuning is needed, and failures are
  device-specific. I found no streaming client that ships this on Android. **Defer** until slot pacing on the
  MediaCodec path is measured and found lacking.

### 2.5 OnFrameRenderedListener (true present measurement)

- Docs: "for informational purposes only: to get precise render timing samples, and can be significantly delayed and
  batched. Some frames may have been rendered even if there was no callback generated." (MediaCodec reference,
  `setOnFrameRenderedListener`).
- **Use it for telemetry, not control.** Per-frame `renderTimeNanos` gives true present intervals, so you can build a
  histogram in refresh units and count repeated, skipped and late frames. Missing samples must not count as drops
  (Nonary's SteamOS investigation reached the same rule: `nonary-moonlight-qt/docs/steamos-judder-20260910.md`,
  "Missing feedback cannot be counted as either displayed successes or dropped frames").
- Cross-check outside the app: `adb shell dumpsys SurfaceFlinger --latency '<SurfaceView layer name>'` (desired
  present / actual present / ready for the last ~128 frames), and a Perfetto trace with the
  `android.surfaceflinger.frametimeline` data source. That trace shows jank types such as "Buffer Stuffing" and
  "App Deadline Missed" per frame. **[inferred]** Both work on the stock AYN Android 13 builds over adb, without root.

### 2.6 60 fps on a 120 Hz panel

- With the panel at 120 Hz, each 60 fps frame should take exactly two refreshes. The latency lever is **which
  phase** (odd or even vsync) frames land on. Arrival relative to the two phases decides whether a frame waits
  ~0–8 ms or ~8–16 ms. A fixed phase (today: whichever vsync first passes the 80% gate) can sit on the bad side for the
  whole session.
- **[inferred]** Keeping 120 Hz and choosing the phase by measured readiness beats a 60 Hz panel mode by up to one
  120 Hz refresh (8.3 ms) at the same smoothness. The cost is panel/SoC power; battery mode could choose 60 Hz.
- Android docs: the platform may pick a multiple of the requested rate, and apps "should then specify presentation
  timestamps for each frame to avoid unnecessary judder"
  ([frame-rate guide](https://developer.android.com/media/optimize/performance/frame-rate)). This is exactly what
  slot pacing does.
- Host clock drift: client 120.00 Hz vs host 120.00 fps on different crystals slips one slot every
  `1/(fps × drift)`. At 100 ppm that is one repeat or drop about every 83 s. **[inferred]** This is unavoidable without
  VRR. The pacer should absorb it as a single deliberate drop or repeat, not a burst. Nonary's `ReceiveDriftClock`
  (`pacer/vrr/receivedriftclock.h:9-20`) fits this drift from the earliest packet per 100 ms bucket over 120 s.

### 2.7 MediaCodec tunneled mode

- Tunneling is tied to an `AudioTrack` session clock (`KEY_AUDIO_SESSION_ID`, `PARAMETER_KEY_TUNNEL_PEEK`, see the
  MediaCodec reference). It is built for A/V-synced playback on TV SoCs.
- **[inferred]** Qualcomm phone decoders usually do not expose `FEATURE_TunneledPlayback` for AVC/HEVC. It also hands
  timing to the hardware against an audio clock, which is the opposite of low-latency streaming. **Not
  recommended.** Check `MediaCodecInfo...isFeatureSupported(FEATURE_TunneledPlayback)` once on each device and then
  forget it.

### 2.8 SurfaceView vs TextureView / SurfaceControl

- Keep **SurfaceView**. On Android 12+ it is BLAST-backed, honours buffer timestamps, and can go straight to a HWC
  overlay plane (no GPU composition).
- TextureView adds a GPU composition pass and at least one frame of latency. **[inferred, widely known]**
- Watch for anything forcing CLIENT (GPU) composition of the video layer, such as alpha or rounded-corner effects on
  the SurfaceView. Check the composition type for the layer in `dumpsys SurfaceFlinger`.

### 2.9 What other clients do

- **Upstream Moonlight-android:** Choreographer callback, a queue limit of 2, `releaseOutputBuffer(idx, frameTime)`
  (the code the fork inherited, `:1071-1135`).
- **Moonlight-qt (Nonary fork):** a full adaptive playout engine (~14 k lines in
  `app/streaming/video/ffmpeg-renderers/pacer/`):
  - Host RTP timestamps rebuild the source cadence.
  - An adaptive buffer is sized to a timing target: Low Latency 1 frame max at 99%, Balanced 2 frames at 99.5%,
    Smooth 4 frames at 99.99%, with a 0.5 ms tolerance (`docs/how-vrr-improves-game-streaming.md:120-129`).
  - On fixed refresh, **`RefreshSlots`** learns the grid and the compositor cutoff and keeps one frame per refresh.
    It holds a whole refresh of lead only while readiness needs it, and releases it by dropping one frame after 2 s
    of quiet (`pacer/vrr/refreshslots.h:12-45`).
  - Source-gap smoothing is limited to a tolerance (`pacer/vrr/sourcegapsmoothing.h`).
  - It never drops the only image after a stall (`pacer/vrr/vrrframedroppolicy.h:6-8`).
  - Key lesson from `docs/steamos-judder-20260910.md`: spacing submissions evenly by uneven host timestamps scores
    well but still looks uneven. Measure *display* cadence, not submit cadence.
- **GeForce NOW:** varies the stream rate to the client and, with Cloud G-Sync, the client display refresh, together
  with Reflex ([NVIDIA CES 2024](https://www.nvidia.com/en-us/geforce/news/g-sync-pulsar-gaming-monitor)). This
  applies only to Windows/macOS VRR clients and does not translate to fixed-refresh Android.
- **Parsec:** documents only a client VSync on/off trade-off (on = no tearing, more latency)
  ([Parsec support](https://support.parsec.app/hc/en-us/articles/32361386984212-VSync-Setting-In-Parsec-Window)).
  Android internals are not documented.
- **Steam Link (Android) and Chiaki-ng (Android):** I found no public documentation of their pacing internals. Treat
  any claims about them as unknown.
- **Android Frame Pacing library (Swappy):** Choreographer plus presentation timestamps plus fences against buffer
  stuffing ([frame-pacing](https://developer.android.com/games/sdk/frame-pacing)). It is the same idea as slot pacing,
  but for GL/Vulkan swapchains, so it is not directly usable with MediaCodec.

**Which options give measurable wins on Qualcomm:**
- Proven in principle (by docs and other clients): timestamped release aimed at a chosen vsync, one frame per slot,
  and an adaptive lead instead of a fixed 2-deep queue.
- Unproven on these devices, needing a measurement: ASurfaceControl, and the size of the 60-on-120 phase win.
- Not worth it: tunneling.

---

## 3. Proposed pacing design for the fork

### 3.1 Modes (keep three user-facing modes, and rename Smoothness's current behaviour away)

| Mode | Present rule | Lead (jitter buffer) | Drop policy | Est. added latency at 120 fps / 120 Hz | Est. at 60 fps / 120 Hz |
|---|---|---|---|---|---|
| **Lowest latency** (today's latest-only) | On decode, immediate `releaseOutputBuffer(idx, now)` | none | newest wins; SurfaceFlinger drops same-vsync duplicates | 0 (baseline); visible judder under jitter | 0; phase luck decides 0–8 ms |
| **Balanced** (new default) | Slot pacing: one frame per refresh slot, timestamp = mid-slot of the chosen expected present | adaptive, 0 or 1 refresh, target 99% on-time over 60 s | drop one frame only to release lead, never the sole frame | **+0–8.3 ms, typical ~2–4 ms [inferred]** | +0–8.3 ms (phase choice) |
| **Smooth** | Same as Balanced | adaptive, 0–2 refreshes, target 99.9% over 120 s, plus ±tolerance source-gap smoothing | same | +4–16.7 ms, typical ~8 ms [inferred] | +8–16.7 ms |

For comparison, today's Balanced uses a fixed queue of up to 2 frames: up to +16.7 ms at 120 fps, never released.
"Typical" values are estimates for good Wi-Fi 6/7 with an even host source, and must be measured (3.4).

### 3.2 Algorithm (Balanced/Smooth)

1. **Inputs per frame:** `rtp90k` (host cadence), `arrivalUs` (first packet), `decodeDoneNs`
   (`dequeueOutputBuffer` return). Feed `pts = unwrap(rtp90k)*1000/90` to `queueInputBuffer` so the output buffer
   carries it.
2. **Source→client clock map:** `offset = min over a sliding 2–5 s window of (arrivalUs - rtpUs)`, which is the
   least-delayed frame. Plus a slow drift fit (port `ReceiveDriftClock`: earliest packet per 100 ms bucket, 120 s
   window, ±500 ppm cap). `sourceSlotNs(frame) = rtpUs + offset + drift`. No host capture timing is needed.
3. **Vsync grid:** a dedicated `URGENT_DISPLAY` HandlerThread with `postVsyncCallback`. Keep the latest `FrameData`.
   The period comes from timeline spacing, cross-checked against `Display.getRefreshRate()`.
4. **Target:** `targetNs = sourceSlotNs + leadNs`. Pick the first FrameTimeline with
   `expectedPresent ≥ targetNs` **and** `deadline ≥ now + releaseMarginNs`.
   - Release with `releaseOutputBuffer(idx, expectedPresent - period/2)`.
   - For 60-on-120, `leadNs` moves in 8.3 ms steps, which is the phase choice.
5. **One frame per slot:** if the chosen slot is already taken by the previous frame, take the next slot. If the
   frame would then sit more than `lead + 1 period` behind target, and a newer decoded frame exists, drop this one
   (count it as `dropCatchup`). Never drop when it is the only frame.
6. **Lead adaptation (RefreshSlots idea):** for every frame record `readyMargin = slotDeadline - decodeDoneNs`.
   - Grow the lead by one refresh immediately when on-time over the window falls below target (99% / 99.9%).
   - Shrink it by one refresh only after ≥2 s with no frame needing it, *and* when p99 of readiness shows one refresh
     less would still meet the target. Shrinking = one deliberate drop.
   - Cap: Balanced 1 refresh, Smooth 2.
7. **Stall rule:** after a host gap longer than 3 periods (RTP), re-anchor the offset and do not "catch up" by
   bursting frames.
8. **Host repeats:** treat as normal frames; they keep the grid alive.
9. **Release thread:** do slot selection in the vsync callback thread from a small decoded queue, at most 3 buffers.
   Leave enough codec output buffers that held future timestamps (released only when shown) do not starve the
   decoder. **[inferred]** Check `MediaFormat` output-buffer counts on the Qualcomm C2 decoder.

### 3.3 Stats overlay fields (all per 1 s window, plus session p50/p99)

- `src fps` and `src jitter`: from RTP intervals. This shows whether the *host* cadence is uneven; check
  `timestamp_source` on the host too.
- `net jitter`: (arrival − mapped source) p50/p99.
- `decode`: (decodeDone − arrival) p50/p99.
- `lead`: the current lead in ms and in refreshes; `on-time %` against target.
- `present`: from `OnFrameRenderedListener`, a histogram of present intervals in refresh units (1×/2×/3×+) plus
  `late`, `repeat` and `drop` counts per minute. Coverage % is shown so missing callbacks do not count as drops.
- `client latency`: present − arrival p50/p99 (true client contribution). Add `host` = `frameHostProcessingLatency`.
- `panel`: current mode Hz and stream fps; `phase` (odd/even) for 60-on-120.

### 3.4 On-device test (synthetic pattern, not games)

- **Host pattern:** a small fullscreen app on the Linux host that draws, every frame, a vertical bar moving exactly
  N px per frame, a frame counter, and a binary frame-index strip. Limit it to the stream fps with the Vibepollo
  MangoHUD limiter (`early`). Verify the host log shows `timestamp_source=drm` and an even "Frame capture interval".
- **Matrix:** {120 fps @ 120 Hz, 60 fps @ 120 Hz, 60 fps @ 60 Hz} × {Lowest, Balanced, Smooth} × {clean Wi-Fi,
  added jitter (host `tc netem delay 2ms 2ms`)}. Run 2 minutes each, on both devices.
- **Pass/fail from app telemetry:**
  - Present-interval histogram: Balanced at 120/120 should be ≥99% 1× intervals.
  - Client latency p50/p99.
  - Drops and repeats per minute: ≤1 per drift period at steady state.
- **Ground truth:** `dumpsys SurfaceFlinger --latency` dumps and a Perfetto FrameTimeline trace per run. Optionally a
  240 fps slow-motion camera clip of the bar, where uneven bar spacing shows judder. Do the camera check once per
  mode to validate that the telemetry matches the photons.
- Games only as the final validation.

---

## 4. Implementation order (smallest useful steps)

1. **(S)** JNI: pass `rtpTimestamp` and `presentationTimeUs`. Either port the nonary-common-c DU fields, or at least
   expose the existing `presentationTimeMs` as a stop-gap. Use the result as the decoder PTS. Switch every
   `releaseOutputBuffer(idx, true)` to an explicit client-clock timestamp.
2. **(S)** Enable `OnFrameRenderedListener` telemetry and the overlay fields; write the adb measurement procedure.
   Take a baseline of today's modes.
3. **(M)** Balanced → slot pacing with a fixed 1-refresh lead (no adaptation yet). Measure against the baseline.
4. **(M)** Adaptive lead plus phase choice for 60-on-120. Measure.
5. **(S)** Smooth = the same engine with the bigger cap and target. Remove the current drop-on-age Smoothness and
   Cap-FPS paths. Delete the dead reflective `SurfaceView.setFrameRate`.
6. **(L, optional)** Host capture timing (with Nonary) for capture-to-photon; an ASurfaceControl spike only if
   step 4's numbers show SurfaceFlinger missing targeted vsyncs.

## Sources

- MediaCodec reference (releaseOutputBuffer timestamp rules, OnFrameRenderedListener caveat, tunnel peek):
  https://developer.android.com/reference/android/media/MediaCodec
- Choreographer.FrameData / FrameTimeline (API 33): https://developer.android.com/reference/android/view/Choreographer.FrameData,
  https://developer.android.com/reference/android/view/Choreographer.FrameTimeline
- SurfaceControl.Transaction: https://developer.android.com/reference/android/view/SurfaceControl.Transaction ; NDK
  `ASurfaceTransaction_setFrameTimeline` (API 33) via AOSP commit mirror:
  https://gitlab.e.foundation/e/os/android_frameworks_base/-/commit/67199f70512fdbadfce1a896a3268be1a9014403
- Android frame-rate guide: https://developer.android.com/media/optimize/performance/frame-rate
- High refresh rate rendering on Android: https://android-developers.googleblog.com/2020/04/high-refresh-rate-rendering-on-android.html
- Android Frame Pacing library: https://developer.android.com/games/sdk/frame-pacing
- GeForce NOW Cloud G-Sync: https://www.nvidia.com/en-us/geforce/news/g-sync-pulsar-gaming-monitor
- Parsec VSync setting: https://support.parsec.app/hc/en-us/articles/32361386984212-VSync-Setting-In-Parsec-Window
- Nonary moonlight-qt docs (local): `nonary-moonlight-qt/docs/how-vrr-improves-game-streaming.md`,
  `docs/steamos-judder-20260910.md`, `docs/stream-performance.md`
