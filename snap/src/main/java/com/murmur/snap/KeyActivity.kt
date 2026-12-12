package com.murmur.snap

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.widget.*

/** No action on launch. Starting the listener always requires a deliberate tap. */
class KeyActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var action: Button
    private lateinit var check: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val peach = Color.rgb(255, 152, 118)
    private val paper = Color.rgb(248, 245, 238)
    private val dim = Color.rgb(199, 193, 186)
    private val ink = Color.rgb(24, 24, 23)

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun LinearLayout.line(label: String, size: Float, color: Int, bold: Boolean, top: Int) =
        TextView(this@KeyActivity).also {
            it.text = label
            it.textSize = size
            it.setTextColor(color)
            if (bold) it.setTypeface(null, Typeface.BOLD)
            it.setLineSpacing(dp(3).toFloat(), 1f)
            addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ink)
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                insets
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(32))
        }
        scroll.addView(body)
        with(body) {
            line("M U R M U R    /    S H O R T C U T", 12f, peach, true, 0)
            line("Snap Key", 34f, paper, true, 10)
            line("Keep Gboard. Press the side key once to dictate, then again to finish and copy.", 16f, dim, false, 8)
            val card = LinearLayout(this@KeyActivity).apply {
                orientation = LinearLayout.VERTICAL
                background = box(Color.rgb(42, 41, 39), 24)
                setPadding(dp(20), dp(20), dp(20), dp(20))
            }
            addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(26) })
            with(card) {
                status = line("", 21f, paper, true, 0)
                detail = line("", 15f, dim, false, 8)
                action = Button(this@KeyActivity).apply {
                    isAllCaps = false
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(ink)
                    background = box(peach, 28)
                    gravity = Gravity.CENTER
                    setOnClickListener { next() }
                }
                addView(action, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(20) })
                check = line("", 13f, dim, false, 14)
            }
            line("Before you start", 18f, paper, true, 30)
            line("Leave Snap Key set to No action. On OnePlus / ColorOS, also allow Settings → Apps → Special app access → Display pop-ups while running in the background for Murmur Key and Murmur Beta. Stay on this screen until status says Listening for Snap Key, and tap Allow one-time access if Android asks. Tip: lock Murmur Key in Recent Apps so ColorOS camera cleanup does not close it.", 15f, dim, false, 8)
            line("Quick setup shortcuts", 18f, paper, true, 24)
            line("Jump straight to Android settings if a permission or ColorOS background toggle ever needs checking.", 15f, dim, false, 8)
            shortcut("Display over other apps") {
                openSafe(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), packageName)
            }
            shortcut("Murmur Key app info (pop-ups & battery)") {
                openAppInfo(packageName)
            }
            shortcut("Murmur Beta app info (pop-ups & battery)") {
                openAppInfo(KeyService.APP)
            }
            shortcut("Battery optimization settings") {
                openSafe(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), packageName)
            }
            line("On this phone", 18f, paper, true, 24)
            line("Log access is sensitive. This helper filters for Snap Key events, saves no logs and has no microphone or internet permission. Display over other apps lets it open Murmur while you’re in another app. It draws no floating button.", 15f, dim, false, 8)
        }
        setContentView(scroll)
    }

    private fun LinearLayout.shortcut(label: String, onClick: () -> Unit) {
        val btn = Button(this@KeyActivity).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(paper)
            background = box(Color.rgb(42, 41, 39), 18)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { onClick() }
        }
        addView(btn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    private fun openSafe(intent: Intent, fallbackPkg: String) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            openAppInfo(fallbackPkg)
        }
    }

    private fun openAppInfo(pkg: String) {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
        } catch (_: Exception) {
        }
    }

    private fun next() {
        when {
            KeyService.state != KeyService.State.Off -> stopService(Intent(this, KeyService::class.java))
            !KeyService.paired(this) || !KeyService.logsAllowed(this) -> refresh()
            !Settings.canDrawOverlays(this) ->
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !getPreferences(MODE_PRIVATE).getBoolean("asked", false) -> {
                getPreferences(MODE_PRIVATE).edit().putBoolean("asked", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            else -> startForegroundService(Intent(this, KeyService::class.java))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 1 && KeyService.state == KeyService.State.Off && KeyService.paired(this) &&
            KeyService.logsAllowed(this) && Settings.canDrawOverlays(this)) {
            startForegroundService(Intent(this, KeyService::class.java))
        }
    }

    private fun refresh() {
        val paired = KeyService.paired(this)
        val logs = KeyService.logsAllowed(this)
        val overlay = Settings.canDrawOverlays(this)
        val (title, message, label) = when {
            KeyService.state == KeyService.State.Listening -> Triple("Listening for Snap Key", KeyService.message, "Stop listening")
            KeyService.state == KeyService.State.Authorizing -> Triple(
                "Confirming log access…",
                "Stay on this screen and tap Allow one-time access if Android prompts you.",
                "Cancel",
            )
            !paired -> Triple("Murmur update needed", "Install the paired Murmur Beta update first.", "Check again")
            !logs -> Triple("Log access needed", "The one-time USB setup has not completed yet.", "Check again")
            !overlay -> Triple("Allow background launch", "Choose Murmur Key in Android’s list and allow display over other apps. Then come back here.", "Open Android settings")
            else -> Triple("Ready to start", if (KeyService.message == "Off")
                "Stay on this screen and tap Allow if prompted. Press the key only when you want to record." else KeyService.message, "Start listening")
        }
        if (title != status.text) status.text = title
        if (detail.text != message) detail.text = message
        if (action.text != label) action.text = label
        val summary = listOfNotNull(if (paired) "Paired" else null, if (logs) "Log grant" else null,
            if (overlay) "Background launch" else null).joinToString("   ·   ")
        if (summary != check.text) check.text = summary
    }

    private val update = object : Runnable {
        override fun run() {
            refresh()
            val delayMs = if (KeyService.state == KeyService.State.Authorizing) 250L else 800L
            handler.postDelayed(this, delayMs)
        }
    }

    override fun onResume() {
        super.onResume()
        update.run()
    }

    override fun onPause() {
        handler.removeCallbacks(update)
        super.onPause()
    }
}
