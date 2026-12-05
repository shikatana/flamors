# Flamors — Engineering Handoff

## Current Working State
- **Build:** Clean Gradle project (`Gradle 8.11.1`, `AGP 8.7.3`, `Kotlin 2.0.21`) compiling with zero Kotlin warnings via `./gradlew assembleDebug` (Min API 26, Compile/Target API 35).
- **Unit Tests:** 38 / 38 passing (`./gradlew test`):
  - `Crc8Test` (4): SMBUS `0x07` check vector (`"123456789" -> 0xF4`), empty input, exhaustive single-bit flip detection, slice computation.
  - `ManchesterCodecTest` (3): G.E. Thomas bit mapping, 256-byte round-trip + DC balance check, violation/odd-length rejection.
  - `PacketFramerTest` (4): Exact wire layout, empty/Unicode/emoji/255-byte max round-trips, >255-byte rejection, corrupted header/payload/CRC rejection.
  - `OpticalSignalDecoderTest` (13): End-to-end simulated optical channel at 60 FPS and 30 FPS fallback, 50–250 ms bit durations, ambient light drift + sensor noise, ±10% clock drift PLL tracking, CRC error emission, back-to-back multi-packet reception, auto-baud multi-speed lock (50–250 ms without manual RX config), mixed-speed back-to-back switching, 140-byte payload (`LENGTH` MSB=1), asymmetric torch turn-off lag, and live status transitions (`Idle -> Syncing -> Receiving -> Decoded`).
  - `RoiLumaExtractorTest` (2): Padded `rowStride` center-ROI isolation against bright outer borders, plus dynamic off-center `measureWindow` boundary clamping.
  - `BrightSpotTrackerTest` (7): Full-frame off-center bright-spot detection with padded stride, frame-by-frame centroid re-centering under hand-shake drift, dark-hold lock persistence across blink-OFF/500 ms pauses without jumping to static distractions, lock timeout & re-acquisition, noise/uniform-frame rejection, end-to-end off-center blinking decode through `OpticalSignalDecoder`, and sensor-to-preview coordinate mapping.
  - `TxLoopEngineTest` (5): Single-shot transmission & redundant-IPC suppression, continuous repeat loop with 500 ms inter-frame dark pause & cycle counter, mid-frame cancel/abort safety (torch guaranteed OFF), pause-phase cancellation, and end-to-end 3-cycle loop reception in `OpticalSignalDecoder`.
- **Hardware Modules:**
  - `FlashlightTransmitter` + `TxLoopEngine`: Pure-Kotlin timing/loop engine driven by a high-priority thread using `System.nanoTime()` absolute deadlines (coarse sleep capped at 25 ms for responsive Stop + final sub-ms spin), skipping redundant `setTorchMode` IPC calls on `11`/`00` runs, and supporting continuous repeat-loop mode with a 500 ms inter-frame dark pause (`PAUSE` phase) and live cycle tracking (`currentCycle`, `completedCycles`).
  - `NightVisionCameraController` + `BrightSpotTracker`: Camera2 `YUV_420_888` (`~640x480`), 60 FPS preferred / 30 FPS fallback, `CONTROL_AE_MODE_OFF`, minimum `SENSOR_SENSITIVITY` and `SENSOR_EXPOSURE_TIME`, `LENS_FOCUS_DISTANCE = 0.0f`, graceful fallback on devices lacking `MANUAL_SENSOR`, and full-frame bright-spot auto-tracking (stride-sampled acquisition, brightness-weighted centroid re-centering, 1.5 s dark-hold persistence).
- **RX Auto-Tracking, Auto-Baud & Live Status (`BrightSpotTracker`, `OpticalSignalDecoder`, `MainViewModel`, `RxScreen`):**
  - Full-frame bright-spot tracker removes the strict center-reticle alignment requirement: detects any active light source above the noise floor anywhere in the viewfinder, dynamically re-centers the sampling window each frame to track hand tremor, and renders a live mapped tracking box (`AutoTrackOverlay`) + `TRACK LOCK / SCAN FRAME` HUD indicator.
  - Scale-invariant 18-pulse Preamble (`0xAA`) + SFD (`0x7E`) auto-baud detector locks onto any TX `bitDurationMs` across `50–250 ms` (`4–20 bps`) automatically, including payloads `>= 128 B` (`LENGTH` MSB=1) and asymmetric torch turn-off lag, with ±30% PLL tracking around the locked rate.
  - Manual RX bit-rate slider removed; RX UI displays the detected BPS (`AUTO-BAUD RX` readout + top-bar badge) and per-message detected BPS.
  - Compact live RX status badge (`IDLE / SYNCING / RECEIVING / DECODED / CRC ERROR`) with 2.5 s sticky hold on `DECODED` and `CRC ERROR`, plus thread-safe `DateTimeFormatter` / `AtomicLong` message IDs and Decoded Messages moved directly below the viewfinder so decoded text is immediately visible without scrolling.
- **UI:** Night-vision red/black Compose screens (`TxScreen`, `RxScreen`, `FlamorsApp`) with TX Repeat/Loop toggle & live cycle counter, full-frame RX auto-tracking overlay, and live luma/threshold oscilloscope.

## Hardware Calibration Notes (Field Testing)
Real-device optical performance varies by camera sensor, LED driver latency, and distance:
1. **Exposure & ISO (`NightVisionCameraController.kt`):**
   - Defaults strictly to `1x MIN` (`SENSOR_INFO_SENSITIVITY_RANGE.lower` and `SENSOR_INFO_EXPOSURE_TIME_RANGE.lower`).
   - On some flagship sensors, minimum exposure can be as low as `10–25 µs`, which makes an indoor or ultra-distant (>500 m) phone LED very faint. Use the RX UI **EXP** pills (`MIN 1x`, `4x`, `16x`) to raise exposure while staying well under the 60 FPS frame budget (`< 13.3 ms`).
   - If a device drops below 60 FPS under manual mode, verify `SENSOR_FRAME_DURATION` vs `CONTROL_AE_TARGET_FPS_RANGE` in `applyRepeatingNightLockRequest()`.
2. **Adaptive Threshold (`AdaptiveThreshold.kt`):**
   - `minContrast = 8.0f` (0–255 Y-scale): prevents pitch-black sensor noise from triggering edges. For extreme distance with a tiny pinpoint LED, try tightening ROI to **TIGHT 6%** first (increases mean luma delta); if contrast is still `< 8`, lower `minContrast` to `4.0f–5.0f` or switch ROI extraction to top-k brightest pixels / peak-weighted luma.
   - `decayTauMs = 1800f`: slow enough to hold across `250 ms` bit durations without sagging, fast enough to track ambient drift.
   - `hysteresisRatio = 0.15f`: suppresses chatter on rolling-shutter transition frames.
3. **Torch IPC Latency (`FlashlightTransmitter.kt`):**
   - Some Android OEM HALs exhibit asymmetric `torch ON` vs `torch OFF` turn-on delay (e.g., 5–15 ms). At `100 ms/bit` (50 ms half-bit) this is well within the `1.45x` short/long pulse boundary; at `50 ms/bit` (25 ms half-bit), verify duty-cycle symmetry on the RX oscilloscope and use `75–100 ms/bit` if the TX LED has slow turn-off decay.

## Suggested Next Steps
1. **SOS / Morse Beacon Mode:** Add a dedicated continuous SOS (`... --- ...`) or custom Morse transmitter mode with adjustable WPM and optional repeat interval for emergency signaling without requiring a smartphone receiver.
2. **Forward Error Correction (FEC):** Add Hamming(7,4) or Reed-Solomon parity bytes (optional toggle in `PacketFramer`) to recover single/burst bit errors caused by hand shake or atmospheric scintillation at extreme range.
3. **Multi-Packet Chunking & RX Deduplication:** Split messages longer than 255 UTF-8 bytes into sequenced frames and optionally deduplicate repeated loop frames on the RX feed.
