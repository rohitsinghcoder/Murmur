# Murmur Beta for Android

[Download Murmur Beta 33 for Android](https://github.com/rohitsinghcoder/Murmur/releases/tag/v3.0-beta.33) · [Report a problem](https://github.com/rohitsinghcoder/Murmur/issues/new/choose)

Dictate into a text field with the voice keyboard or use Quick Dictate to copy a transcript. The signed APK supports arm64 Android 10+, English offline recognition on the CPU, Gemini and Groq. It uses the separate package `com.murmur.app.beta`. GitHub release builds include the Snapdragon QNN runtime. The Murmur Key companion is separate.

> Looking for the older floating-bubble release (Murmur 2.1)? See the [`main`](https://github.com/rohitsinghcoder/Murmur/tree/main) branch. For Windows (x64 & ARM64), see [Murmur Desktop](https://github.com/rohitsinghcoder/murmur-desktop).

The beta installs alongside the original app under `com.murmur.app.beta`. Keys, history and models are separate. Disable the original Murmur bubble in Android Accessibility settings if you used it. The beta has no Accessibility service.

## New in Beta 33

- **Murmur Voice** supports tap-to-toggle or long press to record. Wait for the mic to start, then speak. Release to finish or slide left past the button to cancel a hold.
- In **Settings → Dictate in other apps**, enable **Keep voice keyboard open** for consecutive turns. After a plain insertion at a collapsed cursor, tap **Undo** or **Select last** then **Edit**. These actions require the same field, cursor and exact text, with a limit of 2,048 UTF-16 units. Some editors limit how much preceding text the keyboard can verify.
- Tap the keyboard language or style to cycle per-app overrides. **↳** follows the global language. **Default** follows the global writing style. **Chat** uses Smart cleanup and removes a final period on short, single-sentence replies. Reset overrides in Settings. You can also turn off history and failed-clip storage for keyboard sessions. That switch leaves cloud processing and Quick Dictate unchanged.
- **Hinglish** uses Hindi recognition and converts Devanagari to Roman text locally on final dictations. Spelling is approximate. Voice edits can preserve the original script. Explicit Hindi and Hinglish skip the English CPU model. Auto-detect still runs in English on CPU.
- **History** offers Undo learning after an edit. This keeps your edited transcript and restores the previous dictionary if no newer changes have been made.
- **Recovery** keeps up to five failed clips in the app cache. Tap Retry to use the current provider and the captured language, or Discard to remove a clip. A successful retry is saved to History. Android can reclaim cached files. The oldest entry is replaced when full.
- **Offline** releases the loaded model after 90 seconds idle. The next local turn may take longer to start processing. On supported Snapdragon devices the optional NPU performance switch trades battery life for faster inference.

## Getting started

1. Transfer the signed APK to an arm64 Android 10+ phone and open the file to install it. No USB debugging or Developer options are required.
2. Open **Murmur Beta → Settings → Add Google AI Studio key**. Tap **Test and save**. Alternatively choose Groq or download a model and choose Offline.
3. Tap **Start dictation**, allow microphone access, speak and tap **Finish dictation**. Tap a recent transcript to copy. Hold to edit, share or delete it.
4. For direct typing choose **Enable keyboard**, then enable **Murmur Voice** in Android keyboard settings. Android displays a keyboard trust warning. Keep your usual keyboard enabled. Switch to Murmur in a text field, dictate and tap **Finish** to insert and switch back. If your phone restricts microphone startup, tap **Enable mic** in Murmur first.
5. For manual paste, add **Quick Dictate** from the Quick Settings edit menu. Tapping the tile starts recording when unlocked and configured. Tap **Finish & copy** to return, then paste into the field. This works with Gboard and requires no keyboard change. If recording ends automatically, choose **Copy and return** to copy the result.

## Quick Dictate Live Alerts

**Murmur is ready** stays silent in the notification shade while the service runs. During dictation, the separate **Quick Dictate** Live Alert shows the timer and controls. The temporary alert closes after confirmation, cancellation or an unsuccessful recording.

In **Settings → Appearance**, switch on **Quick Dictate Live Alerts** to try a top pill for the Snap Key and Quick Settings tile. Switch it off to restore the original bottom recorder. The keyboard and dashboard recorder keep their existing layouts.

- **System Live Alert** is the default style on Android 16+ unless you previously chose a style. Allow notifications, then on the OnePlus 15 with ColorOS 17 tap **Notification settings** and enable **Show Live Updates on Live Alerts**. **Preview on Home** shows a 12-second countdown without starting the microphone. ColorOS handles the camera area, other alerts, status icons and animation. It may display a static icon, omit the capsule from screenshots or hide it while Murmur is in front.
- **Murmur pill** opens below the status bar to keep music and system indicators clear. Tap the black pill to expand it. The recorder stays in front like the bottom overlay. **Preview Murmur pill** uses a simulated waveform with the microphone off. The controls support screenshots. If a transcript is available, **View live text** opens it in a separate, screenshot-protected window.

For a system alert, start Quick Dictate over another app. Tap the pill to expand it, then **Finish & copy** or **Cancel**. A second Snap Key press also finishes and copies. The expanded card uses a circular version of the five-bar launcher icon. When you stop, the native timer stays in place until the result arrives. It can keep counting while transcription finishes. The expanded alert offers **Cancel** during processing. Once the clipboard write succeeds, the pill contracts to a ✔︎ for 750 ms. **Preview on Home** shows the same transition with the microphone off and leaves the clipboard alone.

**Settings → Snap Key → Quick Dictate haptics** controls a short tap when recording starts and another when audio capture ends on a manual stop. It defaults to on and respects system touch feedback. The stop tap indicates the end of capture. Wait for the checkmark before pasting.

For a native Live Alert, Murmur skips building its recorder screen unless startup is slow or the phone needs a fallback. Once Android confirms promotion, you can use the other app during recording. Locking the phone cancels an active system alert. An automatic stop saves successful text to History without replacing your clipboard. Notifications never include speech or transcripts.

### Choosing a transcription provider

Gemini sends the full clip after recording stops. Live streams during recording, so audio may already have been sent if you cancel. It signals the end of the turn as soon as the last audio block is queued. If Live fails, Murmur retries the full recording with Gemini first, including after a 1011 disconnect. Only a failed Gemini batch request can trigger a configured Groq fallback. A confirmed no-speech response ends the session. For recordings of at least 30 seconds with a Live preview, Murmur starts preparing a local retry after 600 ms of waiting. This can use extra CPU. It keeps waiting for the final answer and sends no duplicate audio while Live is pending. Offline keeps recognition local. See [Google's Live transcription guide](https://aistudio.google.com/docs/live-api/live-transcribe).

### Measuring Snap Key latency

In **Settings → Local data & permissions → View timing report**, choose 7, 30 or 90 days. The report shows medians and sample counts for first audio, copy, recordings of 30 seconds or more, and stops without words. Beta 33 also shows the 95th percentile for startup and copy, plus stop-to-copy breakdowns by version, provider, recording length and retry status. Long-press the text to select it. Recording with the Snap Key starts a sample. No debugging connection is required to view the report.

Since Beta 29, Murmur keeps numeric samples in private daily files for the current UTC day and the previous 89 days. It prunes expired files on startup, write and read. Diagnostics exclude audio, words, app names, identifiers and exact times. Older versions kept 48 undated samples biased toward slow sessions. Those remain available in the default ADB dump for up to 90 days after upgrading and are excluded from dated reports.

For more detail, run `python3 scripts/measure-snap.py --days 90` with ADB connected and the Murmur service running. Use `--last 10` to limit results and `--serial` to choose a device. The default dump still returns up to 48 recent rows for compatibility with `scripts/measure-snap.ps1`. The Python report groups samples by build and provider.

- `firstAudio` and `handoff` start at the physical press. Handoff ends when Murmur releases its activity after confirming that Android promoted the recording. ColorOS controls the visible animation.
- `processing`, `lastBuffer`, `liveEnd`, `batchStart`, `copied` and `closed` start at the stop press. They measure the processing notification, final microphone read, Live end signal, start of batch transcription, clipboard write and recorder closure respectively. Missing durations are -1. Beta 31 records `checkPosted` when Murmur posts a successful checkmark. On sessions dismissed directly, `pillOff` measures the removal request. Fast sessions skip the intermediate processing update. ColorOS controls the on-screen animation.
- Beta 32 records the network type at startup (`network` is 0 for unknown or disconnected, 1 for Wi-Fi, 2 for cellular, 3 for VPN and 4 for other). It records no network name or address. `liveDroppedAt` is the audio duration when a stream failed during recording. `batchDone` includes failed responses.
- `speculative` marks a request to prepare a retry early. `encodeStart` and `encodeDone` measure preparation from stop. `encodeCpu` measures milliseconds on the encoding thread, excluding work in system codec processes. It cannot measure battery drain. A cancelled preparation may finish after the timing sample closes.
- `outcome` is 1 for copied, 2 for no words, 3 for failure, 4 for cancelled, 5 for text delivered without a confirmed copy and 0 for unknown. `noise` is 0 for unclassified or skipped, 1 for steady noise, 2 for low contrast and 3 for a sustained rise over the background.
- Quick Dictate checks both volume and high-frequency changes. With no preview, steady hiss or low rumble can finish locally. For loud, low-contrast audio, Live gets 1.1 seconds from the end signal to return text before Murmur skips another upload (`liveErr=25`). Interim or committed words keep the full revision window. A nearby speaker can still sound like dictation. Without a preview, the normal retry deadline (`liveErr=24`) is 1.5 seconds under four seconds of audio, 2.3 seconds for 4–30 seconds and 3.5 seconds for 30 seconds or more. Live gets its full revision budget if words arrive during that wait.
- Manual stops credit silence already recorded. At 160 ms of quiet no extra audio is requested. Speech at the button press still gets up to 120 ms. Gemini batch refreshes the connection while longer recordings are underway. Live only copies a final result.

System mode always requests a native Live Alert, even from inside Murmur. If the phone cannot promote the recording or setup needs attention, the bottom recorder keeps the controls accessible. Only choosing **Murmur pill** enables the custom top pill.

## OnePlus Snap Key (Beta 4+)

The optional **Murmur Key** companion for Android 13+ uses the OnePlus 15 ColorOS 17 system marker `KEYCODE_ACTION_BUTTON_CLICK` and scan code 735. We measured this event on a CPH2745. Other phones or updates may use a different marker. Leave Snap Key set to **No action**.

1. Install the signed Murmur Beta update first and then Murmur Key signed by the same certificate. The recorder checks the signature permission on external launches and uses a signature-protected `SnapBridge` provider to finish active recordings cleanly on the second press.
2. The companion requires a one-time development grant of `android.permission.READ_LOGS` to the package `com.murmur.snap`. This is a powerful permission to read potentially sensitive device logs. On ColorOS 17, temporarily turn ON Developer options → **Disable permission monitoring** (or **Disable system optimization**) only while running `adb -d shell pm grant com.murmur.snap android.permission.READ_LOGS`, then turn it back OFF. Skip this setup if you prefer to use Quick Dictate from Quick Settings.
3. Open Murmur Key and allow **Display over other apps** so the button can launch Murmur while another app is in front. The helper draws no floating windows. This special access can still affect banking apps.
4. **Required on OnePlus / ColorOS 17 (once "Disable permission monitoring" is back OFF):** Go to **Settings → Apps → Special app access → Display pop-ups while running in the background** and enable it for **Murmur Key** (and **Murmur Beta**). Without this toggle, ColorOS's `BackgroundActivityStartControllerExtImpl` silently blocks background launches (`BAL_BLOCK`) even when **Display over other apps** is enabled and Murmur Key counts presses. This setting and `READ_LOGS` persist across reboots and in-place updates signed with the same key (only uninstalling resets them).
5. Tap **Start listening**, allow notifications for a Stop action, and **stay on the Murmur Key screen** while it says **Confirming log access…** until Android's **"Allow one-time access"** prompt appears — tap **Allow** and wait until the card changes to **Listening for Snap Key**. Leaving before tapping Allow causes Android to auto-dismiss the dialog and trigger a 60-second cooldown where log access is denied (Murmur Key verifies real system-UID log access and reports this clearly instead of staying silently stuck). After a reboot or if ColorOS camera cleanup (`cameraLowFree`) stops the service, reopen **Murmur Key** and tap **Start listening** again — no laptop or USB is needed. Tip: **Lock** Murmur Key in Recent Apps to resist ColorOS memory cleanup.
6. With the phone unlocked, press once to open Quick Dictate. When listening, press again to finish, copy and return. Paste using Gboard. The first press starts microphone capture in the visible recorder and the helper ignores presses on the lock screen. You can check all permissions and shortcuts anytime in **Murmur Beta → Settings → Local data & permissions → Setup & permissions**.

The companion has no network or microphone permission. Its log reader selects two system input tags and a specific key marker. It verifies system UID, scan code, press/release time and duplicates, and sends a fixed action with no log content. It keeps only counters and timing in memory. The main Murmur app never receives a log permission or `SYSTEM_ALERT_WINDOW`. To pause detection tap **Stop listening**. To remove all helper grants, uninstall only **Murmur Key**. Murmur Beta stays installed.

## Foreground-only Snap Key test (without the companion)

With the phone's Snap Key set to **No action**, open **Murmur → Settings → Test Snap Key → Start test**. Press and release twice, one second apart. If no press registers, try holding for two seconds and releasing. The 15-second check only sees key events delivered to this window. It needs no Accessibility service, device logs, debugging connection or microphone access.

After two matching presses, **Enable in Murmur** saves the device-local key and scan codes. Return to Murmur’s home screen, press once to open Quick Dictate and press again while listening to finish and copy. You can also finish with the on-screen button. Select **Remove shortcut** on the test screen to clear the mapping.

The foreground-only test cannot launch Murmur from other apps. Use the Quick Dictate tile with Gboard if the phone handles the key itself or you need to start from another app.

## Data and behavior

- Gemini Transcribe 1 with Smart formatting is the default. Live streams audio and can retry the full recording through Gemini. Exact uses verbatim mode with local dictionary corrections. Select text and tap **Edit** on the keyboard to send it for voice editing.
- Cloud providers receive audio and vocabulary. Groq can receive the app name for tone matching. Review [Google’s unpaid service terms](https://ai.google.dev/gemini-api/terms#unpaid-services) before using a free key.
- API keys are encrypted with Android Keystore. History and corrections stay in app-private files. Auto-learn uses edits in History. New retry clips encrypt audio and the originating package using a random key protected by Android Keystore. Duration, language and time are in the file name. An existing Beta 32 clip remains in its original format until retried, discarded or evicted. Voice edits are excluded from retry storage.
- The keyboard blocks password, numeric password and no-personalized-learning fields flagged by the host app. It cancels if the input view closes or the cursor moves. Recordings have a five-minute limit.
- Offline uses Nemotron. The English CPU download is about 464 MB. The Snapdragon SM8850 download is about 443 MB and requires a QNN build. Downloads are checked against SHA-256 hashes before extraction. Keep the app open until installation completes.

## Project layout

- `app/src/main/java/com/murmur/app/` — Main app (`com.murmur.app.beta`):
  - `Gemini.kt`, `GroqClient.kt`, `Engine.kt`, `ModelInstaller.kt`, `AudioEncoder.kt` — Gemini (`gemini-transcribe-1` & `gemini-transcribe-live-1`), Groq Whisper + Smart cleanup, offline Nemotron (`sherpa-onnx 2.0.2` CPU/QNN NPU) and SHA-256 verified downloads.
  - `DictationService.kt`, `QuickDictateActivity.kt`, `LiveAlerts.kt`, `QuickLiveSession.kt`, `QuickPill.kt`, `MicHaptics.kt` — Foreground microphone service, Quick Dictate overlay, native Live Alerts, custom Murmur pill and optional start/stop haptics.
  - `MurmurKeyboard.kt`, `MurmurTileService.kt`, `Insertion.kt`, `Cleanup.kt`, `Numbers.kt`, `PersonalMemory.kt` — Voice IME keyboard, Quick Settings tile, deterministic text cleanup and dictionary/auto-learning.
  - `SnapBridge.kt`, `SnapKey.kt`, `SnapKeyActivity.kt`, `SnapTrace.kt` — Signature-protected companion bridge, foreground Snap Key test and local latency metrics.
  - `SecurePrefs.kt`, `History.kt`, `MainActivity.kt`, `SettingsPage.kt`, `PermissionsScreen.kt`, `HistoryScreen.kt`, `DictionaryScreen.kt` — Android Keystore encryption, app-private history and UI screens.
- `snap/src/main/java/com/murmur/snap/` — Optional **Murmur Key** companion (`com.murmur.snap`, `1.4-beta`): `KeyActivity.kt`, `KeyService.kt`, `SnapPress.kt`.
- `scripts/` — `fetch-deps.sh` (`sherpa-onnx 2.0.2` + Nemotron models), `sign-beta.ps1`, `measure-snap.ps1`, `test-snap-key.ps1`, `install-model.sh`, `benchmark.sh`.

## GitHub beta builds

Push to `codex/android-beta` with one of these prefixes on the **last commit**. Include a space and a description after the prefix.

- `[check-beta]` runs tests, lint and an unsigned release build.
- `[release-beta]` runs the same checks, signs and verifies the APK, then creates a prerelease and tag at the tested commit. Bump the app version and SnapTrace build number first. The tag must be unused.

Branch builds reuse the Gradle and QNN caches. A release can run directly without a separate check. The existing tag-only release trigger still works, but each new tag starts with a separate cache. Use one trigger per release.

## Build on Windows

Use JDK 17, Android SDK platform 36 and build-tools 36.0.0. Set `sdk.dir` in local.properties. For the public build, place the [sherpa-onnx 2.0.2 AAR](https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.2/sherpa-onnx-2.0.2.aar) in `app/libs/` on a clean checkout. Verify its SHA-256 against `6420cfb86c2ef8462dadd77b2202b7430487bdfb2bc715e9ce2864871209a80e`. Gradle prefers a QNN AAR if present. Only for an optional QNN build, run `bash scripts/fetch-deps.sh --npu SM8850` with curl, sha256sum, zip and unzip installed. The APK excludes the model files.

Run these commands in PowerShell 7.

```powershell
.\gradlew.bat :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
.\scripts\sign-beta.ps1
# Optional signed companion
.\gradlew.bat :snap:testReleaseUnitTest :snap:lintRelease :snap:assembleRelease
.\scripts\sign-beta.ps1 -Module snap
```

Find the signed file at `app/build/outputs/apk/release/Murmur-Beta.apk`. The script reuses a local beta signing key. Keep the files under `%LOCALAPPDATA%\Murmur\AndroidBetaSigning` private and backed up. Windows DPAPI protects the password file for the current Windows user. Changing the signing key prevents in-place updates.

## Device checks

Test insertion in Notes, cancellation when changing fields, password blocking, switching back to Gboard, Quick Dictate without the keyboard, and offline dictation in airplane mode with an installed model. Check payment and railway apps separately with the old Accessibility service disabled.

## License

MIT. See [LICENSE](LICENSE). Nemotron, sherpa-onnx and Qualcomm runtime libraries have their own licenses.
