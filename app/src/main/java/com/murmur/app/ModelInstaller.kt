package com.murmur.app

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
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
    data class Status(val running: Boolean = false, val message: String = "")
    val status = MutableStateFlow(Status())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null

    fun cancel() { job?.cancel() }

    fun start(ctx: Context, pack: ModelPack) {
        if (status.value.running) return
        status.value = Status(true, "Connecting…")
        job = scope.launch {
            val tmp = File(ctx.cacheDir, "offline.tar.bz2")
            val stage = File(ctx.filesDir, "model-install")
            try {
                check(ctx.filesDir.usableSpace > 1_800_000_000L) { "Free up at least 1.8 GB and try again." }
                stage.deleteRecursively()
                stage.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" + pack.asset + ".tar.bz2"
                val client = OkHttpClient.Builder().followSslRedirects(false).build()
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    check(response.isSuccessful) { "Download unavailable. Try again later." }
                    response.body!!.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var bytes = 0L
                            while (true) {
                                ensureActive()
                                val size = input.read(buffer)
                                if (size < 0) break
                                bytes += size
                                check(bytes <= 500_000_000) { "Unexpected model size." }
                                output.write(buffer, 0, size)
                                digest.update(buffer, 0, size)
                                status.value = Status(true, "Downloaded " + bytes / 1_000_000 + " MB")
                            }
                        }
                    }
                }
                check(digest.digest().joinToString("") { "%02x".format(it) } == pack.hash) {
                    "Download failed verification. Try again."
                }
                status.value = Status(true, "Unpacking model…")
                val npu = pack == ModelPack.Npu
                val suffix = if (npu) ".bin" else ".int8.onnx"
                val files = mutableSetOf("encoder" + suffix, "decoder" + suffix, "joiner" + suffix, "tokens.txt")
                TarArchiveInputStream(BZip2CompressorInputStream(tmp.inputStream().buffered())).use { tar ->
                    while (files.isNotEmpty()) {
                        ensureActive()
                        val entry = tar.nextEntry ?: break
                        val name = entry.name.substringAfterLast('/')
                        if (!entry.isFile || !files.remove(name)) continue
                        File(stage, name).outputStream().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                ensureActive()
                                val size = tar.read(buffer)
                                if (size < 0) break
                                output.write(buffer, 0, size)
                            }
                        }
                    }
                }
                check(files.isEmpty()) { "Missing model files." }
                if (npu) File(stage, "soc.txt").writeText("SM8850")
                val target = if (npu) Engine.npuDir(ctx) else Engine.modelDir(ctx)
                target.delete() // Only empty directories can be removed.
                check(stage.renameTo(target)) { "Could not install the offline files." }
                status.value = Status(message = "Model installed")
            } catch (_: CancellationException) {
                status.value = Status(message = "Download cancelled")
            } catch (e: Exception) {
                status.value = Status(message = if (e is IllegalStateException) e.message.orEmpty()
                    else "Couldn’t install. Check space and connection, then try again.")
            } finally {
                tmp.delete()
                stage.deleteRecursively()
            }
        }
    }
}
