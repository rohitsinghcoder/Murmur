<div align="center">

<h1>Murmur</h1>

<p><strong>Fast, private AI &amp; offline voice typing for Android — speak naturally, get clean punctuated text in any app.</strong></p>

<p>
  <a href="https://github.com/rohitsinghcoder/Murmur/releases">
    <img src="https://img.shields.io/github/v/release/rohitsinghcoder/Murmur?include_prereleases&style=flat-square&label=latest%20beta&color=f47b4e" alt="Latest Beta Release">
  </a>
  <img src="https://img.shields.io/badge/Android-10%2B%20(arm64)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10+ arm64">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin and Jetpack Compose">
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-2563EB?style=flat-square" alt="MIT License">
  </a>
</p>

<p>
  <a href="#screenshots">Screenshots</a> ·
  <a href="#key-features">Features</a> ·
  <a href="#branches--dictation-modes">Modes</a> ·
  <a href="#how-it-works">How It Works</a> ·
  <a href="#getting-started">Getting Started</a> ·
  <a href="#privacy--security">Privacy</a> ·
  <a href="#project-structure--testing">Development</a>
</p>

<p>
  <a href="docs/screens/cover.webp">
    <img src="docs/screens/cover.webp" width="780" alt="Murmur for Android beta showing the Gemini Live dictation interface and coral five-bar app icon over a warm waveform backdrop">
  </a>
</p>

<p>
  <a href="https://github.com/rohitsinghcoder/Murmur/releases">Download Signed Beta APK</a> ·
  <a href="https://github.com/rohitsinghcoder/Murmur/tree/codex/android-beta">Beta Source (<code>codex/android-beta</code>)</a> ·
  <a href="https://github.com/rohitsinghcoder/murmur-desktop">Murmur Desktop (Windows)</a> ·
  <a href="https://rohit-singh-dev.vercel.app/#project/Murmur">Portfolio ↗</a>
</p>

</div>

---

Murmur brings Wispr Flow–style voice typing to Android without locking you into a single cloud provider. Speak at full speed—including fillers, pauses, and mid-sentence self-corrections—and Murmur delivers clean, properly capitalized, cursor-aware text into whatever app you are using, with automatic on-device **NVIDIA Nemotron** fallback when you go offline.

> [!TIP]
> **Two active Android tracks — pick what fits your workflow:**
> - **Android 3.0 Beta (`codex/android-beta`) — Signed APKs ready to install:** Dictate via the **Murmur Voice** keyboard (IME), **Quick Dictate** Quick Settings tile, **Live Alerts**, or optional **OnePlus Snap Key**—**no Accessibility service required**. Supports **Gemini**, **Gemini Live** streaming, **Groq**, and in-app **Offline** English CPU model downloads. Installs side-by-side (`com.murmur.app.beta`). Grab the latest preview on [Releases](https://github.com/rohitsinghcoder/Murmur/releases) (`v3.0-beta.28` and the `android-beta-28-perf` performance build).
> - **Murmur 2.1 (`main`) — Floating Accessibility Bubble:** Build from source on this branch (`com.murmur.app`) for the classic floating bubble above any keyboard, **Hold-to-Talk**, in-place **Voice-Edit**, **Groq Whisper v3 + Smart AI cleanup**, and **Snapdragon NPU / CPU** offline fallback.

---

## Screenshots

These captures showcase the [Android 3.0 Beta (`v3.0-beta.28`)](https://github.com/rohitsinghcoder/Murmur/releases/tag/v3.0-beta.28) interface on [`codex/android-beta`](https://github.com/rohitsinghcoder/Murmur/tree/codex/android-beta) (click any image to view full resolution).

<table>
  <tr>
    <td width="33%" align="center" valign="top">
      <a href="docs/screens/murmur-live.webp">
        <img src="docs/screens/murmur-live.webp" width="240" alt="Murmur Android beta dark theme home screen ready for Gemini Live English dictation with live waveform and voice keyboard switcher">
      </a>
      <br>
      <sub><b>Gemini Live (Dark)</b> — Streaming dictation with live waveform and Murmur Voice keyboard controls</sub>
    </td>
    <td width="33%" align="center" valign="top">
      <a href="docs/screens/murmur-light.webp">
        <img src="docs/screens/murmur-light.webp" width="240" alt="Murmur Android beta light theme home screen pairing a warm cream surface with a dark dictation stage and voice keyboard card">
      </a>
      <br>
      <sub><b>Light Theme</b> — Warm cream surface paired with a high-contrast dictation stage and Gboard Quick Dictate switcher</sub>
    </td>
    <td width="33%" align="center" valign="top">
      <a href="docs/screens/murmur-offline.webp">
        <img src="docs/screens/murmur-offline.webp" width="240" alt="Murmur Android beta dark theme switched to on-device Offline English dictation">
      </a>
      <br>
      <sub><b>Offline Mode</b> — 100% on-device English recognition with zero network required</sub>
    </td>
  </tr>
</table>

<br>

<table>
  <tr>
    <td width="290" align="center" valign="middle">
      <a href="docs/screens/murmur-options.webp">
        <img src="docs/screens/murmur-options.webp" width="250" alt="Murmur Android beta Settings screen showing Gemini, Live, Groq, and Offline engines, Smart and Exact styles, English/Hindi/Auto-detect languages, themes, and Quick Dictate Live Alerts">
      </a>
    </td>
    <td valign="middle">
      <h3>Settings — Transcription &amp; Appearance</h3>
      <p>Configure engines, writing style, language, and system integration from one clean screen:</p>
      <ul>
        <li><b>Transcription Engine:</b> Switch between <b>Gemini</b> (batch), <b>Live</b> (streaming <code>gemini-transcribe-live-1</code>), <b>Groq</b>, and <b>Offline</b>, with automatic fallback (<code>Gemini → Groq (if saved) → Offline</code>) and an inline provider data notice.</li>
        <li><b>Writing Style:</b> Choose <b>Smart</b> (strips fillers and resolves self-corrections while preserving your tone) or <b>Exact</b> (verbatim + personal dictionary rules).</li>
        <li><b>Spoken Language:</b> <b>English</b>, <b>Hindi</b>, or <b>Auto-detect</b>.</li>
        <li><b>Appearance &amp; Live Alerts:</b> <b>System</b>, <b>Light</b>, <b>Dark</b>, and <b>Black</b> (AMOLED) themes, plus <b>Quick Dictate Live Alerts</b> with a toggle between native <b>System Live Alert</b> and the custom <b>Murmur pill</b>.</li>
      </ul>
    </td>
  </tr>
</table>

---

## Key Features

- **Flexible Cloud + On-Device Engines**
  - **Gemini & Gemini Live (`Beta 3.0`):** `gemini-transcribe-1` batch transcription and `gemini-transcribe-live-1` WebSocket streaming (`100 ms` PCM chunks, overlapping turn-end signaling with mic release) with fast-fail fallback (`Live → Gemini → Groq → Offline`).
  - **Groq Cloud (`Main 2.1` & `Beta 3.0`):** `whisper-large-v3` (~0.4 s) with automatic `whisper-large-v3-turbo` (~0.25 s) failover, per-model HTTP 429 cooldown caching, live remaining quota tracking, and sub-second context-aware AI cleanup (`qwen/qwen3.8-27b` and `openai/gpt-oss-20b`, plus `CleanupGate` fast-path skipping Hop-2 LLM calls for clean short English clips in Beta).
  - **100% Offline Recognition:** On-device NVIDIA [Nemotron Speech Streaming](https://huggingface.co/nvidia) (`0.6B`, `int8`, `560 ms` chunks) via [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) on any arm64 CPU—or accelerated on Qualcomm's Snapdragon NPU via QNN (`SM8450`–`SM8850`).
- **Context-Aware Cleanup & In-Place Voice-Edit**
  - Resolves spoken self-corrections (*"Tuesday, no Wednesday"* → *"Wednesday"*), removes fillers and stutters, handles spoken formatting cues (*"new line"*, *"new paragraph"*), converts spoken numbers (`Numbers.kt`), and adapts tone per app on `main` (casual in chat, crisp in email, verbatim technical terms in Termux). Switch between **Smart**, **Polish** (`main`), and **Exact** anytime.
  - **Voice-Edit selected text:** Highlight text in any app and speak a rewrite instruction (*"make this more polite"*, *"fix grammar"*, *"turn into bullet points"*)—the floating bubble glows violet on `main`, or tap **Edit** on the Beta voice keyboard.
- **Zero-Glitch Input Methods**
  - **Beta 3.0 (No Accessibility Service):** Type directly and auto-return to Gboard with the **Murmur Voice** keyboard (IME), dictate from anywhere via the **Quick Dictate** Quick Settings tile, monitor recordings via **System Live Alerts** (Android 16+ / ColorOS 17) or the custom **Murmur pill**, and optionally trigger dictation from the **OnePlus Snap Key**.
  - **Main 2.1 (Floating Bubble):** Two fixed-size non-resizing overlay windows (`60 dp` collapsed dot + `168 dp` window hosting a `152 dp` capsule) eliminate Android SurfaceFlinger resize jumps on cancel and accept. Features a 60 fps 9-bar symmetric voice equalizer, **Tap-to-toggle** or **Hold-to-talk** (slide sideways to cancel), drag-to-reposition or drop onto **X** to dismiss, and a 1-tap **Quick Settings tile** backed by a transparent 1-frame launcher (`QuickStartActivity`).
- **Resilient Audio Pipeline**
  - Instant 0 ms ready state in Cloud mode, TLS pre-warming, RMS silence trimming, quiet-speech normalization, zero-overhead WAV (`≤ 8 s`) vs hardware AAC `.m4a` (`> 8 s`, ~8× smaller), progressive chunking for long clips (`> 18 s` on `main`), a 5-minute recording limit, and **failed-recording recovery** (`last_failed.wav`) so long dictations can be retried in one tap.
- **Personal Dictionary, Auto-Learning & Searchable History**
  - Stores custom names, jargon, and `wrong → right` rules privately in `files/memory.json` (`PersonalMemory.kt`). Learns corrections from **Fix & learn** in History (plus passive post-dictation edit observation on `main` with guardrails against common-word false positives) and feeds them into cloud prompting and offline replacements.
  - Cursor-aware spacing, mid-sentence capitalization, and trailing-period handling (`Insertion.kt`), clipboard-preserving paste fallback, and searchable app-private History stored as fsynced JSON lines (`History.kt`).

---

## Branches & Dictation Modes

### Branch Comparison (`main` vs `codex/android-beta`)

| Capability | Stable 2.1 (`main`) | Beta 3.0 (`codex/android-beta`) |
|---|---|---|
| **Package ID** | `com.murmur.app` | `com.murmur.app.beta` *(installs side-by-side)* |
| **Input method** | Floating bubble (`BubbleService`) + Quick Settings tile | **Murmur Voice** keyboard (IME) + **Quick Dictate** tile + **Live Alerts** + optional **Snap Key** |
| **Accessibility service** | Required for bubble & cross-app insertion | **Not used** *(better compatibility with banking/payment apps)* |
| **Cloud providers** | Groq (`whisper-large-v3` / `turbo` + `qwen3.8-27b` / `gpt-oss-20b`) | **Gemini** (`gemini-transcribe-1`), **Gemini Live** (`gemini-transcribe-live-1`), **Groq** |
| **Offline runtime** | `sherpa-onnx 1.13.8` (CPU + optional QNN NPU via `adb`) | `sherpa-onnx 2.0.2` (in-app SHA-256 verified CPU download; QNN in dev builds) |
| **Distribution** | Build from source (`./gradlew installDebug`) | Signed arm64 APKs on [GitHub Releases](https://github.com/rohitsinghcoder/Murmur/releases) |

### Transcription Engines

| Mode | Models / Runtime | Network | Languages | Best For |
|---|---|---|---|---|
| **Gemini Live** *(Beta)* | `gemini-transcribe-live-1` (WebSocket) | Required *(streams live)* | English, Hindi, Auto-detect | Lowest perceived stop-to-text latency |
| **Gemini** *(Beta)* | `gemini-transcribe-1` (Batch) | Required | English, Hindi, Auto-detect | High-accuracy single-shot dictation & Smart formatting |
| **Groq Cloud** *(Main & Beta)* | `whisper-large-v3` / `turbo` + LLM cleanup | Required | Multilingual / Auto-detect | Fast free-tier cloud dictation & per-app tone cleanup |
| **Offline CPU** *(Main & Beta)* | Nemotron 0.6B int8 (`sherpa-onnx`) | **None (100% local)** | English | Complete privacy, airplane mode, zero API keys |
| **Offline NPU** *(Dev / QNN)* | Nemotron 3.5 QNN (`SM8450`–`SM8850`) | **None (100% local)** | English, Hindi, Auto-detect | Low-CPU-overhead local dictation on Snapdragon chips |

---

## How It Works

```mermaid
flowchart LR
    T["Triggers: Voice Keyboard, Quick Dictate Tile, Snap Key, or Floating Bubble"] --> S["DictationService (16 kHz PCM capture)"]
    S --> A["AudioEncoder (silence trim, normalize, WAV / AAC M4A)"]
    A --> R{"Engine Router"}
    R -->|"Beta: Live / Batch"| G["Gemini Live / Gemini Transcribe"]
    R -->|"Main & Beta"| Q["Groq Whisper v3 / Turbo + Smart LLM"]
    R -->|"Offline or Fallback"| O["Nemotron via sherpa-onnx (CPU / QNN NPU)"]
    G -->|"Fallback on error"| Q
    Q -->|"Fallback on error"| O
    G --> P["Cleanup + Numbers + PersonalMemory + Insertion"]
    Q --> P
    O --> P
    P --> D["Direct Insert (IME / Accessibility), Clipboard, Voice-Edit & Local History"]
```

---

## Getting Started

### Option A: Install the Signed Android 3.0 Beta APK *(Fastest — No PC Required)*

1. Download **`Murmur-3.0-beta.28-arm64.apk`** (or the **`android-beta-28-perf`** performance preview, plus optional **`Murmur-Key-1.4-beta-perf.apk`** for OnePlus Snap Key) from [GitHub Releases](https://github.com/rohitsinghcoder/Murmur/releases) on an **arm64 Android 10+** device.
2. *(Optional)* Verify the download against `SHA256SUMS.txt` attached to the release. Official beta signing certificate SHA-256:
   ```text
   639d047a3733ea2d2b0d4639e237d0fde0e84cd8a5ae6a40340ddd9cae3106e8
   ```
3. Open **Murmur Beta → Settings** and either:
   - Download the **English CPU** offline model (~464 MB, SHA-256 verified in-app) and pick **Offline**, or
   - Add your own **Google AI Studio (Gemini)** or **Groq** API key and tap **Test and save**.
4. Tap **Start dictation** to test, enable **Murmur Voice** in Android keyboard settings for direct typing, or add the **Quick Dictate** tile to Quick Settings to keep Gboard as your default keyboard.

For full Beta setup—including **Quick Dictate Live Alerts** (Android 16+ / ColorOS 17), **OnePlus Snap Key** (`Murmur Key` companion or foreground test), and latency benchmarking—see the [`codex/android-beta` README](https://github.com/rohitsinghcoder/Murmur/tree/codex/android-beta).

---

### Option B: Build & Install Murmur 2.1 Floating Bubble (`main`)

#### Requirements

- An **Android 10+** phone (`arm64-v8a`).
  - **Cloud mode:** A free [Groq API key](https://console.groq.com/keys) (no credit card required).
  - **Offline fallback / Offline-only mode:** ~1 GB free storage (8 GB+ RAM recommended).
- A computer (or Termux on-device) with **JDK 17**, **Android SDK (API 36 & build-tools 36.0.0)**, **`adb`**, `curl`, `tar`, and `bash` (plus `zip` and `unzip` for `--npu`).
- USB or Wireless debugging enabled on the phone.

#### 1. Clone and fetch native dependencies

```bash
git clone https://github.com/rohitsinghcoder/Murmur.git
cd Murmur
./scripts/fetch-deps.sh
```

On a supported Snapdragon phone (`SM8450`, `SM8475`, `SM8550`, `SM8650`, `SM8750`, `SM8845`, or `SM8850`), pass `--npu` (or `--npu SM8850`) to also fetch Nemotron 3.5 compiled for the Snapdragon NPU (~420 MB) and Qualcomm's QNN runtime:

```bash
./scripts/fetch-deps.sh --npu
```

| Artifact | Size | Destination |
|---|---|---|
| [sherpa-onnx 1.13.8](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8) Android library (`.aar`) | ~50 MB | `app/libs/` |
| [Nemotron Speech Streaming EN 0.6B, 560 ms, int8](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models) *(optional for offline)* | ~650 MB | `models/` |

#### 2. Build and install

Connect your phone over USB or wireless `adb`, then run:

```bash
./gradlew installDebug
```

Optional: to pre-seed your Groq API key in local debug builds without committing it, add it to the gitignored `local.properties`:

```properties
sdk.dir=/path/to/Android/sdk
murmur.groqApiKey=gsk_...
```

You can also add, edit, or live-test your key directly inside the app under **Engine & Intelligence → Groq API Key**.

#### 3. Push the offline model to the phone *(optional)*

```bash
./scripts/install-model.sh
```

Copies the Nemotron CPU/NPU model into app-private storage (`files/model/` and `files/model-npu/`) via `adb shell run-as` (debug builds only).

#### 4. Configure permissions on the phone

Open **Murmur** and complete the setup checklist:

1. **Microphone:** Allow audio recording.
2. **Groq Cloud AI:** Add and test your free Groq API key (or skip for Offline-only mode).
3. **Bubble in other apps:** Enable **Murmur bubble** under **Settings → Accessibility**.
   - *Android 13+ "Restricted setting":* Go to **Settings → Apps → Murmur → ⋮ → Allow restricted settings**, then enable Accessibility.
4. **Stay ready:** Allow unrestricted battery use so Android does not kill the background service.
5. Tap **Start** — instant in Cloud mode, or a few seconds once to warm up the offline model.

Tap any text field and the bubble appears above your keyboard. Tap (or hold) to dictate, release or tap Stop to insert, drag anywhere to reposition, or drop onto **X** at the bottom to dismiss.

<details>
<summary><b>Building on Android in Termux, building Beta 3.0 from source &amp; troubleshooting</b></summary>

#### Building directly on Android (Termux)

Murmur `main` was developed and built directly on an Android phone (OnePlus 15) in Termux. `./run.sh` builds `assembleDebug`, installs over wireless `adb` (`localhost:5555`), and launches `MainActivity`. Point Gradle at Termux's ARM64 `aapt2` in `~/.gradle/gradle.properties`:

```properties
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

#### Building Android 3.0 Beta from source (`codex/android-beta`)

Check out `codex/android-beta`, install JDK 17 + Android SDK 36 (`build-tools 36.0.0`), place the `sherpa-onnx 2.0.2` AAR in `app/libs/` (or run `scripts/fetch-deps.sh --npu SM8850` for an optional QNN build), and build with:

```bash
./gradlew :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
```

Windows PowerShell signing instructions (`scripts/sign-beta.ps1`) and the optional `:snap` companion module are documented in the [`codex/android-beta` README](https://github.com/rohitsinghcoder/Murmur/tree/codex/android-beta).

#### Good to know

- **Why the "Start" button on `main`?** Android 14+ blocks background microphone access unless the foreground `microphone` service was started from a visible activity (Accessibility services and overlays are not exempt). The Quick Settings tile uses a transparent 1-frame activity (`QuickStartActivity`) to satisfy this without switching apps.
- **Text went to the clipboard instead:** Some custom or webview inputs reject programmatic text insertion; Murmur copies the transcript to your clipboard automatically.
- **Benchmarking NPU vs CPU (`main` debug builds):** Run `./scripts/benchmark.sh [runs] [wav]` with the phone connected to compare load time, decode time, and CPU time via `logcat`.

</details>

---

## Privacy & Security

- **Hardware-backed key encryption:** API keys are encrypted at rest with **Android Keystore (AES-256-GCM)** (`SecurePrefs.kt`).
- **No cloud or transfer leakage:** `android:allowBackup="false"` and [`data_extraction_rules.xml`](app/src/main/res/xml/data_extraction_rules.xml) exclude all app data from both Android cloud backup and device-to-device transfers.
- **Password & private field protection:** Password, visible-password, web-password, numeric-password, and `IME_FLAG_NO_PERSONALIZED_LEARNING` fields are never read, observed for auto-learning, or dictated into.
- **Zero speech content in notifications:** Quick Dictate Live Alerts emit only fixed status strings—never transcripts, provider error payloads, or audio levels.
- **Clear local vs cloud boundaries:**
  - In **Offline** mode, nothing leaves your device.
  - In **Cloud** modes, audio clips, personal dictionary terms, and brief cursor/selected-text context (plus app name for tone matching on Groq) are sent to your chosen provider. Review [Google's unpaid service terms](https://ai.google.dev/gemini-api/terms#unpaid-services) before using a free Gemini key. Note that **Gemini Live** streams audio while you speak, so cancelling cannot recall audio already sent.
- **Verified downloads & isolated Snap Key companion (Beta):** In-app model downloads verify SHA-256 checksums before extraction. The optional **Murmur Key** helper (`com.murmur.snap`) requests no network or microphone permissions and communicates with Murmur Beta exclusively over a signature-protected permission and `SnapBridge` provider.

---

## Project Structure & Testing

### `main` Source Layout (`app/src/main/java/com/murmur/app/`)

| File | Responsibility |
|---|---|
| `GroqClient.kt` | Groq Whisper v3 / Turbo STT, Smart AI cleanup, Voice-Edit, 429 cooldowns & live quota tracking |
| `SecurePrefs.kt` | Android Keystore AES-256-GCM encryption for API keys at rest |
| `AudioEncoder.kt` | RMS silence trimming, quiet-voice normalization, WAV & hardware AAC `.m4a` encoding |
| `PersonalMemory.kt` | Personal vocabulary, `wrong → right` rules & automatic word-diff learning (`files/memory.json`) |
| `Engine.kt` | On-device Nemotron loader (Snapdragon QNN NPU or CPU) & streaming `Transcriber` |
| `DictationService.kt` | Foreground mic service: hybrid cloud, progressive chunking, Voice-Edit, offline fallback & retry cache |
| `BubbleService.kt` | Accessibility service: two-window bubble, hold-to-talk, selection Voice-Edit, insertion & passive auto-learn |
| `Bubble.kt` | Collapsed dot, `152 dp` capsule (violet Voice-Edit accent), 60 fps 9-bar equalizer & close target |
| `MurmurTileService.kt`, `QuickStartActivity.kt` | Quick Settings tile + transparent 1-frame launcher for Android 14+ |
| `Cleanup.kt`, `Numbers.kt` | Deterministic filler/stutter stripping & spoken numbers to digits |
| `Insertion.kt` | Cursor-aware spacing, mid-sentence capitalization & trailing-period handling |
| `History.kt` | Local dictation history as fsynced JSON lines in app-private storage |
| `MainActivity.kt`, `HomeCards.kt`, `HistoryScreen.kt`, `DictionaryScreen.kt` | Setup checklist, Engine & AI settings, personal dictionary, searchable history with Fix & learn, try-it box |
| `SpeedTest.kt`, `State.kt`, `Theme.kt` | Offline benchmark runner, shared `DictationState`, Material 3 / AMOLED theme & preferences |

<details>
<summary><b>Additional modules on <code>codex/android-beta</code> (Beta 3.0)</b></summary>

- `Gemini.kt` — `gemini-transcribe-1` batch client & `gemini-transcribe-live-1` WebSocket streaming with short-TTL DNS cache.
- `MurmurKeyboard.kt` — Voice IME keyboard (`Murmur Voice`) with protected-field guards, selection editing, and keyboard auto-return.
- `QuickDictateActivity.kt`, `LiveAlerts.kt`, `QuickLiveSession.kt`, `QuickPill.kt`, `MicHaptics.kt` — Quick Dictate flow, Android 16+ System Live Alerts, custom top pill, and haptics.
- `ModelInstaller.kt` — In-app SHA-256 verified Nemotron model downloader & extractor.
- `SnapBridge.kt`, `SnapKey.kt`, `SnapKeyActivity.kt`, `SnapTrace.kt` — Signature-protected Snap Key companion bridge, foreground key test, and local numeric latency metrics.
- `snap/` — Optional **Murmur Key** companion module (`com.murmur.snap`, `1.4-beta`).

</details>

### Running Tests

```bash
# Main branch (JVM unit tests: Cleanup, Numbers, Insertion, AudioEncoder, PersonalMemory, GroqClient)
./gradlew testDebugUnitTest
```

```bash
# Beta branch (app + optional Murmur Key companion unit tests & release lint)
./gradlew :app:testReleaseUnitTest :app:lintRelease :snap:testReleaseUnitTest :snap:lintRelease
```

---

## Contributing & License

Contributions, device reports, and bug fixes are welcome—see [CONTRIBUTING.md](CONTRIBUTING.md) and [open an issue](https://github.com/rohitsinghcoder/Murmur/issues/new/choose). When filing reports, test with a made-up sentence and never attach private transcripts, API keys, or raw device logs.

Licensed under the [MIT License](LICENSE). NVIDIA [Nemotron](https://huggingface.co/nvidia), [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), and Qualcomm QNN runtime libraries are governed by their respective licenses.
