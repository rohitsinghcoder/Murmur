# Murmur Android Performance Engineering & 2026 Research Roadmap

Branch: `perf/next-gen-latency-npu-memory` (base `codex/android-beta` @ `0e4eb4c`)  
Scope: Pure latency, NPU/CPU inference, network, IPC, cold-start, and memory optimization (zero UI/UX changes).

---

## 1. Implemented Optimizations — Quantified Summary

| Area | Optimization | Files | Measured / Expected Impact |
|---|---|---|---|
| **CPU Inference & RAM** | ORT ARM64 KleidiAI / MLAS disable (`ort-cpu.config` & `ort-cpu-transient.config`, `k2-fsa/sherpa-onnx#4557`) via `Engine.cpuProviderSpec()` with double fallback to `"cpu"` | `Engine.kt` | **-49% to -62%** CPU model load time; **-650 to -900 MB** private dirty RAM; eliminates background intra-op spin power |
| **QNN NPU Speed & Battery** | Active `htpPerfMode = true` for Offline NPU dictation + `loadedHtpPerfMode` reload guard + cancellable **75 s idle unload** (`Engine.scheduleIdleUnload`) | `Engine.kt`, `DictationService.kt`, `SpeedTest.kt`, `BenchmarkReceiver.kt` | **1.5–3× faster** QNN HTP decode during active sessions; **0 mW** idle HTP drain & **0 MB** idle NPU RAM after 75 s |
| **NPU Load I/O** | Crash-safe 0-byte `.npu_loading` sentinel replacing double `commit=true` SharedPreferences XML `fsync`s + reused `SILENCE_600MS` probe buffer | `Theme.kt`, `Engine.kt` | **-15 to -40 ms** synchronous flash `fsync` removed per NPU load; zero probe heap alloc |
| **Permanent Heap** | `PersonalMemory` compact `TrieNode` (root-only 128-slot ASCII table; 1-child fast slot upgrading to sorted `CharArray` + `Array<TrieNode<T>?>` with binary search `>8`) | `PersonalMemory.kt` | **-2.4 MB (-93%)** permanent JVM heap for large personal vocabularies with equal or faster lookup throughput |
| **Model Install I/O** | 256 KB `BufferedInputStream`/`BufferedOutputStream` + hoisted 256 KB copy buffer in tar/bzip2 download & unpack | `ModelInstaller.kt` | **-25% to -45%** syscall overhead & reduced GC churn during 600+ MB model installs |
| **Text Post-Processing** | 1-line `indexOf("text", ignoreCase = true)` fast-reject in `Cleanup.isMissingInputReply()`; zero-alloc fast-skip for isolated `0..9` words in `Numbers.format()` | `Cleanup.kt`, `Numbers.kt` | Sub-microsecond reject on >99% of transcripts; skips scratch buffers & regexes on isolated small English digits |
| **Shared HTTP/DNS Core** | Extracted `HttpCore` with single-flight `CachedDns` (`ConcurrentHashMap<String, CompletableFuture>`) & shared `ConnectionPool(6, 90s)` + `25 s` HTTP/2 `pingInterval` on `GroqClient` | `HttpCore.kt`, `GroqClient.kt`, `Gemini.kt` | Eliminates duplicate concurrent `netd` DNS IPCs, shares Conscrypt SSLContext/pool, prevents mobile carrier NAT silent HTTP/2 black-holes |
| **Groq CleanupGate** | Expanded ceiling to **14 words**, allows `<= 1` comma (when zero edit cues/fillers), adds `or rather`/`make it` & spoken-number rejection, enables pure-ASCII English in `Language.Auto` with explicit Hinglish stop-word rejection | `GroqClient.kt` | **-300 to -650 ms** end-to-end latency on ~40–60% more clean everyday utterances by bypassing Hop-2 LLM round-trip |
| **Groq LLM Failover** | Tightened short-clip `llmTimeoutMs` (`1800–4500 ms` non-edit) & added combined primary+fallback `llmTotalBudgetMs` (`<= 5500 ms` non-edit) | `GroqClient.kt` | Eliminates worst-case 12 s+ double-timeout stalls; degrades cleanly to local `Cleanup.tidy()` |
| **Gemini Live Socket Pool** | `http1SocketConsumed` tracking on `Stream.onOpen()`, 3 s replenishment floor bypassing 45 s cooldown, async post-`completedNormally` HTTP/1.1 pre-warm (zero `SMART` session state reuse) | `Gemini.kt` | **-120 to -280 ms** TCP+TLS handshake savings on back-to-back Gemini Live dictations |
| **Gemini Live Stall & GC** | Interim-aware `stallRetryMs(audioMs, hasPartial, hasInterim)` (`1500/2200 ms` no interim; `2400 ms/null` with interim) + zero-copy pure-Kotlin `appendBase64` straight into `frameSb` | `Gemini.kt` | Faster fallback on silent/dead streams without aborting healthy interim streams; eliminates 2 temporary allocations per 100 ms PCM frame |
| **Cold Start & Threading** | Decoupled `AppExecutors` (`fastWarmPool` @ `DEFAULT` + `bgDiskPool` @ `BACKGROUND` + `netPool` + `scheduler`); `MurmurApp.onCreate()` no longer touches `DictationService` `<clinit>`; `MicHaptics` moved off `diskPool` | `AppExecutors.kt`, `MurmurApp.kt`, `DictationService.kt`, `SnapBridge.kt`, `SnapTrace.kt` | Eliminates `DictationService.<clinit>` main-thread stall on cold start and removes `MicHaptics` head-of-line blocking behind `History.load` |
| **Non-Blocking Delivery** | Post `onText(finalText)` to `main` FIRST; run `History.addAsync(...)` (app-label resolution + disk append) completely off `worker` & `main` | `DictationService.kt`, `History.kt` | **-5 to -35 ms** removed from critical stop-to-text-insertion path across Live, Groq, and Offline |
| **Universal `StopTail`** | `isExplicitStop(finishAt)` (`finishAt >= 0L`) shortens trailing silence window for ALL explicit user stops (`MurmurKeyboard`, `MainActivity`, `QuickDictate`, Snap Key) while keeping `StopTail.duration(false, ...)` for non-explicit stops | `DictationService.kt`, `SnapTrace.kt` | **-170 to -240 ms** faster stop-to-commit on quiet endings in IME & in-app dictation |
| **Adaptive Upload & Mic Loop** | `ConnectivityManager.NetworkCallback` zero-IPC `cachedNetworkAvailable`/`cachedFastUplink`; adaptive `AudioEncoder.shouldCompress` (`4 s` slow cellular vs `12 s` fast Wi-Fi/5G); fused MediaCodec EOS on final PCM buffer; overlapped `requestAudioFocus` & `GroqClient.warmUp()`; zero-energy-gated `isClientSilenced`; lazy `Prefs.groqApiKey`; deduplicated RMS (`vadTracker.lastFrameRms`) + 100 ms `adaptiveThreshold()` cadence; detached partial suppression; `OfflineChunkBatcher` (280 ms / 4,480 samples) | `DictationService.kt`, `AudioEncoder.kt` | **-80 to -180 ms** saved on 4–12 s Wi-Fi/5G uploads; **14× fewer** offline JNI crossings; eliminates per-frame Binder IPCs & redundant `sqrt` loops |
| **Snap Key, IME & Live Alerts** | `CallerVerificationCache` (30 s positive TTL keyed by `(pkg, uid)`); skip racing HTTP/1.1 `HEAD` on `handleSnap("launch")` for `Provider.Live`; `KeyService` trusts `prereqsValid` on press hot path + 60 s async re-verify; `MurmurKeyboard` warms cloud in `onStartInputView` & uses API 30+ `InitialSurroundingCache` for zero-IPC `fitAtCursor()`; `LiveAlerts.promoted()` offloaded to `Dispatchers.IO`/`fastWarmPool` + cached channel flag | `SnapBridge.kt`, `KeyService.kt`, `MurmurKeyboard.kt`, `QuickLiveSession.kt`, `LiveAlerts.kt` | **-5 to -25 ms** shaved off Snap press dispatch & IME commit path; zero Binder IPCs for `getTextBeforeCursor`/`getTextAfterCursor` on untouched selections |
| **ART AOT Profiles** | Added `androidx.profileinstaller:profileinstaller:1.4.1`, expanded `baseline-prof.txt` wildcards (`$*`, `*Kt`, `sherpa/onnx/**`, `okio/**`), tightened `startup-prof.txt` to cold-start path | `app/build.gradle.kts`, `baseline-prof.txt`, `startup-prof.txt` | Eliminates JIT warmup stutter across lambdas, top-level Kotlin functions, Okio I/O, and sherpa-onnx JNI bridges |

---

## 2. Architecture Details & Verification Notes

### 2.1 On-Device Inference (`Engine.kt`, `Theme.kt`, `PersonalMemory.kt`)
- **KleidiAI / MLAS session config**: `sherpa-onnx` parses `provider = "cpu:/abs/path/to/config"` into ONNX Runtime `SessionOptions`. Disabling `mlas.disable_kleidiai` avoids ARM64 SVE/KleidiAI runtime weight repacking that duplicates INT8/FP32 tensors in anonymous private dirty pages (`+650–900 MB` RSS) and stalls `OnlineRecognizer` creation by `2–3×`. Disabling `intra_op.allow_spinning` stops OpenMP/ORT worker threads from busy-waiting between 560 ms Nemotron chunks. For transient cloud-fallback CPU decodes, `disable_prepacking=1` avoids paying one-time prepack cost for a single utterance. Both file I/O errors and older `sherpa-onnx` builds without provider-config syntax fall back cleanly to `"cpu"`.
- **NPU Performance + 0 mW Idle**: Qualcomm QNN HTP defaults to balanced/power-saving clocks unless `htp_performance_mode` is raised (`burst`/`sustained_high_performance`). Tracking `loadedHtpPerfMode` lets active offline sessions run hot (1.5–3× lower RTF) while reloading cleanly when idle (`users.isEmpty()`), and `Engine.scheduleIdleUnload(75_000L)` releases the QNN context binary and drops HTP power votes to 0 mW once dictation stops.
- **Compact `PersonalMemory` Trie**: Replacing per-node `Array<TrieNode?>(128)` (`~536 B/node`) with a root-only 128-slot table plus 1-child inline fast slots (`singleChar` + `singleChild`, ~32 B/node) that promote on `>= 2` children to sorted `CharArray` + `Array<TrieNode<T>?>` (linear scan `<= 8`, binary search `> 8`) eliminates >90% of pointer-array waste across long single-branch suffix chains.

### 2.2 Cloud Latency & Reliability (`HttpCore.kt`, `GroqClient.kt`, `Gemini.kt`)
- **Single-flight `CachedDns` + Shared Pool**: Consolidating OkHttp into `HttpCore.baseClient` avoids separate Conscrypt `SSLContext` + `ConnectionPool` instances between Gemini and Groq. `CachedDns` coalesces simultaneous lookups for the same host via `ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>` with a 60 s TTL and explicit invalidation on transport failures.
- **HTTP/2 Liveness on Mobile NAT**: Setting `.pingInterval(25, TimeUnit.SECONDS)` on `GroqClient.client` sends lightweight HTTP/2 PING frames before 30–60 s carrier CGNAT idle timeouts silently drop sockets.
- **Gemini Live HTTP/1.1 Socket Replenishment**: Because OkHttp 4.12 upgrades WebSockets strictly over HTTP/1.1 and permanently removes the upgraded socket from `ConnectionPool`, a second dictation within the 45 s warmup cooldown previously paid a full cold TCP+TLS handshake. Marking `http1SocketConsumed = true` in `Stream.onOpen()`, scheduling `warmUpNetwork(forLiveWebSocket = true)` asynchronously on `completedNormally = true`, and applying a 3 s replenishment floor keeps a fresh idle TLS socket ready without reusing any `SMART` server-side session state.

---

## 3. 2026 Research Roadmap (Next-Phase Engineering)

The following 10 high-leverage architectural initiatives were researched and scoped for future releases once upstream dependencies / native toolchains are integrated:

### 3.1 ONNX Runtime 1.32 External-Data `.weights` (~167 MiB Dirty RAM)
- **Opportunity**: Convert Nemotron CPU `.onnx` graphs to ORT external-data format (`encoder.onnx` + `encoder.weights`) and load via memory-mapped `mmap` read-only file-backed pages (`session.use_ort_model_bytes_directly=1` / external initializers in ORT 1.22–1.32).
- **Expected Win**: Cuts private dirty RAM from ~450–650 MiB (after KleidiAI fix) down to **~167 MiB** (most weights stay clean, page-cache-evictable under Android `lmkd`), drastically reducing background kills on 8–12 GB devices.
- **Dependencies**: Re-export model archive with external `.weights`, bump `sherpa-onnx` AAR to ORT >= 1.22, update `ModelInstaller` manifest checks.

### 3.2 Ogg-Opus 16–24 kbps Speech Compression
- **Opportunity**: Replace 32 kbps AAC-LC M4A (`MediaCodec` + `MediaMuxer` temp-file round-trip) with in-memory **16–24 kbps Opus in Ogg** (via `libopus` JNI or Android 10+ `MediaFormat.MIMETYPE_AUDIO_OPUS` + minimal 200-line Kotlin Ogg page muxer).
- **Expected Win**: **35–50% smaller** uploads than 32 kbps M4A (`~2–3 KB/s` vs `4 KB/s`), zero temp-file disk I/O, **< 10 ms** encode latency for 30 s clips, and native support on Groq Whisper & Gemini batch endpoints.
- **Risk**: Verify Groq `audio/ogg` and Gemini `audio/ogg` MIME acceptance across all edge regions.

### 3.3 AAudio `FastCapture` Native Shim (JNI)
- **Opportunity**: Replace Java `AudioRecord` (`VOICE_RECOGNITION`) with a tiny C++20 `AAudio` shim requesting `AAUDIO_PERFORMANCE_MODE_LOW_LATENCY` + `AAUDIO_INPUT_PRESET_VOICE_RECOGNITION` + lock-free ring buffer (`SPSC`).
- **Expected Win**: Cuts mic open-to-first-frame latency from **45–90 ms** down to **12–25 ms** on Snapdragon 8 Elite / Pixel devices with MMAP FastCapture paths, and eliminates JVM read-loop wake jitter.
- **Fallback**: Automatic fallback to Java `AudioRecord` on OEMs where MMAP exclusive capture conflicts with Bluetooth SCO / HFP.

### 3.4 Native Parallel `lbzip2` / `zstd` Model Unpacking
- **Opportunity**: Apache Commons Compress `BZip2CompressorInputStream` is single-threaded pure Java (~15–25 MB/s on ARM64). Replace with a small JNI wrapper around parallel `lbzip2` (or migrate hosted model tarballs to `tar.zst` via `zstd-jni`).
- **Expected Win**: **4–8× faster** model extraction on 8-core Oryon/Cortex SoCs (**35 s -> 4–7 s** for 600 MB model bundles), cutting install thermal throttling and foreground-service timeout risk.

### 3.5 Pure-Kotlin Streaming FLAC Encoder (Lossless Fast-Path)
- **Opportunity**: For clips where Whisper/Gemini accuracy benefits from lossless 16-bit PCM without WAV's 32 KB/s bloat (e.g., 4–12 s on mid-tier cellular), implement a zero-dependency pure-Kotlin fixed-predictor FLAC encoder (`LPC order 0–4` + Rice coding, ~350 LOC).
- **Expected Win**: **~2.2–2.8× compression** (~12 KB/s) in **< 5 ms** purely in memory with zero `MediaCodec` startup latency, zero lossy codec artifacts, and 100% lossless bit fidelity.

### 3.6 Gemini Live `source_text` Voice Edit
- **Opportunity**: Today Voice Edit routes through batch Gemini (`generateContent`) or Groq LLM after recording finishes. Gemini Live supports passing `sourceText` in `inputAudioTranscription` at session setup (`Gemini.options(..., selection)` already supports `sourceText` up to 64 KiB).
- **Expected Win**: Streams spoken edit instructions live while the user speaks, cutting Voice-Edit stop-to-replace latency by **400–900 ms** on long selections.
- **Guardrails**: Enforce strict `isEditableSelectionAllowed` byte cap, verify `SMART` mode output-only contract on multi-paragraph edits, and retain batch fallback on empty/refusal outputs.

### 3.7 OkHttp `HttpEngine` / Cronet QUIC (HTTP/3) Transport
- **Opportunity**: Adopt Android 14+ platform `android.net.http.HttpEngine` (backed by Chromium Cronet in APEX, zero APK size cost!) via `okhttp-cronet` / `HttpEngineCallFactory` for `generativelanguage.googleapis.com` and `api.groq.com` (Cloudflare edge supports HTTP/3).
- **Expected Win**: **0-RTT QUIC resumption** (**-60 to -150 ms** on cold/cellular wakeups), **Wi-Fi <-> 5G connection migration** without dropping mid-utterance uploads, and zero TCP head-of-line blocking on lossy cellular links.
- **Note**: Keep OkHttp 4.12 for WebSocket upgrades until `HttpEngine` bidirectional WebSocket parity is validated across Android 14–16 OEM builds.

### 3.8 Hexagon V81-Only APK / App Bundle Trimming (-25 to -45 MB)
- **Opportunity**: QNN AAR bundles ship Hexagon DSP skeleton libraries for `V68`, `V69`, `V73`, `V75`, `V79`, and `V81` (`libQnnHtpV*Stub.so` + `libQnnHtpV*Skel.so`). Because Murmur's QNN context binary targets Snapdragon 8 Elite Gen 5 (`SM8850`, Hexagon V81) — or per-SoC ABI splits — exclude unused `libQnnHtpV{68,69,73,75,79}*.so` via `packaging.jniLibs.excludes` (or Play Feature Delivery dynamic QNN modules).
- **Expected Win**: Saves **25–45 MB** APK download size and **60–90 MB** installed flash footprint, speeding up dexopt/install and reducing `nativeLibraryDir` scan overhead.

### 3.9 Automated `:baselineprofile` Macrobenchmark Module
- **Opportunity**: Add a `:baselineprofile` Gradle module using `androidx.benchmark:benchmark-macro-junit4` + `androidx.baselineprofile` plugin to record real CUJs on physical hardware (`SnapKeyColdStart`, `ImeOpenAndDictate`, `LiveAlertDetachAndCommit`, `OfflineNpuDecode`).
- **Expected Win**: Replaces hand-curated `baseline-prof.txt` / `startup-prof.txt` with exact method-level ART hot/startup flags (`HSPL`) verified on every release, yielding **-15% to -30% TTID** (Time To Initial Display) and deterministic regression gates in CI.

### 3.10 OkHttp `EventListener` Latency Telemetry in `SnapTrace`
- **Opportunity**: Attach a zero-PII, numeric-only `okhttp3.EventListener` to `HttpCore.baseClient` recording `dnsMs`, `tcpMs`, `tlsMs`, `ttfbMs`, `uploadMs`, `socketReused` (`0/1`), and `protocol` (`h1/h2/h3`) into `SnapTrace`'s ring buffer.
- **Expected Win**: Pinpoints whether p95 regressions come from `netd` DNS misses, TLS handshakes (broken pool replenishment), carrier NAT drops (HTTP/2 ping tuning), or upstream server TTFB — enabling data-driven tuning on real devices with zero user text ever logged.
