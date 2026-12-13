# Contributing to Murmur for Android

Use `codex/android-beta` for the voice keyboard, Quick Dictate, model downloads and Gemini.
Use `main` for the original 2.1 accessibility bubble. Target the same branch in your pull request.

## Try a beta build

Download the [signed APK](https://github.com/rohitsinghcoder/Murmur/releases/tag/v3.0-beta.21).
Use a made-up sentence in Notes. Compare dictation in the app with insertion through
Murmur Voice and copying via Quick Dictate. Try cancelling before finishing. If you have
the English CPU model installed, test Offline in airplane mode. Include the device model,
Android version, keyboard, language and provider in a [report](https://github.com/rohitsinghcoder/Murmur/issues/new/choose).

Never attach real dictations, logs, API keys, signing credentials or screenshots containing
private text. For sensitive problems, use a private channel.

## Test a change

Use JDK 17 and SDK 36. Follow the README for the branch you checked out. Put the matching
sherpa-onnx AAR in `app/libs/`. For the standard beta, use the CPU AAR without QNN.
Run these checks in PowerShell on the beta branch.

```powershell
.\gradlew.bat :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
```

For the optional helper, also run `:snap:testReleaseUnitTest` and `:snap:lintRelease`.
On the original 2.1 branch use `.\gradlew.bat testDebugUnitTest` and keep local keys out of builds you share.

Start with a failing test, a small documentation fix or a reproducible device report.
Explain the user-visible change and include the checks you ran, including what you could
only test in an emulator. Keep APKs, local.properties and signing files out of pull requests.
