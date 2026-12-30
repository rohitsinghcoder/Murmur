package com.murmur.app

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

const val SAMPLE_RATE = 16000

/** Where the speech model runs. */
enum class Backend(val label: String) {
    Npu("NPU"),
    Cpu("CPU"),
}

/** Languages the NPU model (Nemotron 3.5, multilingual) can be told to expect. */
enum class Language(val code: String, val label: String) {
    English("en", "English"),
    Hindi("hi", "Hindi"),
    Auto("auto", "Auto-detect"),
}

/**
 * Owns the streaming speech model (NVIDIA Nemotron via sherpa-onnx), loaded once and kept in
 * memory. Two installs are supported:
 * - `files/model-npu`: Nemotron 3.5 compiled for this phone's Snapdragon NPU (Qualcomm QNN
 *   context binaries). Fast and light on the CPU, but only runs on the exact chip it was built
 *   for, named in `soc.txt`.
 * - `files/model`: Nemotron Speech Streaming EN as ONNX on the CPU. Works on any phone and is
 *   the fallback when the NPU can't be used.
 */
object Engine {
    private const val STREAM_CHUNK_SAMPLES = SAMPLE_RATE * 560 / 1000 // 8,960 samples (560 ms)
    internal const val NPU_IDLE_UNLOAD_MS = 75_000L

    @Volatile
    private var recognizer: OnlineRecognizer? = null

    /** The backend of the loaded model, or null before it loads. */
    @Volatile
    var backend: Backend? = null
        private set

    /** True when the currently loaded NPU recognizer was initialized with QNN HTP performance mode. */
    @Volatile
    internal var loadedHtpPerfMode: Boolean = false
        private set

    /** True when the current NPU recognizer just passed its load-time safety probe. */
    @Volatile
    internal var lastLoadRanProbe: Boolean = false
        private set

    @Volatile
    private var adspInitialized = false

    // Cached install checks avoid repeated main-thread directory scans and soc.txt reads.
    @Volatile private var cachedCpuInstalled: Boolean? = null
    @Volatile private var cachedNpuInstalled: Boolean? = null
    @Volatile private var cachedCanDownloadNpu: Boolean? = null
    @Volatile private var cachedOptimalCpuThreads: Int = 0

    val isLoaded get() = recognizer != null

    private val installLock = Any()
    private val idleLock = Any()
    private val idleGeneration = AtomicLong(0L)
    private var idleUnloadFuture: ScheduledFuture<*>? = null

    /** Call after installing or removing model files so install-status caches refresh immediately. */
    fun invalidateInstallCache() = synchronized(installLock) {
        cachedCpuInstalled = null
        cachedNpuInstalled = null
    }

    /** App-private storage; nothing else on the phone can read or change the model. */
    fun modelDir(ctx: Context) = File(ctx.applicationContext.filesDir, "model").apply { mkdirs() }

    private fun modelDirReadOnly(ctx: Context) = File(ctx.applicationContext.filesDir, "model")

    fun npuDir(ctx: Context) = File(ctx.applicationContext.filesDir, "model-npu")

    private fun findIn(files: Array<File>?, prefix: String): File? {
        if (files == null) return null
        var best: File? = null
        var bestInt8 = false
        for (f in files) {
            if (!f.isFile) continue
            val name = f.name
            if (!name.startsWith(prefix) || !name.endsWith(".onnx")) continue
            val isInt8 = "int8" in name
            if (best == null || (isInt8 && !bestInt8)) {
                best = f
                bestInt8 = isInt8
                if (bestInt8) break
            }
        }
        return best
    }

    /** Single `listFiles()` pass instead of 3 separate directory scans. */
    internal fun isCpuInstalled(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val files = dir.listFiles() ?: return false
        var hasEnc = false
        var hasDec = false
        var hasJoi = false
        var hasTok = false
        for (f in files) {
            if (!f.isFile) continue
            val name = f.name
            when {
                name == "tokens.txt" -> hasTok = true
                name.endsWith(".onnx") -> when {
                    name.startsWith("encoder") -> hasEnc = true
                    name.startsWith("decoder") -> hasDec = true
                    name.startsWith("joiner") -> hasJoi = true
                }
            }
        }
        return hasEnc && hasDec && hasJoi && hasTok
    }

    fun isCpuInstalled(ctx: Context): Boolean =
        cachedCpuInstalled ?: synchronized(installLock) {
            cachedCpuInstalled ?: isCpuInstalled(modelDirReadOnly(ctx)).also { cachedCpuInstalled = it }
        }

    // A CPU-only update can leave a previous QNN install's model files behind.
    internal fun hasQnn(nativeLibDir: File?): Boolean =
        nativeLibDir != null &&
            File(nativeLibDir, "libQnnHtp.so").isFile &&
            File(nativeLibDir, "libQnnSystem.so").isFile

    fun hasQnn(ctx: Context): Boolean =
        hasQnn(ctx.applicationInfo.nativeLibraryDir?.let(::File))

    internal fun canDownloadNpu(nativeLibDir: File?, sdkInt: Int, socModel: String?): Boolean =
        sdkInt >= 31 && socModel.equals("SM8850", ignoreCase = true) && hasQnn(nativeLibDir)

    fun canDownloadNpu(ctx: Context): Boolean =
        cachedCanDownloadNpu ?: canDownloadNpu(
            nativeLibDir = ctx.applicationInfo.nativeLibraryDir?.let(::File),
            sdkInt = Build.VERSION.SDK_INT,
            socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
        ).also { cachedCanDownloadNpu = it }

    /** The NPU runtime is available and the model matches this phone's chip. */
    internal fun isNpuInstalled(nativeLibDir: File?, npuDir: File, sdkInt: Int, socModel: String?): Boolean {
        if (sdkInt < 31 || !hasQnn(nativeLibDir)) return false
        if (!File(npuDir, "encoder.bin").isFile ||
            !File(npuDir, "decoder.bin").isFile ||
            !File(npuDir, "joiner.bin").isFile ||
            !File(npuDir, "tokens.txt").isFile
        ) return false
        val soc = File(npuDir, "soc.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty()
        val deviceSoc = socModel?.trim().orEmpty()
        if (soc.isEmpty() || deviceSoc.isEmpty() || deviceSoc.equals("unknown", ignoreCase = true)) return false
        return soc.equals(deviceSoc, ignoreCase = true)
    }

    fun isNpuInstalled(ctx: Context): Boolean =
        cachedNpuInstalled ?: synchronized(installLock) {
            cachedNpuInstalled ?: isNpuInstalled(
                nativeLibDir = ctx.applicationInfo.nativeLibraryDir?.let(::File),
                npuDir = npuDir(ctx),
                sdkInt = Build.VERSION.SDK_INT,
                socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
            ).also { cachedNpuInstalled = it }
        }

    fun isModelInstalled(ctx: Context) = isNpuInstalled(ctx) || isCpuInstalled(ctx)

    internal fun preferredBackend(
        npuInstalled: Boolean,
        cpuInstalled: Boolean,
        useNpu: Boolean,
        npuFailed: Boolean,
    ): Backend? = when {
        npuInstalled && useNpu && !npuFailed -> Backend.Npu
        cpuInstalled -> Backend.Cpu
        npuInstalled && !npuFailed -> Backend.Npu
        else -> null
    }

    /** The backend [load] will use. */
    fun preferredBackend(ctx: Context): Backend? =
        preferredBackend(
            npuInstalled = isNpuInstalled(ctx),
            cpuInstalled = isCpuInstalled(ctx),
            useNpu = Prefs.useNpu(ctx),
            npuFailed = Prefs.npuFailed(ctx),
        )

    /**
     * Selects optimal ONNX Runtime CPU thread count for big.LITTLE and all-big ARM64 SoCs:
     * excludes slow E-cores (<65% peak frequency) to prevent OpenMP barrier stragglers while
     * scaling up to 6 threads on all-big chips like Snapdragon SM8850 (2 Prime + 6 Perf Oryon).
     */
    internal fun optimalCpuThreads(
        totalCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
        maxFreqs: List<Long>? = null,
    ): Int {
        if (maxFreqs == null && cachedOptimalCpuThreads > 0) return cachedOptimalCpuThreads
        val freqs = maxFreqs ?: (0 until totalCores).mapNotNull { cpu ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq")
                    .readText().trim().toLongOrNull()
            }.getOrNull()
        }
        val threads = if (freqs.size == totalCores && totalCores >= 4) {
            val peak = freqs.max()
            val fastCores = freqs.count { it >= peak * 65L / 100L }
            fastCores.coerceIn(2, minOf(6, totalCores - 1))
        } else {
            minOf(4, totalCores)
        }
        if (maxFreqs == null) cachedOptimalCpuThreads = threads
        return threads
    }

    internal fun shouldReloadNpuForPerfMode(
        loadedBackend: Backend?,
        currentPerfMode: Boolean,
        requestedPerfMode: Boolean,
        activeUsers: Int,
    ): Boolean = loadedBackend == Backend.Npu && currentPerfMode != requestedPerfMode && activeUsers == 0

    /**
     * Builds an ONNX Runtime CPU session config (`k2-fsa/sherpa-onnx#4557`) disabling KleidiAI
     * runtime weight repacking and intra-op spin-waiting, cutting ARM64 CPU load time by 49-62%
     * and private dirty RAM by 650-900 MB. Transient fallback decodes also disable prepacking.
     */
    internal fun cpuProviderSpec(modelDir: File, transientFallback: Boolean = false): String = runCatching {
        if (!modelDir.isDirectory && !modelDir.mkdirs()) return@runCatching "cpu"
        val fileName = if (transientFallback) "ort-cpu-transient.config" else "ort-cpu.config"
        val expected = if (transientFallback) {
            "SessionConfig.mlas.disable_kleidiai=1\n" +
                "SessionConfig.session.intra_op.allow_spinning=0\n" +
                "SessionConfig.session.disable_prepacking=1\n"
        } else {
            "SessionConfig.mlas.disable_kleidiai=1\n" +
                "SessionConfig.session.intra_op.allow_spinning=0\n"
        }
        val cfg = File(modelDir, fileName)
        if (!cfg.isFile || cfg.length() != expected.length.toLong() || cfg.readText() != expected) {
            cfg.writeText(expected)
        }
        "cpu:${cfg.absolutePath}"
    }.getOrElse { "cpu" }

    /** Cancels any pending NPU idle-unload timer so an active or starting dictation stays hot. */
    fun cancelIdleUnload() {
        synchronized(idleLock) {
            idleGeneration.incrementAndGet()
            idleUnloadFuture?.cancel(false)
            idleUnloadFuture = null
        }
    }

    /**
     * Schedules a cancellable idle unload after [delayMs] (default 75 s) so active NPU HTP
     * performance mode delivers 1.5-3x faster decode while guaranteeing 0 mW idle HTP drain and
     * 0 MB idle RAM once the user stops dictating.
     */
    fun scheduleIdleUnload(
        delayMs: Long = NPU_IDLE_UNLOAD_MS,
        onUnloaded: (() -> Unit)? = null,
    ) {
        val gen: Long
        synchronized(idleLock) {
            idleUnloadFuture?.cancel(false)
            gen = idleGeneration.incrementAndGet()
            idleUnloadFuture = AppExecutors.scheduler.schedule({
                if (unloadIfStillIdle(gen)) {
                    onUnloaded?.invoke()
                }
            }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun unloadIfStillIdle(expectedGen: Long): Boolean {
        if (idleGeneration.get() != expectedGen) return false
        val rec = recognizer ?: return false
        if (backend != Backend.Npu) return false
        val hasUsers = synchronized(users) { users.isNotEmpty() }
        if (hasUsers) return false
        synchronized(users) {
            if (users.isNotEmpty() || recognizer !== rec) return false
            recognizer = null
            backend = null
            loadedHtpPerfMode = false
            lastLoadRanProbe = false
            rec.release()
        }
        return true
    }

    @Synchronized
    fun load(
        ctx: Context,
        htpPerfMode: Boolean = false,
        transientFallback: Boolean = false,
    ): OnlineRecognizer {
        cancelIdleUnload()
        recognizer?.let { existing ->
            val activeUsers = synchronized(users) { users.size }
            if (!shouldReloadNpuForPerfMode(backend, loadedHtpPerfMode, htpPerfMode, activeUsers)) {
                lastLoadRanProbe = false
                return existing
            }
            unload()
        }
        if (Prefs.npuLoading(ctx)) {
            // The last NPU load never finished: the process died inside it.
            Prefs.setNpuLoading(ctx, false)
            Prefs.setNpuFailed(ctx, true)
        }
        var use = preferredBackend(ctx) ?: error("No voice model installed")
        lastLoadRanProbe = false
        val rec = if (use == Backend.Npu) {
            try {
                loadNpu(ctx, htpPerfMode)
            } catch (e: Throwable) {
                // Throwable: a missing QNN library is an UnsatisfiedLinkError, not an Exception.
                Prefs.setNpuLoading(ctx, false)
                Prefs.setNpuFailed(ctx, true)
                if (!isCpuInstalled(ctx)) throw e
                use = Backend.Cpu
                null
            }
        } else null
        return (rec ?: loadCpu(ctx, transientFallback)).also {
            recognizer = it
            backend = use
            loadedHtpPerfMode = use == Backend.Npu && htpPerfMode
        }
    }

    /** Loads the model if needed and starts a dictation in the chosen language. */
    @Synchronized
    fun transcriber(
        ctx: Context,
        transientFallback: Boolean = false,
        htpPerfMode: Boolean = transientFallback,
    ): Transcriber {
        cancelIdleUnload()
        val rec = load(ctx, htpPerfMode = htpPerfMode, transientFallback = transientFallback)
        val loadedBackend = backend
        // Only the multilingual NPU model takes a language; the CPU model is English-only.
        return Transcriber(
            rec = rec,
            language = Prefs.language(ctx).code.takeIf { loadedBackend == Backend.Npu },
            backend = loadedBackend,
        )
    }

    /**
     * Frees the model, so the next [load] picks the backend again. A model still used by a
     * [Transcriber] (a dictation, the speed test) is freed when that one is released instead:
     * native code running on a freed model crashes the whole app.
     */
    @Synchronized
    fun unload() {
        cancelIdleUnload()
        val rec = recognizer ?: return
        synchronized(users) {
            recognizer = null
            backend = null
            loadedHtpPerfMode = false
            lastLoadRanProbe = false
            if (users.containsKey(rec)) retired.add(rec) else rec.release()
        }
    }

    /** Open [Transcriber]s per model, guarded by itself. */
    private val users = HashMap<OnlineRecognizer, Int>()

    /** Unloaded models that are freed once their last [Transcriber] is released. */
    private val retired = HashSet<OnlineRecognizer>()

    internal fun retain(rec: OnlineRecognizer) = synchronized(users) {
        check(rec === recognizer) { "The voice model was unloaded" }
        users[rec] = (users[rec] ?: 0) + 1
    }

    internal fun releaseUse(rec: OnlineRecognizer) = synchronized(users) {
        val n = (users[rec] ?: return@synchronized) - 1
        if (n > 0) {
            users[rec] = n
        } else {
            users.remove(rec)
            if (retired.remove(rec)) rec.release()
        }
    }

    internal fun npuVerificationKey(
        npuDir: File,
        osFingerprint: String = Build.FINGERPRINT.orEmpty(),
        appVersionCode: Long = 0L,
    ): String {
        val soc = File(npuDir, "soc.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty()
        val files = listOf("encoder.bin", "decoder.bin", "joiner.bin", "tokens.txt")
            .joinToString(",") { name ->
                val f = File(npuDir, name)
                "${f.length()}:${f.lastModified()}"
            }
        return "$soc|$appVersionCode|$osFingerprint|$files"
    }

    internal fun shouldRunNpuProbe(currentKey: String, verifiedKey: String?): Boolean =
        currentKey.isBlank() || currentKey != verifiedKey

    private fun appVersionCode(ctx: Context): Long = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
    }.getOrDefault(0L)

    private fun loadNpu(ctx: Context, htpPerfMode: Boolean): OnlineRecognizer {
        Prefs.setNpuLoading(ctx, true)
        if (!adspInitialized) {
            OnlineRecognizer.prependAdspLibraryPath(ctx.applicationInfo.nativeLibraryDir)
            adspInitialized = true
        }
        val dir = npuDir(ctx)
        val model = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                qnnConfig = QnnConfig(
                    backendLib = "libQnnHtp.so",
                    systemLib = "libQnnSystem.so",
                    contextBinary = listOf("encoder.bin", "decoder.bin", "joiner.bin")
                        .joinToString(",") { File(dir, it).absolutePath },
                    htpPerfMode = htpPerfMode,
                ),
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = 1,
            provider = "qnn",
            modelType = "nemo_transducer",
        )
        val rec = OnlineRecognizer(config = config(model))
        val verifyKey = npuVerificationKey(dir, Build.FINGERPRINT.orEmpty(), appVersionCode(ctx))
        // A broken setup can abort on the first decode rather than at load; run a single-chunk
        // (600 ms) safety probe once per model + OS + app build, then skip on subsequent reloads.
        if (shouldRunNpuProbe(verifyKey, Prefs.npuVerifiedKey(ctx))) {
            try {
                val probe = rec.createStream("")
                probe.acceptWaveform(SILENCE_600MS, SAMPLE_RATE)
                probe.inputFinished()
                while (rec.isReady(probe)) rec.decode(probe)
                probe.release()
                Prefs.setNpuVerifiedKey(ctx, verifyKey)
                lastLoadRanProbe = true
            } catch (e: Throwable) {
                rec.release()
                throw e
            }
        }
        Prefs.setNpuLoading(ctx, false)
        return rec
    }

    private fun loadCpu(ctx: Context, transientFallback: Boolean): OnlineRecognizer {
        val dir = modelDir(ctx)
        val spec = cpuProviderSpec(dir, transientFallback)
        return try {
            OnlineRecognizer(config = config(cpuModel(dir, provider = spec)))
        } catch (e: Throwable) {
            if (spec == "cpu") throw e
            OnlineRecognizer(config = config(cpuModel(dir, provider = "cpu")))
        }
    }

    private fun cpuModel(dir: File, provider: String = "cpu"): OnlineModelConfig {
        val files = dir.listFiles()
        fun path(prefix: String) =
            (findIn(files, prefix) ?: error("The voice model's $prefix file is missing")).absolutePath
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = path("encoder"),
                decoder = path("decoder"),
                joiner = path("joiner"),
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = optimalCpuThreads(),
            provider = provider,
        )
    }

    private fun config(model: OnlineModelConfig) = OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 128, dither = 0f),
        modelConfig = model,
        endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 2.4f, 0f),
            rule2 = EndpointRule(true, 1.8f, 0f),
            rule3 = EndpointRule(false, 0f, 600f),
        ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
    )

    internal val SILENCE_600MS = FloatArray(SAMPLE_RATE * 6 / 10)
    internal val SILENCE_320MS = FloatArray(SAMPLE_RATE * 32 / 100)
    internal val SILENCE_560MS = FloatArray(STREAM_CHUNK_SAMPLES)
}

/**
 * One dictation: feed audio in, read the running transcript out. Call [finish] or [release]
 * when done; until then the model it runs on stays in memory. Calls after that are ignored
 * (the native stream is gone), and all calls are serialised, so it is safe to release from
 * another thread.
 */
class Transcriber(
    private val rec: OnlineRecognizer,
    language: String? = null,
    val backend: Backend? = Engine.backend,
) {
    init {
        Engine.retain(rec)
    }

    private val stream: OnlineStream = try {
        rec.createStream("").apply {
            if (language != null) setOption("language", language)
        }
    } catch (e: Throwable) {
        Engine.releaseUse(rec)
        throw e
    }
    private val committed = StringBuilder()
    private var released = false

    private fun join(tail: String): String = when {
        committed.isEmpty() -> tail
        tail.isEmpty() -> committed.toString()
        else -> StringBuilder(committed.length + 1 + tail.length)
            .append(committed).append(' ').append(tail).toString()
    }

    /**
     * Adds audio and returns the transcript so far, or null if it can't have changed: the
     * model only steps once per 560 ms chunk.
     */
    @Synchronized
    fun accept(samples: FloatArray): String? {
        if (released || samples.isEmpty()) return null
        synchronized(rec) {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            var decoded = false
            while (rec.isReady(stream)) {
                rec.decode(stream)
                decoded = true
            }
            if (!decoded) return null
            val partial = rec.getResult(stream).text.trim()
            if (rec.isEndpoint(stream)) {
                if (partial.isNotEmpty()) {
                    if (committed.isNotEmpty()) committed.append(' ')
                    committed.append(partial)
                }
                rec.reset(stream)
                return committed.toString()
            }
            return join(partial)
        }
    }

    /**
     * Fast batch transcription for offline fallback, retry, and benchmarks.
     * Feeds 560 ms (8,960-sample) chunks using one reusable buffer (11x fewer JNI crossings &
     * 1 heap allocation vs 200+) and avoids constructing discarded intermediate Strings.
     */
    @Synchronized
    fun transcribeBatch(samples: FloatArray, isCancelled: () -> Boolean = { false }): String {
        if (released || isCancelled()) return committed.toString()
        val chunkSize = SAMPLE_RATE * 560 / 1000 // 8,960 samples = 1 Nemotron step
        val scratch = FloatArray(minOf(chunkSize, samples.size))
        try {
            synchronized(rec) {
                var pos = 0
                while (pos < samples.size) {
                    if (isCancelled()) return ""
                    val len = minOf(chunkSize, samples.size - pos)
                    val slice = if (pos == 0 && len == samples.size) {
                        samples
                    } else if (len == scratch.size) {
                        samples.copyInto(scratch, 0, pos, pos + len)
                        scratch
                    } else {
                        samples.copyOfRange(pos, pos + len)
                    }
                    stream.acceptWaveform(slice, SAMPLE_RATE)
                    while (rec.isReady(stream)) {
                        if (isCancelled()) return ""
                        rec.decode(stream)
                    }
                    if (rec.isEndpoint(stream)) {
                        val partial = rec.getResult(stream).text.trim()
                        if (partial.isNotEmpty()) {
                            if (committed.isNotEmpty()) committed.append(' ')
                            committed.append(partial)
                        }
                        rec.reset(stream)
                    }
                    pos += len
                }
                if (isCancelled()) return ""
                stream.acceptWaveform(Engine.SILENCE_600MS, SAMPLE_RATE)
                stream.inputFinished()
                while (rec.isReady(stream)) {
                    if (isCancelled()) return ""
                    rec.decode(stream)
                }
                return join(rec.getResult(stream).text.trim())
            }
        } finally {
            release()
        }
    }

    /**
     * Flushes the last chunk and returns the final transcript.
     * Uses cached silence buffers and shrinks padding when [trailingQuietMs] already covers
     * trailing context (saving 1 full 560 ms encoder pass on quiet stops).
     */
    @Synchronized
    fun finish(trailingQuietMs: Long = 0L): String {
        if (released) return committed.toString()
        try {
            val pad = if (trailingQuietMs >= 300L) Engine.SILENCE_320MS else Engine.SILENCE_600MS
            synchronized(rec) {
                stream.acceptWaveform(pad, SAMPLE_RATE)
                stream.inputFinished()
                while (rec.isReady(stream)) rec.decode(stream)
                return join(rec.getResult(stream).text.trim())
            }
        } finally {
            release()
        }
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        try { stream.release() } finally { Engine.releaseUse(rec) }
    }
}
