# Murmur Android (`codex/android-beta`)

Fast AI dictation for Android with **Gboard kept as default**, **zero Accessibility service**, **no root**, and **no permanent debugging** (compatible with banking/payment apps like Google Pay, Axis Bank, and IRCTC).

- **Main app (`com.murmur.app.beta`, `3.0-beta.30`):** Gemini Transcribe 1 (Smart / Live) primary, Groq Whisper secondary, optional offline Snapdragon SM8850 NPU / CPU Nemotron fallback (`sherpa-onnx 2.0.2`), Quick Dictate native Live Alerts + optional Murmur pill, Quick Settings tile, optional start/stop haptics, and Murmur Voice keyboard. Never requests `READ_LOGS`, `SYSTEM_ALERT_WINDOW`, or Accessibility.
- **Optional companion (`com.murmur.snap`, "Murmur Key" `1.4-beta`):** Offline OnePlus 15 Plus Key / Snap Key detector (`KEYCODE_ACTION_BUTTON_CLICK`, `scanCode=735`). Has **no** `INTERNET` or `RECORD_AUDIO` permission. Paired via signature-level permission `com.murmur.app.beta.permission.SNAP`.

## Build & Sign (Windows PowerShell)
- Use JDK 17, Android SDK platform 36, build-tools 36.0.0, and the local Gradle wrapper (`.\gradlew.bat`).
- Release build + unit tests + lint:
  ```powershell
  .\gradlew.bat --console=plain --max-workers=4 :app:assembleRelease :app:testReleaseUnitTest :app:lintRelease :snap:assembleRelease :snap:testReleaseUnitTest :snap:lintRelease
  .\scripts\sign-beta.ps1
  .\scripts\sign-beta.ps1 -Module snap
  ```
- Keep signing files under `%LOCALAPPDATA%\Murmur\AndroidBetaSigning` private and unchanged (changing certs breaks in-place updates and signature pairing). Never commit APKs, signing material, `local.properties`, API keys, logs, or user text.
- Update only changed packages with `adb -d install -r` — never uninstall or clear app data.

## Key Architecture (`app/` & `snap/`)
- `QuickDictateActivity.kt`, `LiveAlerts.kt`, `QuickLiveSession.kt`, `QuickPill.kt`, `MicHaptics.kt` — Translucent `singleTask` (`taskAffinity="${applicationId}.quick"`) recorder overlay with 1ms transparent OS transition XMLs (`res/anim/quick_enter.xml`, `quick_exit.xml`), Android 16+ / ColorOS 17 native Live Alert handoff (the running timer dismisses directly on stop, processing and Cancel move to the silent foreground notification), optional custom Murmur pill, and optional start/stop haptics respecting system touch feedback.
- `SnapBridge.kt` & `SnapTrace.kt` — Signature-protected `ContentProvider` (`content://com.murmur.app.beta.snap`). Handles 2nd-press finish directly in-process over Binder (idempotent via `SnapSignalGate`, avoids background `startActivity` on active sessions), supports non-mic `warmup`, and persists 90 UTC days of numeric-only latency samples in `SnapArchive.kt` (`scripts/measure-snap.ps1` reads them without ever storing user text or audio).
- `DictationService.kt` & `Gemini.kt` — Foreground microphone service (`FOREGROUND_SERVICE_MICROPHONE`) driving Gemini (`gemini-transcribe-1` & streaming `gemini-transcribe-live-1` with overlapped end-of-turn finalization and standard Gemini retry), Groq Whisper (`GroqClient.kt`), and offline Nemotron (`Engine.kt`).
- `SecurePrefs.kt` & `Theme.kt` (`Prefs`) — Hardware Android Keystore AES-256-GCM key encryption with in-memory ciphertext-keyed caching (avoids repeated main-thread Keystore IPC during Quick Dictate startup).
- `PermissionsScreen.kt` — Secluded **Settings → Local data & permissions → Setup & permissions** live checklist with 1-tap Settings deep links for both `com.murmur.app.beta` and `com.murmur.snap`.
- `snap/.../SnapPress.kt` — Strict system-UID (`1000`/`system`) detector for `KEYLOG_PhoneWindowManagerExtImpl` and `KEYLOG_Notify` (`KEYCODE_ACTION_BUTTON_CLICK`, `scanCode=735`). Triggers immediately on `ACTION_DOWN` (ignoring duplicates, repeats, and the matching `ACTION_UP`), with `ACTION_UP` fallback. Includes `isSystemLogLine()` to verify real system-UID log access.
- `snap/.../KeyService.kt` & `KeyActivity.kt` — Foreground service (`specialUse`, `START_NOT_STICKY`, no boot receiver). Verifies system-UID log access (`logcat -b system -d -t 1`) before entering `State.Listening` and spawning the single filtered `KEYLOG_*` logcat stream.

## Critical Device Quirks — OnePlus 15 (CPH2745, ColorOS 17 / Android 17, API 37)
Read these before debugging any Snap Key or background launch issue:

1. **One-time `READ_LOGS` grant requires temporary Developer toggle:**
   - `adb -d shell pm grant com.murmur.snap android.permission.READ_LOGS` is blocked by ColorOS unless Developer options → **Disable permission monitoring** (also called **Disable system optimization**) is temporarily toggled **ON** during the grant, then switched back **OFF**.
   - Once granted, `READ_LOGS` persists across reboots and same-cert in-place updates (only uninstalling resets it).

2. **ColorOS 17 `BackgroundActivityStartControllerExtImpl` blocks launches when "Disable permission monitoring" is OFF:**
   - Even when **Display over other apps** (`SYSTEM_ALERT_WINDOW`) is allowed on `com.murmur.snap` and presses increment `KeyService.count`, ColorOS logs `BackgroundActivityStartControllerExtImpl: checkBackgroundActivityPermission deny!` / `BAL_BLOCK` unless **Settings → Apps → Special app access → Display pop-ups while running in the background** (`appop: BACKGROUND_START_ACTIVITY`) is enabled for **Murmur Key** (and **Murmur Beta**).
   - Both `SYSTEM_ALERT_WINDOW` and `BACKGROUND_START_ACTIVITY` persist across reboots and in-place updates.
   - **Murmur Beta** intentionally does NOT declare `SYSTEM_ALERT_WINDOW` (so it does not appear under "Display over other apps" — that is by design).

3. **Android 13–17 `LogcatManagerService` one-time consent & silent self-only downgrade trap:**
   - Android shows `LogAccessDialogActivity` ("Allow one-time access") per logcat session.
   - If the user leaves `KeyActivity` before tapping **Allow**, `LogAccessDialogActivity` auto-destroys (`!mAppVisible`) and puts `com.murmur.snap` into Android's **60-second `STATUS_DECLINED` cooldown**.
   - During that cooldown (or if declined), `logd` can keep `/system/bin/logcat` alive with **0 system-UID events** (silently downgraded to self-only UID `10603`).
   - **Never** report `Listening` before verifying real system-UID log output! `KeyService.verifySystemLogAccess()` probes `-b system -d -t 1` for a system UID (`< 10000`, `!= myUid`) first, keeps the UI on **"Confirming log access…"** until verified, and fails loudly with clear cooldown guidance if denied.
   - Never bypass the user consent dialog. After a reboot or app update, just open **Murmur Key → tap Start listening** and stay on that screen until it switches to **Listening for Snap Key**.

4. **ColorOS camera memory cleanup (`cameraLowFree`):**
   - Heavy camera use can trigger ColorOS `OTHER KILLS BY SYSTEM` (`grp(cameraLowFree)`) against background foreground services. Locking **Murmur Key** in Recent Apps + allowing background battery activity helps keep it alive; if killed, simply reopen **Murmur Key → Start listening** (no laptop needed).

5. **Safe aggregate debugging (never collect raw device logs or user text):**
   - Helper status: `adb -d shell "dumpsys activity service com.murmur.snap/.KeyService | grep 'Murmur Key active='"`
   - Recorder latency metrics: `adb -d shell "dumpsys activity service com.murmur.app.beta/com.murmur.app.DictationService | grep -E 'DictationService|SnapMetrics'"`
   - Permission/appop check: `adb -d shell "cmd appops get com.murmur.snap | grep -E 'SYSTEM_ALERT_WINDOW|BACKGROUND_START_ACTIVITY'"`
