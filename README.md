# ChonkyFetch 🐱

<div align="center">

<img src="Mascot/logo_lockup.png" alt="ChonkyFetch logo" width="420">

### A download manager with a little more personality.

Direct HTTP/HTTPS downloads · Rust transfer engine · Native Android app

<img src="https://img.shields.io/badge/platform-Android-3DDC84?logo=android&logoColor=white" alt="Android">
<img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
<img src="https://img.shields.io/badge/engine-Rust-000000?logo=rust&logoColor=white" alt="Rust">
<img src="https://img.shields.io/badge/release-0.1--alpha-orange" alt="Alpha">
<img src="https://img.shields.io/badge/license-All%20Rights%20Reserved-lightgrey" alt="License">

<img src="Mascot/play_feature_graphic.png" alt="ChonkyFetch feature artwork" width="100%">

</div>

---

## About

**ChonkyFetch** is a native Android download manager focused on making direct file transfers easier to understand and control.

It combines a Kotlin and Jetpack Compose interface with a Rust-powered transfer engine connected through JNI.

Instead of treating a download as just a filename and percentage, ChonkyFetch is built around resource inspection, transfer strategy, progress, recovery, and file publication.

> A download should be understandable, controllable, and recoverable.

## ✨ Features

| Feature | Description |
|---|---|
| Direct downloads | Accepts direct HTTP and HTTPS file URLs. |
| Resource inspection | Checks response metadata before transferring. |
| Parallel transfers | Uses HTTP byte ranges and bounded workers when supported. |
| Sequential fallback | Uses a single stream when range requests are unavailable. |
| Pause and resume | Supports pausing and resuming validated transfer progress. |
| Cancellation | Stops transfer work and handles partial-download cleanup. |
| Recovery checkpoints | Persists low-level progress for recovery. |
| Transfer visibility | Displays progress and transfer speed. |
| Background execution | Includes an Android foreground-service implementation. |
| Downloads integration | Includes MediaStore publication for completed files. |
| Share Sheet | Accepts shared URLs from other Android apps. |

## Meet Chonku 🐱

Chonku is the little mascot behind ChonkyFetch. The artwork lives in the `Mascot/` directory.

<div align="center">

<table>
<tr>
<td align="center">
<img src="Mascot/chonku_sniffing.png" width="150" alt="Chonku inspecting a link">
<br><sub>Inspect the link</sub>
</td>
<td align="center">
<img src="Mascot/chunk_cube.png" width="150" alt="Chunk illustration">
<br><sub>Split the work</sub>
</td>
<td align="center">
<img src="Mascot/chonku_sleeping.png" width="150" alt="Sleeping Chonku">
<br><sub>Pause when needed</sub>
</td>
<td align="center">
<img src="Mascot/chonku_happy.png" width="150" alt="Happy Chonku">
<br><sub>Finish the download</sub>
</td>
</tr>
</table>

</div>

## How downloads work

1. **Add a link** — Enter a direct HTTP/HTTPS URL or share one from another app.
2. **Inspect the resource** — Check redirects, content type, filename, size, and range support.
3. **Choose a strategy** — Use parallel byte ranges when supported; otherwise use a sequential stream.
4. **Track and control** — Monitor progress and use the available pause, resume, or cancel controls.
5. **Publish the file** — Android handles publication into the device's Downloads collection where supported.

### Transfer overview

```text
                 Direct HTTP/HTTPS URL
                           |
                           v
                    Resource probe
                           |
                 Is ranged transfer safe?
                     /           \
                   yes            no
                    |              |
                    v              v
             Parallel workers   Sequential stream
                    \              /
                     \            /
                      v          v
                    Partial file
                         |
                   Checkpoint state
                         |
                   Completion check
                         |
                  Android Downloads
```

The engine validates range responses and transfer progress rather than assuming that a server honored a request.

## Architecture

ChonkyFetch keeps Android responsibilities in Kotlin and the network-transfer engine in Rust.

| Layer | Technology | Responsibility |
|---|---|---|
| Android app | Kotlin | App lifecycle and Android integration |
| UI | Jetpack Compose | Downloads, details, and settings |
| Native boundary | JNI | Connects Kotlin to Rust |
| Transfer engine | Rust | HTTP transfer, workers, checkpoints, recovery |
| Background execution | Android foreground service | Coordinates transfer execution |
| File publication | MediaStore / Downloads | Makes completed files available in Android storage |

For more technical detail, see the [architecture notes](project_showcase/ARCHITECTURE.md) and [Rust engine notes](project_showcase/RUST_ENGINE.md).

## Project status

ChonkyFetch is currently an **alpha project**.

| Area | Current status |
|---|---|
| Direct HTTP/HTTPS transfer engine | Host-side verified |
| Range validation and parallel workers | Host-side verified |
| Sequential fallback | Host-side verified |
| Pause, resume, cancellation | Host-side verified; Android lifecycle testing pending |
| Checkpoint and recovery logic | Host-side verified |
| Foreground service and notifications | Implemented in source; device verification pending |
| MediaStore publication | Implemented in source; device verification pending |
| Share Sheet URL intake | Implemented in source; device verification pending |
| Full Android release readiness | Not yet verified |

Passing host tests does not prove that background execution, storage publication, or lifecycle behavior works on every Android device.

See the [feature matrix](project_showcase/FEATURE_MATRIX.md) and [honest status notes](project_showcase/HONEST_STATUS.md).

## Supported links and limitations

ChonkyFetch currently targets **direct HTTP/HTTPS file URLs**.

A webpage URL is not automatically a downloadable file.

The current project does not include universal website extraction or media resolvers for YouTube, Instagram, Facebook, or X. HLS/DASH manifests are also not treated as ordinary direct-file downloads.

## Build from source

### Requirements

- JDK 17
- Android SDK Platform 35
- Android NDK `27.2.12479018`
- Rust stable toolchain
- `aarch64-linux-android` Rust target
- `cargo-ndk`

### Android configuration

| Setting | Value |
|---|---|
| Application ID | `com.dm.app` |
| Minimum Android SDK | 26 |
| Compile / target SDK | 35 |
| Native ABI | `arm64-v8a` |
| Java / Kotlin target | 17 |
| Current version | `0.1-alpha` |

### Build a debug APK on Windows

Clone the repository:

```powershell
git clone https://github.com/Geeko001/Chonky-Fetch.git
cd Chonky-Fetch
```

Set up the Android environment and Rust target:

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\27.2.12479018"

rustup target add aarch64-linux-android
cargo install cargo-ndk --locked
```

Build the native Rust library:

```powershell
Push-Location rust
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release

if ($LASTEXITCODE -ne 0) {
    Pop-Location
    throw "cargo-ndk failed"
}

Pop-Location
```

Build the Android debug APK:

```powershell
.\gradlew.bat assembleDebug
```

APK output:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## GitHub Actions

The repository includes an Android APK workflow that:

1. Runs on pushes to `main` or by manual dispatch.
2. Sets up Java 17 and Android SDK Platform 35.
3. Installs Android NDK `27.2.12479018`.
4. Builds the Rust library for `arm64-v8a`.
5. Builds the Android debug APK.
6. Uploads the artifact as `xdm-debug-apk`.

Open the repository's **Actions** tab, select a successful run, and download its artifact.

## Project documentation

- [Product brief](project_showcase/PRODUCT_BRIEF.md)
- [Architecture overview](project_showcase/ARCHITECTURE.md)
- [Feature matrix](project_showcase/FEATURE_MATRIX.md)
- [Implementation status](project_showcase/HONEST_STATUS.md)
- [Build and CI notes](project_showcase/BUILD_AND_CI.md)
- [Testing and verification](project_showcase/TESTING_AND_VERIFICATION.md)
- [Mascot artwork](Mascot/)

## License and source access

**All Rights Reserved. This is not an open-source-licensed project.**

The repository is publicly available for viewing, reading, and educational inspection only. Copying, redistributing, modifying, sublicensing, or creating derivative works requires prior written permission from the copyright holder.

See [LICENSE](LICENSE) for the full terms.

Copyright (c) 2026 Aashirwad Sharma. All Rights Reserved.

---

<div align="center">

<img src="Mascot/chonku_loaf.png" alt="Chonku" width="130">

**ChonkyFetch**

*Downloads, with a little more care.*

</div>
