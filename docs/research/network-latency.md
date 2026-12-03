# Artemis Handheld: network transport, input and audio latency

Research only (2026-12-03). Nothing was built, installed or run on a device.
Paths below are relative to `the research workspace (checkouts of Vibepollo, this fork, nonary-common-c and nonary-moonlight-qt)/`:

- `AC` = `artemis/app/src/main/jni/moonlight-core/moonlight-common-c` (Artemis submodule, c999436)
- `NC` = `nonary-common-c` (head f0de13c, 2026-11-28)
- `VP` = `vibepollo-master` (head 1f9ea16)
- `AJ` = `artemis/app/src/main/java/com/limelight`

Lines marked **[inferred]** are reasoning, not something read in code or measured.

## Correction to the brief

Artemis has **no AAudio code**. Audio goes through Java `AudioTrack` with
`PERFORMANCE_MODE_LOW_LATENCY` and `USAGE_GAME` (`AJ/binding/audio/AndroidAudioRenderer.java:28-66`).
That is the FastMixer path, not MMAP. See recommendation R6.

---

## Ranked recommendations

| # | Change | Effort | Risk | Expected gain |
|---|---|---|---|---|
| R1 | Raise priority of the native stream threads (VideoRecv, VideoDec, AudioRecv, AudioDec, ControlRecv, InputSend) and add them to an ADPF hint session | S (nice) / M (ADPF) | Low | Less receive and decode jitter when the CPU is busy or clocked down **[inferred]** |
| R2 | Mark the uplink (input/ENet) for WMM AC_VO instead of AC_VI | S | Low on LAN | Less input queuing on a busy Wi-Fi channel **[inferred]** |
| R3 | Measurement harness: µs receive timestamps, per-hop logging, a host flash/test-pattern probe (see the Measurement section) | M | None | Required before tuning anything else |
| R4 | Try the host's `host_adaptive_pacing` and an explicit `pacing_max_bitrate_kbps`, A/B'd with the FEC-status loss data Artemis already sends | S (config only) | Low | Fewer Wi-Fi burst losses, so fewer RFI/IDR stalls, if loss is seen |
| R5 | Gamepad analog state unreliable, button edges reliable | M | Medium | Removes head-of-line blocking on a lost gamepad packet (one retransmit is about 2×RTT) **[inferred]** |
| R6 | AAudio (Oboe) output with exclusive/MMAP and a smaller pending-audio cap | M | Medium (device-specific) | Often 10-20 ms less output latency on Qualcomm when MMAP is granted **[inferred, verify with `dumpsys media.aaudio`]** |
| R7 | Sensor listeners on a HandlerThread with `maxReportLatencyUs=0` | S | Low | Gyro no longer waits behind main-thread work |
| R8 | Port selected nonary-common-c fixes (atomics, RFI/IDR exclusivity, FEC block bounds, `recvUdpSocketWithTimeout`) | M | Medium (merge) | Correctness; small latency gains |
| R9 | Wi-Fi environment: 5/6 GHz, Wi-Fi scanning off, WMM on, the low-latency lock only works with the screen on and the app in front | S (docs) | None | Removes periodic spikes **[inferred]** |
| — | Not worth it: changing packet size 1392, changing FEC 20%, larger SO_RCVBUF, `addQosPolicies` | — | — | See notes |

### R1. Native thread priority and ADPF (S/M, low risk)

- `PltCreateThread` on POSIX/Android is plain `pthread_create` with a 1 MiB stack and no priority
  (`AC/src/Platform.c:285-299`). There is no Android-specific code in common-c.
- The threads inherit the nice value of the Java thread that starts the connection
  (`AJ/nvstream/NvConnection.java:390`, a plain `new Thread`, nice 0).
- The only raised thread is the Choreographer thread (`THREAD_PRIORITY_URGENT_DISPLAY`,
  `AJ/binding/video/MediaCodecDecoderRenderer.java:1144,1163`).
- Thread names are VideoRecv/VideoDec/VideoPing (`AC/src/VideoStream.c:343,352,386`) and AudioRecv/AudioDec
  (`AC/src/AudioStream.c:447,456`).
- **Fix:** add an `#ifdef __ANDROID__` hook in `ThreadProc` that sets the priority by thread name, using
  `setpriority(PRIO_PROCESS, gettid(), n)`:
  - `-19` (URGENT_AUDIO) for AudioRecv/AudioDec
  - `-10`/`-8` for VideoRecv/ControlRecv/InputSend

  Android apps may lower their own threads' nice value (RLIMIT_NICE allows this). This is how
  `THREAD_PRIORITY_URGENT_AUDIO` works for ordinary apps.
- **ADPF:** `PerformanceHintManager.createHintSession(tids, targetNs)` is API 31, so Android 13 has it.
  Collect the tids through a JNI callback, set the target to the frame period, and report each frame's
  receive-to-decode work. On Snapdragon this tells the governor to keep these threads on the fast cores
  instead of reacting late **[inferred: the benefit depends on AYN's power HAL; measure it]**.

### R2. Uplink QoS marking (S, low risk on LAN)

What is marked today:

- **Client control/input (ENet):** `ENET_SOCKOPT_QOS` is set before connecting (`AC/src/ControlStream.c:1746-1750`).
  On Linux/Android this sets `IP_TOS = 46<<2 | 1` (DSCP EF + ECT(1)) and `SO_PRIORITY 6`
  (`AC/enet/unix.c:457-479`).
- **Client video/audio sockets:** only `SO_PRIORITY` 5/6, no DSCP (`AC/src/PlatformSockets.c:241-289`). Only
  500 ms keepalive pings go up on these sockets (`AC/src/VideoStream.c` ping thread, `PltSleepMsInterruptible(...,500)`),
  so this does not matter.
- **Host video/audio:** DSCP **CS5 (40) for video and CS6 (48) for audio**, plus `SO_PRIORITY` 5/6
  (`VP/src/platform/linux/misc.cpp:1153-1218`). This only happens when the client asks for it:
  `qosTrafficType` 5/4 is sent only when the stream is detected as LAN (`AC/src/SdpGenerator.c:399-406`), and
  the host reads it at `VP/src/rtsp.cpp:2391-2392` and applies it at `VP/src/stream.cpp:3613,3635`.
- **Host control (ENet):** `ENET_SOCKOPT_QOS` (EF) at `VP/src/network.cpp:165`.

Gap **[inferred]:** typical 802.11 drivers map DSCP to User Priority by the top 3 bits (`tos>>5`).

- EF (46) → UP5 → **AC_VI**, the same access category as the downlink video.
- CS6 (48) → UP6 → **AC_VO**.

So client input competes in the same EDCA class as the AP's video bursts.

- **Fix:** on Android, set the ENet socket TOS to CS6 (`0xC0`, optionally `|0x01` to keep the ECT(1) idea) or
  CS7. Do it either in `enet/unix.c` under `__ANDROID__`, or with a new socket option after
  `ENET_SOCKOPT_QOS` in `ControlStream.c`.
- RFC 8325 maps EF to UP6, but many drivers do not follow it. Check what the Qualcomm `qcacld` driver on
  these devices does with a capture (see the Measurement section).
- Keep the LAN-only gating (`StreamConfig.streamingRemotely == STREAM_CFG_LOCAL`).
- The downlink is already AC_VO for audio and AC_VI for video **if the router honours DSCP for WMM**. This
  depends on the router; check with a Wi-Fi capture or the router's WMM counters.

### R3. Measurement (M), see the section below

### R4. Host packet pacing (S, config only)

- **Default:** the host paces a frame at **80 % of 1 Gbps**, a fixed assumption
  (`VP/src/stream.cpp:2664-2665`, `ratecontrol_packets_in_1ms = 1e9*0.8/1000/blocksize/8`).
  `pacing_max_bitrate_kbps=0` means "legacy 1 Gbps" (`VP/src/config.cpp:1012`). Batches are up to 64 KB
  (`video_max_batch_size_kb`, `VP/src/config.cpp:1003`), sent with GSO/`sendmmsg`
  (`VP/src/platform/linux/misc.cpp:773-990`). The send thread runs at "critical" priority (nice -15)
  (`VP/src/stream.cpp:2363-2370`).
- **Host wired at 1 GbE, client on Wi-Fi:** a 60-100 packet frame reaches the AP in about 1 ms. Whether
  the AP's per-station queue absorbs this decides whether it costs latency or loss.
- **New Vibepollo options, all default off** (`VP/src/config.cpp:1004-1013`, docs `VP/docs/configuration.md:~2800-2850`):
  - `host_adaptive_pacing`: loss-responsive spacing driven by the client's `SS_FRAME_FEC_STATUS` (0x5502) reports
    (`VP/src/stream.cpp:1722-1744`, `VP/src/video_fec_status.h:21`). It never changes encoder bitrate or FPS.
  - `pacing_group_demand_limit`
  - `pacing_batch_demand_limit`
  - an explicit `pacing_max_bitrate_kbps`
- **Artemis already sends FEC status:** it advertises `ML_FF_FEC_STATUS` (`AC/src/SdpGenerator.c:271`), builds
  reports in `AC/src/RtpVideoQueue.c:92-107`, and sends them unsequenced (`AC/src/ControlStream.c:1400-1415`).
  So `host_adaptive_pacing` has its feedback with no client change.
- **Plan:** A/B with the same scene and bitrate:
  1. off
  2. `host_adaptive_pacing=true`
  3. `pacing_max_bitrate_kbps` ≈ 2-3× the stream bitrate

  Compare the FEC-recovered/dropped counts and the time from first to last packet per frame. Pacing *adds*
  per-frame transmit time (a 100 KB frame at 300 Mbps is about 2.7 ms against 1 ms at 800 Mbps), so only keep
  it if it cuts loss. A Wi-Fi AP aggregates bursts well **[inferred]**.

### R5. Gamepad reliability (M, medium risk)

- Gamepad state is **ENet reliable**, one channel per controller (`AC/src/InputStream.c:1082-1086`). The code
  has a TODO: *"Send this as unreliable sequenced when we have a delayed reliable retransmission thread"*.
- Other input:
  - Mouse, keyboard and battery messages are reliable.
  - Touch/pen moves are unreliable (`:1327,1376`).
  - Motion is unreliable, except a gyro zeroing packet (`:567-580`).
- **Batching:** gamepad/mouse/pen packets closer than 1 ms are coalesced
  (`CONTROLLER_BATCHING_INTERVAL_MS 1`, `AC/src/InputStream.c:55-60, 348-410`). Reliable sends wait up to
  10 ms for the packet to leave (backpressure, `AC/src/ControlStream.c:770-797`).
- **Retransmit timer:** ENet RTO = RTT + min(RTT, 4·var) (`AC/enet/protocol.c:1383`). On the LAN, a lost
  gamepad packet stalls that controller's channel for about 2×RTT plus the service wake-up. The receive loop
  wakes for the RTO (`AC/src/ControlStream.c:1112-1150`).
- **Idea:** the packet is full state (idempotent). Send it unreliable when only the sticks/triggers changed.
  Send it reliable when the button bits changed, and as a 50-100 ms reliable "heartbeat" of the latest state.
- Host impact: Vibepollo handles each packet the same regardless of flags **[inferred, check
  `VP/src/input.cpp` for any ordering assumption]**. The benefit is only on lossy Wi-Fi; measure loss first (R3).

### R6. Audio output path (M, medium risk)

- **Buffering today** (`AJ/binding/audio/AndroidAudioRenderer.java:104-187`):
  - The AudioTrack buffer is tried at 2 Opus frames first (2×5 ms), then at `getMinBufferSize`.
  - The low-latency flag is skipped if the native output rate is not 48 kHz, or if AudioFx is on.
  - `write()` blocks, and pending decoded audio is capped at **40 ms** (`:189-200`).
- **Opus packet size:** 5 ms Opus packets, because Android advertises `CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION`
  (`artemis/.../moonlight-core/callbacks.c:413`). It falls back to 10 ms only below 5 Mbps stream bitrate
  (`AC/src/SdpGenerator.c:505-522`, `LOW_AUDIO_BITRATE_TRESHOLD 5000` in `Limelight-internal.h:100`).
- **Host side, already minimal:**
  - Opus `RESTRICTED_LOWDELAY` (`VP/src/audio.cpp:297-303`)
  - frame = packetDuration (`:314`)
  - PulseAudio `fragsize` = one frame (`VP/src/platform/linux/audio.cpp:380-385`)
- **Audio FEC:** 4 data + 2 parity shards per block. The client waits for out-of-order data up to
  `AudioPacketDuration*4 + 10 ms` = 30 ms (`AC/src/RtpAudioQueue.h:9-13`, `AC/src/RtpAudioQueue.c:534`).
- **Proposal:** add an AAudio output (NDK, so it can be written directly from the AudioDec thread in C and the
  JNI hop disappears) with:
  - `AAUDIO_PERFORMANCE_MODE_LOW_LATENCY`
  - `AAUDIO_SHARING_MODE_EXCLUSIVE`
  - a buffer of 2 bursts, then tuned with `AAudioStream_setBufferSizeInFrames`

  Keep AudioTrack as the fallback.
- On a device, check whether MMAP is granted: `dumpsys media.aaudio`, `getprop aaudio.mmap_policy` and
  `aaudio.mmap_exclusive_policy`. Snapdragon 8 Gen 2 reference builds normally support it; AYN's build is
  unknown **[inferred]**.
- Lower the 40 ms pending cap to about 20 ms once the output is stable, and log underruns
  (`AudioTrack.getUnderrunCount()` / `AAudioStream_getXRunCount`).
- **A/V sync:** there is none in this client family. Audio and video each play as soon as they arrive, so the
  offset equals the difference in their pipeline latencies. Measure it (Measurement section) rather than add
  sync logic.
- **Haptics:** Vibepollo can send PCM haptics (`ML_FF_HAPTICS_PCM`, `VP/src/stream.cpp:1395-1400`), and NC has the
  callback (`NC/src/Limelight.h`, `ConnListenerControllerHaptics`). The Odin 2/Thor have plain rumble motors, so
  this is low value.

### R7. Gyro delivery (S)

- The host asks for **100 Hz** accel and gyro on Linux/inputtino (`VP/src/platform/linux/input/inputtino_gamepad.cpp:173-174`).
- The client clamps to ≤200 Hz (`AJ/binding/input/ControllerHandler.java:2362`). It registers with
  `registerListener(listener, sensor, periodUs)` without a Handler (`:2404,2417`), so events arrive on the
  **main looper**.
- Common-c only keeps the latest sample per sensor, unreliable (`AC/src/InputStream.c:555-585`).
- **Fix:** use a dedicated `HandlerThread` and `registerListener(l, s, periodUs, 0 /*maxReportLatencyUs*/, handler)`.
  Optionally use 200 Hz when the built-in IMU is the source.

### R8. Port from nonary-common-c (M)

What NC has over c999436 (diff sizes: ControlStream.c ~1000 lines, InputStream.c ~770, RtpVideoQueue.c ~400,
VideoDepacketizer.c ~370, PlatformSockets.c ~165). `git log` in NC:

- **Correctness:**
  - "Keep RFI and IDR waits mutually exclusive" (ae6633e)
  - "Add a lock to fix races in the VideoDepacketizer" (e64327c)
  - "bound frame reassembly and reject missing SOF" (bf71226)
  - LBQ/event multi-waiter fixes (eac4c46, a84a69a)
  - C11 atomics series
  - "Fix potentially missing ENet batching in mouse and UTF-8 cases" (d5b38a3)
  - "End mouse motion batches on mouse button events" (421bd74)
- **Transport:**
  - `recvUdpSocketWithTimeout`: drains a burst without one `poll` per packet (`NC/src/PlatformSockets.c:239-300`).
    Today it is used only for the PyroWave partial-frame deadline (`NC/src/VideoStream.c:98-185`). It is a
    candidate for all video if profiling shows syscall cost **[inferred]**.
  - Jumbo control messages and no ENet backpressure for large payloads (4853e70, 7d61e2d).
- **Measurement:** host capture timing and a clock-offset estimator, for true capture→present latency
  (`NC/src/CaptureClock.h`, `NC/src/ControlStream.c:350-416,1572,1657,1810-1839`, `NC/src/RtspConnection.c:986,1270`).
  `LI_DECODE_UNIT` gains `receiveTimeUs/enqueueTimeUs/presentationTimeUs/captureStartHostUs`. **Vibepollo master
  does not advertise `x-ss-video.captureTiming`**; a grep of `VP/src` finds nothing, so the host needs this
  work too, or the host NC targets ("Amaterasu", `NC/src/RtspConnection.c:1157-1160`).
- **Input extensions:** Steam Controller 2026 (3f9c009), controller touch v2, speaker PCM. These are not needed
  for the built-in controls.
- **Trap:** NC's audio OOS timeout was converted to µs but adds the packet-duration term in ms:
  `PltGetMicroseconds() - queueTimeUs > (AudioPacketDuration * RTPA_DATA_SHARDS) + (RTPQ_OOS_WAIT_TIME_MS * 1000)`
  (`NC/src/RtpAudioQueue.c:547`). The wait becomes ≈10.02 ms instead of 30 ms. If porting, multiply the first
  term by 1000, or keep it on purpose as a lower-latency choice.

### R9. Wi-Fi environment and Android Wi-Fi APIs

- **Already done:** `WIFI_MODE_FULL_HIGH_PERF` plus `WIFI_MODE_FULL_LOW_LATENCY` (`AJ/Game.java:549-560`).
  - The low-latency lock is **only active with the screen on, the app in the foreground and the device
    associated** (AOSP `WifiManager.java` javadoc).
  - In API 34 HIGH_PERF is deprecated and silently replaced by LOW_LATENCY.
  - On Qualcomm the lock disables power save and puts the driver into low-latency mode (fewer roaming scans)
    **[inferred from AOSP WifiLockManager behaviour]**.
- **`WifiManager.addQosPolicies` (SCS/QoS policies) is not usable:**
  - It is absent from the public `WifiManager` reference.
  - Its status constants are `@SystemApi @hide` (AOSP `WifiManager.java`).
  - It needs API 34, and the handhelds are Android 13.
- **Wi-Fi 7 MLO:**
  - Framework MLO APIs arrived in API 34. `isTidToLinkMappingNegotiationSupported()` is public at API 34;
    MLO link info is in `WifiInfo` at 34.
  - On Android 13, any MLO on the Odin 2 Portal is driver-only, and there is no app control **[inferred]**.
- **Practical setup:**
  - A dedicated 5 GHz or 6 GHz SSID, 80/160 MHz, WMM on.
  - Location "Wi-Fi scanning" off, because background scans cause periodic 50-200 ms spikes **[inferred,
    well-known]**.
  - Avoid Bluetooth audio while streaming.
  - Keep the handheld within one hop of the AP, with no mesh backhaul.
- **Other clients:**
  - GeForce NOW's 2025 low-latency mode combines server-side packet pacing (Rivermax) with L4S/ECN
    ([Beebom](https://beebom.com/nvidia-geforce-now-powered-by-rtx-5080-supports-low-latency-streaming/),
    [HotHardware](https://hothardware.com/news/comcast-low-latency-l4s)). Moonlight's ENet already sets ECT(1)
    on control traffic (`AC/enet/unix.c:463-471`), but the video path has no ECN feedback loop.
  - I found no public source showing that Steam Link, Parsec or other Moonlight forks do anything on Android
    beyond Wi-Fi locks and DSCP. Treat that as not established.

### Not worth changing

- **Packet size 1392** (`AJ/Game.java:793`): the UDP payload is 1392+16 = 1408 B, or 1440 B encrypted
  (`VP/src/stream.cpp:387-391,862`). IPv4 total ≤1468, safe under a 1500 MTU. LAN video encryption defaults to
  off (`lan_encryption_mode` NEVER, `VP/src/config.cpp:1009`). Raising it gains under 3 %, and remote streams
  use 1024 anyway (`AJ/nvstream/NvConnection.java:288-290`).
- **FEC:** the host default is 20 % (`VP/src/config.cpp:1002`), and the encoder bitrate is reduced so wire
  bitrate = requested (`VP/src/rtsp.cpp:2660-2662`). The client asks for at least 2 parity shards per block
  (`AC/src/SdpGenerator.c:210`). FEC recovery adds no round trip, while RFI/IDR costs ≥1 RTT plus at least one
  bad frame. Keep 20 %; lower it only if R3 shows zero loss.
- **Loss recovery:** RFI is active on this hardware.
  - The client lists `c2.qti` for AVC/HEVC RFI (`AJ/binding/video/MediaCodecHelper.java:398-407`), and enables
    HEVC/AV1 RFI automatically on decoders with the low-latency feature (`:784-810`).
  - The host NVENC encoders have `REF_FRAMES_INVALIDATION` (`VP/src/video.cpp:1937,2069,2229`, handling at
    `:5529-5533`), and fall back to IDR if invalidation fails.
  - The client requests RFI through `connectionDetectedFrameLoss` and IDR through `LiRequestIdrFrame`
    (`AC/src/VideoDepacketizer.c:110-125,780-790,1040-1085`).
  - Intra-refresh (NC 0d92c94, `CAPABILITY_INTRA_REFRESH 0x80`) avoids IDR spikes.
- **SO_RCVBUF:** 2048 × (packetSize+16) ≈ 2.9 MB is requested, stepping down until accepted
  (`AC/src/VideoStream.c:333-335`, `AC/src/PlatformSockets.c:363-390`). The actual size is logged only in
  `LC_DEBUG`. A bigger buffer only matters if VideoRecv stalls, which is R1's job. Do log the actual size in
  release builds (S).

---

## Measurement (R3): latency without games

**What already exists:**

- **Per-frame values:** `frameHostProcessingLatency` (host capture→send, 0.1 ms units, sent in the video
  header; `VP/src/stream.cpp:341,2498`), `receiveTimeMs` (first packet), `enqueueTimeMs`. They are surfaced in
  `AJ/binding/video/MediaCodecDecoderRenderer.java:1734-1780,2093-2137`.
- **RTT:** `LiGetEstimatedRttInfo` = ENet RTT/variance (`AC/src/ControlStream.c:1694-1705`), shown in the overlay
  (`MediaCodecDecoderRenderer.java:1780`).
- **Loss:** FEC status reports (above). NC adds `LiGetRTPAudioStats` (packet/FEC/OOS counters,
  `NC/src/RtpAudioQueue.c`).
- **Host debug loggers:** frame send burst ms/Mbps, rate-control sleep/late, FEC block latency
  (`VP/src/stream.cpp:2372-2388`). There is also a DRM timing trace at `/run/vibepollo/host/drm-timing.trace`
  (`VP/src/drm_timing_trace.h`).

**Proposed harness, in order:**

1. **Per-hop log (S, client only).** Log µs timestamps per frame:
   - first packet received (VideoRecv)
   - last packet / frame complete
   - `queueInputBuffer`
   - output-buffer available
   - `releaseOutputBuffer(renderTimestamp)`
   - `SurfaceControl`/`FrameMetrics` present (`Choreographer` frame time or `OnFrameRenderedListener` on API 23+)

   Together with `frameHostProcessingLatency` and RTT/2 this gives network transit + reassembly + decode + present.
   NC's `receiveTimeUs/enqueueTimeUs/presentationTimeUs` fields are a ready template.
2. **Clock-synced capture→present (M, host + client).** Port NC's capture-clock probe
   (`NC/src/CaptureClock.h`, offset = NTP-style midpoint, bounded by RTT), and add the matching
   `x-ss-video.captureTiming` SDP plus a probe reply to Vibepollo. Then latency = client present time −
   (host capture time + offset), ± RTT/2 uncertainty. This needs no camera.
3. **Optical ground truth (S, no code).** Run a host window that flashes white with a frame counter or
   timestamp (any full-screen test page), point a 240 fps phone camera or a photodiode at the host monitor
   and the handheld together, and count frames. Use it to validate step 2 once.
4. **Input round trip (M).** The client sends a button press and records T0. The host test page turns white on
   that button (a browser Gamepad API page works). A photodiode or camera on the handheld gives
   input→photon. Without hardware: log the host-side receive time of the input packet (Vibepollo debug) and
   map it with the step 2 clock offset to get the uplink one-way time.
5. **Audio latency (S).** The host plays a click on the same flash frame. Record the handheld speaker and the
   camera together, and the audio-vs-video offset gives A/V skew. On the device, `AudioTrack.getTimestamp()`
   (or `AAudioStream_getTimestamp`) gives the presentation position for the output-buffer part.
6. **Wi-Fi layer.** Run `iperf3 -u -b <stream rate> -l 1408` host→handheld for jitter/loss baselines, and
   `ping -Q 0xc0` vs `-Q 0xb8` from the handheld to check R2's WMM mapping (RTT under a parallel download).
   Use a monitor-mode capture on a third machine to read the UP/TID field in the 802.11 QoS header.

Always A/B one variable at a time, with ≥60 s per run, and report median, p95 and p99, not the average.

## Sources (web)

- AOSP `WifiManager.java` (low-latency lock conditions; QoS constants are `@SystemApi @hide`):
  https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/main/framework/java/android/net/wifi/WifiManager.java
- `WifiManager` public reference (`addQosPolicies` absent; `isTidToLinkMappingNegotiationSupported` API 34; HIGH_PERF deprecated in 34):
  https://developer.android.com/reference/android/net/wifi/WifiManager
- GeForce NOW low-latency mode (pacing + L4S): https://beebom.com/nvidia-geforce-now-powered-by-rtx-5080-supports-low-latency-streaming/ ,
  https://hothardware.com/news/comcast-low-latency-l4s
