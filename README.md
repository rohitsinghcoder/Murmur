# Murmur

Fast, smart voice typing for Android (Wispr Flow style). A small floating bubble sits above your
keyboard in any app: tap it, speak naturally — even fast — tap again, and clean, punctuated text
is typed straight into the active text field.

> **[Download the signed Android Beta 21 APK](https://github.com/rohitsinghcoder/Murmur/releases/tag/v3.0-beta.21)** for arm64 Android 10+. Dictate with the voice keyboard or Quick Settings tile without an Accessibility service. Choose English offline recognition on the CPU or provide your own Gemini or Groq key. The optional QNN runtime and Snap Key helper are separate developer builds.
>
> [Beta setup and source](https://github.com/rohitsinghcoder/Murmur/tree/codex/android-beta) · [Report a problem](https://github.com/rohitsinghcoder/Murmur/issues/new/choose) · [Contribute](CONTRIBUTING.md)
>
> The instructions below cover the original floating bubble on `main` (Murmur 2.1).
>
> **Windows:** See [Murmur Desktop](https://github.com/rohitsinghcoder/murmur-desktop) (x64 & ARM64).

<p align="center">
  <a href="docs/screens/cover.webp">
    <img src="docs/screens/cover.webp" width="720" alt="Murmur for Android beta showing the Gemini Live dictation interface and app icon over a warm waveform backdrop">
  </a>
</p>

These screens show the [Android beta (3.0-beta.28)](https://github.com/rohitsinghcoder/Murmur/releases/tag/v3.0-beta.28), including Gemini Live, offline dictation and the voice keyboard. The original app on `main` uses a floating button.

<table>
  <tr>
    <td align="center" valign="top" width="350">
      <a href="docs/screens/murmur-live.webp"><img src="docs/screens/murmur-live.webp" width="250" alt="Murmur Android beta dark theme home screen ready for Gemini Live English dictation with voice keyboard controls"></a><br>
      <sub><strong>Gemini Live (dark)</strong> — Streaming dictation and voice keyboard controls in the Android beta</sub>
    </td>
    <td align="center" valign="top" width="350">
      <a href="docs/screens/murmur-light.webp"><img src="docs/screens/murmur-light.webp" width="250" alt="Murmur Android beta light theme home screen with Gemini Live and voice keyboard options"></a><br>
      <sub><strong>Light theme</strong> — Light interface with Quick Dictate and keyboard switcher</sub>
    </td>
  </tr>
  <tr>
    <td align="center" valign="top" width="350">
      <a href="docs/screens/murmur-offline.webp"><img src="docs/screens/murmur-offline.webp" width="250" alt="Murmur Android beta dark theme configured for on-device offline English dictation"></a><br>
      <sub><strong>Offline dictation</strong> — On-device English recognition with no network required</sub>
    </td>
    <td align="center" valign="top" width="350">
      <a href="docs/screens/murmur-options.webp"><img src="docs/screens/murmur-options.webp" width="195" alt="Murmur Android beta Settings screen with Gemini, Live, Groq, and Offline engines, writing styles, languages, themes, and Quick Dictate Live Alerts"></a><br>
      <sub><strong>Transcription &amp; appearance</strong> — Engine selector, Smart/Exact styles, languages, themes, and Live Alerts</sub>
    </td>
  </tr>
</table>

[View Murmur for Android in the portfolio ↗](https://rohit-singh-dev.vercel.app/#project/Murmur)

## Highlights

- **Hybrid Cloud + Offline engine:**
  - **Cloud (default):** Uses Groq's `whisper-large-v3` (~0.4 s) with automatic failover to
    `whisper-large-v3-turbo` (~0.25 s) — up to **4,000 free dictations/day** — followed by
    sub-second context-aware AI cleanup (`qwen/qwen3.8-27b` with `openai/gpt-oss-20b` failover).
  - **Smart AI cleanup:** Fixes fast-speech & homophone errors from context, resolves spoken
    self-corrections (*"Tuesday, no Wednesday"* → *"Wednesday"*), handles spoken formatting cues
    (*"new line"*, *"new paragraph"*), strips fillers/stutters, and adapts tone per app (casual
    in chat, crisp in email, verbatim tech terms in Termux). Switch between **Smart**, **Polish**,
    and **Exact** anytime.
  - **Voice-Edit selected text:** Highlight text in any app and tap/hold the bubble (it glows
    violet) to speak an edit instruction (*"make this more polite"*, *"fix grammar"*, *"turn into
    bullet points"*) and replace the selection in-place (~0.3 s).
  - **Fast & resilient audio pipeline:** Instant 0 ms startup in Cloud mode, TLS connection
    pre-warming, per-model 429 cooldown failover + live remaining quota display, silence trimming,
    quiet-speech normalization, hardware AAC `.m4a` compression (~8× smaller) for clips over 8 s,
    progressive chunking for long (>18 s) dictations, and **failed-recording recovery** so you
    never lose a long dictation if both cloud and offline fail.
  - **Automatic offline fallback:** If internet drops or the API errors, Murmur automatically
    transcribes the exact recorded audio on-device via NVIDIA Nemotron (Snapdragon NPU or CPU) so
    no words are lost — or switch to **Offline only** for 100% local privacy.
- **Personal Dictionary & Auto-Learning:**
  - Automatically learns names, jargon, and corrections when you fix a misheard word right after
    dictation in any app or via **Fix & learn** in History (with guardrails against common-word
    false positives).
  - Feeds your vocabulary into Whisper `prompt` biasing, AI cleanup context, and offline
    replacements.
- **Zero-glitch compact floating bubble + Quick Settings tile:**
  - Two fixed-size non-resizing overlay windows (`60 dp` collapsed dot + `168 dp` compact capsule)
    eliminate Android SurfaceFlinger resize glitches on cancel and accept.
  - Compact `152 dp` capsule with a 60 fps 9-bar symmetric voice equalizer, draggable anywhere,
    with Stop always placed under your thumb on both left and right sides.
  - **Tap-to-toggle OR Hold-to-talk:** Quick tap toggles recording; press-and-hold speaks and
    inserts on release (slide sideways to cancel).
  - **Quick Settings tile:** Toggle Murmur on/off from the notification shade in 1 tap via a
    transparent 1-frame trampoline activity (works on Android 14+ without switching apps).
  - Cursor-aware spacing, mid-sentence capitalization, and trailing-period handling (`Insertion.kt`),
    plus clipboard-preserving paste fallback.
- **Searchable History** stored privately on-device with tap-to-copy, undoable delete, and
  one-tap **Fix & learn**.

Offline recognition uses NVIDIA's [Nemotron Speech Streaming](https://huggingface.co/nvidia)
(0.6B, int8) through [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx).

## Requirements

- An Android phone with **Android 10 or newer** (64-bit ARM).
  - **Cloud mode:** A free [Groq API key](https://console.groq.com/keys) (no credit card).
  - **Offline fallback / Offline-only mode:** ~1 GB free storage (8 GB+ RAM recommended).
- A computer (or Termux on-device) with **JDK 17**, the **Android SDK**, and **adb**.
  `curl`, `tar`, and `bash` for the dependency scripts (plus `zip` and `unzip` for `--npu`).
- USB or Wireless debugging enabled on the phone.

## Setup

### 1. Get the code and dependencies

```bash
git clone https://github.com/rohitsinghcoder/Murmur.git
cd Murmur
./scripts/fetch-deps.sh
```

On a recent Snapdragon phone (8 Gen 1 or newer), use `./scripts/fetch-deps.sh --npu` with the
phone connected to also fetch Nemotron 3.5 compiled for the Snapdragon NPU (~420 MB) and
Qualcomm's QNN runtime.

| What | Size | Goes to |
|---|---|---|
| [sherpa-onnx 1.13.8](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8) Android library (`.aar`) | ~50 MB | `app/libs/` |
| [Nemotron Speech Streaming EN 0.6B, 560 ms, int8](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) *(optional for offline)* | ~650 MB | `models/` |

### 2. Build and install the app

Connect your phone via USB or wireless adb, then:

```bash
./gradlew installDebug
```

Optional: to pre-seed your Groq API key in local debug builds (without committing it), add it to
the gitignored `local.properties`:

```properties
sdk.dir=/path/to/Android/sdk
murmur.groqApiKey=gsk_...
```

You can also add, edit, or live-test your Groq key directly inside the app under **Engine & Intelligence → Groq API Key**.

### 3. Copy the offline model onto the phone *(optional)*

```bash
./scripts/install-model.sh
```

Copies the Nemotron model into app-private storage (`files/model/` and `files/model-npu/`) via
`adb shell run-as` (debug builds only).

### 4. Set it up on the phone

Open **Murmur** and follow the checklist:

1. **Microphone:** allow it.
2. **Groq Cloud AI:** add and test your free Groq API key (or skip for Offline-only mode).
3. **Bubble in other apps:** turn on Murmur under Settings → Accessibility so it can show the
   bubble and type into text fields.
4. **Stay ready:** allow unrestricted battery use so Android doesn't kill Murmur in the background.
5. Tap **Start** — instant in Cloud mode, or a few seconds once to load the offline model.

Tap into any text field and the bubble appears above your keyboard. Tap to dictate, tap Stop to
insert, drag to reposition, or drop onto the **X** at the bottom to dismiss until you reopen Murmur.

## Good to know

- **Privacy & Security:** Password fields (including visible-password fields) are never read,
  observed for auto-learning, or dictated into. Your Groq API key is encrypted at rest using
  hardware-backed Android Keystore (AES-256-GCM). In **Offline only** mode nothing leaves your
  phone; in **Cloud + Offline** mode audio clips and brief cursor/dictionary context are sent to
  Groq's API for transcription and cleanup.
- **Why the "Start" button?** Android 14+ only allows an app to access the microphone from the
  background if its foreground mic service was started from a visible activity.
- **"Restricted setting" when enabling Accessibility:** On Android 13+, go to Settings → Apps →
  Murmur → ⋮ → *Allow restricted settings*, then enable Accessibility.
- **Text went to the clipboard instead:** Some custom inputs refuse programmatic insertion; Murmur
  copies the result to your clipboard automatically.
- **Tests:** Run the JVM unit test suite (`Cleanup`, `Numbers`, `Insertion`, `AudioEncoder`,
  `PersonalMemory`, `GroqClient`) with `./gradlew testDebugUnitTest`.

## Building on the phone itself (Termux)

Murmur is developed and built directly on an Android phone (OnePlus 15) in Termux. `./run.sh`
builds, installs over wireless adb (`localhost:5555`), and launches it. Point Gradle at Termux's
ARM64 `aapt2` in `~/.gradle/gradle.properties`:

```properties
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

## Project layout

Everything lives in `app/src/main/java/com/murmur/app/`:

| File | What it does |
|---|---|
| `GroqClient.kt` | Groq Whisper v3/Turbo STT, Smart AI cleanup, Voice-Edit, 429 cooldowns & quota tracking |
| `SecurePrefs.kt` | Android Keystore AES-256-GCM encryption for API keys at rest |
| `AudioEncoder.kt` | Silence trimming, quiet-voice normalization, WAV & hardware AAC M4A upload encoding |
| `PersonalMemory.kt` | Personal vocabulary, `wrong → right` corrections & automatic word-diff learning |
| `Engine.kt` | Loads the offline Nemotron model (NPU or CPU); `Transcriber` streams audio in and text out |
| `DictationService.kt` | Foreground mic service: hybrid cloud, progressive chunking, Voice-Edit, offline fallback & failed-clip retry |
| `BubbleService.kt` | Accessibility service: two-window bubble, hold-to-talk, selection Voice-Edit, insertion & passive auto-learn |
| `Bubble.kt` | Collapsed dot, compact `152 dp` capsule (with violet Voice-Edit accent), 60 fps 9-bar equalizer, close target |
| `MurmurTileService.kt`, `QuickStartActivity.kt` | Quick Settings tile + 1-frame transparent launcher for Android 14+ |
| `Cleanup.kt`, `Numbers.kt` | Deterministic filler/stutter removal and spoken numbers to digits |
| `Insertion.kt` | Fits text to the cursor: spacing, mid-sentence capitalization, trailing period |
| `SpeedTest.kt` | Benchmarks the offline model on a sample recording |
| `MainActivity.kt`, `HomeCards.kt`, `HistoryScreen.kt`, `DictionaryScreen.kt` | Collapsible setup, Engine & AI settings, personal dictionary, searchable history with Fix & learn, try-it box |
| `History.kt` | Dictation history as fsynced JSON lines in app-private storage |
| `State.kt`, `Theme.kt` | Shared state, Material 3 / AMOLED theme, and preferences |

## License

MIT. See [LICENSE](LICENSE). The Nemotron model and sherpa-onnx have their own licenses.
