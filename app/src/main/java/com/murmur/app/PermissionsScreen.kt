package com.murmur.app

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val SNAP_PKG = "com.murmur.snap"
private const val PERM_READ_LOGS = "android.permission.READ_LOGS"

private enum class CheckTone { Good, Needed, Manual }

@Composable
internal fun PermissionsScreen(
    resume: Int,
    keyboard: Boolean,
    back: () -> Unit,
    openProviderSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    var micRefresh by remember { mutableIntStateOf(0) }
    val refreshKey = resume + micRefresh

    val micGranted = remember(refreshKey) {
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val provider = remember(refreshKey) { Prefs.provider(ctx) }
    val providerReady = remember(refreshKey) {
        if (provider == Provider.Offline) Engine.isModelInstalled(ctx) else Prefs.useCloud(ctx)
    }
    val betaBatteryOk = remember(refreshKey) {
        runCatching {
            ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
        }.getOrDefault(false)
    }
    val snapLaunch = remember(refreshKey) { ctx.packageManager.getLaunchIntentForPackage(SNAP_PKG) }
    @Suppress("DEPRECATION")
    val snapPaired = remember(refreshKey) {
        snapLaunch != null &&
            ctx.packageManager.checkSignatures(ctx.packageName, SNAP_PKG) == PackageManager.SIGNATURE_MATCH
    }
    val snapLogsGranted = remember(refreshKey) {
        snapPaired && ctx.packageManager.checkPermission(PERM_READ_LOGS, SNAP_PKG) == PackageManager.PERMISSION_GRANTED
    }
    val snapNotifGranted = remember(refreshKey) {
        snapPaired && (Build.VERSION.SDK_INT < 33 ||
            ctx.packageManager.checkPermission(Manifest.permission.POST_NOTIFICATIONS, SNAP_PKG) ==
            PackageManager.PERMISSION_GRANTED)
    }
    val snapBatteryOk = remember(refreshKey) {
        snapPaired && runCatching {
            ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(SNAP_PKG)
        }.getOrDefault(false)
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        micRefresh++
    }

    fun openSafe(primary: Intent, fallbackPkg: String = ctx.packageName) {
        runCatching { ctx.startActivity(primary) }.onFailure {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", fallbackPkg, null),
                    )
                )
            }
        }
    }

    fun openAppInfo(pkg: String) = openSafe(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)),
        fallbackPkg = pkg,
    )

    fun openBatteryList(pkg: String) = openSafe(
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        fallbackPkg = pkg,
    )

    fun openOverlayList(pkg: String) = openSafe(
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$pkg".toUri()),
        fallbackPkg = pkg,
    )

    fun openNotifications(pkg: String) = openSafe(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
        fallbackPkg = pkg,
    )

    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Setup & permissions", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Caption(
                    "One place to verify every setting needed for Murmur Beta and the OnePlus Snap Key helper. " +
                        "Statuses refresh automatically when you return from Android Settings."
                )
            }

            item {
                Text("Murmur Beta", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }

            item {
                CheckItem(
                    title = "Microphone access",
                    badge = if (micGranted) "Allowed" else "Needed",
                    tone = if (micGranted) CheckTone.Good else CheckTone.Needed,
                    detail = "Required to capture speech in Quick Dictate and Murmur.",
                    primaryLabel = if (micGranted) "App permissions" else "Allow microphone",
                    onPrimary = {
                        if (micGranted) openAppInfo(ctx.packageName)
                        else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                )
            }

            item {
                CheckItem(
                    title = "Transcription provider",
                    badge = if (providerReady) provider.label else "Set up",
                    tone = if (providerReady) CheckTone.Good else CheckTone.Needed,
                    detail = if (providerReady) "${provider.label} is configured and ready."
                    else "Add a Google AI Studio / Groq API key or download an offline model in Settings.",
                    primaryLabel = "Open Transcription settings",
                    onPrimary = openProviderSettings,
                )
            }

            item {
                CheckItem(
                    title = "Display pop-ups in background",
                    badge = "OnePlus / ColorOS",
                    tone = CheckTone.Manual,
                    detail = "Go to Settings → Apps → Special app access → Display pop-ups while running in the " +
                        "background and enable it for both Murmur Beta and Murmur Key. Required on ColorOS 17 " +
                        "so the Plus Key can open Quick Dictate with Developer options turned off.",
                    primaryLabel = "Murmur Beta info",
                    onPrimary = { openAppInfo(ctx.packageName) },
                    secondaryLabel = if (snapPaired) "Murmur Key info" else null,
                    onSecondary = if (snapPaired) { { openAppInfo(SNAP_PKG) } } else null,
                )
            }

            item {
                CheckItem(
                    title = "Background battery access",
                    badge = if (betaBatteryOk) "Unrestricted" else "Check",
                    tone = if (betaBatteryOk) CheckTone.Good else CheckTone.Manual,
                    detail = "Allow background activity so ColorOS does not suspend Quick Dictate between presses.",
                    primaryLabel = "Battery settings",
                    onPrimary = { openBatteryList(ctx.packageName) },
                    secondaryLabel = "App info",
                    onSecondary = { openAppInfo(ctx.packageName) },
                )
            }

            item {
                CheckItem(
                    title = "Quick Dictate tile & keyboard",
                    badge = if (keyboard) "Keyboard on" else "Fallback",
                    tone = if (keyboard) CheckTone.Good else CheckTone.Manual,
                    detail = "Keep Gboard as default and add the Quick Dictate tile as a no-helper fallback, " +
                        "or optionally enable Murmur Voice keyboard for direct insertion.",
                    primaryLabel = if (Build.VERSION.SDK_INT >= 33) "Add Quick Dictate tile" else "Manage keyboards",
                    onPrimary = {
                        if (Build.VERSION.SDK_INT >= 33) requestQuickTile(ctx)
                        else openSafe(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    },
                    secondaryLabel = if (Build.VERSION.SDK_INT >= 33) "Manage keyboards" else null,
                    onSecondary = if (Build.VERSION.SDK_INT >= 33) {
                        { openSafe(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
                    } else null,
                )
            }

            item {
                Spacer(Modifier.height(4.dp))
                Text("Murmur Key (OnePlus Snap Key)", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }

            if (!snapPaired) {
                item {
                    Panel {
                        Text("Murmur Key not installed", fontWeight = FontWeight.SemiBold)
                        Caption(
                            "Install the companion Murmur Key APK signed with the same certificate to trigger " +
                                "Quick Dictate from the OnePlus Plus Key."
                        )
                    }
                }
            } else {
                item {
                    CheckItem(
                        title = "Companion pairing",
                        badge = "Paired",
                        tone = CheckTone.Good,
                        detail = "Murmur Key matches this app's signing certificate. Keep the phone's Plus Key " +
                            "set to No action, then tap Start listening inside Murmur Key after any reboot.",
                        primaryLabel = "Open Murmur Key",
                        onPrimary = { snapLaunch?.let { runCatching { ctx.startActivity(it) } } },
                    )
                }

                item {
                    CheckItem(
                        title = "System log grant (READ_LOGS)",
                        badge = if (snapLogsGranted) "Granted" else "USB setup",
                        tone = if (snapLogsGranted) CheckTone.Good else CheckTone.Needed,
                        detail = if (snapLogsGranted) {
                            "One-time USB grant is active and persists across reboots and in-place updates. " +
                                "Only Murmur Key holds it — Murmur Beta never reads device logs."
                        } else {
                            "Requires one-time USB setup: temporarily enable Developer options → Disable " +
                                "permission monitoring, run adb pm grant com.murmur.snap android.permission.READ_LOGS, " +
                                "then turn that toggle back OFF."
                        },
                        primaryLabel = "Open Murmur Key",
                        onPrimary = { snapLaunch?.let { runCatching { ctx.startActivity(it) } } },
                    )
                }

                item {
                    CheckItem(
                        title = "Display over other apps (Murmur Key)",
                        badge = "Verify",
                        tone = CheckTone.Manual,
                        detail = "Allow Display over other apps for Murmur Key so Android permits background launches. " +
                            "Murmur Key draws no floating window, and Murmur Beta does not request this permission.",
                        primaryLabel = "Open overlay list",
                        onPrimary = { openOverlayList(SNAP_PKG) },
                        secondaryLabel = "Murmur Key info",
                        onSecondary = { openAppInfo(SNAP_PKG) },
                    )
                }

                item {
                    CheckItem(
                        title = "Murmur Key notifications & battery",
                        badge = if (snapNotifGranted && snapBatteryOk) "Ready" else "Check",
                        tone = if (snapNotifGranted && snapBatteryOk) CheckTone.Good else CheckTone.Manual,
                        detail = "Keep notifications allowed for the ongoing Stop button, and allow background " +
                            "activity so ColorOS keeps the listener alive.",
                        primaryLabel = "Notifications",
                        onPrimary = { openNotifications(SNAP_PKG) },
                        secondaryLabel = "Battery settings",
                        onSecondary = { openBatteryList(SNAP_PKG) },
                    )
                }
            }

            item {
                Panel {
                    Text("Test right now", fontWeight = FontWeight.SemiBold)
                    Caption("Launch Quick Dictate directly to confirm the popup, microphone, and Cancel animation.")
                    FilledTonalButton(onClick = {
                        ctx.startActivity(
                            Intent(ctx, QuickDictateActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        )
                    }) { Text("Test Quick Dictate") }
                }
            }
        }
    }
}

@Composable
private fun CheckItem(
    title: String,
    badge: String,
    tone: CheckTone,
    detail: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    val container = when (tone) {
        CheckTone.Good -> MaterialTheme.colorScheme.primaryContainer
        CheckTone.Needed -> MaterialTheme.colorScheme.errorContainer
        CheckTone.Manual -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val content = when (tone) {
        CheckTone.Good -> MaterialTheme.colorScheme.onPrimaryContainer
        CheckTone.Needed -> MaterialTheme.colorScheme.onErrorContainer
        CheckTone.Manual -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Surface(shape = RoundedCornerShape(999.dp), color = container) {
                Text(
                    badge,
                    color = content,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Caption(detail)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onPrimary) { Text(primaryLabel) }
            if (secondaryLabel != null && onSecondary != null) {
                TextButton(onClick = onSecondary) { Text(secondaryLabel) }
            }
        }
    }
}

private fun requestQuickTile(ctx: Context) {
    if (Build.VERSION.SDK_INT < 33) return
    ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
        ComponentName(ctx, MurmurTileService::class.java),
        "Quick Dictate",
        Icon.createWithResource(ctx, R.drawable.ic_mic),
        ctx.mainExecutor,
    ) { result ->
        val message = when (result) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Quick Dictate added"
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Quick Dictate is already in Quick Settings"
            else -> "You can also add Quick Dictate from Quick Settings → Edit"
        }
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }
}
