package com.murmur.app

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating voice bubble + universal text insertion + passive auto-learning from edits.
 *
 * Uses TWO fixed-size overlay windows (`dotRoot` 60dp x 60dp, `pillRoot` 280dp x 60dp) that
 * NEVER change width or height after creation. Handing off between them on Choreographer frames
 * at exact matching screen pixels eliminates Android SurfaceFlinger's window-resize glitch
 * completely (no left-right jump on cancel or accept).
 */
class BubbleService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val owner = OverlayOwner()
    private lateinit var wm: WindowManager

    // Window 1: collapsed 60dp dot (middle z-order, never resized).
    private var dotRoot: TouchFrame? = null
    private var dotLp: WindowManager.LayoutParams? = null

    // Window 2: expanded 280dp pill (top z-order, never resized).
    private var pillRoot: TouchFrame? = null
    private var pillLp: WindowManager.LayoutParams? = null

    private var lastImeTop: Int? = null
    private val imeTopByApp = HashMap<String?, Int>()

    private val visible = mutableStateOf(false)
    private val pillActive = mutableStateOf(false)
    private val pillSessionGen = mutableIntStateOf(0)
    private val growRight = mutableStateOf(false)
    private val dotOffsetPx = mutableIntStateOf(0)

    private var handoffGen = 0
    private var pillWindowShown = false
    /** True while user is holding the dot for push-to-talk; keeps dotRoot touchable until finger lifts. */
    private var holdActive = false

    /** Collapsed bubble's distance from the right screen edge, in px (compatible with Prefs). */
    private var baseX = 0

    /** The text field dictation will go into, captured when listening starts. */
    private var target: AccessibilityNodeInfo? = null
    private var lastFocused: AccessibilityNodeInfo? = null

    private val insertedTick = mutableIntStateOf(0)
    private val errorTick = mutableIntStateOf(0)
    private var destroyed = false
    private var configKey: Triple<Int, Int, Int>? = null

    // ---- Passive auto-learning from post-dictation user edits ----
    private data class RecentInsert(
        val pkg: String?,
        val before: String,
        val inserted: String,
        val after: String,
        val atMs: Long,
    )
    private var recentInsert: RecentInsert? = null
    private var pendingObservedText: String? = null
    private val learnDebounce = Runnable { processObservedEdit() }

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).roundToInt()
    private fun dotWinW() = dp(BUBBLE_HEIGHT_DP + 2 * BUBBLE_MARGIN_DP)
    private fun pillWinW() = dp(PILL_WIDTH_DP + 2 * BUBBLE_MARGIN_DP)
    private fun winH() = dp(BUBBLE_HEIGHT_DP + 2 * BUBBLE_MARGIN_DP)

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        baseX = Prefs.bubbleX(this) ?: dp(12)
        owner.start()
        configKey = configKey(resources.configuration)

        scope.launch {
            var wasActive = false
            Murmur.state.map { it.phase.isActive }.distinctUntilChanged().collect { active ->
                pillRoot?.keepScreenOn = active
                dotRoot?.keepScreenOn = active
                if (active) {
                    if (!wasActive) haptic(HapticFeedbackConstants.CONTEXT_CLICK)
                    beginExpand()
                } else if (wasActive) {
                    onDictationEnded()
                    beginCollapse()
                }
                wasActive = active
            }
        }
    }

    private fun beginExpand() {
        val pRoot = pillRoot ?: return
        val pLp = pillLp ?: return
        val dLp = dotLp ?: return
        main.removeCallbacks(collapseFailsafe)
        settle?.cancel()

        handoffGen++
        val gen = handoffGen
        syncPillGeometry(dLp.y)
        pillSessionGen.intValue = gen
        pillActive.value = true

        // Disable touches on dot unless hold-to-talk owns the active finger gesture.
        if (!holdActive) {
            dLp.flags = dLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updateDotLayout(dLp)
        }

        pLp.flags = pLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        updatePillLayout(pLp)
        pRoot.visibility = View.VISIBLE
        pillWindowShown = true
    }

    private fun onPillPainted(gen: Int) {
        if (gen != handoffGen || !pillActive.value || !pillWindowShown) return
        if (!holdActive) dotRoot?.visibility = View.INVISIBLE
    }

    private fun beginCollapse() {
        pillActive.value = false
        val gen = handoffGen
        main.removeCallbacks(collapseFailsafe)
        // Backup in case Compose is throttled (e.g., screen locks mid-collapse).
        main.postDelayed(collapseFailsafe, 650)
        if (!pillWindowShown) {
            onPillCollapsed(gen)
        }
    }

    private val collapseFailsafe = Runnable { onPillCollapsed(handoffGen) }

    private fun onPillCollapsed(gen: Int) {
        if (gen != handoffGen || Murmur.state.value.phase.isActive) return
        main.removeCallbacks(collapseFailsafe)
        val dRoot = dotRoot
        val dLp = dotLp
        val pRoot = pillRoot
        val pLp = pillLp
        if (dRoot == null || dLp == null || pRoot == null || pLp == null) return

        // Keep dot at exact matching screen position before showing it underneath the pill.
        val screenW = screenSize().x
        dLp.x = dotScreenX(screenW)
        dLp.y = pLp.y
        if (visible.value) {
            dLp.flags = dLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            updateDotLayout(dLp)
            dRoot.visibility = View.VISIBLE
            // Wait two animation frames so dotRoot is 100% composited beneath pillRoot before hiding pillRoot.
            dRoot.postOnAnimation {
                dRoot.postOnAnimation {
                    if (gen != handoffGen || Murmur.state.value.phase.isActive) return@postOnAnimation
                    hidePillWindow()
                    refresh()
                }
            }
        } else {
            hidePillWindow()
            dRoot.visibility = View.INVISIBLE
            dLp.flags = dLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updateDotLayout(dLp)
        }
    }

    private fun hidePillWindow() {
        pillWindowShown = false
        pillRoot?.visibility = View.INVISIBLE
        pillLp?.let { lp ->
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updatePillLayout(lp)
        }
    }

    private fun onDictationEnded() {
        val error = Murmur.state.value.error ?: return
        if (!visible.value) return
        errorTick.intValue++
        haptic(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
        Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
    }

    private fun haptic(type: Int) {
        (if (pillWindowShown) pillRoot else dotRoot)?.performHapticFeedback(type)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (dragging) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_CLICKED -> onFieldEvent(event)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onTextChangedEvent(event)
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (event.windowChanges and WINDOW_CHANGES == 0) return
                main.removeCallbacks(refreshNow)
                main.post(refreshNow)
            }
            else -> {
                main.removeCallbacks(refreshNow)
                main.post(refreshNow)
            }
        }
    }

    private fun onFieldEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.className?.contains("EditText") != true
        ) return
        val field = event.source?.takeIf { it.isEditable } ?: return
        if (event.isPassword || isPassword(field)) {
            lastFocused = null
            recentInsert = null
            main.removeCallbacks(confirmKeyboard)
            if (!Murmur.state.value.phase.isActive && !pillWindowShown) hide()
            return
        }
        lastFocused = field
        val pkg = event.packageName?.toString()
        if (!visible.value) (imeTopByApp[pkg] ?: lastImeTop)?.let { show(it) }
        main.removeCallbacks(confirmKeyboard)
        main.postDelayed(confirmKeyboard, 800)
    }

    /**
     * Passively detects quick manual fixes right after dictation (within 20 s in the same
     * non-password field) so Murmur learns names, technical terms, and repeated mishearings
     * automatically. Drops all unrelated text events in O(1) without touching nodes.
     */
    private fun onTextChangedEvent(event: AccessibilityEvent) {
        val recent = recentInsert ?: return
        if (event.isPassword || !Prefs.autoLearn(this)) return
        val age = SystemClock.elapsedRealtime() - recent.atMs
        if (age > AUTO_LEARN_WINDOW_MS) {
            recentInsert = null
            return
        }
        if (age < 400L) return // Ignore the event fired by Murmur's own SET_TEXT / PASTE.
        val pkg = event.packageName?.toString()
        if (recent.pkg != null && pkg != null && recent.pkg != pkg) return
        val fullText = event.text?.joinToString("")?.takeIf { it.isNotEmpty() } ?: return
        if (fullText.length > recent.before.length + recent.inserted.length + recent.after.length + 120) return
        pendingObservedText = fullText
        main.removeCallbacks(learnDebounce)
        main.postDelayed(learnDebounce, 1_800)
    }

    private fun processObservedEdit() {
        val recent = recentInsert ?: return
        val observed = pendingObservedText ?: return
        pendingObservedText = null
        if (!Prefs.autoLearn(this)) return

        // Extract the edited portion corresponding to what Murmur inserted.
        val start = if (recent.before.isEmpty() || observed.startsWith(recent.before)) recent.before.length else return
        val end = if (recent.after.isEmpty()) {
            observed.length
        } else if (observed.endsWith(recent.after) && observed.length - recent.after.length >= start) {
            observed.length - recent.after.length
        } else {
            return
        }
        val editedSpan = observed.substring(start, end).trim()
        val origSpan = recent.inserted.trim()
        if (editedSpan.isEmpty() || editedSpan == origSpan) return

        // Learn once per insertion window so incremental edits don't double-count.
        recentInsert = null
        PersonalMemory.learnFromEdit(applicationContext, origSpan, editedSpan, autoLearned = true)
    }

    private val refreshNow = Runnable { refresh() }
    private val confirmKeyboard = Runnable { refresh() }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val key = configKey(newConfig)
        if (key == configKey) return
        configKey = key
        lastImeTop = null
        imeTopByApp.clear()
        val dLp = dotLp ?: return
        val screen = screenSize()
        dLp.x = dotScreenX(screen.x)
        dLp.y = dLp.y.coerceIn(0, maxOf(0, screen.y - winH()))
        updateDotLayout(dLp)
        syncPillGeometry(dLp.y)
    }

    private fun configKey(c: Configuration) = Triple(c.orientation, c.screenWidthDp, c.screenHeightDp)

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        settle?.cancel()
        pillRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        dotRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        closeRoot?.let { runCatching { wm.removeViewImmediate(it) } }
        pillRoot = null
        dotRoot = null
        closeRoot = null
        pillLp = null
        dotLp = null
        target = null
        lastFocused = null
        recentInsert = null
        owner.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun refresh() {
        if (dragging) return
        val ime = try {
            windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) {
            null
        }
        val busy = Murmur.state.value.phase.isActive || pillWindowShown
        if (ime == null) {
            if (!busy) hide()
            return
        }
        if (!busy && (!visible.value || lastFocused == null)) lastFocused = focusedEditable()
        val top = keyboardTop(ime)
        lastImeTop = top
        lastFocused?.packageName?.toString()?.let { imeTopByApp[it] = top }
        if (!busy && lastFocused?.let(::isPassword) == true) hide() else show(top)
    }

    private fun keyboardTop(ime: AccessibilityWindowInfo): Int {
        if (Build.VERSION.SDK_INT >= 33) {
            val region = Region()
            ime.getRegionInScreen(region)
            val minWidth = screenSize().x * 0.9f
            var top = Int.MAX_VALUE
            val rect = Rect()
            val rects = RegionIterator(region)
            while (rects.next(rect)) {
                if (rect.width() >= minWidth) top = minOf(top, rect.top)
            }
            if (top != Int.MAX_VALUE) return top
        }
        val r = Rect()
        ime.getBoundsInScreen(r)
        return r.top
    }

    private val reanchor = Runnable {
        val y = pendingY ?: return@Runnable
        if (dragging || pillWindowShown) return@Runnable
        moveVertical(y)
    }
    private var pendingY: Int? = null

    private fun show(imeTop: Int) {
        if (!visible.value && Prefs.bubbleClosed(this)) return
        if (dotLp == null && !createViews(imeTop)) return
        val dLp = dotLp ?: return
        val dRoot = dotRoot ?: return

        if (!visible.value) {
            main.removeCallbacks(reanchor)
            val y = anchorY(imeTop)
            val screenW = screenSize().x
            dLp.x = dotScreenX(screenW)
            dLp.y = y
            if (!pillWindowShown) {
                dLp.flags = dLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                dRoot.visibility = View.VISIBLE
            }
            updateDotLayout(dLp)
            syncPillGeometry(y)
            visible.value = true
            return
        }
        // Never fight the settle animation or a collapsing pill.
        if (settle?.isRunning == true || pillWindowShown) return
        val y = anchorY(imeTop)
        main.removeCallbacks(reanchor)
        if (y < dLp.y - dp(6)) {
            moveVertical(y)
        } else if (abs(y - dLp.y) > dp(6)) {
            pendingY = y
            main.postDelayed(reanchor, 250)
        }
    }

    private fun moveVertical(y: Int) {
        val dLp = dotLp ?: return
        if (dLp.y != y) {
            dLp.y = y
            updateDotLayout(dLp)
        }
        pillLp?.let { pLp ->
            if (pLp.y != y) {
                pLp.y = y
                updatePillLayout(pLp)
            }
        }
    }

    private fun createViews(imeTop: Int): Boolean {
        val screen = screenSize()
        val y = anchorY(imeTop)
        val dotX = dotScreenX(screen.x)

        createCloseTarget()

        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        // 1. Collapsed dot window (fixed 60dp x 60dp, Gravity.TOP|START).
        val dLp = WindowManager.LayoutParams(
            dotWinW(),
            winH(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dotX
            this.y = y
        }
        val dCompose = ComposeView(this).apply {
            setContent {
                BubbleDot(
                    visible = visible.value,
                    insertedTick = insertedTick.intValue,
                    errorTick = errorTick.intValue,
                    onTap = ::onTap,
                    onHoldStart = ::onHoldStart,
                    onHoldEnd = ::onHoldEnd,
                    onHoldCancel = ::onHoldCancel,
                    onDragStart = { dragStart(fromPill = false) },
                    onDrag = ::drag,
                    onDragEnd = ::dragEnd,
                    onSwitchSide = ::switchSide,
                    onClose = { dotLp?.let { closeBubble(it, restore = false) } },
                )
            }
        }
        val dFrame = TouchFrame(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            addView(dCompose)
        }

        // 2. Expanded pill window (fixed 280dp x 60dp, added AFTER dot so it always z-orders on top).
        val pLp = WindowManager.LayoutParams(
            pillWinW(),
            winH(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = computePillX(dotX, screen.x)
            this.y = y
        }
        val pCompose = ComposeView(this).apply {
            setContent {
                BubblePill(
                    active = pillActive.value,
                    sessionGen = pillSessionGen.intValue,
                    growRight = growRight.value,
                    dotOffsetPx = dotOffsetPx.intValue,
                    insertedTick = insertedTick.intValue,
                    errorTick = errorTick.intValue,
                    onStop = ::onTap,
                    onCancel = { DictationService.instance?.cancel() },
                    onDragStart = { dragStart(fromPill = true) },
                    onDrag = ::drag,
                    onDragEnd = ::dragEnd,
                    onPillPainted = ::onPillPainted,
                    onCollapsed = ::onPillCollapsed,
                )
            }
        }
        val pFrame = TouchFrame(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            visibility = View.INVISIBLE
            addView(pCompose)
        }

        val addedDot = runCatching { wm.addView(dFrame, dLp) }.isSuccess
        if (!addedDot) return false
        val addedPill = runCatching { wm.addView(pFrame, pLp) }.isSuccess
        if (!addedPill) {
            runCatching { wm.removeViewImmediate(dFrame) }
            return false
        }
        dotRoot = dFrame
        dotLp = dLp
        pillRoot = pFrame
        pillLp = pLp
        syncPillGeometry(y)
        return true
    }

    private fun updateDotLayout(lp: WindowManager.LayoutParams) {
        dotRoot?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun updatePillLayout(lp: WindowManager.LayoutParams) {
        pillRoot?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun screenSize(): android.graphics.Point {
        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            runCatching { wm.currentWindowMetrics.bounds }.getOrNull()
        } else null
        if (bounds != null) return android.graphics.Point(bounds.width(), bounds.height())
        val m = resources.displayMetrics
        return android.graphics.Point(m.widthPixels, m.heightPixels)
    }

    /** Left-edge screen x of the 60dp dot window derived from saved right-edge [baseX]. */
    private fun dotScreenX(screenW: Int): Int {
        val small = dotWinW()
        baseX = baseX.coerceIn(0, maxOf(0, screenW - small))
        return (screenW - small - baseX).coerceIn(0, maxOf(0, screenW - small))
    }

    /** Left-edge screen x of the 280dp pill window, always fully on screen. */
    private fun computePillX(dotX: Int, screenW: Int): Int {
        val small = dotWinW()
        val wide = pillWinW()
        val right = dotX + small / 2 < screenW / 2
        growRight.value = right
        val raw = if (right) dotX else dotX + small - wide
        val px = raw.coerceIn(0, maxOf(0, screenW - wide))
        dotOffsetPx.intValue = (dotX - px).coerceIn(0, maxOf(0, wide - small))
        return px
    }

    private fun syncPillGeometry(y: Int) {
        val pLp = pillLp ?: return
        val screenW = screenSize().x
        val dotX = dotScreenX(screenW)
        val px = computePillX(dotX, screenW)
        if (pLp.x != px || pLp.y != y) {
            pLp.x = px
            pLp.y = y
            updatePillLayout(pLp)
        }
    }

    private fun aboveKeys(imeTop: Int) = imeTop - dp(BUBBLE_HEIGHT_DP + 2 * BUBBLE_MARGIN_DP + 6)

    private fun anchorY(imeTop: Int): Int {
        val aboveKeys = aboveKeys(imeTop)
        Prefs.bubbleLift(this)?.let { lift -> Prefs.setBubbleY(this, imeTop - lift) }
        val saved = Prefs.bubbleY(this) ?: return aboveKeys.coerceAtLeast(0)
        return minOf(saved, aboveKeys).coerceAtLeast(0)
    }

    private fun hide() {
        main.removeCallbacks(reanchor)
        if (!visible.value) return
        visible.value = false
        dotLp?.let { lp ->
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            updateDotLayout(lp)
        }
        hidePillWindow()
    }

    // ---- Dragging & close target ----
    private var dragging = false
    private var dragFromPill = false
    private var dragFromX = 0f
    private var dragFromY = 0f
    private var dragBaseX = 0
    private var dragBaseY = 0
    private var settle: ValueAnimator? = null

    private var closeRoot: ComposeView? = null
    private val closeShown = mutableStateOf(false)
    private val closeArmed = mutableStateOf(false)

    private fun dragStart(fromPill: Boolean) {
        val frame = (if (fromPill) pillRoot else dotRoot) ?: return
        val lp = (if (fromPill) pillLp else dotLp) ?: return
        main.removeCallbacks(reanchor)
        settle?.cancel()
        dragging = true
        dragFromPill = fromPill
        dragFromX = frame.rawX
        dragFromY = frame.rawY
        dragBaseX = baseX
        dragBaseY = lp.y
        closeArmed.value = false
        showCloseTarget()
    }

    private fun drag() {
        val frame = (if (dragFromPill) pillRoot else dotRoot) ?: return
        val lp = (if (dragFromPill) pillLp else dotLp) ?: return
        if (!dragging) return
        val screen = screenSize()
        baseX = (dragBaseX - (frame.rawX - dragFromX).roundToInt()).coerceIn(0, maxOf(0, screen.x - dotWinW()))
        val newY = (dragBaseY + (frame.rawY - dragFromY).roundToInt()).coerceIn(0, maxOf(0, screen.y - winH()))

        val (cx, cy) = closeCenter()
        val armed = kotlin.math.hypot(frame.rawX - cx, frame.rawY - cy) < dp(72)
        if (armed != closeArmed.value) {
            closeArmed.value = armed
            if (armed) frame.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                else HapticFeedbackConstants.VIRTUAL_KEY
            )
        }
        if (armed) {
            lp.x = (cx - lp.width / 2f).roundToInt()
            lp.y = (cy - lp.height / 2f).roundToInt()
        } else if (dragFromPill) {
            val dotX = dotScreenX(screen.x)
            lp.x = computePillX(dotX, screen.x)
            lp.y = newY
        } else {
            lp.x = dotScreenX(screen.x)
            lp.y = newY
        }
        if (dragFromPill) updatePillLayout(lp) else updateDotLayout(lp)
    }

    private fun dragEnd() {
        if (!dragging) return
        dragging = false
        val lp = (if (dragFromPill) pillLp else dotLp) ?: return
        val close = closeArmed.value
        closeArmed.value = false
        closeShown.value = false
        if (close) {
            closeBubble(lp)
            return
        }
        val maxY = lastImeTop?.let { aboveKeys(it) } ?: (screenSize().y - winH())
        val targetY = lp.y.coerceIn(0, maxOf(0, maxY))
        settleTo(baseX, targetY)
        main.post(refreshNow)
    }

    private fun settleTo(targetBaseX: Int, targetY: Int) {
        val dLp = dotLp ?: return
        val pLp = pillLp ?: return
        val activeLp = if (pillWindowShown) pLp else dLp
        Prefs.setBubbleX(this, targetBaseX)
        Prefs.setBubbleY(this, targetY)
        val fromX = baseX
        val fromY = activeLp.y
        if (targetBaseX == fromX && targetY == fromY) {
            dLp.x = dotScreenX(screenSize().x)
            dLp.y = targetY
            updateDotLayout(dLp)
            syncPillGeometry(targetY)
            return
        }
        settle?.cancel()
        settle = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            addUpdateListener {
                val f = it.animatedValue as Float
                baseX = fromX + ((targetBaseX - fromX) * f).roundToInt()
                val curY = fromY + ((targetY - fromY) * f).roundToInt()
                val screenW = screenSize().x
                dLp.x = dotScreenX(screenW)
                dLp.y = curY
                updateDotLayout(dLp)
                syncPillGeometry(curY)
            }
            start()
        }
    }

    private fun switchSide() {
        if (pillWindowShown) return
        val screenW = screenSize().x
        val small = dotWinW()
        settleTo((screenW - small - baseX).coerceIn(0, maxOf(0, screenW - small)), dotLp?.y ?: return)
    }

    private fun closeBubble(lp: WindowManager.LayoutParams, restore: Boolean = true) {
        if (Murmur.state.value.phase.isActive) DictationService.instance?.cancel()
        Prefs.setBubbleClosed(this, true)
        hide()
        if (restore) {
            baseX = dragBaseX
            val y = dragBaseY
            main.postDelayed({
                val dLp = dotLp ?: return@postDelayed
                dLp.x = dotScreenX(screenSize().x)
                dLp.y = y
                updateDotLayout(dLp)
                syncPillGeometry(y)
            }, 150)
        }
        Toast.makeText(this, "Bubble closed. Open Murmur to bring it back.", Toast.LENGTH_SHORT).show()
    }

    private fun closeCenter(): Pair<Float, Float> {
        val screen = screenSize()
        return screen.x / 2f to (closeTop(screen.y) + dp(CLOSE_TARGET_DP) / 2f)
    }

    private fun closeTop(screenH: Int) = screenH - dp(CLOSE_TARGET_DP) - dp(48)

    private fun showCloseTarget() {
        val view = closeRoot ?: return
        runCatching { wm.updateViewLayout(view, closeParams()) }
        closeShown.value = true
    }

    private fun createCloseTarget() {
        if (closeRoot != null) return
        val compose = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent { CloseTarget(closeShown.value, closeArmed.value) }
        }
        runCatching { wm.addView(compose, closeParams()) }.onSuccess { closeRoot = compose }
    }

    private fun closeParams(): WindowManager.LayoutParams {
        val screen = screenSize()
        val size = dp(CLOSE_TARGET_DP)
        return WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.x - size) / 2
            y = closeTop(screen.y)
        }
    }

    private fun onHoldStart() {
        holdActive = true
        haptic(HapticFeedbackConstants.LONG_PRESS)
        if (!startListeningFromField()) {
            holdActive = false
        }
    }

    private fun onHoldEnd() {
        if (!holdActive) return
        holdActive = false
        if (pillWindowShown && pillActive.value) {
            dotLp?.let { lp ->
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                updateDotLayout(lp)
            }
            dotRoot?.visibility = View.INVISIBLE
        }
        DictationService.instance?.finish()
    }

    private fun onHoldCancel() {
        if (!holdActive) return
        holdActive = false
        haptic(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
        DictationService.instance?.cancel()
    }

    private fun onTap() {
        val service = DictationService.instance
        when (Murmur.state.value.phase) {
            Phase.Off -> openApp("Open Murmur and tap Start to use the bubble")
            Phase.Loading, Phase.Finishing -> Unit
            Phase.Busy -> Toast.makeText(this, "Murmur is running its speed test", Toast.LENGTH_SHORT).show()
            Phase.Ready -> startListeningFromField()
            Phase.Listening -> service?.finish()
        }
    }

    private fun startListeningFromField(): Boolean {
        val service = DictationService.instance
        if (service == null) {
            openApp("Open Murmur and tap Start to use the bubble")
            return false
        }
        val field = focusedEditable() ?: lastFocused
        if (field != null && isPassword(field)) {
            Toast.makeText(this, "Murmur doesn't type passwords", Toast.LENGTH_SHORT).show()
            hide()
            return false
        }
        target = field
        val beforeCursor = field?.let(::extractBeforeCursor)
        val selectedText = field?.let(::extractSelection)
        val isVoiceEdit = !selectedText.isNullOrBlank() && Prefs.useCloud(this)
        if (!service.listen(field?.packageName?.toString(), beforeCursor, selectedText) { text ->
                insert(text, replaceSelection = isVoiceEdit)
            }
        ) {
            target = null
            Toast.makeText(this, "Murmur isn't ready yet", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    /** Extracts highlighted text (up to 2,000 chars, never from passwords) for in-place Voice-Edit. */
    private fun extractSelection(node: AccessibilityNodeInfo): String? {
        if (isPassword(node)) return null
        val raw = node.text?.toString().orEmpty()
        if (raw.isEmpty() || node.isShowingHintText || raw == node.hintText?.toString()) return null
        val s = node.textSelectionStart
        val e = node.textSelectionEnd
        if (s < 0 || e < 0 || s == e) return null
        val lo = minOf(s, e).coerceIn(0, raw.length)
        val hi = maxOf(s, e).coerceIn(0, raw.length)
        val sel = raw.substring(lo, hi)
        return sel.takeIf { it.isNotBlank() && it.length <= 2_000 }
    }

    /** Safely grabs up to 120 chars before the cursor (never from password fields) for AI context. */
    private fun extractBeforeCursor(node: AccessibilityNodeInfo): String? {
        if (isPassword(node)) return null
        val raw = node.text?.toString().orEmpty()
        if (raw.isEmpty() || node.isShowingHintText || raw == node.hintText?.toString()) return null
        val sel = node.textSelectionStart
        val idx = if (sel in 0..raw.length) sel else raw.length
        return raw.substring(0, idx).takeLast(120).takeIf { it.isNotBlank() }
    }

    private fun openApp(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?.takeIf { it.isEditable }?.let { return it }
        val appWindows = try {
            windows.filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    it.type == AccessibilityWindowInfo.TYPE_SYSTEM
            }
        } catch (_: Exception) {
            emptyList()
        }
        for (window in appWindows.sortedByDescending { it.isFocused }) {
            val node = window.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (node != null && node.isEditable) return node
        }
        return lastFocused?.takeIf { it.refresh() && it.isEditable && it.isFocused }
    }

    /** Inserts [text] at the cursor (or replaces highlighted selection in Voice-Edit mode). */
    private fun insert(text: String, replaceSelection: Boolean = false) {
        if (destroyed) return
        val node = target?.takeIf { it.refresh() && it.isEditable } ?: focusedEditable()
        target = null
        if (node == null) {
            copyToClipboard(text)
            Toast.makeText(this, "No text field found — copied to clipboard", Toast.LENGTH_SHORT).show()
            return
        }
        if (isPassword(node)) {
            Toast.makeText(this, "Murmur doesn't type passwords", Toast.LENGTH_SHORT).show()
            return
        }
        val raw = node.text?.toString().orEmpty()
        val current = if (node.isShowingHintText || (raw.isNotEmpty() && raw == node.hintText?.toString())) "" else raw
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val textKnown = (selStart in 0..current.length && selEnd in 0..current.length) ||
            (current.isEmpty() && selStart < 0 && selEnd < 0)
        val start: Int
        val end: Int
        if (selStart < 0 || selEnd < 0 || !textKnown) {
            start = current.length
            end = current.length
        } else {
            start = minOf(selStart, selEnd)
            end = maxOf(selStart, selEnd)
        }
        val before = current.substring(0, start)
        val after = current.substring(end)
        val insertion = if (replaceSelection && start != end) text else Insertion.fit(before, text, after)

        val ok = if (textKnown && setText(node, before + insertion + after, before.length + insertion.length)) {
            true
        } else {
            pasteInto(node, if (textKnown) insertion else text)
        }
        if (ok) {
            insertedTick.intValue++
            haptic(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK)
            if (textKnown && !replaceSelection && Prefs.autoLearn(this)) {
                recentInsert = RecentInsert(
                    pkg = node.packageName?.toString(),
                    before = before,
                    inserted = insertion,
                    after = after,
                    atMs = SystemClock.elapsedRealtime(),
                )
            }
        } else {
            copyToClipboard(text)
            Toast.makeText(this, "Couldn't type here — copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setText(node: AccessibilityNodeInfo, value: String, cursor: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            },
        )
        return true
    }

    private fun pasteInto(node: AccessibilityNodeInfo, text: String): Boolean {
        val cm = getSystemService(ClipboardManager::class.java)
        val previous = runCatching { cm.primaryClip }.getOrNull()
        val clip = ClipData.newPlainText("Murmur", text)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (previous != null) {
            val restore = Runnable { runCatching { cm.setPrimaryClip(previous) } }
            if (ok) main.postDelayed(restore, 600) else restore.run()
        }
        return ok
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Murmur", text))
    }

    private fun isPassword(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val type = node.inputType
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private companion object {
        const val AUTO_LEARN_WINDOW_MS = 20_000L
        const val WINDOW_CHANGES = AccessibilityEvent.WINDOWS_CHANGE_ADDED or
            AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
            AccessibilityEvent.WINDOWS_CHANGE_BOUNDS or
            AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
            AccessibilityEvent.WINDOWS_CHANGE_ACTIVE
    }
}

private class TouchFrame(ctx: Context) : FrameLayout(ctx) {
    var rawX = 0f
        private set
    var rawY = 0f
        private set

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        rawX = ev.rawX
        rawY = ev.rawY
        return super.dispatchTouchEvent(ev)
    }
}

private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

    fun start() {
        saved.performAttach()
        saved.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun stop() {
        if (registry.currentState == Lifecycle.State.INITIALIZED) return
        registry.currentState = Lifecycle.State.DESTROYED
    }
}
