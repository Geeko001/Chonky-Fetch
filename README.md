# XpressDownloadManager

XpressDownloadManager (xDM) is a personal download manager for Android phones. Version 0.1 Alpha targets `arm64-v8a` and combines a Kotlin + Jetpack Compose app with a native Rust transfer engine connected through JNI.

## Alpha features

- Probe HTTP links and use range requests when the server supports them, with a sequential-stream fallback when it does not.
- Divide downloads into size-scaled chunks, run up to eight workers, and let idle workers split large remaining ranges.
- Save chunk progress at 25%, 50%, 75%, and 100% checkpoints for resumable transfers.
- Show smoothed transfer speed and progress in the app and a `dataSync` foreground-service notification.
- Manage downloads across four screens: Downloads, Add Download, Download Details, and Settings.
- Publish completed files to Android Downloads.

The Android application ID is `com.dm.app`. This alpha builds for Android API 35 and uses the Android NDK to package the Rust library.

## Build a debug APK on Windows

Install JDK 17, Android Studio with Android SDK Platform 35 and NDK `27.2.12479018`, Rust stable, and `cargo-ndk`. From the repository root in PowerShell:

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\27.2.12479018"
rustup target add aarch64-linux-android
cargo install cargo-ndk --locked

Push-Location rust
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release
if ($LASTEXITCODE -ne 0) { Pop-Location; throw "cargo-ndk failed" }
Pop-Location

.\gradlew.bat assembleDebug
```

The APK is created at `app/build/outputs/apk/debug/app-debug.apk`.

## GitHub Actions

The `XpressDownloadManager Android APK` workflow runs on pushes to `main` and can also be started manually from the Actions tab. It builds the Rust library and Android debug APK, then uploads an artifact named `xdm-debug-apk`.

## Source access and license

The source is publicly available for viewing, reading, and educational inspection. **This project is not offered under an open-source license.** The repository is All Rights Reserved and view-only under the terms in [LICENSE](LICENSE).

Copyright (c) 2026 Aashirwad Sharma. All Rights Reserved.

The LICENSE prohibits copying, redistributing forks, modifying, sublicensing, or creating derivative works without the copyright holder's prior written permission. Bug reports may be submitted through GitHub Issues.
