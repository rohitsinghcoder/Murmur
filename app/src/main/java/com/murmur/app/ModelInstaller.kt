package com.murmur.app

import android.content.Context
import android.os.StatFs
import android.os.storage.StorageManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

internal enum class ModelPack(val label: String, val asset: String, val hash: String) {
    Npu("Snapdragon · 443 MB",
        "asr-models-qnn-binary-3/sherpa-onnx-qnn-SM8850-binary-nemotron-3.5-asr-streaming-0.6b-560ms",
        "feb72d6576e2e61b1755abc794026093c978b47bfb20516c494452569a423b31"),
    Cpu("English CPU · 464 MB",
        "asr-models/sherpa-onnx-nemotron-speech-streaming-en-0.6b-560ms-int8-2026-04-25",
        "78e2b79fcf7271553a74402a76b771b09ea40117a39566a79f52235b23db6358")
}

internal object ModelInstaller {
    private const val MIN_FREE_SPACE_BYTES = 1_800_000_000L
    private const val MAX_ARCHIVE_BYTES = 500_000_000L
    private const val MAX_EXTRACTED_BYTES = 950_000_000L
    private const val STREAM_BUF_BYTES = 256 * 1024
    private const val WRITE_BUF_BYTES = 512 * 1024

    // Shared singleton client prevents per-download thread/connection pool leaks.
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .followSslRedirects(false)
            .build()
    }

    data class Status(val running: Boolean = false, val message: String = "")

    internal class InstallRunner(
        private val scope: CoroutineScope,
        val status: MutableStateFlow<Status> = MutableStateFlow(Status()),
    ) {
        private val lock = Any()
        private var job: Job? = null
        @Volatile private var activeCall: Call? = null

        internal fun attachCall(call: Call?) {
            activeCall = call
        }

        fun cancel() {
            val current = synchronized(lock) { job }
            activeCall?.cancel()
            current?.cancel()
        }

        fun start(run: (checkActive: () -> Unit, onStatus: (Status) -> Unit) -> Status): Boolean {
            val launched: Job
            synchronized(lock) {
                if (status.value.running) return false
                status.value = Status(true, "Connecting…")
                lateinit var created: Job
                created = scope.launch(start = CoroutineStart.LAZY) {
                    val finalStatus = try {
                        run(
                            { coroutineContext.ensureActive() },
                            { update ->
                                synchronized(lock) {
                                    if (job === created && coroutineContext.isActive) status.value = update
                                }
                            },
                        )
                    } finally {
                        activeCall = null
                    }
                    synchronized(lock) {
                        if (job === created) {
                            status.value = finalStatus
                            job = null
                        }
                    }
                }
                launched = created
                job = launched
                launched.invokeOnCompletion { cause ->
                    activeCall?.cancel()
                    synchronized(lock) {
                        if (job === launched) {
                            if (status.value.running) {
                                status.value = Status(
                                    running = false,
                                    message = if (cause is CancellationException) "Download cancelled"
                                    else "Couldn’t install. Check space and connection, then try again.",
                                )
                            }
                            job = null
                        }
                    }
                }
            }
            launched.start()
            return true
        }
    }

    private val runner = InstallRunner(CoroutineScope(Dispatchers.IO + SupervisorJob()))
    val status = runner.status

    fun cancel() = runner.cancel()

    private fun availableStorageBytes(ctx: Context, dir: File, requiredBytes: Long): Long {
        // Avoid evicting other apps' caches via allocateBytes() when plenty of free space exists.
        val statBytes = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(0L)
        if (statBytes > requiredBytes) return statBytes
        val storage = ctx.getSystemService(StorageManager::class.java)
        if (storage != null) {
            val allocatable = runCatching {
                val uuid = storage.getUuidForPath(dir)
                val bytes = storage.getAllocatableBytes(uuid)
                if (bytes >= requiredBytes) {
                    runCatching { storage.allocateBytes(uuid, requiredBytes) }
                }
                bytes
            }.getOrNull()
            if (allocatable != null) return allocatable
        }
        return statBytes
    }

    /**
     * Atomically moves [stage] into [target]. If [target] already contains files (for example
     * a previous install or partial directory), moves it to a sibling backup first and restores
     * it if moving [stage] into place fails.
     */
    internal fun swapDirectory(stage: File, target: File): Boolean {
        if (!target.exists()) return stage.renameTo(target)
        if (target.isDirectory && target.list().isNullOrEmpty()) {
            return target.delete() && stage.renameTo(target)
        }
        val backup = File(target.parentFile, "${target.name}-backup")
        if (backup.exists() && !backup.deleteRecursively()) return false
        if (!target.renameTo(backup)) return false
        if (stage.renameTo(target)) {
            backup.deleteRecursively()
            return true
        }
        backup.renameTo(target)
        return false
    }

    /**
     * Wraps the raw download stream to compute SHA-256, enforce [maxArchiveBytes], check cancellation,
     * and throttle status updates to 1 MB steps while streaming directly into BZip2 + Tar unpack
     * (eliminating ~928 MB of intermediate cache write + read I/O and overlapping unpack with download).
     */
    private class DigestCountingInputStream(
        input: InputStream,
        private val digest: MessageDigest,
        private val maxArchiveBytes: Long,
        private val checkActive: () -> Unit,
        private val onStatus: (Status) -> Unit,
    ) : FilterInputStream(input) {
        var bytesRead = 0L
            private set
        private var lastReportedMb = -1L

        private fun account(n: Int) {
            if (n <= 0) return
            bytesRead += n
            check(bytesRead <= maxArchiveBytes) { "Unexpected model size." }
            val mb = bytesRead / 1_000_000L
            if (mb != lastReportedMb) {
                lastReportedMb = mb
                onStatus(Status(true, "Downloaded $mb MB"))
            }
        }

        override fun read(): Int {
            checkActive()
            val b = `in`.read()
            if (b >= 0) {
                digest.update(b.toByte())
                account(1)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkActive()
            val n = `in`.read(b, off, len)
            if (n > 0) {
                digest.update(b, off, n)
                account(n)
            }
            return n
        }
    }

    /**
     * Downloads, verifies, unpacks, and commits [pack] in a single streaming pass without touching
     * [target] until the full-archive SHA-256 digest and all required files are verified in [stage].
     */
    internal fun installPack(
        pack: ModelPack,
        tmp: File,
        stage: File,
        target: File,
        availableSpaceBytes: () -> Long,
        openDownload: (String) -> InputStream,
        onStatus: (Status) -> Unit = {},
        checkActive: () -> Unit = {},
        expectedHash: String = pack.hash,
        minSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
        maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
    ): Status {
        return try {
            check(availableSpaceBytes() > minSpaceBytes) { "Free up at least 1.8 GB and try again." }
            stage.deleteRecursively()
            check(stage.mkdirs()) { "Could not prepare offline storage." }
            val digest = MessageDigest.getInstance("SHA-256")
            val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" + pack.asset + ".tar.bz2"
            val npu = pack == ModelPack.Npu
            val suffix = if (npu) ".bin" else ".int8.onnx"
            val files = mutableSetOf("encoder" + suffix, "decoder" + suffix, "joiner" + suffix, "tokens.txt")
            val copyBuf = ByteArray(STREAM_BUF_BYTES)
            var extractedBytes = 0L

            openDownload(url).use { rawIn ->
                val countingIn = DigestCountingInputStream(
                    input = rawIn,
                    digest = digest,
                    maxArchiveBytes = maxArchiveBytes,
                    checkActive = checkActive,
                    onStatus = onStatus,
                )
                val bufferedIn = BufferedInputStream(countingIn, STREAM_BUF_BYTES)
                val bz2In = BZip2CompressorInputStream(bufferedIn, true)
                val tar = TarArchiveInputStream(bz2In)
                while (files.isNotEmpty()) {
                    checkActive()
                    val entry = tar.nextEntry ?: break
                    val name = entry.name.substringAfterLast('/')
                    if (!entry.isFile || !files.remove(name)) continue
                    BufferedOutputStream(File(stage, name).outputStream(), WRITE_BUF_BYTES).use { output ->
                        while (true) {
                            checkActive()
                            val size = tar.read(copyBuf)
                            if (size < 0) break
                            extractedBytes += size
                            check(extractedBytes <= MAX_EXTRACTED_BYTES) { "Unexpected model size." }
                            output.write(copyBuf, 0, size)
                        }
                    }
                }
                // Drain remaining compressed bytes to true EOF so SHA-256 hashes the entire archive.
                onStatus(Status(true, "Verifying model…"))
                while (countingIn.read(copyBuf) >= 0) {
                    // checkActive() & digest.update() run inside countingIn.read().
                }
            }

            check(digest.digest().joinToString("") { "%02x".format(it) } == expectedHash) {
                "Download failed verification. Try again."
            }
            check(files.isEmpty()) { "Missing model files." }
            if (npu) File(stage, "soc.txt").writeText("SM8850")
            checkActive()
            check(swapDirectory(stage, target)) { "Could not install the offline files." }
            Engine.invalidateInstallCache()
            Status(message = "Model installed")
        } catch (_: CancellationException) {
            Status(message = "Download cancelled")
        } catch (e: Exception) {
            Status(message = if (e is IllegalStateException) e.message.orEmpty()
                else "Couldn’t install. Check space and connection, then try again.")
        } finally {
            tmp.delete()
            stage.deleteRecursively()
        }
    }

    fun start(ctx: Context, pack: ModelPack) {
        val appCtx = ctx.applicationContext
        runner.start { checkActive, onStatus ->
            val tmp = File(appCtx.cacheDir, "offline.tar.bz2")
            val stage = File(appCtx.filesDir, "model-install")
            val target = if (pack == ModelPack.Npu) Engine.npuDir(appCtx) else Engine.modelDir(appCtx)
            val result = installPack(
                pack = pack,
                tmp = tmp,
                stage = stage,
                target = target,
                availableSpaceBytes = { availableStorageBytes(appCtx, appCtx.filesDir, MIN_FREE_SPACE_BYTES) },
                openDownload = { url ->
                    val call = httpClient.newCall(Request.Builder().url(url).build())
                    runner.attachCall(call)
                    checkActive()
                    val response = call.execute()
                    if (!response.isSuccessful) {
                        response.close()
                        error("Download unavailable. Try again later.")
                    }
                    val body = response.body ?: run {
                        response.close()
                        error("Download unavailable. Try again later.")
                    }
                    body.byteStream()
                },
                onStatus = onStatus,
                checkActive = checkActive,
            )
            if (result.message == "Model installed") {
                DictationService.instance?.reloadModel()
            }
            result
        }
    }
}
