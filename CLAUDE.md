# Murmur

Fast AI voice typing for Android with a floating bubble (Wispr Flow style): Hybrid Groq Cloud
(`whisper-large-v3` + `qwen/qwen3.8-27b` Smart AI cleanup) with automatic offline fallback on the
Snapdragon NPU or CPU. Built and run on the phone (OnePlus 15, Termux).

## Build & run
- `./run.sh` — builds, installs over adb (`localhost:5555`) and launches. After a reboot adb TCP
  mode must be re-enabled (connect via the Wireless debugging port, then `adb tcpip 5555`).
- `app/libs/sherpa-onnx-1.13.8.aar` and the model are not in git: `scripts/fetch-deps.sh`
  downloads both, `scripts/install-model.sh` copies the model onto the phone. README.md has the
  full setup for other machines (`./gradlew installDebug`).
- The Termux-only `aapt2` override lives in `~/.gradle/gradle.properties`, not the project,
  so the project builds on a normal computer too.
- After installing, open the app and tap **Start** (Android only allows the mic service to be
  started from a visible activity).

## Speech model
- NVIDIA Nemotron Speech Streaming EN 0.6B, 560 ms chunks, int8
  (`sherpa-onnx-nemotron-speech-streaming-en-0.6b-560ms-int8-2026-04-25`, sherpa-onnx `asr-models`
  release). feat_dim 128.
- Must live in the app's private `files/model/` (encoder/decoder/joiner `.onnx`, `tokens.txt`,
  optional `sample.wav` for the speed test). Files pushed to `Android/data/...` are unreadable to
  the app. `scripts/install-model.sh` pushes to /data/local/tmp and copies in with `run-as`.

## NPU (Snapdragon)
- Optional second model: Nemotron 3.5 (multilingual) compiled for one Snapdragon chip as QNN
  context binaries, in `files/model-npu/` (`encoder/decoder/joiner.bin`, `tokens.txt`, `soc.txt`
  naming the chip). Used when `soc.txt` matches `Build.SOC_MODEL` and the user picks NPU.
- `scripts/fetch-deps.sh --npu` builds `app/libs/sherpa-onnx-1.13.8-qnn.aar`: the plain AAR with
  arm64 native code taken from sherpa-onnx's prebuilt QNN demo APK (no QNN AAR is published).
  Gradle uses it when present. `jniLibs.useLegacyPackaging` is required (the DSP loads
  `libQnnHtpV*Skel.so` from the native lib dir) and `modelType = "nemo_transducer"` is required.
- Native QNN failures abort the process, so `Engine` writes an `npu_loading` flag before
  loading; a load that never finished marks the NPU failed and the CPU model is used.
- Measured on SM8850 (6.6 s clip): NPU ~2.0 s wall / ~0.3 s CPU time; CPU ~1.2 s wall /
  ~5 s CPU time. NPU output had slightly less punctuation on that clip.
- `scripts/benchmark.sh [runs] [wav]` (debug builds) compares both backends via logcat.

## Layout (`app/src/main/java/com/murmur/app/`)
- `GroqClient.kt` — Groq Cloud STT (`whisper-large-v3` ↔ `whisper-large-v3-turbo`), Smart AI cleanup (`qwen/qwen3.8-27b` `reasoning_effort=none` ↔ `openai/gpt-oss-20b`), in-place Voice-Edit, per-model 429 cooldown caching, live quota `StateFlow`, TLS warm-up, hallucination & assistant-reply guards.
- `SecurePrefs.kt` — Android Keystore AES-256-GCM encryption for `groq_api_key` at rest (auto-migrates legacy plaintext).
- `AudioEncoder.kt` — RMS silence trimming, quiet-speech normalization, WAV (<=8 s) & hardware AAC M4A (>8 s) upload packing.
- `PersonalMemory.kt` — personal vocabulary & `wrong → right` correction rules (`files/memory.json`), Whisper prompt biasing, LLM memory context, deterministic replacement, and word-diff edit learning.
- `Engine.kt` — loads the offline Nemotron model once; `Transcriber` streams audio and returns running text.
- `DictationService.kt` — foreground mic service: instant Ready in Hybrid Cloud mode, progressive chunking, Voice-Edit mode, per-app tone adaptation, automatic offline fallback, failed-recording WAV retry cache (`cacheDir/last_failed.wav`).
- `BubbleService.kt` — accessibility service: two fixed-size non-resizing overlay windows (`dotRoot` 60dp + `pillRoot` 168dp), tap-to-toggle + hold-to-talk (slide to cancel), highlighted-selection Voice-Edit, universal text insertion, cursor context extraction, passive post-dictation edit auto-learning.
- `Bubble.kt` — `BubbleDot` (unified tap/hold/drag gesture handler), compact `152dp` `BubblePill` (violet Voice-Edit accent), 60 fps 9-bar `VoiceEqualizer`, `Waveform`, `CloseTarget`.
- `MurmurTileService.kt`, `QuickStartActivity.kt` — Quick Settings tile + transparent 1-frame activity to start `DictationService` on Android 14+.
- `MainActivity.kt`, `HomeCards.kt`, `HistoryScreen.kt`, `DictionaryScreen.kt` — collapsible setup, Engine & AI settings, retry banner, personal dictionary, fix-and-learn history, try-it box, speed test.
- `Cleanup.kt`, `Numbers.kt` — deterministic filler/stutter removal and spoken numbers to digits.
- `Insertion.kt` — fits the transcript to the text around the cursor (spacing, capitals, period).
- Unit tests (`Cleanup`, `Numbers`, `Insertion`, `AudioEncoder`, `PersonalMemory`, `GroqClient`) are plain JVM; `./gradlew testDebugUnitTest`.
- `History.kt` — dictation history as JSON lines in app-private storage (fsynced atomic rewrites).
- `State.kt`, `Theme.kt` — shared dictation state, theme and preferences (`EngineMode`, `CleanupStyle`, `CloudModel`, `autoAdaptTone`, encrypted Groq API key via Settings or gitignored `local.properties` `murmur.groqApiKey`).

## Device quirks (OnePlus)
- adb `pm grant` and `screenrecord` are blocked unless Developer options → **Disable permission monitoring** (or **Disable system optimization**) is temporarily toggled ON for the one-time `pm grant`, then turned back OFF.
- Android 14+: accessibility services and overlays are NOT exempt from the background mic
  restriction — hence the "Start" step.
- **ColorOS 17 / Android 17 (OnePlus 15 CPH2745) background launch requirement:** When **Disable permission monitoring** is OFF (normal daily use), ColorOS's `BackgroundActivityStartControllerExtImpl` blocks `com.murmur.snap` from launching `com.murmur.app.beta`'s `QuickDictateActivity` (`checkBackgroundActivityPermission deny!` / `BAL_BLOCK`) even if `SYSTEM_ALERT_WINDOW` is granted and `KeyService` counts presses. Users MUST enable **Settings → Apps → Special app access → Display pop-ups while running in the background** for **Murmur Key** (and **Murmur Beta**). Both this toggle and `READ_LOGS` persist across reboots and same-cert in-place updates; after a reboot, just reopen **Murmur Key → Start listening**.
