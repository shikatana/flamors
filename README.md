# Flamors

Offline Android application for long-distance night-time text messaging using the smartphone rear flashlight (**TX**) and Camera2 API (**RX**).

## Tech Stack
- **Language:** Kotlin (Android SDK, Min API 26, Compile/Target API 35)
- **UI:** Jetpack Compose (OLED pitch-black / red night-vision theme)
- **Hardware APIs:** `CameraManager.setTorchMode` (TX) & `Camera2` manual sensor `YUV_420_888` stream (RX)

## Protocol Summary
- **Line Coding:** Manchester encoding (G.E. Thomas: `1 -> [HIGH, LOW]`, `0 -> [LOW, HIGH]`) for DC balance, ambient light immunity, and edge-based clock recovery.
- **Packet Structure (MSB-first):**
  ```
  [Preamble: 0xAA (10101010)] + [SFD: 0x7E (01111110)] + [Length: 1B (0..255)] + [UTF-8 Payload] + [CRC-8: 1B]
  ```
- **Error Detection:** CRC-8/SMBUS (polynomial `0x07`, init `0x00`) computed over `[Length || UTF-8 Payload]`.
- **Sync & Clock Recovery:** Adaptive min/max luminance envelope with Schmitt hysteresis, sub-frame linear edge interpolation, 24-chip sync lock (trailing preamble + SFD), and a ±30% tracking PLL.

## Usage
1. **TX (Transmitter):**
   - Select **TRANSMIT (TX)**, enter a UTF-8 message (up to 255 bytes) or tap a quick preset.
   - Set **Bit Duration** (`50–250 ms/bit`, default `100 ms` = `10 bps`).
   - Tap **TRANSMIT FLASHLIGHT SIGNAL** and point the rear LED toward the receiver.
2. **RX (Receiver):**
   - Select **RECEIVE (RX)** and grant Camera permission.
   - Match **RX Bit Rate** to the transmitter's bit duration.
   - Camera2 automatically enables **Night-Mode Lock** (AE off, minimum ISO and minimum exposure time, infinity focus, 60 FPS with 30 FPS fallback).
   - Center the distant blinking flashlight inside the red **targeting reticle (ROI)**; monitor the live luma oscilloscope and read CRC-verified messages as they arrive.

## Build & Test
```bash
# Run core protocol and ROI extractor unit tests
./gradlew testDebugUnitTest

# Assemble debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug
```
