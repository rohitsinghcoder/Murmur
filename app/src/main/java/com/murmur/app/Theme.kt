package com.murmur.app

import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

enum class ThemeMode(val label: String) {
    System("System"),
    Light("Light"),
    Dark("Dark"),
    Amoled("AMOLED black"),
}

enum class EngineMode(val label: String) {
    Hybrid("Cloud + Offline"),
    Offline("Offline only"),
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

object Prefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("murmur", Context.MODE_PRIVATE)

    fun theme(ctx: Context): ThemeMode =
        prefs(ctx).getString("theme", null)
            ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
            ?: ThemeMode.System

    fun setTheme(ctx: Context, mode: ThemeMode) =
        prefs(ctx).edit().putString("theme", mode.name).apply()

    /**
     * Groq API key stored encrypted via Android Keystore AES-GCM (transparently migrates
     * any legacy plaintext entry and falls back to the gitignored local build seed).
     */
    fun groqApiKey(ctx: Context): String {
        val p = prefs(ctx)
        if (p.contains("groq_api_key_enc")) {
            val enc = p.getString("groq_api_key_enc", "") ?: ""
            return SecurePrefs.decrypt(enc) ?: ""
        }
        if (p.contains("groq_api_key")) {
            val legacy = p.getString("groq_api_key", "") ?: ""
            // Migrate transparently to hardware-backed encrypted storage.
            setGroqApiKey(ctx, legacy)
            return legacy
        }
        return BuildConfig.DEFAULT_GROQ_API_KEY
    }

    fun setGroqApiKey(ctx: Context, key: String) {
        val clean = key.trim()
        val encrypted = SecurePrefs.encrypt(clean)
        val ed = prefs(ctx).edit().remove("groq_api_key")
        if (encrypted != null) {
            ed.putString("groq_api_key_enc", encrypted)
        } else {
            ed.putString("groq_api_key", clean)
        }
        ed.apply()
    }

    fun hasCloudKey(ctx: Context): Boolean = groqApiKey(ctx).isNotBlank()

    fun engineMode(ctx: Context): EngineMode =
        prefs(ctx).getString("engine_mode", null)
            ?.let { name -> EngineMode.entries.firstOrNull { it.name == name } }
            ?: if (hasCloudKey(ctx)) EngineMode.Hybrid else EngineMode.Offline

    fun setEngineMode(ctx: Context, mode: EngineMode) =
        prefs(ctx).edit().putString("engine_mode", mode.name).apply()

    fun useCloud(ctx: Context): Boolean =
        engineMode(ctx) == EngineMode.Hybrid && hasCloudKey(ctx)

    fun cleanupStyle(ctx: Context): CleanupStyle =
        prefs(ctx).getString("cleanup_style", null)
            ?.let { name -> CleanupStyle.entries.firstOrNull { it.name == name } }
            ?: CleanupStyle.Smart

    fun setCleanupStyle(ctx: Context, style: CleanupStyle) =
        prefs(ctx).edit().putString("cleanup_style", style.name).apply()

    fun cloudModel(ctx: Context): CloudModel =
        prefs(ctx).getString("cloud_model", null)
            ?.let { name -> CloudModel.entries.firstOrNull { it.name == name } }
            ?: CloudModel.Accurate

    fun setCloudModel(ctx: Context, model: CloudModel) =
        prefs(ctx).edit().putString("cloud_model", model.name).apply()

    fun autoLearn(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_learn", true)

    fun setAutoLearn(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean("auto_learn", enabled).apply()

    /** Automatically adapts dictation tone by app (casual in chat, crisp in email, verbatim tech in terminals). */
    fun autoAdaptTone(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_adapt_tone", true)

    fun setAutoAdaptTone(ctx: Context, enabled: Boolean) =
        prefs(ctx).edit().putBoolean("auto_adapt_tone", enabled).apply()

    /** Bubble distance from the right edge, in px, once the user has dragged it. */
    fun bubbleX(ctx: Context): Int? = prefs(ctx).getInt("bubble_x", -1).takeIf { it >= 0 }

    /** Bubble position before it was stored as a screen position: px above the keyboard. */
    fun bubbleLift(ctx: Context): Int? = prefs(ctx).getInt("bubble_lift", -1).takeIf { it >= 0 }

    /** Bubble window top on screen, in px, once the user has dragged it. */
    fun bubbleY(ctx: Context): Int? = prefs(ctx).getInt("bubble_y", -1).takeIf { it >= 0 }

    fun setBubbleX(ctx: Context, x: Int) =
        prefs(ctx).edit().putInt("bubble_x", x.coerceAtLeast(0)).apply()

    fun setBubbleY(ctx: Context, y: Int) =
        prefs(ctx).edit().putInt("bubble_y", y.coerceAtLeast(0)).remove("bubble_lift").apply()

    /** The user dragged the bubble onto the close target; it stays away until Murmur is opened. */
    fun bubbleClosed(ctx: Context) = prefs(ctx).getBoolean("bubble_closed", false)

    fun setBubbleClosed(ctx: Context, closed: Boolean) =
        prefs(ctx).edit().putBoolean("bubble_closed", closed).apply()

    /** Run the speech model on the NPU when the NPU model is installed. */
    fun useNpu(ctx: Context) = prefs(ctx).getBoolean("use_npu", true)

    /** Choosing a backend again also retries an NPU that failed before. */
    fun setUseNpu(ctx: Context, on: Boolean) =
        prefs(ctx).edit().putBoolean("use_npu", on).putBoolean("npu_failed", false).apply()

    /** The NPU couldn't load on this phone; the CPU model is used instead. */
    fun npuFailed(ctx: Context) = prefs(ctx).getBoolean("npu_failed", false)

    fun setNpuFailed(ctx: Context, failed: Boolean) =
        prefs(ctx).edit().putBoolean("npu_failed", failed).commit()

    fun npuLoading(ctx: Context) = prefs(ctx).getBoolean("npu_loading", false)

    /** Written synchronously: it must be on disk before native code gets a chance to crash. */
    fun setNpuLoading(ctx: Context, loading: Boolean) =
        prefs(ctx).edit().putBoolean("npu_loading", loading).commit()

    fun language(ctx: Context): Language =
        prefs(ctx).getString("language", null)
            ?.let { code -> Language.entries.firstOrNull { it.code == code } }
            ?: Language.English

    fun setLanguage(ctx: Context, language: Language) =
        prefs(ctx).edit().putString("language", language.code).apply()
}

@Composable
fun MurmurTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark, ThemeMode.Amoled -> true
    }
    val ctx = LocalContext.current
    val base = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    val scheme = if (mode == ThemeMode.Amoled) base.copy(
        background = Color.Black,
        surface = Color.Black,
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color(0xFF0B0B0B),
        surfaceContainer = Color(0xFF111111),
        surfaceContainerHigh = Color(0xFF181818),
        surfaceContainerHighest = Color(0xFF202020),
    ) else base

    val activity = ctx as ComponentActivity
    DisposableEffect(dark) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        onDispose {}
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
