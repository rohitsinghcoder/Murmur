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
    @Volatile
    private var recognizer: OnlineRecognizer? = null

    /** The backend of the loaded model, or null before it loads. */
    @Volatile
    var backend: Backend? = null
        private set

    val isLoaded get() = recognizer != null

    /** App-private storage; nothing else on the phone can read or change the model. */
    fun modelDir(ctx: Context) = File(ctx.filesDir, "model").apply { mkdirs() }

    fun npuDir(ctx: Context) = File(ctx.filesDir, "model-npu")

    private fun find(dir: File, prefix: String): File? =
        dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".onnx") }
            ?.minByOrNull { if ("int8" in it.name) 0 else 1 }

    internal fun isCpuInstalled(dir: File): Boolean =
        listOf("encoder", "decoder", "joiner").all { find(dir, it) != null } &&
            File(dir, "tokens.txt").isFile

    fun isCpuInstalled(ctx: Context): Boolean = isCpuInstalled(modelDir(ctx))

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
        canDownloadNpu(
            nativeLibDir = ctx.applicationInfo.nativeLibraryDir?.let(::File),
            sdkInt = Build.VERSION.SDK_INT,
            socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
        )

    /** The NPU runtime is available and the model matches this phone's chip. */
    internal fun isNpuInstalled(nativeLibDir: File?, npuDir: File, sdkInt: Int, socModel: String?): Boolean {
        if (sdkInt < 31 || !hasQnn(nativeLibDir)) return false
        val files = listOf("encoder.bin", "decoder.bin", "joiner.bin", "tokens.txt")
        if (!files.all { File(npuDir, it).isFile }) return false
        val soc = File(npuDir, "soc.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty()
        val deviceSoc = socModel?.trim().orEmpty()
        if (soc.isEmpty() || deviceSoc.isEmpty() || deviceSoc.equals("unknown", ignoreCase = true)) return false
        return soc.equals(deviceSoc, ignoreCase = true)
    }

    fun isNpuInstalled(ctx: Context): Boolean =
        isNpuInstalled(
            nativeLibDir = ctx.applicationInfo.nativeLibraryDir?.let(::File),
            npuDir = npuDir(ctx),
            sdkInt = Build.VERSION.SDK_INT,
            socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
        )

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

    @Synchronized
    fun load(ctx: Context): OnlineRecognizer {
        recognizer?.let { return it }
        if (Prefs.npuLoading(ctx)) {
            // The last NPU load never finished: the process died inside it.
            Prefs.setNpuLoading(ctx, false)
            Prefs.setNpuFailed(ctx, true)
        }
        var use = preferredBackend(ctx) ?: error("No voice model installed")
        val rec = if (use == Backend.Npu) {
            try {
                loadNpu(ctx)
            } catch (e: Throwable) {
                // Throwable: a missing QNN library is an UnsatisfiedLinkError, not an Exception.
                Prefs.setNpuLoading(ctx, false)
                Prefs.setNpuFailed(ctx, true)
                if (!isCpuInstalled(ctx)) throw e
                use = Backend.Cpu
                null
            }
        } else null
        return (rec ?: OnlineRecognizer(config = config(cpuModel(ctx)))).also {
            recognizer = it
            backend = use
        }
    }

    /** Loads the model if needed and starts a dictation in the chosen language. */
    @Synchronized
    fun transcriber(ctx: Context): Transcriber {
        val rec = load(ctx)
        // Only the multilingual NPU model takes a language; the CPU model is English-only.
        return Transcriber(rec, Prefs.language(ctx).code.takeIf { backend == Backend.Npu })
    }

    /**
     * Frees the model, so the next [load] picks the backend again. A model still used by a
     * [Transcriber] (a dictation, the speed test) is freed when that one is released instead:
     * native code running on a freed model crashes the whole app.
     */
    @Synchronized
    fun unload() {
        val rec = recognizer ?: return
        synchronized(users) {
            recognizer = null
            backend = null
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
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrDefault(0L)

    private fun loadNpu(ctx: Context): OnlineRecognizer {
        // A broken NPU setup aborts the whole process inside native code rather than throwing,
        // so remember that a load is in progress: if it never finishes, the next start uses
        // the CPU instead of crashing again.
        Prefs.setNpuLoading(ctx, true)
        // The NPU half of Qualcomm's runtime (libQnnHtpV81Skel.so) is loaded by the DSP, which
        // looks for it on ADSP_LIBRARY_PATH; it ships in the APK's native library folder.
        OnlineRecognizer.prependAdspLibraryPath(ctx.applicationInfo.nativeLibraryDir)
        val dir = npuDir(ctx)
        val model = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                qnnConfig = QnnConfig(
                    backendLib = "libQnnHtp.so",
                    systemLib = "libQnnSystem.so",
                    contextBinary = listOf("encoder.bin", "decoder.bin", "joiner.bin")
                        .joinToString(",") { File(dir, it).absolutePath },
                ),
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = 1,
            provider = "qnn",
            modelType = "nemo_transducer",
        )
        val rec = OnlineRecognizer(config = config(model))
        val verifyKey = npuVerificationKey(dir, Build.FINGERPRINT.orEmpty(), appVersionCode(ctx))
        // A broken setup can abort on the first decode rather than at load; run the 1-second
        // safety probe once per model + OS + app build, then skip it on subsequent reloads.
        if (shouldRunNpuProbe(verifyKey, Prefs.npuVerifiedKey(ctx))) {
            try {
                val probe = rec.createStream("")
                probe.acceptWaveform(FloatArray(SAMPLE_RATE), SAMPLE_RATE)
                probe.inputFinished()
                while (rec.isReady(probe)) rec.decode(probe)
                probe.release()
                Prefs.setNpuVerifiedKey(ctx, verifyKey)
            } catch (e: Throwable) {
                rec.release()
                throw e
            }
        }
        Prefs.setNpuLoading(ctx, false)
        return rec
    }

    private fun cpuModel(ctx: Context): OnlineModelConfig {
        val dir = modelDir(ctx)
        fun path(prefix: String) =
            (find(dir, prefix) ?: error("The voice model's $prefix file is missing")).absolutePath
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = path("encoder"),
                decoder = path("decoder"),
                joiner = path("joiner"),
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = 4,
            provider = "cpu",
        )
    }

    private fun config(model: OnlineModelConfig) = OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 128, dither = 0f),
        modelConfig = model,
        // Split long dictation into segments at natural pauses, which keeps the text read
        // back after each step short. The user still decides when dictation ends. Every rule
        // is live (the first argument only says whether speech must come first), so the
        // length cap is set far beyond a dictation: it cut segments mid-word at 30 s.
        endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 2.4f, 0f),
            rule2 = EndpointRule(true, 1.8f, 0f),
            rule3 = EndpointRule(false, 0f, 600f),
        ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
    )
}

/**
 * One dictation: feed audio in, read the running transcript out. Call [finish] or [release]
 * when done; until then the model it runs on stays in memory. Calls after that are ignored
 * (the native stream is gone), and all calls are serialised, so it is safe to release from
 * another thread.
 */
class Transcriber(private val rec: OnlineRecognizer, language: String? = null) {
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

    private fun join(tail: String) =
        listOf(committed.toString(), tail).filter { it.isNotBlank() }.joinToString(" ")

    /**
     * Adds audio and returns the transcript so far, or null if it can't have changed: the
     * model only steps once per 560 ms chunk, while audio arrives every 50 ms.
     */
    @Synchronized
    fun accept(samples: FloatArray): String? {
        if (released) return null
        // Serialize native decodes across callers (e.g. dictation + speed test).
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

    /** Flushes the last chunk and returns the final transcript. */
    @Synchronized
    fun finish(): String {
        if (released) return committed.toString()
        try {
            // Silence padding lets the streaming encoder emit the final words.
            synchronized(rec) {
                stream.acceptWaveform(FloatArray(SAMPLE_RATE * 8 / 10), SAMPLE_RATE)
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
        stream.release()
        Engine.releaseUse(rec)
    }
}
