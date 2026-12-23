# xDM Handoff

Updated: 2026-12-21 (Milestones 1–3 hardening)

## Project and architecture

xDM (XpressDownloadManager) is an Android-only v0.1 Alpha direct-download manager. Kotlin and Jetpack Compose provide the app and UI; `DownloadService.kt` runs transfers through an Android `dataSync` foreground service; `NativeEngine.kt` declares JNI calls into Rust. Keep namespace/application ID `com.dm.app` and native library `dm_engine`. The configured native ABI is `arm64-v8a`.

Key files: `app/src/main/java/com/dm/app/MainActivity.kt` (UI), `DownloadService.kt` (service, notifications and current publication), `NativeEngine.kt` (JNI declarations), `app/src/main/AndroidManifest.xml`, `app/build.gradle.kts`, `rust/src/lib.rs`, `rust/Cargo.toml`, `rust/Cargo.lock`, and `.github/workflows/android-apk.yml`.

Kotlin currently owns app interaction and calls the Rust API. Rust owns transfer records, worker/chunk logic, partial payloads and JSON checkpoints. The longer-term design is Kotlin-owned queue/history with Rust retaining low-level transfer/checkpoint responsibilities. Media resolvers and FFmpeg are out of scope.

## Actual repository state

Current checkout remains branch `main`, base HEAD `c6a997e` (`Merge pull request #3 from Geeko001/fix/jvm-target-17`). The async implementation from `fix/jvm-target-17` at `3893345` was applied to the working tree without switching branches, staging, or committing. It preserves main's Kotlin, Gradle, manifest, and JNI lifetime changes. No unmerged index entries or conflict markers are present. The unstaged files are `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/dm/app/DownloadService.kt`, `app/src/main/java/com/dm/app/MainActivity.kt`, `rust/src/lib.rs`, `rust/Cargo.toml`, and `rust/Cargo.lock`. `XDM_CODEX_HANDOFF.md` and `XDM_ENGINEERING_LOG.md` are untracked.

The JNI exports use `JClass<'a>` paired with `JNIEnv<'a>` and `JString<'a>`, matching the locked `jni` 0.21 dependency and Kotlin native declarations. This only adds Rust lifetime annotations; JNI symbols and Kotlin API remain unchanged.

## Milestone 1 status

Milestone 1 async hardening is now integrated in the current working tree (not committed). It uses a process-wide lazy Tokio runtime, Reqwest async networking, watch cancellation, bounded per-transfer worker threads, strict status/range/length validation, sequential fallback, validator revalidation, persisted checkpoints, recovery validation, serialized file writes, pause preservation and cancellation cleanup. The probe API reports size, verified range support, validators internally, and the available content type. Resume does not reuse progress until a probe confirms validators, size, and range support. Completion is based on expected byte counts when known; no cryptographic checksum is claimed.

A deterministic dynamic tail-split test verifies that split ranges remain disjoint and cover the original resource. A recovery regression test verifies that completed unknown-length streams survive restart when EOF and byte counts match. The Rust suite has **18 tests**, all passing. See verification below.

## Android changes and status

`DownloadService.kt` leaves the foreground service running when the Activity task is removed. Native initialization and download creation/control/clear commands are queued on a managed executor; Activity initialization runs on IO, and Rust serializes one-time recovery initialization. Shutdown is queued after accepted commands. Completed-file publication uses a dedicated executor, persists its destination, checks source/copy/destination sizes, handles failure, and avoids deleting a completed source during publication. Publication retries use bounded backoff (30, 60, 120 and 240 seconds, up to five automatic attempts) and Resume can request another attempt. The service remains active during publication and scheduled retries.

Publication uses pending MediaStore rows under `Downloads/` on API 29+, with `IS_PENDING` finalized only after size checks. Because the app's minSdk is 26, API 26–28 use a permission-gated legacy Downloads file path, temporary file copy, verification, rename and media scan. The manifest limits `WRITE_EXTERNAL_STORAGE` to API 28 and earlier.

These Android changes are source-reviewed but **not Android-compiled or device-tested**. The service's in-memory transfer coordination and SharedPreferences publication record are not a full Kotlin-owned queue/history database. Queue/history, global scheduling, full per-download publication-state UI, Share Sheet intake, dedicated retry UI, and file open/share actions remain incomplete. Android timeout behavior, executor ordering under service recreation, legacy permission behavior, and both MediaStore paths still require device verification.

## Verification on this checkout

Commands run on the current `main` working tree on 2026-12-21:

- `cargo test --manifest-path rust/Cargo.toml`: **18 passed, 0 failed**. Includes a new unknown-length completed-transfer recovery regression test, plus redirects, HEAD fallback, valid/malformed/oversized/truncated responses, rejected-range fallback, changed validators, recovery validation, pause/cancel/resume, and dynamic interval splitting.
- `cargo check --manifest-path rust/Cargo.toml`: passed for host.
- `cargo fmt --manifest-path rust/Cargo.toml --check`: passed after formatting the new Rust changes.
- `git diff --check`: passed.
- Full-tree conflict-marker search returned none; `git ls-files -u` was empty.

Continuation audit reconfirmed branch `main`, HEAD `c6a997e`, remote `origin` at `https://github.com/Geeko001/XtremeDownloadManager-Xdm-.git`. All listed implementation changes remain unstaged, and the handoff and engineering log remain untracked. No staged files, commits, or conflict entries were found.

`gradlew.bat :app:compileDebugKotlin` was attempted and stopped before Kotlin compilation because Android SDK location is unavailable. `JAVA_HOME` points to Java 17 and the Rust `aarch64-linux-android` target is installed, but `ANDROID_HOME` and `ANDROID_SDK_ROOT` are unset; no `local.properties`, SDK directory, `adb`, `sdkmanager`, or `ndk-build` was found at the checked standard locations. Android native linking, APK generation, and device behavior remain unverified locally. The repository's `.github/workflows/android-apk.yml` installs API 35, NDK 27.2.12479018, Rust `aarch64-linux-android`, and cargo-ndk, then builds and uploads an arm64 debug APK. Run that workflow after code is ready and inspect its result; it still does not replace device testing.

## Continuation audit findings

- The previous session's Rust async hardening and service/publication edits survived the account switch in the working tree exactly as reported. The handoff itself exists as an untracked file.
- Rust Milestone 1 host checks pass with 18 tests. Review found and fixed unknown-length completed-file recovery validation: known-size files still require `file_len == total`; unknown-size completed files now require a valid EOF checkpoint and `file_len == downloaded`.
- Android source review found/fixed service idle-stop during retries, untracked add threads, synchronous service shutdown, main-thread startup recovery, completed-transfer cancel/clear races, and the missing API 26–28 publication path. Automatic retries are bounded to avoid keeping a foreground service alive indefinitely.
- Kotlin/Android changes have not compiled, and no Android test or device test has run. Android milestones cannot be marked VERIFIED.
- `XDM_ENGINEERING_LOG.md` records the inspection map, issue details, tests, and blocked verification.

## Graphify status

Graphify is not installed or on PATH; `uv` exists but Python is not usable here and the documented Graphify assistant skill is unavailable. No graph was generated. The official workflow uses `/graphify <path>` and writes graph artifacts; see https://github.com/Graphify-Labs/graphify and https://www.graphiffy.com/docs/cli. Do not treat a manually authored diagram as Graphify output. When available, generate from the final tree and store under `docs/architecture/`.

## Remaining work and next task

| Milestone | Responsibility | Status |
|---|---|---|
| 1. Rust HTTP Download Engine | HTTP transfer, chunks, integrity, pause/resume/cancel and checkpoints | **VERIFIED** (host checks/tests; Android integration separate) |
| 2. Android Background Execution | Service, lifecycle, foreground execution, notifications and Rust coordination | **IN PROGRESS** (source changes; Android build/device checks pending) |
| 3. File Publication | MediaStore, integrity, retry and completed files in Downloads | **IN PROGRESS** (source changes; Android build/device checks pending) |
| 4. Persistent Queue and Scheduler | Database, history, recovery, global scheduling and concurrency limits | NOT STARTED (out of scope) |
| 5. URL Intake and Share Sheet | URL entry, resource inspection workflow and sharing | NOT STARTED (out of scope) |
| 6. Download Command Center UI | Download dashboard, details, controls and history UI | NOT STARTED (out of scope) |
| 7. Integration and Release Readiness | Full application validation and release | NOT STARTED |

Milestone 1 is host-verified. Milestones 2 and 3 have targeted source changes but lack Android compilation and device evidence. Next, run the existing GitHub Actions ARM64/APK workflow, resolve any build failures, then test service recreation, control ordering, publication retry and MediaStore finalization on Android. Android 15 `dataSync` has a six-hour-per-24-hour limit for target 35; test `onTimeout`. Android's user-initiated data transfer jobs are intended for long user-started transfers and are available from API 34, but require JobScheduler/JobService integration and eligibility while the app is visible; evaluate them as a separate execution-model change after validating the current service.

## Current continuation update — 2026-12-21

This section supersedes older HEAD, file-status and test-count statements above. Current branch is `main`, HEAD is `7cff8b4`, and the existing source edits remain unstaged and uncommitted. No changes were staged, committed, pushed, reset, or discarded.

### Direct HTTP and resource validation

- Rust probe now includes final redirected URL, content type and Content-Disposition filename in its JNI response. It rejects webpage HTML and unsupported HLS/DASH manifests, handles servers that reject HEAD, and validates range probe responses. The transfer worker independently checks the first response bytes before writing, so a response mislabeled as binary but beginning with HTML is rejected.
- Unknown-size stream chunk end offsets now follow bytes actually written and are rebuilt during checkpoint recovery. The UI shows indeterminate progress, actual bytes received, and no chunk breakdown or percentage while the total is unknown. A successfully transferred item is distinct from successful publication; completed items do not show Resume and failed transfer items offer Retry.
- Generic HTTP/HTTPS downloads remain extension-agnostic. Redirects, binary responses, unknown-length streams, and explicit HTML file downloads are covered by host tests. Errors avoid logging request URLs, which may contain signed query credentials.

### Source integrations and limitations

- `SourceAdapters.kt` adds a small recognition/dispatch boundary. It blocks YouTube, Facebook, Instagram and X/Twitter webpage URLs with an explicit message because this checkout has no authorized resource resolver for those platforms. This is not media support. Direct HTTP(S) resources continue through Rust.
- Do not claim platform video/audio resolution, quality selection, OAuth, FTP/SFTP, or BitTorrent. HLS/DASH manifests are currently rejected with an unsupported-resolver error. Add a platform adapter only after a legitimate access method and real resource handoff have test evidence.
- The user's 1.4 MB phone response is consistent with the former HTML/unknown-size completion loophole, but no response headers or output bytes were captured, so the payload identity and exact device root cause are not confirmed. The new regression tests reproduce and prevent that class of failure on host.

### Current verification and status

- `cargo test --manifest-path rust/Cargo.toml`: **25 passed, 0 failed**.
- `cargo check --manifest-path rust/Cargo.toml`: passed.
- `cargo fmt --manifest-path rust/Cargo.toml --check`: passed.
- `git diff --check`: passed.
- No local Android build was attempted. Android/Kotlin compilation, GitHub Actions build, native Android linking, and physical-device behavior remain pending. The user will build with GitHub Actions and perform device testing.
- Milestone 1 direct HTTP transfer: **HOST VERIFIED**. Milestones 2 and 3: implemented source changes, Android build/device verification pending. Platform media resolution: **NOT STARTED/BLOCKED**. Persistent queue/history, Share Sheet, media selection and torrent remain future work.
- Modified paths in this continuation are detailed in `XDM_ENGINEERING_LOG.md`. Keep every change unstaged and uncommitted unless the user explicitly authorizes otherwise.

## Final Milestone 1 audit — 2026-12-21

This audit supersedes older test counts and Milestone 1 status statements above. Current Rust status is **HOST VERIFIED** for controlled direct HTTP/HTTPS transfers. This does not establish Android build or device behavior.

### Additional audited behavior

- A two-range worker integration test downloads a deterministic 16 KiB byte sequence and compares the assembled payload byte-for-byte with the source. This is exact equality evidence; xDM does not calculate a SHA-256 checksum or verify a server-provided digest.
- A pinned byte-range connection that ends partway through retries at the saved offset, sends `If-Match`, and completes without duplicate bytes. The engine makes at most two retries (three attempts total) for timeout/connect/network errors on pinned ranged requests. It does not automatically retry HTTP status responses or unpinned/sequential transfers; those fail visibly and can be manually retried through the existing failed state.
- A serialized checkpoint file round trip now validates paused byte offsets and payload bytes. Existing tests also cover changed validators, checkpoint/file mismatch, unknown-length completion recovery, pause, cancellation, and resume offset behavior.
- HTML prefix sniffing applies to missing or generic binary MIME types. `text/plain` is preserved even if its content begins with an HTML-looking tag; `text/html` is rejected unless explicitly downloaded as `.html`/`.htm` or as an attachment. HLS and DASH MIME types are rejected as unsupported manifests.
- Clippy findings in path argument types, clamp expressions, and partial-file open options were corrected. `download_chunk` retains nine explicit execution parameters with a local Clippy allowance because it represents the job/request/chunk/cancellation context without introducing a broader refactor.

### Verification evidence and limits

- Final commands: `cargo test --manifest-path rust/Cargo.toml` (**33 passed, 0 failed**); `cargo check --manifest-path rust/Cargo.toml` (passed); `cargo fmt --manifest-path rust/Cargo.toml --check` (passed); `cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings` (passed); `git diff --check` (passed).
- Host tests exercise probe/worker code with controlled local TCP HTTP servers. Test assertions compare bytes, sizes and states; they do not invoke a built JNI library or Android storage provider.
- Kotlin/JNI contract, command wiring, UI mapping, service and publication were source-inspected. Android compilation, native ARM64 linking, Android service execution, notification behavior, MediaStore behavior, and physical-device behavior remain unverified. No Gradle/Android build was run.
- No response capture or video of the reported 1.4 MB phone failure has yet been included in the repository. The prior HTML/unknown-length loophole is reproduced in host tests, but the exact phone response body remains unconfirmed.
- No platform media resolver exists. YouTube/Facebook/Instagram/X webpage hosts are rejected by the source registry; this recognition is not platform media support. No FTP, SFTP, or BitTorrent transport is implemented.

## Next Codex instructions

1. Read this handoff, then re-check `git status`, branch refs, and current source.
2. Preserve all unstaged changes; do not reset, stage, commit, or push.
3. Build/test the Android module once the SDK/NDK are available; inspect JNI compatibility and MediaStore behavior.
4. Continue with queue/history and global scheduler only after reviewing current app-state ownership; do not assume the Kotlin persistence model exists.

## M1.5 continuation status — 2026-12-22

The 2026-12-22 engineering-log entry supersedes earlier roadmap statements about Share Sheet and platform integrations.

- Direct HTTP/HTTPS uses the existing Rust engine. The current 33 controlled-server tests and host checks pass.
- Android Share Sheet text URLs now enter the existing Add screen and are probed through the current source classifier and Rust engine. This is implemented in source; Android build and device behavior are not verified.
- `SourceAdapters.kt` only recognizes and rejects supported-platform webpage hosts when no resolver exists. It does not resolve media or offer format selection.
- YouTube/Facebook/Instagram/X media resolution, OAuth/configuration, media options, adaptive-stream assembly, and resolver-to-transfer handoff remain unimplemented. YouTube requires prior written approval for audiovisual downloading via an API client; Meta and X integrations require application registration, permissions/entitlements, authorized users/resources, and secure OAuth configuration.
- M1.5 is **IN PROGRESS / BLOCKED for platform integrations**, not complete. Do not add mocked or scraping-based adapters and call them supported.
- Android/Kotlin compilation and device testing remain pending; no local Android build was run.

Next implementation step once prerequisites are supplied: design and implement one official API adapter at a time, with credential-safe OAuth/configuration, a real authorized test resource, resolver metadata/format models, explicit selection UI, transfer handoff, expiry/error handling, and end-to-end tests. Keep the generic direct-download path independent.

## 2026-12-24 bug-fix continuation

The current checkout is `e1a9ba9`, which includes the earlier `7a0133f` work; it is not the exact report HEAD because later project documentation was merged. The 24 December device report was applied against the current source.

- Resume/start race fixed in Rust by persisting `downloading` before worker spawn. Queued service work now keeps the foreground service alive, and an idle `stopSelf` no longer shuts down the native engine from `onDestroy`.
- `Transfer.content_type` is optional and backward-compatible with old state files. Creation and remote revalidation retain the probed MIME.
- `DownloadNaming.kt` selects a type-safe filename before transfer. Known MIME types receive standard extensions, mismatched user/server extensions are corrected, APKs are labeled explicitly, and generic unknown resources do not receive a fabricated extension.
- The Add screen requires a successful probe before starting, displays the detected type/size/range information, shows the final filename with extension and locks the extension during edits.
- Publication uses the stored MIME type rather than guessing from an extension whenever the stored type is specific.
- Final host Rust result after these edits: **34 tests passed**; Cargo check, formatting, Clippy and diff checks passed. Android compilation and physical-device verification remain pending.
