# Flamors

**Send text messages at night using only your phone's flashlight and camera — no internet, no cell signal, no Wi-Fi, no Bluetooth required.**

Flamors turns two Android phones into a completely offline, line-of-sight optical messenger. One phone blinks your message out as rapid pulses of light using its rear flashlight, and the other phone watches with its camera and automatically turns those flashes back into text.

---

## Why Use Flamors?

- **100% Offline:** Works anywhere you can see the other person's flashlight — hiking, camping, festivals, emergencies, or blackouts.
- **No Aiming Hassle (Auto-Tracking):** Just point the receiver camera in the general direction of the flashlight. Flamors automatically finds the blinking light anywhere on screen and locks a tracking box onto it, even if your hands shake.
- **Automatic Speed Detection:** No need to match settings between phones. The receiver automatically detects how fast the sender is blinking.
- **Night-Vision Friendly:** Designed in pitch-black and red so it won't ruin your night vision in the dark.
- **Error-Checked Messages:** Every message is verified before it appears, so garbled flashes won't turn into random text.

---

## How to Use

You need **two Android phones** (Android 8.0 or newer) with Flamors installed, ideally in a dim or dark environment with a clear line of sight.

### 1. Sending a Message (Transmit / TX)
1. Open Flamors and tap **TRANSMIT (TX)** at the top.
2. Type your message (up to 255 bytes, including emojis and international characters) or tap a quick preset like **SOS**, **OK**, **READY**, or **PING 1**.
3. *(Optional)* Adjust the **Speed (Bit Duration)** slider:
   - **100 ms (default):** Best balance of speed and reliability.
   - **150–250 ms (slower):** Better for very long distances or older phone cameras.
   - **50–80 ms (faster):** Great for short-to-medium distances.
4. *(Optional)* Turn on **REPEAT / LOOP** to keep broadcasting your message over and over (with a brief pause between repeats) until you tap **Stop** — ideal when you're not sure if the other person is already looking.
5. Point your rear flashlight toward the receiver and tap **TRANSMIT FLASHLIGHT SIGNAL** (or **START LOOP TRANSMISSION**).

### 2. Receiving a Message (Receive / RX)
1. Open Flamors on the second phone and tap **RECEIVE (RX)** (allow Camera permission when prompted).
2. Point the rear camera toward the sender's flashlight. The screen will look very dark — **this is intentional!** Flamors dims the camera sensor so only the bright flashlight stands out against the night.
3. As soon as the flashlight starts blinking anywhere in view, Flamors will automatically:
   - Lock a red/amber tracking box onto the light (`TRACK LOCK`)
   - Detect the sender's blink speed (`AUTO-BAUD`)
   - Show live progress (`SYNCING` → `RECEIVING` → `DECODED`)
4. Read the decoded message directly below the camera preview (tap the copy icon to copy it).

---

## Tips for Best Results

- **Darkness helps:** Works best at night or in a dark room. Avoid pointing the camera directly at bright streetlights or lamps.
- **Can't see a very distant flashlight?** Tap **4x** or **16x** under **EXP** on the Receive screen to brighten the camera slightly.
- **Light is tiny at long range?** Tap **TIGHT 6%** under **ROI** to tighten the tracking box around the pinpoint light.
- **Use Repeat / Loop mode** on the sender so the receiver has plenty of time to point and lock on.

---

## Download & Install

1. Download the latest `flamors-vX.Y.Z-debug.apk` from the [GitHub Releases](https://github.com/shikatana/flamors/releases) page.
2. Open the downloaded `.apk` file on your Android phone and allow installation from unknown sources if prompted.

---

<details>
<summary><strong>Technical Details & Building from Source (For Developers)</strong></summary>

### Stack & Architecture
- **Language / UI:** Kotlin, Jetpack Compose (Min API 26, Target/Compile API 35)
- **TX:** `CameraManager.setTorchMode` driven by `TxLoopEngine` with drift-free `System.nanoTime()` deadlines and a 500 ms inter-frame dark pause in loop mode.
- **RX:** `Camera2` `YUV_420_888` stream (60 FPS preferred / 30 FPS fallback) with Night-Mode Lock (`CONTROL_AE_MODE_OFF`, minimum ISO & exposure, infinity focus) and full-frame `BrightSpotTracker` (stride-sampled acquisition, centroid re-centering, 1.5 s dark-hold persistence).
- **Protocol:** G.E. Thomas Manchester encoding (`1 -> [HIGH, LOW]`, `0 -> [LOW, HIGH]`), frame format `[Preamble 0xAA] + [SFD 0x7E] + [Length 1B] + [UTF-8 Payload 0..255B] + [CRC-8/SMBUS 1B]`, scale-invariant 18-pulse auto-baud lock (`50–250 ms/bit`), and ±30% edge-based PLL tracking.

### Build & Test
```bash
# Run all unit tests
./gradlew test

# Build debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug
```

</details>
