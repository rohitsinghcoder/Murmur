package com.murmur.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EngineDecisionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun createCpuModel(dir: File): File = dir.apply {
        mkdirs()
        File(this, "encoder.int8.onnx").writeText("enc")
        File(this, "decoder.int8.onnx").writeText("dec")
        File(this, "joiner.int8.onnx").writeText("joi")
        File(this, "tokens.txt").writeText("tok")
    }

    private fun createNpuModel(dir: File, soc: String? = "SM8850"): File = dir.apply {
        mkdirs()
        File(this, "encoder.bin").writeText("enc")
        File(this, "decoder.bin").writeText("dec")
        File(this, "joiner.bin").writeText("joi")
        File(this, "tokens.txt").writeText("tok")
        if (soc != null) File(this, "soc.txt").writeText(soc)
    }

    private fun createQnnLibs(dir: File, htp: Boolean = true, system: Boolean = true): File = dir.apply {
        mkdirs()
        if (htp) File(this, "libQnnHtp.so").writeText("so")
        if (system) File(this, "libQnnSystem.so").writeText("so")
    }

    @Test
    fun staleNpuFilesWithNoQnnRuntimeAreIgnoredAndFallBackToCpu() {
        val libDir = tmp.newFolder("libs-cpu-only")
        val npuDir = createNpuModel(File(tmp.root, "model-npu"), soc = "SM8850")
        val cpuDir = createCpuModel(File(tmp.root, "model"))

        assertFalse(Engine.hasQnn(libDir))
        assertFalse(Engine.canDownloadNpu(libDir, sdkInt = 36, socModel = "SM8850"))
        assertFalse(Engine.isNpuInstalled(libDir, npuDir, sdkInt = 36, socModel = "SM8850"))
        assertTrue(Engine.isCpuInstalled(cpuDir))
        assertEquals(
            Backend.Cpu,
            Engine.preferredBackend(
                npuInstalled = Engine.isNpuInstalled(libDir, npuDir, 36, "SM8850"),
                cpuInstalled = Engine.isCpuInstalled(cpuDir),
                useNpu = true,
                npuFailed = false,
            ),
        )
    }

    @Test
    fun staleNpuFilesWithNoRuntimeAndNoCpuReportNoModel() {
        val libDir = tmp.newFolder("libs-empty")
        val npuDir = createNpuModel(File(tmp.root, "model-npu"), soc = "SM8850")
        val cpuDir = tmp.newFolder("model-empty")

        val npuInstalled = Engine.isNpuInstalled(libDir, npuDir, sdkInt = 36, socModel = "SM8850")
        val cpuInstalled = Engine.isCpuInstalled(cpuDir)
        assertFalse(npuInstalled)
        assertFalse(cpuInstalled)
        assertNull(Engine.preferredBackend(npuInstalled, cpuInstalled, useNpu = true, npuFailed = false))
    }

    @Test
    fun missingOneQnnLibraryDisablesNpuDetectionAndDownload() {
        val npuDir = createNpuModel(File(tmp.root, "model-npu"), soc = "SM8850")
        val onlyHtp = createQnnLibs(File(tmp.root, "libs-htp"), htp = true, system = false)
        val onlySystem = createQnnLibs(File(tmp.root, "libs-sys"), htp = false, system = true)

        assertFalse(Engine.hasQnn(onlyHtp))
        assertFalse(Engine.canDownloadNpu(onlyHtp, sdkInt = 36, socModel = "SM8850"))
        assertFalse(Engine.isNpuInstalled(onlyHtp, npuDir, sdkInt = 36, socModel = "SM8850"))

        assertFalse(Engine.hasQnn(onlySystem))
        assertFalse(Engine.canDownloadNpu(onlySystem, sdkInt = 36, socModel = "SM8850"))
        assertFalse(Engine.isNpuInstalled(onlySystem, npuDir, sdkInt = 36, socModel = "SM8850"))

        assertFalse(Engine.hasQnn(null as File?))

        // Directories with the library filenames must not count as regular .so files.
        val fakeDir = tmp.newFolder("libs-dirs").apply {
            File(this, "libQnnHtp.so").mkdirs()
            File(this, "libQnnSystem.so").mkdirs()
        }
        assertFalse(Engine.hasQnn(fakeDir))
    }

    @Test
    fun unsupportedChipOrSdkDisablesNpuEvenWithQnnRuntime() {
        val qnnLibs = createQnnLibs(File(tmp.root, "libs-qnn"))
        val npuDir = createNpuModel(File(tmp.root, "model-npu"), soc = "SM8850")
        val cpuDir = createCpuModel(File(tmp.root, "model"))

        assertTrue(Engine.hasQnn(qnnLibs))
        // Different Snapdragon chip
        assertFalse(Engine.isNpuInstalled(qnnLibs, npuDir, sdkInt = 36, socModel = "SM8750"))
        assertFalse(Engine.canDownloadNpu(qnnLibs, sdkInt = 36, socModel = "SM8750"))
        // SDK below Android 12 (API 31)
        assertFalse(Engine.isNpuInstalled(qnnLibs, npuDir, sdkInt = 30, socModel = "SM8850"))
        assertFalse(Engine.canDownloadNpu(qnnLibs, sdkInt = 30, socModel = "SM8850"))
        // Blank or unknown SOC never matches
        val blankSocDir = createNpuModel(File(tmp.root, "model-npu-blank"), soc = "   ")
        assertFalse(Engine.isNpuInstalled(qnnLibs, blankSocDir, sdkInt = 36, socModel = ""))
        val unknownSocDir = createNpuModel(File(tmp.root, "model-npu-unknown"), soc = "unknown")
        assertFalse(Engine.isNpuInstalled(qnnLibs, unknownSocDir, sdkInt = 36, socModel = "unknown"))
        // Falls back to CPU
        assertEquals(
            Backend.Cpu,
            Engine.preferredBackend(
                npuInstalled = Engine.isNpuInstalled(qnnLibs, npuDir, 36, "SM8750"),
                cpuInstalled = Engine.isCpuInstalled(cpuDir),
                useNpu = true,
                npuFailed = false,
            ),
        )
    }

    @Test
    fun supportedQnnBuildSelectsNpuAndRespectsPreferenceAndFailureFallback() {
        val qnnLibs = createQnnLibs(File(tmp.root, "libs-qnn"))
        val npuDir = createNpuModel(File(tmp.root, "model-npu"), soc = "sm8850\n")
        val cpuDir = createCpuModel(File(tmp.root, "model"))

        assertTrue(Engine.hasQnn(qnnLibs))
        assertTrue(Engine.canDownloadNpu(qnnLibs, sdkInt = 36, socModel = "SM8850"))
        assertTrue(Engine.isNpuInstalled(qnnLibs, npuDir, sdkInt = 36, socModel = "SM8850"))
        assertTrue(Engine.isCpuInstalled(cpuDir))

        // Default preference uses NPU
        assertEquals(Backend.Npu, Engine.preferredBackend(npuInstalled = true, cpuInstalled = true, useNpu = true, npuFailed = false))
        // User turned off "Prefer Snapdragon NPU" -> CPU
        assertEquals(Backend.Cpu, Engine.preferredBackend(npuInstalled = true, cpuInstalled = true, useNpu = false, npuFailed = false))
        // Previous NPU load crashed/failed -> CPU fallback
        assertEquals(Backend.Cpu, Engine.preferredBackend(npuInstalled = true, cpuInstalled = true, useNpu = true, npuFailed = true))
        // Only NPU installed and healthy -> NPU even if prefer-NPU toggle is false
        assertEquals(Backend.Npu, Engine.preferredBackend(npuInstalled = true, cpuInstalled = false, useNpu = false, npuFailed = false))
        // Only NPU installed and previously failed -> no usable backend
        assertNull(Engine.preferredBackend(npuInstalled = true, cpuInstalled = false, useNpu = true, npuFailed = true))
    }

    @Test
    fun incompleteModelDirectoriesAreNotTreatedAsInstalled() {
        val qnnLibs = createQnnLibs(File(tmp.root, "libs-qnn"))
        val missingJoiner = createNpuModel(File(tmp.root, "npu-partial")).apply {
            File(this, "joiner.bin").delete()
        }
        assertFalse(Engine.isNpuInstalled(qnnLibs, missingJoiner, sdkInt = 36, socModel = "SM8850"))

        val missingSoc = createNpuModel(File(tmp.root, "npu-no-soc"), soc = null)
        assertFalse(Engine.isNpuInstalled(qnnLibs, missingSoc, sdkInt = 36, socModel = "SM8850"))

        val cpuMissingTokens = createCpuModel(File(tmp.root, "cpu-no-tokens")).apply {
            File(this, "tokens.txt").delete()
        }
        assertFalse(Engine.isCpuInstalled(cpuMissingTokens))

        val cpuDirMasquerading = tmp.newFolder("cpu-dir-fake").apply {
            File(this, "encoder.int8.onnx").mkdirs()
            File(this, "decoder.int8.onnx").writeText("dec")
            File(this, "joiner.int8.onnx").writeText("joi")
            File(this, "tokens.txt").writeText("tok")
        }
        assertFalse(Engine.isCpuInstalled(cpuDirMasquerading))
    }

    @Test
    fun npuProbeSkipsOnlyWhenVerifiedFingerprintMatchesExactly() {
        val npuDir = createNpuModel(File(tmp.root, "model-npu-verify"), soc = "SM8850")
        val k1 = Engine.npuVerificationKey(npuDir, osFingerprint = "OnePlus/CPH2745:17", appVersionCode = 26L)
        assertTrue(Engine.shouldRunNpuProbe(k1, verifiedKey = null))
        assertFalse(Engine.shouldRunNpuProbe(k1, verifiedKey = k1))

        // App update, OS update, or replaced model file invalidates the verified key.
        val kNewApp = Engine.npuVerificationKey(npuDir, osFingerprint = "OnePlus/CPH2745:17", appVersionCode = 27L)
        assertTrue(Engine.shouldRunNpuProbe(kNewApp, verifiedKey = k1))

        val kNewOs = Engine.npuVerificationKey(npuDir, osFingerprint = "OnePlus/CPH2745:17.1", appVersionCode = 26L)
        assertTrue(Engine.shouldRunNpuProbe(kNewOs, verifiedKey = k1))

        File(npuDir, "encoder.bin").writeText("encoder-updated")
        val kNewModel = Engine.npuVerificationKey(npuDir, osFingerprint = "OnePlus/CPH2745:17", appVersionCode = 26L)
        assertTrue(Engine.shouldRunNpuProbe(kNewModel, verifiedKey = k1))
    }
}
