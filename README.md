# Murmur Beta for Android

The beta installs alongside the original app under `com.murmur.app.beta`. Keys, history and models are separate. Disable the original Murmur bubble in Android Accessibility settings if you used it. The beta has no Accessibility service.

## Getting started

1. Transfer the signed APK to an arm64 Android 10+ phone and open the file to install it. No USB debugging or Developer options are required.
2. Open **Murmur Beta → Settings → Add Google AI Studio key**. Tap **Test and save**. Alternatively choose Groq or download a model and choose Offline.
3. Tap **Start dictation**, allow microphone access, speak and tap **Finish dictation**. Tap a recent transcript to copy. Hold to edit, share or delete it.
4. For direct typing choose **Enable keyboard**, then enable **Murmur Voice** in Android keyboard settings. Android displays a keyboard trust warning. Keep your usual keyboard enabled. Switch to Murmur in a text field, dictate and tap **Finish** to insert and switch back. If your phone restricts microphone startup, tap **Enable mic** in Murmur first.
5. For manual paste, add **Quick Dictate** from the Quick Settings edit menu. Tapping the tile starts recording when unlocked and configured. Tap **Finish & copy** to return, then paste into the field. This works with Gboard and requires no keyboard change. If recording ends automatically, choose **Copy and return** to copy the result.

## Data and behavior

- Gemini Transcribe 1 with Smart formatting is the default. Live streams audio and can retry the full recording through Gemini. Exact uses verbatim mode with local dictionary corrections. Select text and tap **Edit** on the keyboard to send it for voice editing.
- Cloud providers receive audio and vocabulary. Groq can receive the app name for tone matching. Review [Google’s unpaid service terms](https://ai.google.dev/gemini-api/terms#unpaid-services) before using a free key.
- API keys are encrypted with Android Keystore. History and corrections stay in app-private files. Auto-learn uses edits in History. A failed recording can remain in the private cache for retry. Discard it on the home screen.
- The keyboard blocks password, numeric password and no-personalized-learning fields flagged by the host app. It cancels if the input view closes or the cursor moves. Recordings have a five-minute limit.
- Offline uses Nemotron. The English CPU download is about 464 MB. The Snapdragon SM8850 download is about 443 MB and requires a QNN build. Downloads are checked against SHA-256 hashes before extraction. Keep the app open until installation completes.

## Build on Windows

Use JDK 17, Android SDK platform 36 and build-tools 36.0.0. Set `sdk.dir` in local.properties. On a fresh checkout, run `bash scripts/fetch-deps.sh --npu SM8850` with curl, sha256sum, zip and unzip installed to get the native libraries and model archives. The APK excludes the model files.

Run these commands in PowerShell 7.

```powershell
.\gradlew.bat :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
.\scripts\sign-beta.ps1
```

Find the signed file at `app/build/outputs/apk/release/Murmur-Beta.apk`. The script reuses a local beta signing key. Keep the files under `%LOCALAPPDATA%\Murmur\AndroidBetaSigning` private and backed up. Windows DPAPI protects the password file for the current Windows user. Changing the signing key prevents in-place updates.

## Device checks

Test insertion in Notes, cancellation when changing fields, password blocking, switching back to Gboard, Quick Dictate without the keyboard, and offline dictation in airplane mode with an installed model. Check payment and railway apps separately with the old Accessibility service disabled.

## License

MIT. See [LICENSE](LICENSE). Nemotron, sherpa-onnx and Qualcomm runtime libraries have their own licenses.
