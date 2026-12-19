# xDM Codex Handoff

Updated: 2026-12-20

## Project overview

XpressDownloadManager (xDM) is an Android-only direct-file download manager in v0.1 Alpha. The long-term plan is to make it a reliable Android download manager first, then add an application-level queue and history, Share Sheet intake, and permitted media-source integrations. Media resolvers and FFmpeg are explicitly out of scope for the current engine milestone.

The application uses Kotlin and Jetpack Compose, with a Rust transfer engine exposed through JNI. Keep the Android package and namespace `com.dm.app`; the native library is `dm_engine`, and the only configured Android ABI is `arm64-v8a`.

Important files and directories:

- `app/src/main/java/com/dm/app/MainActivity.kt`: Compose application UI.
- `app/src/main/java/com/dm/app/DownloadService.kt`: Android foreground service, transfer commands, notification, and current file publication path.
- `app/src/main/java/com/dm/app/NativeEngine.kt`: Kotlin declarations for the JNI interface.
- `app/src/main/AndroidManifest.xml`: app/service declarations and permissions.
- `app/src/main/jniLibs/`: generated native library output location used by CI.
- `app/build.gradle.kts`: Android module configuration and ABI filter.
- `rust/src/lib.rs`: Rust JNI exports, transfer model, HTTP logic, checkpoints, and Rust tests.
- `rust/Cargo.toml`, `rust/Cargo.lock`: Rust dependency manifest and lockfile.
- `.github/workflows/android-apk.yml`: existing arm64 debug APK workflow; do not replace it unnecessarily.
- `README.md`, `LICENSE`: project documentation and current source-available, all-rights-reserved notice. Do not reintroduce GPL references.

## Current implementation

Kotlin calls native `init`, `probe`, `create`, `start`, `pause`, `resume`, `cancel`, `list`, `shutdown`, and `clearFinished` functions. Their JNI export names and Kotlin declarations remain compatible. Rust owns each transfer record and persists JSON state plus `payload.part` under the private directory passed to `init`. State writes use a temporary file, sync, and rename. Recovery validates chunk layout and partial-file bounds, marks active transfers interrupted, and conservatively resets invalid progress.

The Rust engine probes with HEAD and a one-byte ranged GET, follows Reqwest redirects, validates `206` status and `Content-Range`, and falls back to a sequential GET when the server rejects a range. It supports known and unknown lengths, validator-based resource revalidation, bounded per-transfer workers, tail splitting, serialized file writes, checkpoint saves, progress/speed fields, and completion checks against received byte counts. It does not claim cryptographic integrity without a trusted checksum.

Network operations use Reqwest's async client on a process-wide Tokio multithread runtime with four runtime threads. The existing per-transfer worker pool remains standard threads, capped at eight; those workers block on async network futures through the shared runtime. A Tokio watch channel cancels pending request sends and response-body reads. Pause and cancellation synchronously wait until the transfer coordinator has joined its workers and synced or cleaned up the partial file. Pause preserves progress. Cancellation removes `payload.part` after workers stop while retaining a cancelled history record. Resume revalidates the remote resource and resumes at recorded byte offsets when validators and ranges remain valid.

The runtime is initialized lazily in a `OnceLock` and lives for the native library process lifetime. Do not create one runtime per request or transfer. Tokio is a direct dependency because the engine uses the runtime, watch channels, and `select!`; Reqwest's blocking feature was removed. Tokio was already present transitively, but the direct dependency and macro feature are now explicitly recorded in Cargo metadata/lockfile.

## Changes and repository state

The async transport and its dependency changes are already in `HEAD` at `32e46c9` (`Harden async transfers and resume validation`): `rust/src/lib.rs`, `rust/Cargo.toml`, and `rust/Cargo.lock`. This turn added further local HTTP tests and JNI lifetime alignment in `rust/src/lib.rs`, explanatory comments in both Cargo files, and created this handoff; these are uncommitted working-tree changes. No Kotlin, Gradle, Manifest, workflow, package, or JNI declaration changes were made for the hardening work. The Android JVM-target configuration is Java 17 and Kotlin JVM target 17.

## Verification actually run

On 2026-12-20, from the project root:

- `cargo test --offline --manifest-path rust/Cargo.toml`: **16 passed, 0 failed**. Tests cover chunk layout, strict Content-Range parsing, valid/malformed/oversized partial responses, HEAD fallback, redirects, range rejection and sequential fallback, unknown length, truncated responses, validator change reset, checkpoint recovery validation, pause during slow network I/O, no writes after pause returns, active cancellation cleanup, and resume without duplicated bytes.
- `cargo check --offline --manifest-path rust/Cargo.toml`: **passed** for the host target.
- `cargo fmt --manifest-path rust/Cargo.toml -- --check`: **passed**.
- `git diff --check`: **passed**.

The Rust target `aarch64-linux-android` is installed, and `cargo-ndk` is installed. Android ARM64 compilation was **not verified**: no `ANDROID_NDK_HOME`, `ANDROID_NDK_ROOT`, `ANDROID_HOME`, or `ANDROID_SDK_ROOT` was set; the usual local SDK NDK directories checked were absent; `aarch64-linux-android-clang` was not found. A prior cross-target Cargo check failed because the NDK C compiler was unavailable (`aarch64-linux-android-clang` / `clang.exe`). The local Android SDK/APK build is also unverified; do not claim an APK was generated.

When Android SDK/NDK 27.2.12479018 is available, the CI-equivalent Rust build command is, from `rust/`:

```powershell
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release
```

Then use the existing workflow's `bash ./gradlew assembleDebug` in an environment with its configured Java 17 and Android SDK. The workflow installs Android platform 35 and NDK 27.2.12479018.

## Remaining limitations and risks

- The Rust tests exercise the same run/pause/cancel coordinator and HTTP logic with local servers, but do not execute inside Android/JNI or prove behavior under Android process death.
- `DownloadService.onStartCommand` currently invokes native pause/cancel synchronously. The native call now waits for worker shutdown and file sync. Network cancellation is immediate, but slow storage sync can occupy the Android service main thread; consider moving these command calls to a service-owned background executor in a separately reviewed Android lifecycle milestone if device testing shows stalls. Do not mark a transfer paused before Rust reports the joined state.
- Rust host compilation does not verify Android NDK linking, APK packaging, or runtime TLS behavior on-device.
- Application-wide queue ownership, global concurrency, persistent Kotlin history, Android lifecycle redesign, and publication correctness are not part of Milestone 1 and remain for later milestones.
- The current service/UI and Rust state ownership have not been reconciled into a Kotlin-authoritative queue. That remains a deliberate Milestone 2 design task.

## Milestone status and next milestone

Milestone 1's Rust transfer reliability and prompt pause/cancel criteria are considered implemented and host-tested based on the 16 passing Rust tests and checks above. Android arm64 build and device verification remain outstanding environmental checks; distinguish those from the passed host checks.

Milestone 2 is next, but has **not** been started. Its scope is Kotlin-owned application queue and history, a single global scheduler, global concurrency limits, persistent application state, queue priorities and controls, and explicit reconciliation between Kotlin transfer records and Rust chunk checkpoints. Room/database selection and ownership boundaries should be reviewed before implementing that milestone.

## Instructions for the next Codex session

1. Read this handoff.
2. Inspect the repository, branch, and working tree again.
3. Re-read the current Rust source, Cargo files, JNI declarations, and service call sites; verify each claim against the actual source.
4. Treat the repository as newer and more authoritative than this document if they differ.
5. Do not discard the existing changes. The current branch is `fix/jvm-target-17`, at `32e46c9` (`Harden async transfers and resume validation`). This Codex turn made no commit or push. Its current working changes are the added verification tests in `rust/src/lib.rs` and this handoff file.
6. Verify Android NDK availability and build the `arm64-v8a` native library/APK when a suitable SDK/NDK environment is available.
7. Continue with Milestone 2 only after the user directs that work; do not implement it as part of handoff review.
