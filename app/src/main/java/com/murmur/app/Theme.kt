package com.murmur.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

enum class ThemeMode(val label: String) {
    System("System"),
    Light("Light"),
    Dark("Dark"),
    Amoled("Black"),
}

enum class Provider(val label: String) {
    Gemini("Gemini"), Live("Live"), Groq("Groq"), Offline("Offline");
    val google get() = this == Gemini || this == Live
    val keyName get() = if (google) "gemini_api_key_enc" else "groq_api_key_enc"
}

enum class CleanupStyle(val label: String, val summary: String) {
    Smart("Smart", "Fixes errors, self-corrections & fillers while keeping your tone"),
    Polish("Polish", "Tighter grammar & clean formatting for messages and notes"),
    Exact("Exact", "Fastest — Whisper + your dictionary only, no AI rewrite"),
}

enum class CloudModel(val label: String, val apiId: String) {
    Accurate("Whisper v3", GroqClient.STT_MODEL_ACCURATE),
    Fast("Turbo", GroqClient.STT_MODEL_FAST),
}

internal enum class KeyStatus { Missing, Unknown, Valid, Failed }

internal class ApiKeyCache(
    private val decryptor: (String) -> SecurePrefs.DecryptResult = SecurePrefs::decryptDetailed,
) {
    private sealed class Entry {
        abstract val cipher: String
        data class Decrypted(override val cipher: String, val plain: String) : Entry()
        data class Failed(override val cipher: String, val transient: Boolean) : Entry()
    }

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val _revision = kotlinx.coroutines.flow.MutableStateFlow(0)
    val revision: kotlinx.coroutines.flow.StateFlow<Int> = _revision

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
    }

    /** Zero-IPC status distinguishing Missing, Unknown (not yet decrypted), Valid, and Failed. */
    fun status(keyName: String, stored: String?): KeyStatus {
        if (stored.isNullOrEmpty()) return KeyStatus.Missing
        val cached = entries[keyName]
        if (cached != null && cached.cipher == stored) {
            return when (cached) {
                is Entry.Decrypted -> if (cached.plain.isNotBlank()) KeyStatus.Valid else KeyStatus.Missing
                is Entry.Failed -> KeyStatus.Failed
            }
        }
        return if (SecurePrefs.hasValidCiphertextFormat(stored)) KeyStatus.Unknown else KeyStatus.Failed
    }

    /**
     * Decrypts [stored] off the UI thread, caches both valid and failed outcomes per ciphertext,
     * and retries transient Keystore errors on subsequent worker calls so transient faults recover.
     */
    fun resolve(keyName: String, stored: String?): String {
        if (stored.isNullOrEmpty()) {
            if (entries.remove(keyName) != null) bumpRevision()
            return ""
        }
        val existing = entries[keyName]
        if (existing is Entry.Decrypted && existing.cipher == stored) return existing.plain
        if (existing is Entry.Failed && existing.cipher == stored && !existing.transient) return ""
        val lock = locks.computeIfAbsent(keyName) { Any() }
        synchronized(lock) {
            val current = entries[keyName]
            if (current is Entry.Decrypted && current.cipher == stored) return current.plain
            if (current is Entry.Failed && current.cipher == stored && !current.transient) return ""
            val prevStatus = status(keyName, stored)
            val nextEntry = when (val res = decryptor(stored)) {
                is SecurePrefs.DecryptResult.Ok -> Entry.Decrypted(stored, res.plain)
                SecurePrefs.DecryptResult.Invalid -> Entry.Failed(stored, transient = false)
                SecurePrefs.DecryptResult.TransientError -> Entry.Failed(stored, transient = true)
            }
            entries[keyName] = nextEntry
            if (status(keyName, stored) != prevStatus) bumpRevision()
            return (nextEntry as? Entry.Decrypted)?.plain.orEmpty()
        }
    }

    fun putDecrypted(keyName: String, cipher: String?, plain: String) {
        if (cipher.isNullOrEmpty()) entries.remove(keyName)
        else entries[keyName] = Entry.Decrypted(cipher, plain)
        bumpRevision()
    }
}

object Prefs {
    private val apiKeyCache = ApiKeyCache()
    @Volatile private var cachedPrefs: SharedPreferences? = null

    internal val keyRevision: kotlinx.coroutines.flow.StateFlow<Int> = apiKeyCache.revision

    private fun prefs(ctx: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        val appCtx = ctx.applicationContext ?: ctx
        return appCtx.getSharedPreferences("murmur", Context.MODE_PRIVATE).also { cachedPrefs = it }
    }

    fun theme(ctx: Context): ThemeMode =
        prefs(ctx).getString("theme", null)
            ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
            ?: ThemeMode.System

    fun setTheme(ctx: Context, mode: ThemeMode) =
        prefs(ctx).edit { putString("theme", mode.name) }

    fun micHaptics(ctx: Context) = prefs(ctx).getBoolean("quick_haptics", true)

    fun setMicHaptics(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("quick_haptics", enabled) }

    fun liveAlerts(ctx: Context) = prefs(ctx).getBoolean("quick_live_alerts", false)

    fun setLiveAlerts(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("quick_live_alerts", enabled) }

    fun systemPill(ctx: Context) = android.os.Build.VERSION.SDK_INT >= 36 &&
        prefs(ctx).getBoolean("system_pill", true)

    fun setSystemPill(ctx: Context, system: Boolean) =
        prefs(ctx).edit { putBoolean("system_pill", system) }

    fun provider(ctx: Context): Provider =
        Provider.entries.firstOrNull { it.name == prefs(ctx).getString("provider", null) } ?: Provider.Gemini

    fun setProvider(ctx: Context, value: Provider) =
        prefs(ctx).edit { putString("provider", value.name) }

    fun apiKey(ctx: Context, provider: Provider = provider(ctx)): String {
        if (provider == Provider.Offline) return ""
        val keyName = provider.keyName
        val stored = prefs(ctx).getString(keyName, null)
        return apiKeyCache.resolve(keyName, stored)
    }

    /** Zero-IPC status distinguishing Missing, Unknown (not yet decrypted), Valid, and Failed. */
    internal fun keyStatus(ctx: Context, provider: Provider = provider(ctx)): KeyStatus {
        if (provider == Provider.Offline) return KeyStatus.Missing
        val keyName = provider.keyName
        return apiKeyCache.status(keyName, prefs(ctx).getString(keyName, null))
    }

    /**
     * Fast non-blocking presence check (zero Keystore Binder IPC on the main thread).
     * Returns false as soon as a decrypt failure is observed; worker paths always validate the
     * actual decrypted key via [apiKey] before routing cloud audio.
     */
    fun hasApiKey(ctx: Context, provider: Provider = provider(ctx)): Boolean =
        when (keyStatus(ctx, provider)) {
            KeyStatus.Valid, KeyStatus.Unknown -> true
            KeyStatus.Missing, KeyStatus.Failed -> false
        }

    fun setApiKey(ctx: Context, provider: Provider, key: String): Boolean {
        require(provider != Provider.Offline)
        val editor = prefs(ctx).edit()
        val trimmed = key.trim()
        val encrypted = if (trimmed.isBlank()) null else (SecurePrefs.encrypt(trimmed) ?: return false)
        if (encrypted == null) editor.remove(provider.keyName)
        else editor.putString(provider.keyName, encrypted)
        val ok = editor.commit()
        if (ok) apiKeyCache.putDecrypted(provider.keyName, encrypted, trimmed)
        return ok
    }

    /** Pre-loads SharedPreferences and decrypts the active (and fallback) provider keys off the UI thread. */
    fun warmCache(ctx: Context) {
        val p = provider(ctx)
        if (p != Provider.Offline) apiKey(ctx, p)
        if (p.google) apiKey(ctx, Provider.Groq)
    }

    /** Called early from [MurmurApp.onCreate] on a background thread so cold starts never block on XML/Keystore I/O. */
    fun preload(ctx: Context) {
        prefs(ctx)
        warmCache(ctx)
    }

    fun groqApiKey(ctx: Context) = apiKey(ctx, Provider.Groq)
    fun useCloud(ctx: Context) = hasApiKey(ctx)

    fun cleanupStyle(ctx: Context): CleanupStyle =
        prefs(ctx).getString("cleanup_style", null)
            ?.let { name -> CleanupStyle.entries.firstOrNull { it.name == name } }
            ?: CleanupStyle.Smart

    fun setCleanupStyle(ctx: Context, style: CleanupStyle) =
        prefs(ctx).edit { putString("cleanup_style", style.name) }

    fun burstNpu(ctx: Context) = prefs(ctx).getBoolean("burst_npu", false)

    fun setBurstNpu(ctx: Context, on: Boolean) =
        prefs(ctx).edit { putBoolean("burst_npu", on) }

    fun saveKeyboard(ctx: Context) = prefs(ctx).getBoolean("keyboard_save", true)

    fun setSaveKeyboard(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("keyboard_save", enabled) }

    fun stayOpen(ctx: Context) = prefs(ctx).getBoolean("keyboard_stay", false)

    fun setStayOpen(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("keyboard_stay", enabled) }

    internal fun appStyle(ctx: Context, pkg: String?): AppStyle {
        val stored = pkg?.let { prefs(ctx).getString("style.$it", null) }
        return AppStyle.entries.find { it.name == stored } ?: AppStyle.Default
    }

    internal fun appLanguage(ctx: Context, pkg: String?): Language? {
        val code = pkg?.let { prefs(ctx).getString("lang.$it", null) }
        return Language.entries.find { it.code == code }
    }

    internal fun setAppStyle(ctx: Context, pkg: String, style: AppStyle) =
        prefs(ctx).edit { putString("style.$pkg", style.name.takeUnless { style == AppStyle.Default }) }

    internal fun setAppLanguage(ctx: Context, pkg: String, lang: Language?) =
        prefs(ctx).edit { putString("lang.$pkg", lang?.code) }

    internal fun profile(ctx: Context, pkg: String?): WritingProfile {
        val style = appStyle(ctx, pkg)
        return WritingProfile(appLanguage(ctx, pkg) ?: language(ctx), style, style.cleanup(cleanupStyle(ctx)))
    }

    fun clearProfiles(ctx: Context) {
        val store = prefs(ctx)
        val keys = store.all.keys.filter { it.startsWith("style.") || it.startsWith("lang.") }
        store.edit { keys.forEach { remove(it) } }
    }

    fun cloudModel(ctx: Context): CloudModel =
        prefs(ctx).getString("cloud_model", null)
            ?.let { name -> CloudModel.entries.firstOrNull { it.name == name } }
            ?: CloudModel.Accurate

    fun setCloudModel(ctx: Context, model: CloudModel) =
        prefs(ctx).edit { putString("cloud_model", model.name) }

    fun autoLearn(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_learn", true)

    fun setAutoLearn(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("auto_learn", enabled) }

    /** Automatically adapts dictation tone by app (casual in chat, crisp in email, verbatim tech in terminals). */
    fun autoAdaptTone(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_adapt_tone", true)

    fun setAutoAdaptTone(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit { putBoolean("auto_adapt_tone", enabled) }

    /** Run the speech model on the NPU when the NPU model is installed. */
    fun useNpu(ctx: Context) = prefs(ctx).getBoolean("use_npu", true)

    /** Choosing a backend again also retries an NPU that failed before. */
    fun setUseNpu(ctx: Context, on: Boolean) {
        val wasFailed = npuFailed(ctx)
        prefs(ctx).edit {
            putBoolean("use_npu", on)
            putBoolean("npu_failed", false)
            if (wasFailed) remove("npu_verified_key")
        }
    }

    /** The NPU couldn't load on this phone; the CPU model is used instead. */
    fun npuFailed(ctx: Context) = prefs(ctx).getBoolean("npu_failed", false)

    fun setNpuFailed(ctx: Context, failed: Boolean) =
        prefs(ctx).edit(commit = true) {
            putBoolean("npu_failed", failed)
            if (failed) remove("npu_verified_key")
        }

    fun npuVerifiedKey(ctx: Context): String? = prefs(ctx).getString("npu_verified_key", null)

    fun setNpuVerifiedKey(ctx: Context, key: String?) =
        prefs(ctx).edit {
            if (key.isNullOrBlank()) remove("npu_verified_key")
            else putString("npu_verified_key", key)
        }

    fun npuLoading(ctx: Context) = prefs(ctx).getBoolean("npu_loading", false)

    /** Written synchronously: it must be on disk before native code gets a chance to crash. */
    fun setNpuLoading(ctx: Context, loading: Boolean) =
        prefs(ctx).edit(commit = true) { putBoolean("npu_loading", loading) }

    fun language(ctx: Context): Language =
        prefs(ctx).getString("language", null)
            ?.let { code -> Language.entries.firstOrNull { it.code == code } }
            ?: Language.English

    fun setLanguage(ctx: Context, language: Language) =
        prefs(ctx).edit { putString("language", language.code) }
}

private val DarkColors = darkColorScheme(
    primary = Color(0xFFFFAA8F), onPrimary = Color(0xFF471B0D),
    primaryContainer = Color(0xFF583123), onPrimaryContainer = Color(0xFFFFDBCE),
    secondary = Color(0xFFE4BEAC), secondaryContainer = Color(0xFF4B3730),
    onSecondaryContainer = Color(0xFFFFDFD2),
    background = Color(0xFF171716), surface = Color(0xFF171716),
    surfaceContainerLowest = Color(0xFF121211), surfaceContainerLow = Color(0xFF212120),
    surfaceContainer = Color(0xFF262625), surfaceContainerHigh = Color(0xFF302F2D),
    surfaceContainerHighest = Color(0xFF393836), onSurface = Color(0xFFF7F4ED),
    onBackground = Color(0xFFF7F4ED), onSurfaceVariant = Color(0xFFC1BDB6),
    outlineVariant = Color(0xFF44433F),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFFAA3D1F), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE0D4), onPrimaryContainer = Color(0xFF772609),
    secondary = Color(0xFF7E5242), secondaryContainer = Color(0xFFFFE7DA),
    onSecondaryContainer = Color(0xFF6A2E16),
    background = Color(0xFFF6F5F1), surface = Color(0xFFF6F5F1),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF0EEE8), surfaceContainerHigh = Color(0xFFEDEAE4),
    surfaceContainerHighest = Color(0xFFE7E5DF), onSurface = Color(0xFF21211F),
    onBackground = Color(0xFF21211F), onSurfaceVariant = Color(0xFF66635E),
    outlineVariant = Color(0xFFDFDCD6),
)

private val AmoledColors = DarkColors.copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0B0B0B),
    surfaceContainer = Color(0xFF111111),
    surfaceContainerHigh = Color(0xFF181818),
    surfaceContainerHighest = Color(0xFF202020),
)

@Composable
fun MurmurTheme(mode: ThemeMode, edgeToEdge: Boolean = true, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark, ThemeMode.Amoled -> true
    }
    val ctx = LocalContext.current
    val scheme = when {
        mode == ThemeMode.Amoled -> AmoledColors
        dark -> DarkColors
        else -> LightColors
    }

    if (edgeToEdge) {
        (ctx as? ComponentActivity)?.let { activity ->
            DisposableEffect(dark) {
                val transparent = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
                activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose {}
            }
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
