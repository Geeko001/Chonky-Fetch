# ChonkyFetch

ChonkyFetch is an Android app for direct file downloads. The Kotlin and Jetpack Compose app uses a Rust transfer engine through JNI. Its Android application ID is `com.dm.app`.

## What it does

- Accepts direct HTTP or HTTPS file links and probes the resource before downloading.
- Uses HTTP byte ranges and multiple chunks when the server supports them; uses a single stream when it does not.
- Saves chunk progress for resumable downloads.
- Shows download progress and transfer speed, and runs downloads through an Android foreground service.
- Publishes completed files to the Android Downloads collection where supported by the device's Android version.

The app does not provide YouTube, Instagram, Facebook, or other platform media downloads. A webpage link is not treated as a direct file.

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

The Android APK workflow runs on pushes to `main` and can also be started manually from the Actions tab. It builds the Rust library and Android debug APK, then uploads an artifact named `xdm-debug-apk`.

## Source access and license

The source is publicly available for viewing, reading, and educational inspection. **This project is not offered under an open-source license.** The repository is All Rights Reserved and view-only under the terms in [LICENSE](LICENSE).

Copyright (c) 2026 Aashirwad Sharma. All Rights Reserved.

The LICENSE prohibits copying, redistributing forks, modifying, sublicensing, or creating derivative works without the copyright holder's prior written permission. Bug reports may be submitted through GitHub Issues.