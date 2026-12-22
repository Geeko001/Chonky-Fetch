# Technical Facts

## Repository

- Project: XpressDownloadManager (xDM)
- Android application ID: `com.dm.app`
- Namespace: `com.dm.app`
- Native library: `dm_engine`
- Configured ABI: `arm64-v8a`
- Compile/target SDK configuration: API 35
- Minimum SDK configuration: API 26
- Current line: `main`

## Main technologies

- Kotlin
- Jetpack Compose
- Android foreground service
- Android MediaStore
- Rust 2021 edition
- JNI 0.21
- Reqwest 0.12 with Rustls
- Tokio 1
- Serde / Serde JSON

## Source map

| Path | Role |
|---|---|
| `app/src/main/java/com/dm/app/MainActivity.kt` | Compose UI, URL intake, Share Sheet handoff |
| `app/src/main/java/com/dm/app/DownloadService.kt` | Service commands, notifications and publication |
| `app/src/main/java/com/dm/app/NativeEngine.kt` | JNI declarations |
| `app/src/main/java/com/dm/app/SourceAdapters.kt` | URL classification and fail-closed platform gate |
| `app/src/main/AndroidManifest.xml` | Permissions, activity, service and Share Sheet declaration |
| `rust/src/lib.rs` | JNI exports, HTTP engine, transfer state and tests |
| `rust/Cargo.toml` | Native engine dependencies |
| `.github/workflows/android-apk.yml` | CI ARM64 native build and debug APK workflow |

## Verification snapshot

The current host-side Rust checks reported:

- 33 tests passed;
- Cargo check passed;
- Rust formatting check passed;
- Clippy with warnings denied passed;
- Git diff whitespace check passed.

These checks do not replace Android compilation or physical-device testing.

