# VisionAssist with AI — Technical Specification & Architectural Decisions (TECH_SPEC)

- **Project:** VisionAssist with AI (Android Assistive Application)
- **Baseline Documents:**
  - `Semi Final Project Report - System Analysis and Design - VisionAssist AI.docx`
  - `VisionAssist AI - As-Is System Architecture.pdf`
- **Scope:** Resolves all 17 unspecified technical and implementation decisions listed in Section 9 of the As-Is System Architecture while strictly preserving every functional requirement (`FR-01`–`FR-15`), non-functional constraint (`NFR-01`–`NFR-06`), stateless privacy boundary (no backend, no persistent DB/ER schema), and module boundary.

---

## 1. Core Platform, Language & UI (Items 1 & 2)

1. **Programming Languages (Item 1):**
   - **Kotlin** (Coroutines-first) for all Android application layers (`voice`, `navigation`, `vision`, `audio`, `fault`).
   - **C++17 (Android NDK + CMake)** exclusively for the lightweight JNI wrapper around **Tencent NCNN**.
2. **UI Toolkit & Accessibility (Item 2):**
   - **Jetpack Compose** with a single, minimal, high-contrast status screen reflecting current session state (Idle / Listening / Confirming / Navigating / Fault) purely for visual monitoring during demonstration and TalkBack compatibility (`Modifier.semantics`).
   - All user workflows remain **100% hands-free voice-operable** with zero required touch input (`NFR-02`).

---

## 2. Voice Pipeline: Wake-Word, STT, TTS & Language Extensibility (Items 3 & 4)

3. **Wake-Word Engine & Android Lifecycle (Item 3):**
   - **Engine:** **Vosk Android (`com.alphacephei:vosk-android`)** — 100% free, open-source, fully offline, zero API keys, zero custom training.
   - **Model:** Bundled `vosk-model-small-en-us-0.15` (~40 MB) loaded into transient runtime memory.
   - **Grammar-Constrained Detection:** Initialize Vosk `Recognizer` with strict grammar `["hey vision", "[unk]"]` for passive wake-word listening (`FR-01`), ignoring `[unk]` / false triggers (`UC-01 Alt 2a`).
   - **Optional Offline Command Grammar:** During active navigation, use grammar `["stop navigation", "cancel", "retry", "repeat", "[unk]"]` for reliable continuous interruption without system beep loops (`FR-14`, `UC-09`).
   - **Android Foreground Service:** Run active audio/camera/GPS pipelines inside a dedicated Android **Foreground Service** declaring `foregroundServiceType="microphone|camera|location"` (mandatory for Android API 29+ background sensor access).
   - **Microphone Arbitration:** Strictly pause Vosk `AudioRecord` capture before invoking Android `SpeechRecognizer` for free-form destination dictation (`UC-02`), and resume Vosk immediately after STT completion or timeout to prevent audio focus/microphone lock conflicts.

4. **STT, TTS & Low-Complexity Language Extensibility (Item 4):**
   - **STT:** Android native `SpeechRecognizer` for open-ended destination names (`FR-04`, `UC-02`) and confirmation intents (`Yes`/`No`/`Cancel`, `UC-03`).
   - **TTS:** Android native `TextToSpeech` using offline voice pack when installed on device for minimal latency (`FR-03`, `FR-13`).
   - **Language Scope & Future Extensibility:** Defense release targets **English (`Locale.US` / `en-US`)** only. To allow adding other languages (e.g., Arabic) later with minimal complexity:
     - Centralize all spoken prompts, obstacle phrase templates, and intent keyword lists inside a single `VoiceLocaleConfig` + Android `strings.xml` resource abstraction (zero hardcoded spoken strings inside controllers or modules).
     - Pass `activeLocale: Locale` into `SttEngine`, `TtsEngine`, and `IntentClassifier`.

---

## 3. Vision Pipeline: CameraX, Pretrained YOLO/NCNN & Spatial Proximity (Items 5, 9 & 10)

5. **Camera SDK, Resolution & Frame Throttling (Item 5):**
   - **SDK:** Android **CameraX** using `ImageAnalysis` use case only (no `VideoCapture`, no file output).
   - **Backpressure Strategy:** `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST` to prevent frame queuing lag.
   - **Input Resolution:** `640×480` (RGBA/YUV converted transiently in memory).
   - **Frame Throttling:** Software timestamp gate capping inference dispatch at **<= 5 FPS** (minimum 200 ms between dispatched frames, `NFR-01`).
   - **Memory Discipline:** Close every `ImageProxy` immediately in a `finally` block; zero frames written to disk or transmitted externally (`NFR-05`, `UC-07`).

9. **Pretrained YOLO Model, Classes, Quantization & NCNN Binding (Item 9):**
   - **Policy:** Strictly **off-the-shelf pretrained model** (zero training, zero fine-tuning).
   - **Primary Model:** Official Ultralytics **YOLO11s (`yolo11s.pt`)** exported once offline via:
     `yolo export model=yolo11s.pt format=ncnn imgsz=416 half=True`
   - **Quantization & Runtime:** **FP16** NCNN `.param` + `.bin` assets bundled in APK, executed via **JNI + CMake (`arm64-v8a`)**.
   - **CPU Threading Policy:** Bind NCNN to **4 threads on big cores** (`opt.num_threads = 4`, `ncnn::set_cpu_powersave(2)`) tuned for Snapdragon 778G's 4× Cortex-A78 cores to keep inference well below `250 ms` (`NFR-01`) and end-to-end latency `<= 350 ms`.
   - **Confidence Gate:** Strict acceptance `confidence >= 0.60`; suppress all detections `< 0.60` (`NFR-04`, `UC-07 Alt 4a`).
   - **Walking-Path Obstacle Whitelist (COCO Classes):** Filter detections strictly to mobility-relevant hazards to avoid audio noise:
     `person`, `bicycle`, `car`, `motorcycle`, `bus`, `truck`, `traffic light`, `fire hydrant`, `stop sign`, `bench`, `dog`, `chair`, `potted plant`.
   - **Drop-In Alternative (No Code Rewrite):** If on-device spike testing requires `Stairs` or `Street light` detection without training, the NCNN wrapper supports swapping in Ultralytics' pretrained **`yolov8s-oiv7`** (Open Images V7, 600 classes) with an equivalent walking-hazard whitelist, subject to passing the `>= 0.60` confidence and `<= 250 ms` latency checks on Galaxy M52.

10. **Spatial Zones & Bounding-Box Proximity Formula (Item 10):**
    - **Horizontal Spatial Partitioning (`FR-12`):** Using normalized horizontal box center `xCenter = ((xMin + xMax) / 2.0f) / frameWidth`:
      - **Left:** `xCenter < 0.33f`
      - **Center:** `0.33f <= xCenter <= 0.67f`
      - **Right:** `xCenter > 0.67f`
    - **Proximity / Urgency Heuristic:** Using normalized box height `hRatio = (yMax - yMin) / frameHeight` and normalized bottom edge `yBottom = yMax / frameHeight`:
      - **Immediate Hazard (Urgent):** `hRatio >= 0.40f || yBottom >= 0.85f`
      - **Near Hazard (Alert):** `0.25f <= hRatio < 0.40f`
      - **Far / Ignore:** `hRatio < 0.25f && yBottom < 0.85f` (suppressed to prevent premature clutter).
    - **Simultaneous Obstacle Prioritization (`UC-08 Alt 2a`):** Rank candidate hazards by:
      1. `Center` zone strictly before `Left`/`Right` zones.
      2. Higher proximity score (`max(hRatio, yBottom)`).
      3. Higher confidence score as tie-breaker.

---

## 4. Navigation, Location, Networking & Edge Cases (Items 6, 7, 8 & 11)

6. **Android Location (GPS) SDK & Accuracy Floor (Item 6):**
   - **SDK:** Google Play Services `FusedLocationProviderClient`.
   - **Parameters:** `Priority.PRIORITY_HIGH_ACCURACY`, update interval `2000 ms`, min update interval `1000 ms`, min distance `2.0f m`.
   - **Accuracy Filter:** Reject GPS fixes where `location.accuracy > 20.0f` meters to prevent noisy step counts or false maneuver triggers.

7. **HTTP Client, Network Monitor & JSON Parser (Item 7):**
   - **HTTP & Parsing:** **Retrofit 2 + OkHttp** (`connectTimeout = 6s`, `readTimeout = 6s`) with **`kotlinx.serialization`** (`ignoreUnknownKeys = true`) for Google Geocoding API and Directions API JSON responses.
   - **Connectivity Monitoring:** `ConnectivityManager.registerDefaultNetworkCallback(...)` feeding real-time health state into `Permission & Fault Handler` (`FR-15`, `NFR-03`).

8. **Google Maps API Key Security & Quota Handling (Item 8):**
   - Store API key in git-ignored `local.properties` and inject at build time via **Secrets Gradle Plugin** into `BuildConfig.MAPS_API_KEY`.
   - Restrict key in Google Cloud Console strictly to the app's **Android Package Name + SHA-1 fingerprint** and enable **only** Geocoding API and Directions API.
   - Keep active route response in transient session memory (`UC-05`) and rate-limit any re-routing calls (minimum 15 s cooldown) to avoid quota spikes.

11. **Arrival Threshold, Step Advancement & Off-Route Policy (Item 11):**
    - **Step Conversion Formula (`FR-08`):** `steps = round(meters / 0.75)` using `0.75 m` stride.
    - **Next Maneuver Trigger:** Advance to next route step when distance to current step end-point `<= 8.0 m`.
    - **Arrival Threshold (`UC-06 Step 6`):** Trigger arrival (`"You have arrived to your destination"`) when distance to destination `<= 10.0 m` across **2 consecutive valid GPS fixes** (prevents single-fix GPS jitter).
    - **Off-Route Re-Routing:** If user deviates `> 20.0 m` from the active polyline continuously for `10 seconds`, re-query Directions API (subject to the 3-retry fault policy in `Figure 4`).

---

## 5. Concurrency, Audio Priority Queue & Haptic Fallback (Items 12 & 13)

12. **Concurrency & Audio Priority Queue Mechanics (Item 12):**
    - **Concurrency Model:** **Kotlin Coroutines + `SupervisorJob` + `SharedFlow`** implementing the UML Fork/Join concurrency block (`Figure 3`):
      - Navigation Loop runs on `Dispatchers.IO` / main-safe coroutine scope.
      - Vision Inference Loop runs on a single-threaded/limited-parallelism `Dispatchers.Default.limitedParallelism(1)` dispatcher to guarantee sequential frame processing without thread contention.
      - `SupervisorJob` ensures a Vision crash/fault never cancels Navigation (and vice versa), achieving strict fault isolation (`NFR-03`, `Figure 4`).
      - On Stop/Arrival signal (`FR-14`), cancel both child jobs and `join()` synchronously before releasing CameraX and GPS.
    - **Audio Priority Arbitration (`FR-13`, `UC-06`, `UC-08`):**
      - Maintain two channels: **High Priority (Obstacle Warnings)** and **Normal Priority (Navigation & System Cues)**.
      - When a High-Priority alert arrives, immediately call `tts.speak(text, TextToSpeech.QUEUE_FLUSH, ...)` to preempt/interrupt any routine navigation utterance (`UC-06 Alt 5a`, `UC-08 Step 4`).
      - Dispatch Normal-Priority cues via `QUEUE_ADD` **only** when `isHighPriorityActive == false`.
      - **Deduplication & Cessation (`UC-08 Alt 1a`):** Suppress repeating the identical `(obstacleClass, spatialZone)` alert for a **3.0-second cooldown** while continuously visible; reset cooldown immediately once the obstacle disappears from 2 consecutive frames.
      - **Conciseness Gate (`NFR-02`):** Programmatically assert/truncate all spoken navigation and obstacle strings to `<= 12 words` (e.g., `"Car ahead center"`, `"Turn left in 12 steps"`).

13. **Haptic Vibration Fallback (Item 13):**
    - Triggered strictly on TTS initialization or speech utterance failure during obstacle alerting (`UC-08 Exc 5a`).
    - **API:** `VibratorManager` (API 31+) with backward-compatible `Vibrator` fallback (API 29–30).
    - **Pattern:** Distinct triple urgent pulse via `VibrationEffect.createWaveform(longArrayOf(0, 200, 100, 200, 100, 300), intArrayOf(0, 255, 0, 255, 0, 255), -1)`.

---

## 6. Privacy-Safe Logging & Safety Disclaimer (Items 14 & 15)

14. **Internal Fault Logging (`UC-07 Exc 3a` vs `NFR-05`) (Item 14):**
    - Record internal YOLO/camera/service faults strictly in a **volatile in-memory circular buffer** (capacity: 50 `FaultEvent` records, purged automatically on process termination) plus debug-only Android `Logcat` (disabled in release builds).
    - **Zero disk writes**, zero SQLite/Room files, zero crash telemetry uploads (`NFR-05`, `Section 6.b`).

15. **Safety Disclaimer Wording & Timing (`NFR-04`) (Item 15):**
    - **Timing:** Spoken automatically via TTS once per activation immediately following `"VisionAssist is ready"` (`UC-01 Step 4`) before prompting `"Where would you like to go?"`.
    - **Exact Wording (9 words — compliant with `<= 12 words` in `NFR-02`):**
      `"Alerts assist your awareness only; stay cautious while walking."`

---

## 7. Reference Device, Thermal Limits & Build/Test Pipeline (Items 16 & 17)

16. **Reference Hardware Benchmark & Thermal Throttling (Item 16):**
    - **Target Validation Device:** **Samsung Galaxy M52 5G** — Qualcomm Snapdragon 778G (6 nm, 4× Kryo 670 Gold / Cortex-A78 @ 2.4 GHz + 4× Silver @ 1.8 GHz, Adreno 642L GPU), 6/8 GB RAM, `arm64-v8a`, Android API 30–33 (supports minimum `minSdk = 29`).
    - **Thermal Protection:** Observe `PowerManager.addThermalStatusListener` (available API 29+):
      - `THERMAL_STATUS_NONE` / `LIGHT`: target **5 FPS** (200 ms interval).
      - `THERMAL_STATUS_MODERATE`: step down to **3 FPS** (333 ms interval).
      - `THERMAL_STATUS_SEVERE`+: step down to **2 FPS** (500 ms interval) while maintaining obstacle alerts without app crash.

17. **Build System & Verification Strategy (Item 17):**
    - **Build System:** Gradle (Kotlin DSL, `minSdk = 29`, `targetSdk = 34`, ABI filter `arm64-v8a` for release/defense builds) + Android NDK + CMake for NCNN JNI.
    - **Automated Unit Testing:** **JUnit 5 + MockK + `kotlinx-coroutines-test`** covering:
      - Step conversion (`round(meters / 0.75)`), arrival 2-fix hysteresis, and off-route detection.
      - Spatial zone partitioning (`Left`/`Center`/`Right`), proximity ranking, and `>= 0.60` confidence filtering.
      - Audio Priority preemption, 3-second cooldown deduplication, `<= 12 words` enforcement, and haptic fallback trigger.
      - Bounded retry state machines (3 destination retries, 2 confirmation/cancel retries, 3 GPS/Network/API reconnection retries).
    - **On-Device Benchmark Harness:** Debug-only timing overlay/Logcat profiler measuring `(a) NCNN inference ms (<= 250 ms)` and `(b) Frame-capture-to-TTS-dispatch ms (<= 350 ms)` directly on the Samsung Galaxy M52 5G.