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
import android.view.MotionEvent
import android.view.inputmethod.InputConnection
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

internal data class LastInsertion(val start: Int, val text: String) {
    val end get() = start + text.length
    fun atCursor(left: Int, right: Int) = start >= 0 && left == end && right == end
    fun matches(left: Int, right: Int, preceding: CharSequence?) =
        atCursor(left, right) && text.isNotEmpty() && preceding?.toString() == text
}

internal class KeyboardViews(
    val root: LinearLayout,
    val status: TextView,
    val meter: VoiceWaveView,
    val mic: Button,
    val secondary: Button,
    val language: Button,
    val style: Button,
    val undo: Button,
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
    val language = button("Language") {}
    val style = button("Style") {}
    val undo = button("Undo") {}
    val tools = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER
        for (key in listOf(language, style, undo)) {
            key.setTextColor(accent)
            key.maxLines = 1
            addView(key, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }
    panel.addView(tools, LinearLayout.LayoutParams(-1, dp(48)))
    return KeyboardViews(panel, status, meter, mic, secondary, language, style, undo)
}

class MurmurKeyboard : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val guard = KeyboardSessionGuard()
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
    private lateinit var tools: KeyboardViews
    private var last: LastInsertion? = null
    private var lastConnection: InputConnection? = null
    private var lastPackage: String? = null
    private var stay = false
    private var holding = false
    private var releasePending = false

    private fun forgetLast() {
        last = null
        lastConnection = null
        lastPackage = null
    }

    private fun useLast(select: Boolean) {
        val insertion = last ?: return
        val connection = currentInputConnection ?: return
        if (blocked() || connection !== lastConnection || currentInputEditorInfo?.packageName != lastPackage ||
            Murmur.state.value.phase.isActive || pending?.isActive == true) return
        val before = runCatching { connection.getTextBeforeCursor(insertion.text.length, 0) }.getOrNull()
        forgetLast()
        val ok = insertion.matches(guard.selStart, guard.selEnd, before) && runCatching {
            if (select) connection.setSelection(insertion.start, insertion.end)
            else connection.deleteSurroundingText(insertion.text.length, 0)
        }.getOrDefault(false)
        if (!ok) Toast.makeText(this, "Text changed or unavailable", Toast.LENGTH_SHORT).show()
        render(Murmur.state.value)
    }

    private fun changeProfile(language: Boolean) {
        val pkg = currentInputEditorInfo?.packageName ?: return
        if (blocked() || pending?.isActive == true || Murmur.state.value.phase.isActive) return
        if (language) {
            val values = listOf(null) + Language.entries
            val index = values.indexOf(Prefs.appLanguage(this, pkg))
            Prefs.setAppLanguage(this, pkg, values[(index + 1) % values.size])
        } else {
            val styles = AppStyle.entries
            val index = Prefs.appStyle(this, pkg).ordinal
            Prefs.setAppStyle(this, pkg, styles[(index + 1) % styles.size])
        }
        render(Murmur.state.value)
        Toast.makeText(this, "Saved for this app", Toast.LENGTH_SHORT).show()
    }

    // Long press starts capture. A quick tap remains a normal accessible click.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun installHoldGesture() {
        mic.setOnLongClickListener {
            if (owner || blocked() || Murmur.state.value.phase.isActive) return@setOnLongClickListener false
            holding = true
            tap()
            true
        }
        mic.setOnTouchListener { _, event ->
            if (holding) when (event.actionMasked) {
                MotionEvent.ACTION_UP -> {
                    holding = false
                    if (owner) DictationService.instance?.finish()
                    else if (pending?.isActive == true) releasePending = true
                }
                MotionEvent.ACTION_CANCEL -> abandon()
                MotionEvent.ACTION_MOVE -> if (event.x < -32 * resources.displayMetrics.density) abandon()
            }
            false
        }
    }

    override fun onCreate() {
        super.onCreate()
        val appCtx = applicationContext
        DictationService.diskPool.execute {
            runCatching {
                Prefs.warmCache(appCtx)
                PersonalMemory.load(appCtx)
            }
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
                } else if (last != null && guard.selStart == guard.selEnd) useLast(select = true)
                else if (!blocked() && guard.selStart != guard.selEnd && Prefs.useCloud(this)) tap(true)
                else Toast.makeText(this, "Select text and enable a cloud provider to edit", Toast.LENGTH_SHORT).show()
            },
            onKeyboard = { abandon(); previous() },
            onApp = { openApp() },
        )
        tools = views
        views.language.setOnClickListener { changeProfile(true) }
        views.style.setOnClickListener { changeProfile(false) }
        views.undo.setOnClickListener { useLast(select = false) }
        status = views.status
        meter = views.meter
        mic = views.mic
        secondary = views.secondary
        installHoldGesture()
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
        stay = Prefs.stayOpen(this)
        providerLabel = Prefs.provider(this).label
        abandon()
        guard.startField(info.initialSelStart, info.initialSelEnd)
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
        abandon()
        super.onFinishInput()
    }

    private fun blocked() = currentInputEditorInfo?.let { protectedField(it.inputType, it.imeOptions) } ?: true

    private fun render(state: DictationState) {
        if (!state.phase.isActive) owner = false
        val busy = state.phase.isActive || pending?.isActive == true
        val protected = blocked()
        mic.isEnabled = !protected && (!busy || holding || (owner && state.phase == Phase.Listening))
        val cancellable = owner || pending?.isActive == true
        val pkg = currentInputEditorInfo?.packageName
        val canUndo = !protected && !busy && last?.atCursor(guard.selStart, guard.selEnd) == true
        val actionLabel = when {
            cancellable -> "Cancel"
            canUndo -> "Select last"
            else -> "Edit"
        }
        tools.undo.isEnabled = canUndo
        tools.undo.alpha = if (canUndo) 1f else .38f
        for (key in listOf(tools.language, tools.style)) {
            key.isEnabled = !protected && !busy
            key.alpha = if (key.isEnabled) 1f else .5f
        }
        val lang = if (protected) "Language" else Prefs.appLanguage(this, pkg)?.label
            ?: "↳ " + Prefs.language(this).label
        val style = if (protected) "Style" else Prefs.appStyle(this, pkg).label
        if (tools.language.text != lang) tools.language.text = lang
        if (tools.style.text != style) tools.style.text = style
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
            else -> "Murmur Voice  ·  " + providerLabel.ifEmpty { Prefs.provider(this).label } +
                if (Prefs.saveKeyboard(this)) "" else "  ·  History off"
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
            if (releasePending) {
                releasePending = false
                Toast.makeText(this@MurmurKeyboard, "Hold until the microphone is ready", Toast.LENGTH_SHORT).show()
                return@launch
            }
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
            forgetLast()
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
                    val start = guard.selStart
                    val collapsed = start >= 0 && start == guard.selEnd
                    owner = false
                    val committed = runCatching { connection.commitText(insertion, 1) }.getOrDefault(false)
                    if (!committed) {
                        val message = if (Prefs.saveKeyboard(this@MurmurKeyboard)) "Check Murmur History"
                            else "Couldn’t insert. Keyboard history is off."
                        Toast.makeText(this@MurmurKeyboard, message, Toast.LENGTH_SHORT).show()
                    } else if (stay && !edit && collapsed && insertion.length in 1..2048 &&
                        currentInputConnection === connection && !blocked() && guard.generation == token) {
                        last = LastInsertion(start, insertion)
                        lastConnection = connection
                        lastPackage = pkg
                    }
                    if (!stay) previous()
                } != true) owner = false
        }
        pending?.invokeOnCompletion { if (token == guard.generation) render(Murmur.state.value) }
        pending?.start()
        render(Murmur.state.value)
    }

    private fun fitAtCursor(connection: android.view.inputmethod.InputConnection, text: String): String {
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
            val keep = last?.atCursor(newSelStart, newSelEnd) == true && !blocked() &&
                currentInputConnection === lastConnection && currentInputEditorInfo?.packageName == lastPackage
            abandon(keepInsertion = keep)
        }
    }

    private fun abandon(keepInsertion: Boolean = false) {
        if (!keepInsertion) forgetLast()
        holding = false
        releasePending = false
        guard.invalidate()
        pending?.cancel()
        pending = null
        if (owner) DictationService.instance?.cancel()
        owner = false
        if (::mic.isInitialized) render(Murmur.state.value)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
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
