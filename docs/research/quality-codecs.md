# Artemis Handheld: picture quality per bit, codecs, client enhancement, ABR

Research only, 2026-12-03. Nothing was built, installed or run on a device or the host.
Paths are relative to `the research workspace (checkouts of Vibepollo, this fork, nonary-common-c and nonary-moonlight-qt)/`.
Tags: **[code]** = read in source, **[web]** = external source (URL given), **[inferred]** = my reasoning, not verified. Everything inferred needs a check on the device.

Effort: S = under a day, M = a few days, L = weeks. Risk = the chance of a regression or a dead end.

---

## Ranked recommendations

| # | Recommendation | Effort | Risk | Expected gain |
|---|---|---|---|---|
| 1 | **Client-driven ABR** on Vibepollo's `/bitrate` (design in section 4). Lower the bitrate quickly and raise it slowly, because **every raise forces an IDR**. | M | Low-Med | Largest Wi-Fi win: fewer loss/IDR storms, which matter more than codec choice at 50-150 Mbit/s |
| 2 | **10-bit SDR (Main10, SDR matrix)**: add a client toggle that advertises HEVC/AV1 Main10 without the display-HDR check, and turn on `prefer_10bit_sdr` for these clients on the host | S-M | Low | Removes 8-bit banding in skies and dark gradients at about the same bitrate |
| 3 | **Per-client NVENC tuning on the host** (Client Management overrides): `nvenc_spatial_aq=enabled`, try `nvenc_preset` 3-4, keep `nvenc_twopass=quarter_res`, keep `nvenc_split_encode=auto`, set `fec_percentage` for Wi-Fi | S (config only) | Low | Small but free quality gain. Check encode time stays under about 2 ms at 120 fps |
| 4 | **Codec choice: HEVC by default, AV1 as an A/B option.** AV1 is slightly better per bit, but HEVC has intra refresh and a longer-proven recovery path on c2.qti. | S (A/B test) | Low | Around 0.2 dB / about 1 VMAF in AV1's favour at equal bitrate (lab data); needs measuring here |
| 5 | **Optional GLES post-pass**: RCAS/CAS sharpen plus a cheap deband, or SGSR1 when streaming below native. Build it as a new `StreamContainer` mode that reuses the Stereo3D SurfaceTexture path. | M | Med (latency, power, losing the HWC overlay path) | Small at native 1080p, useful at 720p or on bad links |
| 6 | **PyroWave on Android: NO-GO for Wi-Fi play.** At most a later "wired/lab" experiment. | L | High | Needs about 440 Mbit/s at 1080p120 for its quality target, and has no Wi-Fi loss/jitter headroom |
| 7 | 4:4:4 (HEVC RExt / AV1 High) over MediaCodec: **no-go.** No sign of hardware support on c2.qti, and Ada NVENC has no AV1 4:4:4. | - | - | - |
| 8 | ML upscaler: none exists. The LiteRT/OpenCV dependencies serve the "AI 3D" depth (MiDaS) feature only. Not worth building for streaming. | - | - | - |

---

## 1. Codec and settings on these devices over Wi-Fi (50-150 Mbit/s)

### What the host actually does (native Linux NVENC through CUDA)

- Linux uses the **native NVENC** path (`nvenc::nvenc_cuda`), not FFmpeg, unless `encoder=nvenc_legacy` is set: `vibepollo-master/src/platform/linux/cuda.cpp:732`, `src/nvenc/nvenc_config.h` (`encoder_selection_policy`). **[code]**
- Fixed settings: `tuningInfo = NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY` (`src/nvenc/nvenc_base.cpp:385`), P-frames only with no B-frames or look-ahead (`frameIntervalP = 1`, `:484`), CBR (`:485`), and a single-frame VBV of `bitrate/framerate` (`:498`). Look-ahead is never enabled, so nothing needs turning off. **[code]**
- Host-tunable settings (`src/nvenc/nvenc_config.h`, parsed in `src/config.cpp:1803-1810`, documented in `docs/configuration.md:3860-4030`):
  - `nvenc_preset` 1-7, default **1** (fastest)
  - `nvenc_twopass` default **quarter_res** (`:489`)
  - `nvenc_spatial_aq` default off, `nvenc_temporal_aq` default off (`:493-494`)
  - `nvenc_vbv_increase` 0-400 %, default 0
  - `nvenc_split_encode` auto/enabled/disabled, default auto (`:713-737`, needs NVENC API 12.1+, and is turned off when weighted prediction is on)
  - `nvenc_intra_refresh`
- **The client cannot request any of these over RTSP.** It can set them through **per-client overrides**: the whitelist in `src/config.cpp:2743-2835` includes `nvenc_preset`, `nvenc_twopass`, `nvenc_spatial_aq`, `nvenc_temporal_aq`, `nvenc_split_encode`, `nvenc_vbv_increase`, `fec_percentage`, `max_bitrate`, `hevc_mode`, `av1_mode`, `qp`. You set these in the Vibepollo web UI under Client Management, which gives you an "Odin" profile and a "Thor" profile. **[code]**
- What the client *can* request in the SDP (full list grepped from `src`):
  - `x-nv-vqos[0].bitStreamFormat` (0 = H.264, 1 = HEVC, 2 = AV1, 3 = PyroWave)
  - `x-nv-video[0].dynamicRangeMode`
  - `x-ss-video[0].chromaSamplingType`
  - `x-ss-video[0].intraRefresh`
  - `x-nv-video[0].encoderCscMode` (range/matrix)
  - `x-ml-video.configuredBitrateKbps`
  - `x-nv-vqos[0].fec.minRequiredFecPackets`
  - `x-nv-video[0].maxNumReferenceFrames`
  - `x-nv-video[0].refPicInvalidation`
  - `x-nv-video[0].videoEncoderSlicesPerFrame`
  - the PyroWave attributes

  Parsing is in `src/rtsp.cpp:2343-2420`. **[code]**
- Initial bitrate: the host divides the client's configured bitrate by `100/(100-fec_percentage)` (`src/rtsp.cpp:2660`, default `fec_percentage=20` at `docs/configuration.md:3084-3109`). It then subtracts audio (`:2664-2680`). So the encoder gets about 0.8 × the slider minus audio. **[code]**

### Recommendations and evidence

**AV1 vs HEVC.**
- The only rigorous ultra-low-latency data I found is arXiv 2511.18688 (RTX 5070 Ti, 4K, 10-50 Mbps, ULL tuning). Averaged results:

  | Codec | P1 | P7 |
  |---|---|---|
  | AV1 | 36.05 dB / VMAF 87.12 | 36.33 / 87.46 |
  | HEVC | 35.96 / 85.99 | 36.12 / 86.47 |
  | H.264 | 35.58 / 84.55 | |

  Latency was about 7 frames end-to-end for every preset in their pipeline. P1 to P7 gains only about 0.3 dB. Split-frame "fixed overload at P7 at a minor RD cost". https://arxiv.org/html/2511.18688v2 **[web]**
- NVIDIA's own blog shows AV1's advantage is largest at low bitrates and shrinks as bitrate rises: https://developer.nvidia.com/blog/improving-video-quality-and-performance-with-av1-and-nvidia-ada-lovelace-architecture **[web]**
- At 1080p120 the bits per pixel are 50 Mbit/s ≈ 0.20, 100 ≈ 0.40, 150 ≈ 0.60. That is a high-bitrate regime where the AV1-HEVC gap is small. **[inferred]**
- Recovery behaviour matters more on Wi-Fi:
  - Vibepollo implements intra refresh only for H.264 and HEVC (`nvenc_base.cpp:609`, `:651`), not AV1. **[code]**
  - Artemis enables RFI for c2.qti AVC/HEVC (`artemis/.../MediaCodecHelper.java:399-403`). It enables AV1 RFI only when the decoder advertises low-latency (`:801-809`), which the `.low_latency` c2.qti decoders do (inferred: confirm "Enabling AV1 RFI" in logcat).
- **Recommendation: default to HEVC and offer AV1.** A/B them with the perf overlay at equal bitrate on the same scene (a static screenshot comparison plus a "loss events/min" count). Switch the default to AV1 if RFI recovery looks the same.

**Preset and tuning.**
- Raise `nvenc_preset` from 1 to 3-4 per client. The cost is encode time. The RTX 4080 has two NVENC engines, and at 1080p120 there is headroom. **[inferred]**
- Keep the host's encode-latency stat under about 2 ms at 120 fps. The lab data says the gain is small (about 0.1-0.3 dB), so this is a cheap tweak, not a fix.

**Spatial AQ.**
- The docs recommend it "when streaming at lower bitrates" (`docs/configuration.md:3956-3977`). Enable it for Wi-Fi clients. Temporal AQ is optional, and you should measure its CUDA cost.

**Split-frame.**
- Leave it on `auto`. The driver will not split at 1080p, and splitting costs RD. Force it on only if the encode time is the bottleneck. **[web, inferred]**

**VBV.**
- Single-frame VBV is the safe choice on Wi-Fi. `nvenc_vbv_increase` 25-50 % helps complex frames but makes bursts larger, and Wi-Fi drops bursts. Treat it as an ABR-era experiment only.

**10-bit SDR.**
- Host: per-client `prefer_10bit_sdr` turns an HDR request into a Main10 encode with the SDR matrix (`src/rtsp.cpp:2597-2612`). It only triggers when the client asked for HDR (`src/rtsp.h:269-275`, `effective_10bit_sdr_requested = prefer && client_hdr && !force_sdr`). The per-client flag lives in `src/nvhttp.cpp:2451-2600`. **[code]**
- Client blocker: Artemis only adds `VIDEO_FORMAT_H265_MAIN10` / `AV1_MAIN10` when `willStreamHdr` is true. That requires `prefConfig.enableHdr` **and** HDR10 in `Display.getHdrCapabilities()` (`artemis/app/src/main/java/com/limelight/Game.java:600-625`, `:722-735`). The only exception is external displays.
- Whether the Odin 2 Portal / Thor panels report HDR10 is unknown (no source found). Check with `dumpsys display | grep -i hdr` on the device.
- Fix (S-M): add a "10-bit SDR" preference that advertises Main10 and requests HDR on launch without the display check. Keep the decoder's colour metadata as BT.709 SDR so SurfaceFlinger does not tone-map. Then turn on `prefer_10bit_sdr` for these clients on the host.
- Risk: the P010 output to the Surface on the c2.qti low-latency decoders. These are 10-bit capable for HDR10 (inferred). Verify that no extra latency appears in the Plus/Thor perf overlay.

**4:4:4.**
- I found no evidence that the c2.qti HEVC/AV1 decoders support HEVC RExt or AV1 High. An Snapdragon 8 Gen 1 user report says HEVC 4:4:4 10-bit is not hardware-decoded: https://forums.plex.tv/t/plex-on-android-cant-play-enable-software-decoding-for-any-yuv444p10-format-video/807944 **[web, inferred for 8 Gen 2]**
- Verify by listing `MediaCodecInfo.CodecCapabilities.profileLevels` for `c2.qti.hevc.decoder.low_latency` and `c2.qti.av1.decoder.low_latency`.
- Vibepollo sets AV1 to `NV_ENC_AV1_PROFILE_MAIN_GUID` (`nvenc_base.cpp:672`) and rejects 4:4:4 unless the NVENC caps report it (`:339-348`). Ada does not do AV1 4:4:4 (inferred).
- Artemis never advertises `VIDEO_FORMAT_*_444` (only `SdpGenerator.c:305-311` forwards it).
- **No-go.** At 1080p on a 6-7" panel, chroma subsampling is the least visible artifact. Text-heavy desktop use is the only case where it matters.

**FEC.**
- The default is 20 %. Over Wi-Fi, 20-30 % is reasonable. A per-client `fec_percentage` override is allowed (`config.cpp:2799`).
- The client still sends the full slider value as `configuredBitrateKbps` (`artemis/.../SdpGenerator.c:367-371`), and the host carves FEC and audio out of it.

**Intra refresh (`x-ss-video[0].intraRefresh`).**
- Artemis's common-c does not send it. Nonary's does (`nonary-common-c/src/SdpGenerator.c:322-327`).
- Vibepollo uses period 300 and count 299 (`nvenc_base.cpp:609-620`). This spreads the IDR cost across frames, so there are no large bursts that Wi-Fi drops. In exchange, quality drops slightly and recovery is slow (about 2.5 s per wave at 120 fps). **[inferred]**
- Use it only if IDR bursts are shown to cause loss. RFI already covers most loss.

---

## 2. PyroWave on Android: **NO-GO** for this project's Wi-Fi use (revisit only for a wired/USB-Ethernet "lab" mode)

**Feasibility on Adreno 740: technically plausible.**
- PyroWave documents an Android NDK arm64 build (`nonary-moonlight-qt/pyrowave/pyrowave/README.md`, "Android standalone build"). **[code]**
- It has a deliberate Qualcomm path: `Decoder::device_prefers_fragment_path()` returns true for `VK_DRIVER_ID_QUALCOMM_PROPRIETARY` ("QCOM hardware struggles with compute", `pyrowave_decoder.cpp:955-966`). It also uses texel buffers instead of 8-bit SSBOs on non-AMD/Intel/NVIDIA GPUs (`pyrowave_common.cpp:270-274`). **[code]**
- Dequant needs subgroup size control with a size range of 16-128 or 4-128 (`pyrowave_decoder.cpp:303-316`). Vulkan 1.3 makes `subgroupSizeControl` and `computeFullSubgroups` required features. Adreno 7xx runs wave64/wave128, so the range check should pass. **[inferred from the spec]**
- WebGPU survey data shows subgroup-size-control on 86 % of Adreno 7xx browsers: https://web3dsurvey.com/webgpu/features/subgroup-size-control/platform/Android **[web]**
- Confirm with `vulkaninfo` on the Odin (`requiredSubgroupSizeStages` must include COMPUTE).
- **4:4:4 PyroWave runs on the compute path only.** The fragment path that suits Qualcomm handles 4:2:0 (the empty-plane fast path at `pyrowave_decoder.cpp:346` is compute + 4:4:4). So only 8/10-bit 4:2:0 is realistic.

**Decode cost at 1080p120: unknown.**
- The author claims under 0.1 ms at 1080p on desktop GPUs: https://raw.githubusercontent.com/Themaister/pyrowave/master/README.md **[web]**
- I found no Adreno numbers. My guess is a few hundred µs to about 1-2 ms on the fragment path (**[inferred]**, needs a benchmark). Decode cost is *not* the blocker.

**Bitrate and Wi-Fi: the blocker.**
- Vibepollo's guidance for PyroWave's 35 dB target is **about 220 Mbit/s for 1080p60**, scaling linearly with fps. That gives **about 440 Mbit/s for 1080p120** (`vibepollo-master/docs/pyrowave-protocol.md:385-392`). **[code]**
- At 150 Mbit/s and 120 fps a frame gets about 150 KB: roughly one third of the target, which shows as visibly low quality. H.264/HEVC/AV1 look far better at that bitrate.
- Vibepollo caps PyroWave to the routed *wired* link and ignores wireless interfaces for `PyroWaveHostLinkMbps` (`docs/pyrowave-protocol.md:44-52`).
- The calibration pass criteria are ≤0.1 % loss, ≤1 % loss per 100 ms window, p99 jitter ≤4 ms, and delay growth ≤2 ms (`:440-452`). Wi-Fi under load routinely breaks the jitter and burst-loss limits. **[inferred]**
- The protocol doc itself says "PyroWave is never chosen automatically, since it needs a wired link with hundreds of Mbps to spare" (`:102-103`).
- Wi-Fi 7 (the Odin 2 Portal's FastConnect 7800, 320 MHz) can reach the raw rate in ideal conditions. Sustained low-jitter UDP at about 450 Mbit/s on a handheld is not realistic in a home. **[inferred]**
- Loss tolerance is good: partial frames decode when the critical level survives, and critical FEC is on (`docs/pyrowave-protocol.md`, "Partial frames"). Wi-Fi loss shows up as blur flicker rather than freezes.

**Porting plan (if ever revisited), effort L.**
1. **common-c:** port Nonary's PyroWave changes into Artemis's moonlight-common-c. Touched files: `Limelight.h`, `RtspConnection.c`, `SdpGenerator.c`, `RtpVideoQueue.c/.h`, `VideoDepacketizer.c`, `VideoStream.c`, `Video.h` (`grep -c pyrowave` shows 2-39 hits per file in `nonary-common-c/src`). This covers `BUFFER_TYPE_LOST`/`RECORD_START`, the critical packet count and the reassembly deadline.
2. **Reusable from `nonary-moonlight-qt/app/streaming/video/pyrowave/`:**
   - `pyrowaveframing.cpp/.h` (record parser, platform-neutral)
   - `pyrowavebandwidth.h`, `pyrowavebitrate.h`, `pyrowavecalibrationpolicy.h`, `pyrowavelinkpolicy.h` (pure policy)
   - most of `pyrowavedecoder.cpp`, which is tied to SDL/FFmpeg `AVFrame` and Windows headers and needs cleaning up
   - the vendored lib plus patches under `nonary-moonlight-qt/pyrowave/`

   Not reusable: `pyrowaveplacebo.cpp` (libplacebo presenter) and the Metal files.
3. **Android presenter:**
   - Create a VkInstance/VkDevice in the NDK, wrapped through PyroWave's Granite device.
   - Create a VkSwapchain on the `ANativeWindow` from the stream `SurfaceView` (`ANativeWindow_fromSurface`). Use FIFO or MAILBOX present mode plus `VK_GOOGLE_display_timing` for pacing.
   - Decode into Y/Cb/Cr R8 images, then render one YCbCr-to-RGB pass into the swapchain image. This bypasses MediaCodec and HWC overlays.
   - Hook it in as a `VideoDecoderRenderer` replacement that receives decode units over JNI.
4. **Calibration:** reuse the UDP probe protocol (`/pyrowave-udp-probe`) to gate the mode, and refuse to start when not on a passing link.

---

## 3. Client-side enhancement

**What is already in Artemis.**
- `app/build.gradle:182-184` pulls in `com.google.ai.edge.litert:litert`, `litert-gpu` and `org.opencv:opencv`. **[code]**
- They are used only by `app/src/main/java/com/limelight/utils/Stereo3DRenderer.java`, the "AI SBS 3D" render modes (`res/values/strings.xml:576-577`):
  - MiDaS depth estimation (`assets/midas-midas-v2-w8a8.tflite`, 256×256 input, GPU delegate at `:690-701`)
  - OpenCV scene-change detection (Sobel and histograms, `:880-919`)
  - plus `ReflectivePaddingInt8Minimal.java`
- **There is no ML upscaler.**
- The useful finding is that this feature already has the plumbing for a **GPU pass between MediaCodec and the display**:
  - `StreamContainer` (`ui/StreamContainer.java:84-93`) swaps the plain `SurfaceView` for a `GLSurfaceView` (GLES 3, `RENDERMODE_WHEN_DIRTY`).
  - `Stereo3DRenderer` creates an OES `SurfaceTexture` and hands its `Surface` to MediaCodec (`:236-240`).
  - It runs `updateTexImage()` in `onDrawFrame` (`:414-431`).
- An enhancement mode can be a new `StreamMode` (for example `MODE_ENHANCE`) with a slim renderer: no LiteRT and no PBO readback.

**Candidate passes (all single-pass fragment shaders on the OES texture).**
- **SGSR 1**: a 12-tap Lanczos-like upscale plus adaptive sharpening in **one pass, one input texture**, BSD-3, with a GLES version for Android. Use it when the stream is below the panel resolution (for example 720p to 1080p on a bad link). https://github.com/SnapdragonStudios/snapdragon-gsr **[web]**
- **SGSR 2** is temporal. It needs game motion vectors and depth, which a video stream does not have, so it is **not applicable** (inferred from "temporal, samples previous frames").
- **FSR 1 EASU + RCAS**: two passes, MIT, well known. SGSR1 is cheaper on Adreno by design.
- **CAS/RCAS only**: for native 1080p, to counter the encoder's softening. This is the cheapest option and the most likely to be worth it.
- **Deband**: a libplacebo-style randomized gradient deband on luma. It only matters for 8-bit streams, and recommendation #2 (10-bit SDR) removes the need at the source. Prefer 10-bit.

**Cost and latency [mostly inferred; no published numbers found].**
- The direct path decodes into the `SurfaceView`'s buffer queue, and SurfaceFlinger can scan the YUV buffer out as an **HWC overlay** with no GPU work. A GL pass adds the following:
  1. **GPU time:** at 1080p, a single-pass filter on Adreno 740 is about 0.2-0.6 ms (inferred).
  2. **One more buffer queue hop:** frame available, then GL thread draw, then `eglSwapBuffers`. That is at least one more latch. Worst case it adds a vsync (8.3 ms at 120 Hz) unless the GL thread is woken directly from `onFrameAvailable` and presents with `eglPresentationTimeANDROID`.
  3. **Lost pacing control:** the decoder's `releaseOutputBuffer(index, timestampNs)` pacing (`MediaCodecDecoderRenderer.java:74`, `:1099`) no longer decides display time.
  4. **Power:** the GPU wakes every frame, an estimated tens to low hundreds of mW at 120 fps. The decode-to-overlay path is the most power-efficient path there is. https://source.android.com/docs/core/graphics/arch-tv and https://source.android.com/docs/core/graphics/arch-st **[web]**
- A better, lower-latency variant (M-L):
  - Use `ImageReader` with `HardwareBuffer` usage `GPU_SAMPLED_IMAGE` as the decoder output.
  - Import the buffer into Vulkan (`VK_ANDROID_external_memory_android_hardware_buffer` with an external-format `VkSamplerYcbcrConversion`).
  - Run one compute/fragment pass and present to the `SurfaceView` swapchain with explicit timing.
  - The same Vulkan presenter is what PyroWave would need, so build it once if either is pursued.

**When it is worth it.**
- The host has an RTX 4080. Rendering at native 1080p (or DLSS on the host) and streaming 1080p is better than streaming 720p and upscaling on the client.
- At 50 Mbit/s, 1080p120 is still about 0.2 bpp, which is fine for HEVC/AV1.
- So client upscaling is a niche feature. RCAS-only sharpening is the one pass likely to be noticed.
- Ship it off by default, with the GPU time shown in the perf overlay (the overlay already shows Stereo3D draw delay at `MediaCodecDecoderRenderer.java:1807-1832`).

---

## 4. Adaptive bitrate

### What Vibepollo exposes [code]

- **`GET /bitrate?bitrate=<kbps>`** on the paired HTTPS (nvhttp) server: `src/nvhttp.cpp:7566` (route) and `:6961-7020` (`setBitrate`).
  - Needs the client cert's "View stream" permission (`src/nvhttp_bitrate_policy.h`).
  - Clamped to `max_bitrate` and 500 Mbit/s (`:6987-7000`).
  - Applied to every session of that client UUID (`src/stream_broadcast_runtime.cpp:53-79`).
  - XML reply: `root.bitrate` holds the applied kbps; `status_code` is 200, 400 (invalid, or does not fit the pacing ceiling), 403 or 404 (no session).
- **`GET /api/abr/capabilities`** (`src/nvhttp.cpp:7022-7040`, route `:7580`) always returns `{"supported":false,"version":1,"features":["runtime_bitrate"]}`. The in-code comment says server-side ABR is not implemented, so clients should run their own controller and apply its decisions through `/bitrate`.
- How it is applied: a `mail::dynamic_bitrate` event, coalesced to the latest value per frame (`src/video.cpp:5505-5525`). NVENC calls `nvEncReconfigureEncoder` live (`src/nvenc/nvenc_base.cpp:1128-1182`) and scales the VBV with the bitrate.
  - **When the bitrate rises, it sets `resetEncoder=1` and `forceIDR=1` (`:1166-1170`), so every increase costs a full IDR burst.**
  - Decreases are seamless.
  - Encoders that cannot reconfigure rebuild the session (`video.cpp:5521-5523`).
- **Pitfall:** `/bitrate` sets the *encoder* bitrate directly (`session.bitrate = bitrate_kbps`, `stream_broadcast_runtime.cpp:72-75`). It does **not** apply the FEC/audio carve-out that the launch path applies (`rtsp.cpp:2660-2680`). If the client sends its "wire budget", the actual wire rate is about 1.25× that value with the default 20 % FEC. **[code + inferred consequence]**
- Statistics the host already receives: `SS_FRAME_FEC_STATUS` per FEC block that needed recovery, sent from client to host (`artemis/.../moonlight-common-c/src/RtpVideoQueue.c:93-103`; host side `src/stream.cpp:1722-1730`). The host uses it for logging/pacing only and makes no bitrate decisions from it.
- Artemis has no ABR today. Its common-c comment explains why bitrate is latched ("tends to bounce between min and max", `SdpGenerator.c:356-358`), and nothing calls `/bitrate`.

### Client-driven ABR design (effort M)

**Inputs, sampled every 250-500 ms.**
- Frame loss: `framesLost` and `frameLossEvents` from `VideoStats` (`binding/video/VideoStats.java`, filled at `MediaCodecDecoderRenderer.java:1746-1748`).
- FEC pressure: add a JNI getter in common-c for "parity packets used / blocks recovered" per window from `RtpVideoQueue`. This is the early-warning signal, because loss that FEC repaired is invisible in frame loss.
- RTT and variance: `LiGetEstimatedRttInfo` (`Limelight.h:566`).
- Network jitter: the spread of first-packet-to-last-packet arrival per frame, plus the decoder queue depth.
- Wi-Fi state: `WifiManager` RSSI, `getTxLinkSpeedMbps()`/`getRxLinkSpeedMbps()`, and a change of AP/band. A drop in link speed is a pre-emptive "decrease".

**Controller: AIMD with asymmetric hysteresis, shaped by the IDR-on-raise cost.**
- **Decrease immediately** (within one window) when any of these hold:
  - frame loss over 0.5 %, or 2 or more loss events in 1 s
  - FEC recovery rate over about 50 % of parity capacity
  - RTT variance over 2× its baseline
  - PHY rate below 2× the current bitrate

  Multiply by 0.7-0.8, with a floor of about 20 Mbit/s at 1080p120. Decreases have no IDR cost, so they can be fast.
- **Increase slowly:** only after 10-15 s clean, by +10 % (or +5 Mbit/s), with **at least 20-30 s between increases**, because each increase forces an IDR (an about 5-10× frame burst that can itself cause Wi-Fi loss).
  - Back off the increase interval exponentially if a decrease follows within 5 s of an increase. This stops the oscillation that moonlight-common-c warns about.
  - Never exceed the user's slider value.
- **Send encoder kbps, not wire kbps:** `encoder = wire × (1 − fec%/100) − audio`, mirroring `rtsp.cpp:2660-2680`. Read `fec_percentage` from a setting, because the host does not expose it to the client.
- **Transport:**
  - Call `/bitrate` from a background thread over the existing pinned NvHTTP HTTPS client.
  - Debounce to at most one call per 500 ms. The host coalesces too.
  - Treat 404 as "session gone"; treat 403 as "disable ABR and show a toast: grant View stream".
  - Probe `/api/abr/capabilities` once at stream start. Enable ABR when `features` contains `runtime_bitrate`, and run the client controller because `supported:false`.
- **UI:** show "ABR: current / ceiling" in the perf overlay. Add a toggle and a "min bitrate" setting.
- **Testing:** use a reproducible Wi-Fi impairment, such as microwave/2.4 GHz contention or walking to another room, with `tc netem` on the host for loss/jitter shaping. Log every decision with its trigger.

**Host-side improvements worth proposing upstream (optional).**
1. Make `/bitrate` apply the same FEC/audio carve-out, or accept `?wire=1`.
2. Allow raises without `forceIDR`. NVENC can reconfigure without resetting; the reset exists only to drain the VBV faster.
3. Report the encoder's actual bitrate in the reply.

---

## Sources

- Vibepollo: `src/nvenc/nvenc_base.cpp`, `src/nvenc/nvenc_config.h`, `src/config.cpp`, `src/rtsp.cpp`, `src/rtsp.h`, `src/nvhttp.cpp`, `src/nvhttp_bitrate_policy.h`, `src/stream_broadcast_runtime.cpp`, `src/video.cpp`, `docs/configuration.md`, `docs/pyrowave-protocol.md`, `docs/linux/pyrowave.md`
- Artemis (`handheld` branch): `app/build.gradle`, `Game.java`, `ui/StreamContainer.java`, `utils/Stereo3DRenderer.java`, `binding/video/MediaCodecHelper.java`, `MediaCodecDecoderRenderer.java`, `VideoStats.java`, `jni/moonlight-core/moonlight-common-c/src/{SdpGenerator.c,RtpVideoQueue.c,Limelight.h}`
- Nonary: `nonary-common-c/src/SdpGenerator.c`, `nonary-moonlight-qt/app/streaming/video/pyrowave/*`, `nonary-moonlight-qt/pyrowave/pyrowave/{README.md,pyrowave_decoder.cpp,pyrowave_common.cpp}`, `VENDOR.txt`
- [arXiv 2511.18688: GPU encoders at low latency](https://arxiv.org/html/2511.18688v2)
- [NVIDIA: AV1 on Ada](https://developer.nvidia.com/blog/improving-video-quality-and-performance-with-av1-and-nvidia-ada-lovelace-architecture)
- [Snapdragon GSR repository](https://github.com/SnapdragonStudios/snapdragon-gsr)
- [Qualcomm SGSR 2 blog](https://www.qualcomm.com/developer/blog/2024/10/introducing-snapdragon-game-super-resolution-2)
- [PyroWave README](https://raw.githubusercontent.com/Themaister/pyrowave/master/README.md)
- [web3dsurvey: subgroup-size-control on Android](https://web3dsurvey.com/webgpu/features/subgroup-size-control/platform/Android)
- [Android graphics: TextureView](https://source.android.com/docs/core/graphics/arch-tv) and [SurfaceTexture](https://source.android.com/docs/core/graphics/arch-st)
- [Plex forum: 4:4:4 on Snapdragon](https://forums.plex.tv/t/plex-on-android-cant-play-enable-software-decoding-for-any-yuv444p10-format-video/807944)

## Open checks (need a device; not done here)

1. Run `vulkaninfo` on the Odin: subgroup size control, `requiredSubgroupSizeStages`, driver version.
2. List `profileLevels` for the c2.qti `.low_latency` decoders to confirm no 4:4:4 support and Main10 support.
3. Run `dumpsys display` for HDR10 capabilities on the Odin 2 Portal and on both Thor panels.
4. Check logcat for "Enabling AV1 RFI".
5. Do an HEVC vs AV1 A/B at 80 Mbit/s, 1080p120, with `nvenc_preset` 1 vs 4 and spatial AQ on/off.
