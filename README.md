# XpressDownloadManager

**v0.1 Alpha** is an Android-only (`arm64-v8a`) download manager with a Kotlin + Jetpack Compose UI and a Rust engine exposed through JNI. The app includes URL probing, size-scaled HTTP range chunks, up to eight workers, midpoint tail-splitting, persisted 25% chunk checkpoints, EWMA speed, resumable transfers, and a `dataSync` foreground service with progress notification.

The four screens are Downloads, Add Download, Download Details, and Settings. Completed files are published to Android Downloads. The package and JNI namespace remain `com.dm.app`.

## Build on Windows

Install JDK 17, Android Studio with API 35 and an NDK, Rust stable, Gradle 8.9, and `cargo-ndk`. Run from the repository root in PowerShell:

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = (Get-ChildItem "$env:ANDROID_HOME\ndk" -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
rustup target add aarch64-linux-android
cargo install cargo-ndk
cargo ndk -t arm64-v8a -o app/src/main/jniLibs build --manifest-path rust/Cargo.toml --release
gradle wrapper --gradle-version 8.9
.\gradlew.bat assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The first build needs network access for Cargo and Gradle dependencies.

## Source availability

**Source-Available (All Rights Reserved — view-only).** Please use GitHub Issues to report bugs or suggest improvements. See [LICENSE](LICENSE) for the usage terms.
