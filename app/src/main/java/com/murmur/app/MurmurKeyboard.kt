package com.murmur.app

import android.Manifest
import android.content.Context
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
import kotlinx.coroutines.flow.first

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

internal fun isEditableSelectionAllowed(provider: Provider, selected: String?): Boolean =
    !selected.isNullOrBlank() && (!provider.google || !Gemini.isOversizedSourceText(selected))

internal class KeyboardSessionGuard {
    var generation: Int = 0
        private set
    var selStart: Int = -1
        private set
    var selEnd: Int = -1
        private set

    fun startField(initialSelStart: Int, initialSelEnd: Int): Int {
        generation++
        selStart = initialSelStart
        selEnd = initialSelEnd
        return generation
    }

    fun updateSelection(newSelStart: Int, newSelEnd: Int): Boolean {
        if (newSelStart == selStart && newSelEnd == selEnd) return false
        selStart = newSelStart
        selEnd = newSelEnd
        generation++
        return true
    }

    fun invalidate(): Int {
        generation++
        return generation
    }

    fun canStart(
        token: Int,
        protected: Boolean,
        sameConnection: Boolean,
        expectedPackage: String,
        currentPackage: String?,
    ): Boolean =
        token == generation && !protected && sameConnection && currentPackage == expectedPackage

    fun readInitialSelection(
        token: Int,
        protected: Boolean,
        sameConnection: Boolean,
        expectedPackage: String,
        currentPackage: String?,
        edit: Boolean,
        readSelection: () -> String?,
    ): String? {
        if (!edit) return null
        if (!canStart(token, protected, sameConnection, expectedPackage, currentPackage)) return null
        return readSelection()?.takeIf { it.isNotBlank() }
    }

    fun canCommit(
        token: Int,
        protected: Boolean,
        sameConnection: Boolean,
        expectedPackage: String,
        currentPackage: String?,
        edit: Boolean,
        expectedSelection: String?,
        readSelection: () -> String? = { null },
    ): Boolean {
        if (token != generation || protected || !sameConnection) return false
        if (currentPackage != expectedPackage) return false
        if (edit && expectedSelection != readSelection()) return false
        return true
    }
}

/**
 * Caches API 30+ `EditorInfo.getInitialTextBeforeCursor/AfterCursor` captured during
 * `onStartInputView` for zero-IPC `fitAtCursor()` formatting on commit. Invalidated immediately
 * on any selection change, protected field, commit, or input finish.
 */
internal class InitialSurroundingCache {
    private var before: String? = null
    private var after: String? = null
    private var valid: Boolean = false

    fun capture(beforeText: CharSequence?, afterText: CharSequence?) {
        if (beforeText != null && afterText != null) {
            before = beforeText.toString()
            after = afterText.toString()
            valid = true
        } else {
            invalidate()
        }
    }

    fun consume(): Pair<String, String>? {
        if (!valid) return null
        val out = before.orEmpty() to after.orEmpty()
        invalidate()
        return out
    }

    fun invalidate() {
        before = null
        after = null
        valid = false
    }
}

internal class KeyboardViews(
    val root: LinearLayout,
    val status: TextView,
    val meter: VoiceWaveView,
    val mic: Button,
    val secondary: Button,
)

internal fun buildKeyboardPanel(
    ctx: Context,
    themeMode: ThemeMode,
    dark: Boolean,
    landscape: Boolean,
    onMic: () -> Unit,
    onSecondary: () -> Unit,
    onKeyboard: () -> Unit,
    onApp: () -> Unit,
): KeyboardViews {
    fun dp(size: Int) = (size * ctx.resources.displayMetrics.density).toInt()
    val ink = if (dark) Color.rgb(248, 245, 239) else Color.rgb(32, 31, 28)
    val accent = if (dark) Color.rgb(255, 148, 111) else Color.rgb(170, 61, 31)
    fun button(label: String, action: () -> Unit) = Button(ctx).apply {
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
    val panel = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundColor(when {
            themeMode == ThemeMode.Amoled -> Color.BLACK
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
    val status = TextView(ctx).apply {
        setTextColor(ink)
        gravity = Gravity.CENTER
        textSize = 16f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    val meter = VoiceWaveView(ctx).apply { waveColor = accent }
    val mic = button("Dictate", onMic).apply {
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
    val secondary = button("Edit", onSecondary)
    panel.addView(status, -1, dp(if (landscape) 40 else 48))
    panel.addView(meter, LinearLayout.LayoutParams(dp(236), dp(if (landscape) 32 else 54)).apply {
        bottomMargin = dp(if (landscape) 8 else 16)
    })
    panel.addView(mic, dp(232), dp(if (landscape) 48 else 56))
    val actions = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER
        val keys = listOf(button("Keyboard", onKeyboard), secondary, button("Murmur", onApp))
        for (key in keys) addView(key, LinearLayout.LayoutParams(0, -1, 1f))
    }
    panel.addView(actions, LinearLayout.LayoutParams(-1, dp(52)).apply {
        topMargin = dp(if (landscape) 4 else 10)
    })
    return KeyboardViews(panel, status, meter, mic, secondary)
}

class MurmurKeyboard : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val guard = KeyboardSessionGuard()
    private val initialSurrounding = InitialSurroundingCache()
    private var observe: Job? = null
    private var levelObserve: Job? = null
    private var pending: Job? = null
    private var owner = false
    private var providerLabel = ""
    private lateinit var status: TextView
    private lateinit var mic: Button
    private lateinit var secondary: Button
    private lateinit var meter: VoiceWaveView
    private var returning = false

    override fun onCreate() {
        super.onCreate()
        val appCtx = applicationContext
        AppExecutors.fastWarmPool.execute {
            runCatching { Prefs.warmCache(appCtx) }
        }
        AppExecutors.bgDiskPool.execute {
            runCatching { PersonalMemory.load(appCtx) }
        }
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        val themeMode = Prefs.theme(this)
        val dark = when (themeMode) {
            ThemeMode.System -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            ThemeMode.Light -> false
            else -> true
        }
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val views = buildKeyboardPanel(
            ctx = this,
            themeMode = themeMode,
            dark = dark,
            landscape = landscape,
            onMic = { tap() },
            onSecondary = {
                if (owner || pending?.isActive == true) {
                    abandon()
                    previous()
                } else if (!blocked() && guard.selStart != guard.selEnd && Prefs.useCloud(this)) tap(true)
                else Toast.makeText(this, "Select text and enable a cloud provider to edit", Toast.LENGTH_SHORT).show()
            },
            onKeyboard = { abandon(); previous() },
            onApp = { openApp() },
        )
        status = views.status
        meter = views.meter
        mic = views.mic
        secondary = views.secondary
        return views.root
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
        providerLabel = Prefs.provider(this).label
        abandon()
        guard.startField(info.initialSelStart, info.initialSelEnd)
        val isProtected = protectedField(info.inputType, info.imeOptions)
        if (Build.VERSION.SDK_INT >= 30 && !isProtected) {
            val before = runCatching { info.getInitialTextBeforeCursor(24, 0) }.getOrNull()
            val after = runCatching { info.getInitialTextAfterCursor(24, 0) }.getOrNull()
            initialSurrounding.capture(before, after)
        } else {
            initialSurrounding.invalidate()
        }
        if (!isProtected && Prefs.useCloud(this)) {
            val appCtx = applicationContext
            AppExecutors.netPool.execute {
                runCatching {
                    val active = Prefs.provider(appCtx)
                    if (active.google) {
                        Gemini.warmUp()
                        Gemini.warmUpNetwork(forLiveWebSocket = active == Provider.Live)
                    } else if (active == Provider.Groq) {
                        GroqClient.warmUp()
                    }
                    Unit
                }
            }
        }
        observe?.cancel()
        levelObserve?.cancel()
        observe = scope.launch { Murmur.state.collect { render(it) } }
        levelObserve = scope.launch {
            Murmur.audioLevel.collect { level ->
                if (::meter.isInitialized) {
                    meter.update(owner && Murmur.state.value.phase == Phase.Listening, level)
                }
            }
        }
    }

    override fun onFinishInput() {
        initialSurrounding.invalidate()
        abandon()
        super.onFinishInput()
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
        meter.update(owner && state.phase == Phase.Listening, Murmur.audioLevel.value)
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
            else -> "Murmur Voice  ·  " + providerLabel.ifEmpty { Prefs.provider(this).label }
        }
        if (status.text != hint) status.text = hint
    }

    private fun tap(edit: Boolean = false) {
        if (owner) { DictationService.instance?.finish(); return }
        if (blocked() || pending?.isActive == true || Murmur.state.value.phase.isActive) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            (!Prefs.useCloud(this) && !Engine.isModelInstalled(this))) return openApp()
        val token = guard.generation
        val connection = currentInputConnection ?: return
        val pkg = currentInputEditorInfo?.packageName ?: return
        pending = scope.launch(start = CoroutineStart.LAZY) {
            if (Murmur.state.value.phase == Phase.Off) {
                runCatching { DictationService.start(this@MurmurKeyboard) }.onFailure { openApp(); return@launch }
            }
            val ready = withTimeoutOrNull(10000) {
                Murmur.state.first { it.phase == Phase.Ready || (it.phase == Phase.Off && it.error != null) }
                    .phase == Phase.Ready
            }
            if (ready != true) { openApp(); return@launch }
            val startProtected = blocked()
            val startSameConn = currentInputConnection === connection
            val startPkg = currentInputEditorInfo?.packageName
            if (!guard.canStart(token, startProtected, startSameConn, pkg, startPkg)) return@launch
            // Only read and send a selection to the cloud when explicitly requested and all guards pass.
            val selected = guard.readInitialSelection(
                token = token,
                protected = startProtected,
                sameConnection = startSameConn,
                expectedPackage = pkg,
                currentPackage = startPkg,
                edit = edit,
                readSelection = { connection.getSelectedText(0)?.toString() },
            )
            if (edit && selected == null) return@launch
            if (edit && !isEditableSelectionAllowed(Prefs.provider(this@MurmurKeyboard), selected)) return@launch
            owner = true
            if (DictationService.instance?.listen(appPackage = pkg, selectedText = selected) { text ->
                    if (!guard.canCommit(
                            token = token,
                            protected = blocked(),
                            sameConnection = currentInputConnection === connection,
                            expectedPackage = pkg,
                            currentPackage = currentInputEditorInfo?.packageName,
                            edit = edit,
                            expectedSelection = selected,
                            readSelection = { connection.getSelectedText(0)?.toString() },
                        )
                    ) return@listen
                    val insertion = if (edit) text else fitAtCursor(connection, text)
                    owner = false
                    if (!connection.commitText(insertion, 1)) {
                        Toast.makeText(this@MurmurKeyboard, "Saved in Murmur History", Toast.LENGTH_SHORT).show()
                    }
                    previous()
                } != true) owner = false
        }
        pending?.invokeOnCompletion { if (token == guard.generation) render(Murmur.state.value) }
        pending?.start()
        render(Murmur.state.value)
    }

    private fun fitAtCursor(connection: android.view.inputmethod.InputConnection, text: String): String {
        initialSurrounding.consume()?.let { (before, after) ->
            return Insertion.fit(before, text, after)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val surrounding = runCatching { connection.getSurroundingText(24, 24, 0) }.getOrNull()
            if (surrounding != null) {
                val full = surrounding.text
                val s = surrounding.selectionStart.coerceIn(0, full.length)
                val e = surrounding.selectionEnd.coerceIn(s, full.length)
                return Insertion.fit(full.subSequence(0, s).toString(), text, full.subSequence(e, full.length).toString())
            }
        }
        return Insertion.fit(
            connection.getTextBeforeCursor(24, 0)?.toString().orEmpty(),
            text,
            connection.getTextAfterCursor(24, 0)?.toString().orEmpty(),
        )
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (guard.updateSelection(newSelStart, newSelEnd)) {
            initialSurrounding.invalidate()
            abandon()
        }
    }

    private fun abandon() {
        guard.invalidate()
        pending?.cancel()
        pending = null
        if (owner) DictationService.instance?.cancel()
        owner = false
        if (::mic.isInitialized) render(Murmur.state.value)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        initialSurrounding.invalidate()
        observe?.cancel()
        levelObserve?.cancel()
        abandon()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        if (returning) return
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
