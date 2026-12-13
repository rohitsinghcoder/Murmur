package com.murmur.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

class ModelInstallerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildTarBz2(entries: Map<String, ByteArray>): ByteArray {
        val raw = ByteArrayOutputStream()
        BZip2CompressorOutputStream(raw).use { bz2 ->
            TarArchiveOutputStream(bz2).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, bytes) in entries) {
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        return raw.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun validCpuArchive(prefix: String = "model-dir/"): ByteArray = buildTarBz2(
        mapOf(
            "${prefix}encoder.int8.onnx" to "new-encoder".toByteArray(),
            "${prefix}decoder.int8.onnx" to "new-decoder".toByteArray(),
            "${prefix}joiner.int8.onnx" to "new-joiner".toByteArray(),
            "${prefix}tokens.txt" to "new-tokens".toByteArray(),
        )
    )

    private fun seedExistingCpuModel(dir: File): File = dir.apply {
        mkdirs()
        File(this, "encoder.int8.onnx").writeText("existing-encoder")
        File(this, "decoder.int8.onnx").writeText("existing-decoder")
        File(this, "joiner.int8.onnx").writeText("existing-joiner")
        File(this, "tokens.txt").writeText("existing-tokens")
    }

    @Test
    fun installsVerifiedCpuArchiveIntoEmptyExistingTargetDirectory() {
        val archive = validCpuArchive()
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        // Engine.modelDir(ctx) pre-creates an empty target folder before installation.
        val target = File(tmp.root, "model").apply { mkdirs() }

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            expectedHash = sha256(archive),
        )

        assertFalse(result.running)
        assertEquals("Model installed", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("new-encoder", File(target, "encoder.int8.onnx").readText())
        assertFalse(File(target, "soc.txt").exists())
        assertFalse(cache.exists())
        assertFalse(stage.exists())
    }

    @Test
    fun installsVerifiedNpuArchiveWithSocFile() {
        val archive = buildTarBz2(
            mapOf(
                "npu/encoder.bin" to "bin-enc".toByteArray(),
                "npu/decoder.bin" to "bin-dec".toByteArray(),
                "npu/joiner.bin" to "bin-joi".toByteArray(),
                "npu/tokens.txt" to "bin-tok".toByteArray(),
            )
        )
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = File(tmp.root, "model-npu")
        val qnnLibs = File(tmp.root, "libs").apply {
            mkdirs()
            File(this, "libQnnHtp.so").writeText("so")
            File(this, "libQnnSystem.so").writeText("so")
        }

        val result = ModelInstaller.installPack(
            pack = ModelPack.Npu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            expectedHash = sha256(archive),
        )

        assertEquals("Model installed", result.message)
        assertEquals("SM8850", File(target, "soc.txt").readText())
        assertTrue(Engine.isNpuInstalled(qnnLibs, target, sdkInt = 36, socModel = "SM8850"))
    }

    @Test
    fun preservesValidExistingModelWhenDownloadIsCancelled() {
        val archive = validCpuArchive()
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = seedExistingCpuModel(File(tmp.root, "model"))
        var checks = 0

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            checkActive = {
                checks++
                if (checks == 2) throw CancellationException("User cancelled")
            },
            expectedHash = sha256(archive),
        )

        assertFalse(result.running)
        assertEquals("Download cancelled", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-encoder", File(target, "encoder.int8.onnx").readText())
        assertEquals("existing-tokens", File(target, "tokens.txt").readText())
        assertFalse(cache.exists())
        assertFalse(stage.exists())
    }

    @Test
    fun preservesValidExistingModelWhenVerificationFails() {
        val archive = validCpuArchive()
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = seedExistingCpuModel(File(tmp.root, "model"))

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            expectedHash = "0".repeat(64),
        )

        assertFalse(result.running)
        assertEquals("Download failed verification. Try again.", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-encoder", File(target, "encoder.int8.onnx").readText())
        assertFalse(cache.exists())
        assertFalse(stage.exists())
    }

    @Test
    fun preservesValidExistingModelWhenArchiveMissesRequiredFiles() {
        val incomplete = buildTarBz2(
            mapOf(
                "model/encoder.int8.onnx" to "enc".toByteArray(),
                "model/decoder.int8.onnx" to "dec".toByteArray(),
                "model/tokens.txt" to "tok".toByteArray(),
            )
        )
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = seedExistingCpuModel(File(tmp.root, "model"))

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(incomplete) },
            expectedHash = sha256(incomplete),
        )

        assertEquals("Missing model files.", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-joiner", File(target, "joiner.int8.onnx").readText())
        assertFalse(stage.exists())
    }

    @Test
    fun preservesExistingModelAndSkipsNetworkWhenSpaceIsLow() {
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = seedExistingCpuModel(File(tmp.root, "model"))
        var opened = false

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 500_000_000L },
            openDownload = {
                opened = true
                ByteArrayInputStream(ByteArray(0))
            },
        )

        assertFalse(opened)
        assertEquals("Free up at least 1.8 GB and try again.", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-encoder", File(target, "encoder.int8.onnx").readText())
    }

    @Test
    fun replacesNonEmptyPartialTargetAndIgnoresUnexpectedTarEntries() {
        val archive = buildTarBz2(
            mapOf(
                "../../escape.txt" to "nope".toByteArray(),
                "model/encoder.int8.onnx" to "fresh-enc".toByteArray(),
                "model/decoder.int8.onnx" to "fresh-dec".toByteArray(),
                "model/joiner.int8.onnx" to "fresh-joi".toByteArray(),
                "model/tokens.txt" to "fresh-tok".toByteArray(),
            )
        )
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = File(tmp.root, "model").apply {
            mkdirs()
            File(this, "stale-partial.tmp").writeText("corrupt")
        }

        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            expectedHash = sha256(archive),
        )

        assertEquals("Model installed", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("fresh-enc", File(target, "encoder.int8.onnx").readText())
        assertFalse(File(target, "stale-partial.tmp").exists())
        assertFalse(File(tmp.root, "model-backup").exists())
        assertFalse(File(tmp.root, "escape.txt").exists())
    }

    @Test
    fun swapDirectoryRestoresExistingModelIfCommitFails() {
        val target = seedExistingCpuModel(File(tmp.root, "model"))
        val missingStage = File(tmp.root, "does-not-exist")

        assertFalse(ModelInstaller.swapDirectory(missingStage, target))
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-encoder", File(target, "encoder.int8.onnx").readText())
        assertFalse(File(tmp.root, "model-backup").exists())
    }

    @Test
    fun preservesExistingModelWhenCancelledDuringFinalUnpackBeforeSwap() {
        val archive = validCpuArchive()
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = seedExistingCpuModel(File(tmp.root, "model"))
        val expectedFiles = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")

        // Let every in-loop checkActive() pass (including the final EOF read check once all 4 files
        // are written), then cancel right before swapDirectory() as if cancel arrived during the
        // last unpack read/close.
        var sawAllFilesWrittenInLoop = false
        var cancelledImmediatelyBeforeSwap = false
        val result = ModelInstaller.installPack(
            pack = ModelPack.Cpu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            checkActive = {
                val allWritten = expectedFiles.all { File(stage, it).isFile && File(stage, it).length() > 0L }
                if (allWritten) {
                    if (!sawAllFilesWrittenInLoop) {
                        sawAllFilesWrittenInLoop = true
                    } else {
                        cancelledImmediatelyBeforeSwap = true
                        throw CancellationException("Cancelled during final unpack")
                    }
                }
            },
            expectedHash = sha256(archive),
        )

        assertTrue(sawAllFilesWrittenInLoop)
        assertTrue(cancelledImmediatelyBeforeSwap)
        assertFalse(result.running)
        assertEquals("Download cancelled", result.message)
        assertTrue(Engine.isCpuInstalled(target))
        assertEquals("existing-encoder", File(target, "encoder.int8.onnx").readText())
        assertEquals("existing-tokens", File(target, "tokens.txt").readText())
        assertFalse(cache.exists())
        assertFalse(stage.exists())
    }

    @Test
    fun preservesExistingNpuModelWhenCancelledAfterSocWriteBeforeSwap() {
        val archive = buildTarBz2(
            mapOf(
                "npu/encoder.bin" to "new-bin-enc".toByteArray(),
                "npu/decoder.bin" to "new-bin-dec".toByteArray(),
                "npu/joiner.bin" to "new-bin-joi".toByteArray(),
                "npu/tokens.txt" to "new-bin-tok".toByteArray(),
            )
        )
        val cache = File(tmp.root, "offline.tar.bz2")
        val stage = File(tmp.root, "model-install")
        val target = File(tmp.root, "model-npu").apply {
            mkdirs()
            File(this, "encoder.bin").writeText("existing-bin-enc")
            File(this, "decoder.bin").writeText("existing-bin-dec")
            File(this, "joiner.bin").writeText("existing-bin-joi")
            File(this, "tokens.txt").writeText("existing-bin-tok")
            File(this, "soc.txt").writeText("SM8850")
        }

        var cancelledAfterSocWrite = false
        val result = ModelInstaller.installPack(
            pack = ModelPack.Npu,
            tmp = cache,
            stage = stage,
            target = target,
            availableSpaceBytes = { 4_000_000_000L },
            openDownload = { ByteArrayInputStream(archive) },
            checkActive = {
                if (File(stage, "soc.txt").isFile) {
                    cancelledAfterSocWrite = true
                    throw CancellationException("Cancelled right before NPU swap")
                }
            },
            expectedHash = sha256(archive),
        )

        assertTrue(cancelledAfterSocWrite)
        assertFalse(result.running)
        assertEquals("Download cancelled", result.message)
        assertEquals("existing-bin-enc", File(target, "encoder.bin").readText())
        assertFalse(cache.exists())
        assertFalse(stage.exists())
    }

    @Test
    fun cancelBeforeCoroutineStartsClearsRunningAndAllowsRestart() {
        val queued = ArrayDeque<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.addLast(block)
            }
        }
        val runner = ModelInstaller.InstallRunner(CoroutineScope(SupervisorJob() + manualDispatcher))
        var firstBodyRan = false

        assertTrue(runner.start { _, _ ->
            firstBodyRan = true
            ModelInstaller.Status(message = "Should not run")
        })
        assertTrue(runner.status.value.running)
        assertEquals("Connecting…", runner.status.value.message)
        // Duplicate start while running is ignored.
        assertFalse(runner.start { _, _ -> ModelInstaller.Status(message = "Duplicate") })

        // Cancel BEFORE the queued coroutine ever begins executing its body.
        runner.cancel()
        // Drain the dispatcher so the cancelled coroutine finalizes without entering its body.
        while (queued.isNotEmpty()) queued.removeFirst().run()

        assertFalse(firstBodyRan)
        assertFalse(runner.status.value.running)
        assertEquals("Download cancelled", runner.status.value.message)

        // A subsequent install can start and complete normally.
        assertTrue(runner.start { _, _ -> ModelInstaller.Status(message = "Model installed") })
        assertTrue(runner.status.value.running)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertFalse(runner.status.value.running)
        assertEquals("Model installed", runner.status.value.message)
    }

    @Test
    fun startOnCancelledScopeDoesNotLeaveRunningTrue() {
        val cancelledScope = CoroutineScope(SupervisorJob()).apply {
            coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
        val runner = ModelInstaller.InstallRunner(cancelledScope)
        var bodyRan = false

        runner.start { _, _ ->
            bodyRan = true
            ModelInstaller.Status(message = "Should not run")
        }

        assertFalse(bodyRan)
        assertFalse(runner.status.value.running)
        assertEquals("Download cancelled", runner.status.value.message)
    }
}
