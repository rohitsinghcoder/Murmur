package com.murmur.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.os.Build
import android.provider.Settings
import android.content.ComponentName
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*

internal fun protectedField(type: Int, options: Int): Boolean {
    if (options and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return true
    val variation = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        InputType.TYPE_NULL -> true
        else -> false
    }
}

class MurmurKeyboard : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observe: Job? = null
    private var pending: Job? = null
    private var owner = false
    private var generation = 0
    private var start = -1
    private var end = -1
    private lateinit var status: TextView
    private lateinit var mic: Button
    private lateinit var secondary: Button
    private lateinit var meter: VoiceWaveView
    private var returning = false

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()
        val dark = when (Prefs.theme(this)) {
            ThemeMode.System -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            ThemeMode.Light -> false
            else -> true
        }
        val ink = if (dark) Color.rgb(248, 245, 239) else Color.rgb(32, 31, 28)
        val accent = if (dark) Color.rgb(255, 148, 111) else Color.rgb(170, 61, 31)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(ink)
            textSize = 14f
            setPadding(dp(4), 0, dp(4), 0)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x24888888), null,
                GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(Color.WHITE) })
            setOnClickListener { action() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(when {
                Prefs.theme(this@MurmurKeyboard) == ThemeMode.Amoled -> Color.BLACK
                dark -> Color.rgb(29, 29, 28)
                else -> Color.rgb(248, 247, 242)
            })
            // Some gesture bars are drawn over the IME even when its root reports zero insets.
            setPadding(dp(16), dp(8), dp(16), dp(36))
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                val bottom = if (Build.VERSION.SDK_INT >= 30)
                    insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
                else insets.stableInsetBottom
                view.setPadding(dp(16), dp(8), dp(16), maxOf(bottom + dp(6), dp(36)))
                insets
            }
        }
        status = TextView(this).apply {
            setTextColor(ink)
            gravity = Gravity.CENTER
            textSize = 16f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        meter = VoiceWaveView(this).apply { waveColor = accent }
        mic = button("Dictate") { tap() }.apply {
            setTextColor(if (dark) Color.rgb(53, 27, 17) else Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x36000000),
                GradientDrawable().apply {
                    cornerRadius = dp(30).toFloat()
                    setColor(accent)
                }, null)
        }
        secondary = button("Edit") {
            if (owner || pending?.isActive == true) {
                abandon()
                previous()
            } else if (!blocked() && start != end && Prefs.useCloud(this)) tap(true)
            else Toast.makeText(this, "Select text and enable a cloud provider to edit", Toast.LENGTH_SHORT).show()
        }
        panel.addView(status, -1, dp(if (landscape) 40 else 48))
        panel.addView(meter, LinearLayout.LayoutParams(dp(236), dp(if (landscape) 32 else 54)).apply {
            bottomMargin = dp(if (landscape) 8 else 16)
        })
        panel.addView(mic, dp(232), dp(if (landscape) 48 else 56))
        val actions = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            val keys = listOf(button("Keyboard") { abandon(); previous() }, secondary,
                button("Murmur") { openApp() })
            for (key in keys) addView(key, LinearLayout.LayoutParams(0, -1, 1f))
        }
        panel.addView(actions, LinearLayout.LayoutParams(-1, dp(52)).apply {
            topMargin = dp(if (landscape) 4 else 10)
        })
        return panel
    }

    private fun previous(allowPicker: Boolean = true) {
        if (returning) return
        returning = true
        if (!runCatching { switchToPreviousInputMethod() }.getOrDefault(false) && allowPicker) {
            returning = false
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
    }

    private fun openApp() {
        abandon()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        returning = false
        abandon()
        start = info.initialSelStart
        end = info.initialSelEnd
        observe?.cancel()
        observe = scope.launch { Murmur.state.collect { render(it) } }
    }

    private fun blocked() = currentInputEditorInfo?.let { protectedField(it.inputType, it.imeOptions) } ?: true

    private fun render(state: DictationState) {
        if (!state.phase.isActive) owner = false
        val busy = state.phase.isActive || pending?.isActive == true
        val protected = blocked()
        mic.isEnabled = !protected && (!busy || (owner && state.phase == Phase.Listening))
        val cancellable = owner || pending?.isActive == true
        val actionLabel = if (cancellable) "Cancel" else "Edit"
        if (secondary.text != actionLabel) secondary.text = actionLabel
        meter.update(owner && state.phase == Phase.Listening, state.levels.lastOrNull() ?: 0f)
        mic.alpha = if (mic.isEnabled) 1f else .58f
        val label = when {
            protected -> "Unavailable"
            owner && state.phase == Phase.Listening -> "Finish"
            busy -> "Working…"
            else -> "Dictate"
        }
        if (mic.text != label) mic.text = label
        val hint = when {
            protected -> "Private field · switch keyboards"
            owner && state.partial.isNotBlank() -> state.partial.takeLast(85)
            owner && state.statusHint.isNotBlank() -> state.statusHint
            owner && state.phase == Phase.Listening -> "Listening…"
            state.error != null -> state.error
            busy -> "Preparing your dictation…"
            else -> "Murmur Voice  ·  " + Prefs.provider(this).label
        }
        if (status.text != hint) status.text = hint
    }

    private fun tap(edit: Boolean = false) {
        if (owner) { DictationService.instance?.finish(); return }
        if (blocked() || pending?.isActive == true || Murmur.state.value.phase.isActive) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            (!Prefs.useCloud(this) && !Engine.isModelInstalled(this))) return openApp()
        val token = generation
        val connection = currentInputConnection ?: return
        val pkg = currentInputEditorInfo?.packageName ?: return
        pending = scope.launch(start = CoroutineStart.LAZY) {
            if (Murmur.state.value.phase == Phase.Off) {
                runCatching { DictationService.start(this@MurmurKeyboard) }.onFailure { openApp(); return@launch }
            }
            val ready = withTimeoutOrNull(10000) {
                while (Murmur.state.value.phase != Phase.Ready) delay(80)
                true
            }
            if (ready != true) { openApp(); return@launch }
            if (token != generation || blocked() || currentInputConnection !== connection) return@launch
            // Only send a selection to the cloud when explicitly requested by the user.
            val selected = if (edit) connection.getSelectedText(0)?.toString() else null
            if (edit && selected.isNullOrBlank()) return@launch
            owner = true
            if (DictationService.instance?.listen(appPackage = pkg, selectedText = selected) { text ->
                    if (token != generation || currentInputConnection !== connection ||
                        currentInputEditorInfo?.packageName != pkg || blocked()) return@listen
                    if (edit && selected != connection.getSelectedText(0)?.toString()) return@listen
                    val insertion = if (edit) text else Insertion.fit(
                        connection.getTextBeforeCursor(24, 0)?.toString().orEmpty(), text,
                        connection.getTextAfterCursor(24, 0)?.toString().orEmpty())
                    owner = false
                    if (!connection.commitText(insertion, 1)) {
                        Toast.makeText(this@MurmurKeyboard, "Saved in Murmur History", Toast.LENGTH_SHORT).show()
                    }
                    previous()
                } != true) owner = false
        }
        pending?.invokeOnCompletion { if (token == generation) render(Murmur.state.value) }
        pending?.start()
        render(Murmur.state.value)
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (newSelStart != start || newSelEnd != end) {
            start = newSelStart
            end = newSelEnd
            abandon()
        }
    }

    private fun abandon() {
        generation++
        pending?.cancel()
        pending = null
        if (owner) DictationService.instance?.cancel()
        owner = false
        if (::mic.isInitialized) render(Murmur.state.value)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        observe?.cancel()
        abandon()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        // Respect a manual change to another keyboard. Only return while Murmur is still selected.
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (selected != null && ComponentName.unflattenFromString(selected)?.packageName == packageName) {
            previous(allowPicker = false)
        }
    }

    override fun onDestroy() {
        abandon()
        scope.cancel()
        super.onDestroy()
    }
}
