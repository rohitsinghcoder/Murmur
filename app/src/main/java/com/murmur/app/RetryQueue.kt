package com.murmur.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

data class PendingClip(val id: String, val audioMs: Long, val language: Language?)
internal data class RetryAudio(val wav: ByteArray, val appPackage: String?)

/** One atomically published file per failed turn. The Keystore only handles
 * a random per-clip key, never a multi-megabyte recording. No editor text. */
internal object RetryQueue {
    const val LIMIT = 5
    private const val LEGACY = "last_failed"
    private val pattern = Regex("""([0-9]+)-([0-9]+)-([a-z]+)-[a-f0-9-]+\.clip""")
    private fun folder(cache: File) = File(cache, "retries")

    @Synchronized
    fun list(cache: File): List<PendingClip> = buildList {
        val files = folder(cache).listFiles().orEmpty()
        for (f in files.sortedByDescending { it.name }) {
            val match = pattern.matchEntire(f.name) ?: continue
            val ms = match.groupValues[2].toLongOrNull() ?: continue
            val lang = Language.entries.find { it.code == match.groupValues[3] } ?: continue
            add(PendingClip(f.name, ms, lang))
        }
        FailedClipStore.pendingAudioMs(cache)?.let { add(PendingClip(LEGACY, it, null)) }
    }

    @Synchronized
    fun save(
        cache: File, prepared: AudioEncoder.PreparedAudio, ms: Long, pkg: String?, language: Language,
        cancelled: () -> Boolean = { false },
        wrap: (SecretKey) -> String = { key ->
            checkNotNull(SecurePrefs.encrypt(Base64.getEncoder().encodeToString(key.encoded)))
        },
    ): Boolean {
        if (cancelled() || ms < 500 || prepared.samples.size < SAMPLE_RATE / 2) return false
        val dir = folder(cache)
        val name = "${System.currentTimeMillis()}-$ms-${language.code}-${UUID.randomUUID()}.clip"
        val temp = File(dir, "$name.tmp")
        return runCatching {
            dir.mkdirs()
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(name.toByteArray())
            FileOutputStream(temp).use { file ->
                val out = DataOutputStream(file)
                out.writeUTF(wrap(key))
                check(cipher.iv.size == 12)
                out.write(cipher.iv)
                val app = pkg.orEmpty().toByteArray()
                out.writeInt(app.size)
                cipher.updateAAD(app.size.toString().toByteArray())
                if (app.isNotEmpty()) cipher.update(app)?.let(out::write)
                out.write(cipher.doFinal(AudioEncoder.encodeWav(prepared.samples)))
                out.flush()
                file.fd.sync()
            }
            check(!cancelled())
            Files.move(temp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            // Never evict a previous recording until its successor is durable.
            list(cache).filter { it.id != name }.drop(LIMIT - 1).forEach { remove(cache, it) }
            true
        }.getOrDefault(false).also { temp.delete() }
    }

    @Synchronized
    fun read(
        cache: File, clip: PendingClip,
        unwrap: (String) -> SecretKey = { wrapped ->
            SecretKeySpec(Base64.getDecoder().decode(checkNotNull(SecurePrefs.decrypt(wrapped))), "AES")
        },
    ): RetryAudio {
        require(clip in list(cache))
        if (clip.id == LEGACY) {
            val meta = JSONObject(FailedClipStore.metaFile(cache).readText())
            return RetryAudio(FailedClipStore.wavFile(cache).readBytes(), meta.optString("appPkg").ifBlank { null })
        }
        return DataInputStream(File(folder(cache), clip.id).inputStream()).use { input ->
            val key = unwrap(input.readUTF())
            val iv = ByteArray(12).also(input::readFully)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(clip.id.toByteArray())
            val size = input.readInt()
            require(size in 0..4096)
            cipher.updateAAD(size.toString().toByteArray())
            val bytes = cipher.doFinal(input.readBytes())
            require(bytes.size > size + 44 && String(bytes, size, 4, Charsets.US_ASCII) == "RIFF")
            RetryAudio(bytes.copyOfRange(size, bytes.size), String(bytes, 0, size, Charsets.UTF_8).ifBlank { null })
        }
    }

    @Synchronized
    fun remove(cache: File, clip: PendingClip) {
        if (clip.id == LEGACY) FailedClipStore.clear(cache)
        else if (pattern.matches(clip.id)) File(folder(cache), clip.id).delete()
    }

    @Synchronized
    fun cleanTemporary(cache: File) {
        folder(cache).listFiles()?.filter { it.name.endsWith(".clip.tmp") }?.forEach { it.delete() }
    }
}
