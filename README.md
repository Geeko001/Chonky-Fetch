# Chonky-Fetch

ChonkyFetch is a small Android app for one job: fetching a direct file link you already have, even when your connection is slow, flaky, or prepaid. Chonku the cat is the face and voice — he keeps you company and tells you what is really happening. Under the hood, the Kotlin and Jetpack Compose app uses a Rust transfer engine through JNI. Its Android application ID is `com.dm.app`.

## What it does

- Takes a direct HTTPS file link and checks the file before fetching it.
- Fetches in pieces when the server allows it, and falls back to one steady stream when it does not.
- Saves progress so a broken fetch can pick up where it left off, when the server allows it.
- Shows progress and speed while Android keeps the fetch running in the background.
- Puts finished files in Downloads. "Done" is meant to mean the file is really there, not just that the bytes stopped arriving.

If you paste a normal public webpage link, ChonkyFetch can do a plain scan of that page's HTML for ordinary downloadable file links, such as a PDF or ZIP (M4A Link Finder). That is a generic HTML scan only — no per-site scrapers, no platform extraction, and no way around logins or paywalls. It never turns a video or social page into a download.

## What it is not

One job, done honestly: trustworthy direct-file fetching on flaky and prepaid networks. Chonku is here to make that clear and friendly, not to turn the app into a platform.

- No YouTube, Instagram, Facebook, or X page links, and no other platform media downloads. A page link is not a direct file.
- No bypassing DRM, logins, or paywalls.
- No Play Store listing, no ads, no paid tiers, and no donation link.

## Phones, data, and notifications

- **64-bit ARM phones only (`arm64-v8a`).** 32-bit phones are not supported in v1.
- **Android 8.0 or newer** (`minSdk 26`), built for **Android 15** (`targetSdk 35`).
- **Mobile data is treated with care.** Wi-Fi is the safe default. Auto-resume respects a Wi-Fi-only / metered-data guard: the app will not quietly burn prepaid data resuming a fetch on its own, and a metered resume waits for your go-ahead.
- **Notifications** are how Chonku alerts you when a download finishes. The app asks for notification permission after your first verified Done, never before you have had any value from it, and "Not now" never blocks a fetch. You can also change this in Settings.
- Nothing in this README is a device-verified claim, and no APK has been published or shared yet.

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

The Android APK workflow runs on pushes to `main` and can also be started manually from the Actions tab. It builds the Rust library and Android debug APK, then uploads an artifact named `xdm-debug-apk`. That is a developer build artifact, not a published or shared release.

## Source access and license

The source is publicly available for viewing, reading, and educational inspection. **This project is not offered under an open-source license.** The repository is All Rights Reserved and view-only under the terms in [LICENSE](LICENSE).

Copyright (c) 2026 Aashirwad Sharma. All Rights Reserved.

The LICENSE prohibits copying, redistributing forks, modifying, sublicensing, or creating derivative works without the copyright holder's prior written permission. Bug reports may be submitted through GitHub Issues.
