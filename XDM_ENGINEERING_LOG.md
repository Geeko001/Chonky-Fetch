# xDM Engineering Log

## 2026-12-21 — Continuation audit and Milestones 1–3 hardening

### Starting state

- Branch: `main`
- HEAD: `c6a997e` (`Merge pull request #3 from Geeko001/fix/jvm-target-17`)
- Remote: `origin` → `https://github.com/Geeko001/XtremeDownloadManager-Xdm-.git`
- Existing unstaged changes: `rust/src/lib.rs`, `rust/Cargo.toml`, `rust/Cargo.lock`, and `app/src/main/java/com/dm/app/DownloadService.kt`.
- Existing untracked file: `XDM_CODEX_HANDOFF.md`.
- The prior asynchronous transfer implementation and Android service/publication edits are present. No changes were staged, committed, pushed, reset, or discarded.
- Toolchain: Rust/Cargo, rustfmt, Java 17, and the `aarch64-linux-android` Rust target are available. Android SDK/NDK variables, standard SDK locations, `adb`, `sdkmanager`, and `ndk-build` were not found. Android compilation and device checks are blocked locally; the repository has an Android APK GitHub Actions workflow.

### Initial implementation map

- `rust/src/lib.rs`: JNI exports, Rust transfer state/checkpoint loading, HTTP probing, byte-range validation, async body reads, worker/chunk scheduling, pause/resume/cancel and host tests.
- `rust/Cargo.toml` / `rust/Cargo.lock`: Rust HTTP/JNI/Tokio dependencies.
- `app/src/main/java/com/dm/app/NativeEngine.kt`: JNI API boundary.
- `app/src/main/java/com/dm/app/DownloadService.kt`: foreground service, native commands, periodic transfer polling, notifications, and MediaStore copy/finalization/retry metadata.
- `app/src/main/java/com/dm/app/MainActivity.kt`: Compose UI and Activity startup recovery trigger.
- `app/src/main/AndroidManifest.xml`, Gradle files, and `.github/workflows/android-apk.yml`: Android configuration and CI APK build.

### Issue: Unknown-length completed transfers were discarded during recovery

**Milestone:** 1

**Severity:** High

**File and function:** `rust/src/lib.rs`, `validate_saved_transfer`

**Problem:** Recovery compared every completed file's physical length to `total`. An unknown-length stream uses `total == 0`, so any nonempty completed file was reset on process restart, even when its persisted EOF and byte count proved completion.

**Root cause:** The known-size integrity check was applied unconditionally to unknown-size streams.

**Impact:** A completed chunked/unknown-length transfer could lose its completed state and payload after restart, blocking publication and causing unnecessary redownload.

**Fix implemented:** Completed known-size records still require exact `file_len == total`. Unknown-size completed records now require persisted EOF and exact `file_len == downloaded`.

**Regression test:** Added `recovery_preserves_completed_unknown_length_stream`.

**Verification:** `cargo check --manifest-path rust/Cargo.toml`, `cargo test --manifest-path rust/Cargo.toml` (18/18), and `cargo fmt --manifest-path rust/Cargo.toml --check` passed after the fix.

**Remaining limitation:** Android process/service recovery and actual publication still need GitHub Actions build plus device testing.

### Android source review findings

- Previous state: publication failures were stored with a retry deadline, but the service idle check stopped when no transfer or command was active. Fix: refresh now keeps the foreground service active while publication is executing or a persisted retry key exists.
- Previous state: add requests spawned an untracked thread, and lifecycle teardown synchronously called native shutdown after executor shutdown. Fix: add, pause, resume, cancel and clear commands use one managed executor; shutdown is queued after accepted commands to avoid blocking the Android lifecycle thread.
- Previous state: completed items could be cancelled or cleared while publication was still active, deleting the only source payload or racing the copy. Fix: completed cancellation is rejected, publication and cancellation share an ID-scoped lock, and Clear refuses to remove completed items until their published marker is saved. Successful clear removes associated publication metadata.
- API compatibility: the configured minSdk is 26, while `MediaStore.Downloads` pending-row APIs are API 29+. Fix: publication is guarded by SDK level; API 29+ sets `RELATIVE_PATH` to Downloads, while API 26–28 use a permission-gated legacy Downloads file path, a temporary copy, size checks, rename, and media scan. The manifest requests `WRITE_EXTERNAL_STORAGE` only through API 28 and Activity requests it on API 23–28.
- Retry lifetime: automatic publication retries now use 30/60/120/240-second backoff and stop after five attempts; a user Resume command clears the per-transfer retry state to request another attempt. This prevents an unrecoverable publication error from keeping a foreground service alive indefinitely. Publication errors are copied to the existing app event error channel.
- Startup threading: native initialization previously scanned/recovered persisted Rust state synchronously from Activity and Service `onCreate()`. Activity startup now initializes on IO; Service queues initialization before transfer commands. A Rust initialization mutex prevents duplicate concurrent recovery scans if both callers race.
- Android source fixes are not compiled or device-tested. Thread ordering, MediaStore behavior, pre-29 permission behavior, service recreation, and retry durability remain unverified on Android.

### Issue: Foreground service abandoned pending publication retries

**Milestone:** 2 / 3

**Severity:** High

**File and function:** `app/src/main/java/com/dm/app/DownloadService.kt`, `refresh`, `publish`

**Problem:** The service stopped when no transfer or command was active, even when a publication failure had a saved retry deadline.

**Root cause:** The idle condition ignored the publication executor and persisted retry keys.

**Impact:** A failed completed-file copy could remain unpublished indefinitely after the service exited.

**Fix implemented:** Refresh keeps the service active while publication is running or has a retry deadline. Retry delays back off and stop after five automatic attempts; a later Resume action requests another attempt.

**Regression test:** No Android service test could run because the Android SDK is missing.

**Verification:** Source review only; the attempted Gradle compile stopped before Kotlin compilation due to missing SDK location.

**Remaining limitation:** Retry durability, timeout behavior, and service recreation require Android build/device verification.

### Issue: Publication and transfer controls could race or use unsupported APIs

**Milestone:** 2 / 3

**Severity:** High

**File and function:** `DownloadService.kt`, `cancelTransfer`, `clearFinishedSafely`, `publishCompleted`, `publishLegacy`; `AndroidManifest.xml`

**Problem:** Cancel/clear could remove a completed source during publication, and the implementation used API 29 `MediaStore.Downloads` calls even though minSdk is 26.

**Root cause:** Publication and transfer controls had no shared per-transfer serialization; no pre-29 publication implementation existed.

**Impact:** A file could be lost mid-copy or publication could fail to load/run on Android 8/9.

**Fix implemented:** Publication and cancel share an ID lock; completed transfers cannot be cancelled; Clear waits until a completed item is marked published. API 29+ uses pending MediaStore files in Downloads. API 26–28 use permission-gated temporary files, verified copy, rename, and media scan.

**Regression test:** No Android provider or filesystem instrumentation test could run locally.

**Verification:** Manifest/source inspection; Gradle compile blocked before Kotlin compilation by absent SDK.

**Remaining limitation:** Both API paths, collision/recovery behavior, permission denial, and scanner visibility need device tests.

### Issue: Native recovery initialization ran on the main thread and could race

**Milestone:** 2

**Severity:** Medium

**File and function:** `MainActivity.onCreate`, `DownloadService.onCreate`, JNI `NativeEngine_init`

**Problem:** Startup synchronously scanned and recovered all Rust state from Activity/Service lifecycle callbacks; Activity and Service could initialize at the same time.

**Root cause:** Both Android entry points called a synchronous JNI initializer without serialized ownership.

**Impact:** Startup could block UI/service lifecycle work and concurrent initialization could scan/load records twice.

**Fix implemented:** Activity initialization runs on IO. Service initialization is queued before service commands. Rust serializes initialization using a static mutex.

**Regression test:** No Android startup instrumentation test could run. Host Rust compilation validates the mutex code, but no test invokes it through JNI.

**Verification:** `cargo check` and Rust test suite pass; Android build blocked before Kotlin compilation.

**Remaining limitation:** Startup behavior under process death and simultaneous Activity/service creation requires Android testing.

### Milestone 1 resource metadata

- `ProbeInfo` now carries the remote `Content-Type` from the verified ranged GET response, falling back to HEAD metadata when needed, and the JNI probe JSON exposes it. The existing HEAD-fallback/ranged-probe test now asserts this field.
- This is host-tested as part of the Rust suite; the current Compose probe summary still does not display content type, which is left to the URL-intake milestone.

### Android execution model decision

- Official Android documentation identifies user-initiated data transfer jobs as intended for long user-started transfers (API 34+) and requires a `JobService`, notification, and scheduling while the app is visible or otherwise eligible. The current `dataSync` foreground service remains in place to avoid adding a second execution architecture before current service behavior is built/tested.
- Target API 35 `dataSync` services have a cumulative six-hour limit in 24 hours; the existing `onTimeout` path must be exercised on Android 15. References: <https://developer.android.com/develop/background-work/background-tasks/uidt> and <https://developer.android.com/develop/background-work/services/fgs/timeout>.

### Commands and results

- `cargo fmt --manifest-path rust/Cargo.toml` — passed; formatted Rust changes.
- `cargo check --manifest-path rust/Cargo.toml` — passed after the Rust recovery fix.
- `cargo test --manifest-path rust/Cargo.toml` — **18 passed, 0 failed** after the recovery fix.
- `cargo fmt --manifest-path rust/Cargo.toml --check` — passed after formatting.
- `git diff --check` — passed in the final verification pass after Kotlin and documentation changes.
- Android SDK/NDK native build and APK generation — not run; SDK/NDK are not installed in the current environment.
- `.\gradlew.bat :app:compileDebugKotlin` — attempted using the repository-local Gradle cache; failed during task dependency setup because Android SDK location is unavailable (`ANDROID_HOME` unset and no `local.properties`). No Kotlin compiler task ran.
- `rustup target list --installed` — `aarch64-linux-android` and `x86_64-pc-windows-msvc` are installed; Android native linking still cannot run without the NDK toolchain.

### Deferred / blocked

## 2026-12-21 — Direct-resource validation and platform-page handling

### Starting state for this continuation

- Branch: `main`; HEAD: `7cff8b4` (`Document xDM implementation handoff`). Existing unstaged source and handoff edits were preserved. No staging, commit, push, reset, or discard was performed.
- No Android SDK/NDK setup or APK build was attempted, as explicitly requested. `javac` is present, but `kotlinc` and a usable Android build environment are not available; Kotlin compilation and Android/device behavior remain unverified.
- The reported phone response headers, final URL, and saved payload were not supplied. A 1.4 MB HTML response is plausible from the prior completion rules, but that exact payload identity is **not proven**.

### Issue: Successful HTML responses could be accepted as unknown-length downloads

**Milestone:** 1

**Severity:** High

**File and function:** `rust/src/lib.rs`, `probe_with`, `download_chunk`

**Problem:** A successful HTTP response with no known size could be treated as complete at EOF without proving that the response was a direct file resource. Webpage responses were not consistently rejected, and a misleading binary Content-Type could avoid header-only detection.

**Root cause:** Probe and transfer completion previously trusted transport success and EOF too strongly and did not inspect the actual response prefix in all relevant paths.

**Impact:** A webpage response could be saved as a small unknown-size payload and shown as completed, even though it was not the requested media resource.

**Fix implemented:** Probe now captures final URL, MIME type and Content-Disposition filename; rejects HTML page responses and HLS/DASH manifests; follows redirects; and inspects a response prefix when headers do not identify an explicit HTML file download. The transfer worker independently inspects the first response chunk before creating/writing the partial payload, including responses mislabeled as `application/octet-stream`. Explicit `.html`/`.htm` and attachment downloads remain possible. Error mapping distinguishes common HTTP, DNS, TLS, timeout and network failures without echoing signed URLs.

**Regression test:** Added coverage for HTML with HTTP 200, unknown-length HTML, mislabeled HTML at transfer time, valid binary HTTP 200 when Range is ignored, unknown-length binary stream, explicit HTML file preservation, redirects, metadata extraction, and status/error categorization.

**Verification:** `cargo test --manifest-path rust/Cargo.toml`: **25 passed, 0 failed**. `cargo check --manifest-path rust/Cargo.toml`, `cargo fmt --manifest-path rust/Cargo.toml --check`, and `git diff --check` passed after the final Rust changes.

**Remaining limitation:** MIME and short-prefix checks cannot prove semantic identity for every server; only a legitimate source resolver can map a platform webpage to its actual media resource. No response from the user's phone was captured for byte-for-byte diagnosis.

### Issue: Unknown-length transfer chunk details could report an impossible 0–0 interval

**Milestone:** 1 / 6

**Severity:** Medium

**File and function:** `rust/src/lib.rs`, `download_chunk`, `validate_saved_transfer`; `MainActivity.kt`, details and download card rendering

**Problem:** Unknown-size streams began with a placeholder end offset of zero, while `current` increased with received bytes. The UI could render a zero-byte chunk even when bytes had arrived, and unknown totals could resemble a completed percentage.

**Root cause:** The unknown-length stream used a fixed-size chunk representation without updating its displayed end boundary; the UI treated the zero sentinel as a real total.

**Impact:** The details screen could show `0–0` beside a nonzero downloaded count and imply misleading progress.

**Fix implemented:** Unknown-size chunk `end` now tracks the last actual byte written and is reconstructed from the persisted current offset on recovery. The UI shows an indeterminate progress bar and actual received bytes when total is unknown, hides chunk breakdown, and does not render a percentage. Completed transfers no longer get Resume; failed transfers get Retry. Publication status and retry are surfaced separately from transfer completion.

**Regression test:** Unknown-length completion checks `current == 5` and `end == 4`; recovery checks reconstructed end offset against persisted byte count.

**Verification:** Covered by the 25 passing Rust tests. Android UI rendering is source-reviewed only; Kotlin compilation and device verification were not performed.

**Remaining limitation:** No Kotlin unit/instrumentation harness is available in this checkout without Android build infrastructure.

### Source-adapter scope and platform status

- Added `SourceAdapters.kt` with a registry boundary. It recognizes YouTube, Facebook, Instagram and X/Twitter page hosts and returns an explicit unsupported-page decision instead of creating a false direct-file transfer. Other valid HTTP/HTTPS URLs continue through the generic probe and transfer path.
- No platform adapter resolves media resources. These platforms are **not supported for media resolution**; URL recognition is not evidence of downloadable media access. No scraping, session harvesting, access-control bypass, DRM bypass, or fake quality options were added. Media selection UI and OAuth/API flows remain unimplemented.
- HLS/DASH manifests are rejected with a specific unsupported message rather than saved as if they were a single media file. FTP, SFTP and BitTorrent are not implemented.

### Final verification and current file state

- Final Rust verification: `cargo test --manifest-path rust/Cargo.toml` — 25 passed; `cargo check --manifest-path rust/Cargo.toml` — passed; `cargo fmt --manifest-path rust/Cargo.toml --check` — passed; `git diff --check` — passed.
- Android compile, GitHub Actions workflow, and physical-device testing were not run in this turn. The user will build through GitHub Actions and test on their phone.
- Modified tracked paths: `XDM_CODEX_HANDOFF.md`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/dm/app/DownloadService.kt`, `app/src/main/java/com/dm/app/MainActivity.kt`, `rust/src/lib.rs`. Added untracked source path: `app/src/main/java/com/dm/app/SourceAdapters.kt`. This log is now updated. All remain unstaged and uncommitted.
- Current milestone assessment: Rust direct HTTP engine **HOST VERIFIED**; Android background execution and publication **IMPLEMENTED, Android build/device verification pending**; platform media resolution **NOT STARTED/BLOCKED pending legitimate authorized access paths**; persistent queue, Share Sheet and media selection remain future work.

### Prior deferred / blocked items

- Build and package ARM64 native library and APK in GitHub Actions; inspect the actual CI result before claiming Android compilation.
- Test service lifecycle, notification and MediaStore behavior on a device/emulator.
- Add Android-level tests for retry idempotency, interrupted publication, cancellation/publication ordering, legacy permission and service teardown.
- Verify the API 26–28 legacy path and API 29+ MediaStore path against real Android providers; the current environment cannot execute either path.
- Kotlin-owned persistent queue/history and global scheduler remain Milestone 4 and are out of scope here.

## 2026-12-21 — Final Milestone 1 source and host audit

### Repository state at audit start

- Working directory: `C:\Users\somet\Desktop\XtremeDownloadManager [Xdm]`; branch `main`; HEAD `7cff8b4762e3c0d288b252a5026540546ed03d1e`; remote tracking branch `origin/main` at the same HEAD.
- No staged changes or unmerged index entries. Existing unstaged edits were preserved. Tracked modifications at audit start: handoff, manifest, DownloadService, MainActivity, Rust engine; untracked `SourceAdapters.kt`. No reset, checkout, stage, commit or push was performed.
- Conflict-marker search found no markers. No Cargo manifest or lockfile change was required by this audit.

### Pipeline review

- URL intake: Compose and `SourceAdapterRegistry.resolve` trim/validate HTTP(S), preserve query data, encode literal spaces, and reject known platform page hosts without a resolver. Direct HTTP URLs proceed to service probing. Kotlin URL parsing and platform recognition are source-inspected, not Kotlin-test verified.
- Inspection: JNI `NativeEngine.probe` calls Rust `probe`, which performs HEAD as metadata hint and GET with `Range: bytes=0-1023`, follows Reqwest redirects, validates `206 Content-Range`, records final URL/MIME/filename/validators, and returns JSON. If Range is ignored with `200`, the probe uses available GET length and marks range unsupported.
- Strategy/state: JNI `create` probes again, clamps worker count to 1–8, uses multiple chunks only for known-size range resources with a pin-capable validator, then stores Rust-owned state under the app-private directory. Unknown-size and non-ranged resources use one stream chunk.
- Transfer: `run_pass` owns a bounded worker set; each requested range is strictly checked against status, offsets, total and advertised length. File writes seek to byte offsets under a file lock. Failed range support resets partial payload before sequential fallback. Pinned ranged workers retry transport timeout/connect/network failures at the saved in-memory offset, at most two retries; HTTP status errors and sequential/unpinned failures are surfaced rather than automatically retried.
- Integrity/completion: known-size transfer completion requires every chunk to cover its interval and aggregate bytes to equal total. Unknown-size completion requires observed EOF. Truncated and oversized bodies fail. The engine verifies lengths, not cryptographic content identity; actual output byte equality is verified in tests, but no expected source checksum exists in production.
- Persistence/control: Rust checkpoints are serialized to a synced temp file then renamed. Pause/cancel wait on running work and synchronize or remove the payload. Resume re-probes and only preserves progress when size, validators and range support match. Unknown-size interrupted progress is restarted safely because it cannot resume by range. JNI JSON list state is consumed by Kotlin service/UI. Android publication remains separate from Rust completion.

### Audit corrections and tests

- Preserved `text/plain` downloads even when the first text bytes look HTML-like; HTML sniffing now runs for absent or generic binary MIME types while HTML MIME is rejected unless explicitly downloaded. Added probe and actual transfer regressions for this case.
- Added HLS and DASH manifest rejection tests, empty successful response test, two-worker range assembly test comparing a deterministic 16 KiB output byte-for-byte, pinned-range interruption/retry test verifying the resumed offset and `If-Match`, and checkpoint save/read/validate round-trip test.
- Added a probe test distinguishing malformed URLs from unsupported protocols.
- Clippy revealed path arguments expressed as `&PathBuf`, manual clamp patterns, and implicit partial-file truncation behavior. These were corrected. The chunk worker retains a local `too_many_arguments` allowance for its explicit runtime context.
- Existing test areas reviewed: HTML and MIME handling; binary and unknown-size probes; redirects/HEAD fallback; strict range validation; sequential fallback; parallel byte assembly; split interval coverage; pause; cancel; resumed offsets; changed resource validators; checkpoint validation and serialization; truncation/oversize; empty EOF; actionable status/network errors.

### Final verification

- `cargo test --manifest-path rust/Cargo.toml`: **33 passed, 0 failed**.
- `cargo check --manifest-path rust/Cargo.toml`: passed.
- `cargo fmt --manifest-path rust/Cargo.toml --check`: passed.
- `cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings`: passed.
- `git diff --check`: passed.
- Parallel transfer fixture output was compared directly to the deterministic expected bytes. No SHA-256 was calculated; exact byte equality is the recorded evidence.
- JNI names and Kotlin declarations were source-compared: all current `NativeEngine` methods have corresponding `Java_com_dm_app_NativeEngine_*` exports with compatible primitive/String argument shapes. The JNI library was not built or called from Kotlin.
- Kotlin command/result flow, UI status rendering, service lifecycle, manifest permissions/type and publication source were inspected. These are not runtime checks. No Android Gradle task, APK build, GitHub Actions workflow, Android device or emulator was run.

### Final status and limitations

- Milestone 1 direct HTTP/HTTPS engine: **HOST VERIFIED** against the listed controlled host tests. The result does not establish Android JNI packaging or real-server/device operation.
- Known limits: automatic retry is restricted to pinned byte-range transport failures; no automatic retry for HTTP 429/5xx or non-range streams. No production SHA/checksum validation. Authenticated custom headers/cookies, FTP, SFTP, platform media resolvers, and torrent transport are not implemented. Recovery helper and checkpoint format are host-tested, but full Android process recreation is not.
- Platform media pages recognized by Kotlin are rejected; no platform is supported for media resolution. The 1.4 MB physical-device response remains unconfirmed at payload level because no video/response metadata was included in this audit.
- Milestones 2 and 3: source changes remain **SOURCE INSPECTED**; Android build/device verification is pending. Queue/history and platform/media-selection UI remain future work.
- Updated `XDM_CODEX_HANDOFF.md` with this final audit and evidence. All code/document changes remain unstaged and uncommitted.

## 2026-12-22 — M1.5 continuation and connected intake

### Starting state and preservation

- Branch: `main`; HEAD: `7cff8b4762e3c0d288b252a5026540546ed03d1e`; `origin/main` pointed to the same commit.
- Existing working-tree changes were preserved. No staged changes, unmerged entries, resets, checkouts, commits, or pushes were made. Existing changes include the Rust direct-transfer hardening, Kotlin service/publication work, the source-host gate, and earlier handoff/log edits.
- The existing source adapter is a fail-closed page classifier, not a platform media resolver. It rejects page URLs for YouTube, Facebook, Instagram, and X; it does not resolve metadata, formats, or media URLs.

### Connected code change

- Added Android `ACTION_SEND` handling for `text/plain` and `singleTop` delivery in `AndroidManifest.xml`.
- `MainActivity` now extracts an HTTP(S) URL from shared text, places it into the existing Add screen, and displays a prompt to probe it. The existing `SourceAdapterRegistry` and Rust probe remain the decision and validation path. Shared content is not auto-downloaded.
- `ACTION_VIEW` data is handled if delivered to the activity, but the manifest only advertises the supported Share Sheet `ACTION_SEND` contract.
- This Android change is source-inspected only. No Android compilation, instrumentation test, or device test was run, as requested.

### Platform-resolution investigation and limits

- No platform-specific resolver was added because there is no configured official API client, OAuth flow, authorized test account, or credentials in this repository. A mock response would not establish real integration.
- YouTube’s current developer policy prohibits downloading/storing audiovisual content through an API client without YouTube’s prior written approval and also prohibits scraping YouTube applications. Official API metadata is not a media-download URL. Reference: https://developers.google.com/youtube/terms/developer-policies
- Meta Graph API’s Video `source` field can represent a raw playable video resource, but access requires an appropriate Page/User access token and permissions; this does not grant blanket access to arbitrary Facebook videos. Reference: https://developers.facebook.com/docs/graph-api/reference/video
- Instagram API access is scoped to authorized Instagram professional/business use cases; it is not a general resolver for arbitrary posts. Reference: https://developers.facebook.com/docs/instagram-platform/instagram-api
- X API media lookup requires developer API access and an OAuth token with appropriate scopes; available media variants are response data only when the API grants access. Reference: https://docs.x.com/x-api/posts/lookup/introduction
- No secrets or access tokens were added to source, preferences, or logs. No scraping, DRM bypass, permission bypass, or hardcoded temporary URLs were introduced.

### Verification

- `cargo test --manifest-path rust/Cargo.toml --quiet`: **33 passed, 0 failed**.
- `cargo check --manifest-path rust/Cargo.toml --quiet`: passed.
- `cargo fmt --manifest-path rust/Cargo.toml -- --check`: passed.
- `cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings`: passed.
- `git diff --check`: passed after the Share Sheet change.
- The checks above validate the host Rust engine and working-tree whitespace only. They do not validate Kotlin compilation, JNI runtime, manifest installation, Share Sheet behavior, Android service lifecycle, or MediaStore behavior.

### M1.5 status

- Generic direct HTTP/HTTPS transfer: **HOST VERIFIED** in Rust controlled-server tests.
- Android Share Sheet intake: **IMPLEMENTED; ANDROID BUILD/DEVICE UNVERIFIED**.
- YouTube, Facebook, Instagram, and X page-to-media resolution: **BLOCKED / NOT IMPLEMENTED** pending legitimate access prerequisites and test resources. URL recognition is not platform support.
- Format-selection UI, resolver metadata, adaptive stream assembly, OAuth/account configuration, and resolver-to-transfer orchestration: **NOT IMPLEMENTED**.
- No claim of end-to-end M1.5 completion is made.

### Exact external inputs needed to implement and verify platform adapters

- YouTube: written approval from YouTube permitting this application to download/store audiovisual content, plus approved interface documentation and a test resource covered by that approval.
- Facebook: a registered Meta developer app, approved API permissions, and an authorized test Page/User/video ID. Do not send access tokens in chat.
- Instagram: registered Meta app, eligible Instagram professional account, granted permissions, and an authorized test media ID. Do not send access tokens in chat.
- X: developer app/API entitlement, applicable OAuth scopes, and an authorized public or account-visible test post. Do not send access tokens in chat.

Until those inputs exist, adding functional-looking platform adapters would either be unusable or would depend on disallowed scraping.

## 2026-12-24 — Device bug fixes: resume race and type-safe publication

### Issue: Resume/start race during remote revalidation

**Milestone:** 2 / transfer coordination

**Severity:** Critical

**File and function:** `rust/src/lib.rs`, `schedule_run`; `DownloadService.kt`, `refresh` and `onDestroy`

**Problem:** A queued or resumed transfer could remain invisible as active while Rust was probing the remote resource. The service's one-second idle check could call `stopSelf`, and `onDestroy` then shut down the native engine. The result was an interrupted transfer at zero bytes and a Resume action that appeared to do nothing.

**Root cause:** The worker changed the status to `downloading` only after revalidation. The service counted only `downloading` as active and always shut down native work from `onDestroy`.

**Fix implemented:** `schedule_run` now accepts only valid start/resume states, marks the transfer `downloading` and persists that state synchronously before spawning the worker, and records a visible failure if this persistence fails. The worker keeps the existing queued-start behavior without adding an unnecessary second probe, while resumed non-queued states still revalidate. `DownloadService.refresh` keeps the service alive for queued work without counting it as actively downloading. Idle self-stops are tracked and skip native shutdown; timeout/real teardown still shuts the engine down.

**Regression test:** The Rust suite continues to cover start/control, pause, cancellation and resume behavior. A slow-probe regression test was attempted but was not retained because the local test server could deadlock on Windows while cancellation was joining; the production property is directly enforced by the synchronous state transition and remains pending device validation.

**Verification:** `cargo test --manifest-path rust/Cargo.toml --quiet`: **34 passed, 0 failed** after the compatibility test was added; Cargo check, Clippy, formatting and diff checks passed on the final clean run.

**Remaining limitation:** Android service behavior must still be tested on a phone with the 100 MB acceptance scenario.

### Issue: Extensionless files published with generic MIME

**Milestone:** 3

**Severity:** High

**File and function:** `rust/src/lib.rs`, `Transfer`/native create/revalidation; `DownloadNaming.kt`; `DownloadService.kt`, `addTransfer` and `publishCompleted`; `MainActivity.kt`, Add screen

**Problem:** A custom name such as `trail v2` discarded the probed `image/png` type. Publication guessed MIME from the extension, produced `application/octet-stream`, and gallery applications ignored the image.

**Root cause:** The transfer record did not persist `content_type`, and filename selection happened without a type policy.

**Fix implemented:** Added optional serde-defaulted `content_type` to Rust transfer state, populated it at creation and refreshed it during remote reconciliation. Added shared Kotlin naming policy that normalizes MIME, maps common types to extensions, preserves valid server/user base names, replaces mismatched extensions, labels dangerous APK types, and leaves unknown generic resources without an invented extension. The Add screen now requires probing before start, shows the detected type/size/range result, pre-fills the final filename with its extension, locks the extension while the user edits the base name, and shows mismatch notes. Publication uses stored non-generic MIME first and only falls back to filename guessing for generic/missing types. Existing state files without `content_type` deserialize safely.

**Regression test:** Added Rust legacy-state deserialization coverage for missing `content_type`; existing probe/content-type tests remain passing. Kotlin naming and MediaStore behavior remain source-level until Android compilation/device testing.

**Verification:** Host Rust suite and checks passed. Manual device acceptance remains required for PNG publication, explicit extensions, Content-Disposition names and legacy upgrade recovery.

## 2026-12-24 — ChonkyFetch rebrand, Chunk 1

- Applied the Chunk 1 visual identity in `MainActivity.kt`: light cream `#FFF7EC` canvas with white cards; dark `#1E1811` canvas with `#2A2118` cards; `#2B2118` light text, `#8A7B6B` muted text, tangerine `#FF7A1A`, matcha `#5FA860`, and soft red `#E0524D`. Removed monospace UI labels and changed the header brand and tagline to **ChonkyFetch** / **Big files. Chonky downloads.**
- Set the visible launcher/app name to **ChonkyFetch**. `applicationId` remains `com.dm.app`.
- Copied the 19 APK assets from `Mascot/` into `app/src/main/res/drawable-nodpi/` with the exact requested mapping:
  - `chonku_body_parts.png` → `chonku_body_parts.png`
  - `chonku_header.png` → `chonku_header.png`
  - `chonku_sleeping.png` → `chonku_sleeping.png`
  - `chonku_eating.png` → `chonku_eating.png`
  - `chonku_loaf.png` → `chonku_loaf.png`
  - `chonku_empty_bowl.png` → `chonku_empty_bowl.png`
  - `chonku_headshake.png` → `chonku_headshake.png`
  - `chonku_happy.png` → `chonku_happy.png`
  - `chunk_cube.png` → `chunk_cube.png`
  - `link_icon.png` → `link_icon.png`
  - `paw_mark.png` → `paw_mark.png`
  - `paw_pattern.png` → `paw_pattern.png`
  - `ic_launcher_foreground.png` → `ic_launcher_foreground.png`
  - `logo_lockup.png` → `logo_lockup.png`
  - `ic_notification.png` → `ic_notification.png`
  - `chonku_belly_slim.png` → `chonku_belly_1.png`
  - `chonku_belly_medium.png` → `chonku_belly_2.png`
  - `chonku_belly_round.png` → `chonku_belly_3.png`
  - `chonku_belly_very_round.png` → `chonku_belly_4.png`
  - `play_feature_graphic.png` stays in `Mascot/` for Play Store use and is not packaged.
- `chonku_sniffing.png` is absent. No sniffing resource is referenced in this chunk; it must only be referenced after a same-size placeholder is supplied. The source `Mascot/` folder was left untouched.
- Checkerboard transparency review: `chonku_header.png` and `paw_pattern.png` were visually inspected; neither shows a baked checkerboard. A complete visual or pixel-level audit of all PNGs was not available in this environment, so remaining assets are **not verified** for this property.
- Source checks: exact destination count is 19; source folder still contains the original 20 files; no Rust engine, `DownloadService`, `DownloadNaming`, or `SourceAdapters` files were edited. No APK build or Git push was run. Android compilation/device behavior remain unverified.
- **Next chunk (Chunk 2):** continue the rebrand in the app UI by integrating the supplied Chonky mascot artwork into the branded screens and empty states, while preserving the existing download behavior and resource names.
## 2026-12-24 - ChonkyFetch rebrand, Chunk 2: Home / Downloads

- Replaced the Home header text with `R.drawable.logo_lockup` at about 44 dp high and kept Settings at the right. Added a rounded paste-link card with the link icon, editable text, and Fetch action. Fetch or tapping the bar opens the existing Add screen and carries the entered text over.
- Added Active and Completed sections, hidden when empty. Active cards show the filename, plain status, rounded progress, percentage, byte totals, speed and ETA when available, plus Pause/Resume, Cancel and Details. Completed cards show the filename, size, green Done and Details. The empty state uses `chonku_sleeping`, the requested message and first-file action.
- Removed the Add navigation tab. Navigation now contains Downloads and Settings; a floating add button opens Add. Details retains no bottom bar. The warm background-sync and error rows remain.
- Checkerboard review: `logo_lockup.png` and `chonku_sleeping.png` were visually inspected on the preview background. Both have transparent top-left pixels and neither shows a baked checkerboard or box background.
- Source review confirmed the Add form and its probe/start behavior were retained. `git diff --check` passed. No APK build or push was run. UI behavior is source-inspected only; Android compile and device behavior are unverified.
- No Rust engine, `DownloadService`, `DownloadNaming`, or `SourceAdapters` files were changed.
- **Exact next chunk: Chunk 3 - redesign the existing Add screen as the Add bottom sheet.** Keep the current probe, type-safe filename, and start behavior intact while implementing that UI.
## 2026-12-24 - ChonkyFetch rebrand, Chunks 3 and 4: Add sheet and Details

### Chunk 3 - Add bottom sheet
- Replaced the full-screen Add route with a `ModalBottomSheet` over Downloads. Fetch, the paste card, floating add, and a shared URL open it. Dismissal returns to Downloads and keeps the current form state; successful Fetch starts the existing service action and clears the form.
- Kept `SourceAdapterRegistry.resolve`, `NativeEngine.probe`, and `chooseDownloadName`. Added the 600 ms URL debounce and Check link action, live Settings worker count, probe metadata card, error states, and page-specific headshake state. The missing sniffing asset has a code comment only; no resource reference was added.

### Chunk 4 - Details
- Added status-driven Chonku art, loaf/error/completion copy, and belly progress frames crossfaded by real transfer progress. Chunks render from the engine-provided list with per-chunk progress; unknown-size transfers omit the grid and show bytes received.
- Consolidated percent, byte totals, speed and ETA in one stats card. Added pause/resume/cancel controls, publication retry, and Open/Share intents using `published/uri_<id>` when present. If no URI is stored, the UI explains that publication is still underway or that the published location is unavailable.

### Verification and limitations
- Source review confirmed the Add classifier/probe/name policy remains in use, the worker count is read from the Settings preference, the chunk count is data-driven, and Open/Share use the service's saved publication URI. `git diff --check` passed. No APK build, push, Rust change, `DownloadService` change, `DownloadNaming` change, or `SourceAdapters` change was made. Android compilation and device behavior remain unverified.
- Checkerboard review of the images used by Chunks 3 and 4: `paw_mark.png`, `chonku_headshake.png`, `chonku_eating.png`, `chonku_loaf.png`, `chonku_empty_bowl.png`, `chonku_happy.png`, `chonku_header.png`, and `chonku_belly_1.png` through `chonku_belly_4.png`. **No baked checkerboard or box background was visible.**
- **Exact next chunk: Chunk 5 - Settings and onboarding.**
## 2026-12-25 - ChonkyFetch rebrand, Chunks 5 and 6 and sniffing art

### Sniffing image
- Added `Mascot/chonku_sniffing.png` to `app/src/main/res/drawable-nodpi/chonku_sniffing.png`. Source and copy SHA-256 hashes match. The file is exactly named, 1254 x 1254, RGBA; all four corner alpha values are 0 and an artwork center pixel alpha is 254. Visual review shows the same Chonku character and no baked checkerboard.
- The Add sheet displays this art at 120 dp during probing. The prior missing-image comment was removed.

### Chunk 5 - Settings and onboarding
- Added first-launch onboarding with a separate saved completion preference, light paw-pattern background, happy Chonku, six staggered one-shot cube animations, and static behavior when the animator duration scale is zero. Allow requests notifications on API 33+ or the existing storage permission on API 23-28; Not now skips. Startup no longer prompts for permission. Download controls remain usable without notification permission.
- Restyled Settings with resumable toggle, a 1-8 connection stepper, System/Light/Dark theme persisted as `prefs/theme`, notification state and system settings entry, clear and reset actions, and About/version content. Existing `prefs/resumable` and `prefs/workers` keys remain. Onboarding completion is in a separate preferences file so Reset cannot make onboarding repeat.

### Chunk 6 - final branding
- Added adaptive launcher icon resources with cream background and `ic_launcher_foreground`; manifest declares icon and round icon. App label remains `ChonkyFetch` and application ID remains `com.dm.app`.
- Changed only the small-icon reference line in `DownloadService.kt` to `R.drawable.ic_notification`; no service logic changed.
- Rewrote README for ChonkyFetch with direct-file, chunked and resumable behavior only; it does not claim platform media downloads.
- `drawable-nodpi` contains 20 PNG files totaling **16,525,264 bytes (15.76 MiB)**.

### Checks and verification
- `cargo test --manifest-path rust/Cargo.toml`: **34 passed, 0 failed**.
- `cargo check --manifest-path rust/Cargo.toml`: **passed**.
- `cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings`: **passed**.
- `cargo fmt --manifest-path rust/Cargo.toml -- --check`: **passed**.
- `git diff --check`: **passed**.
- Static drawable check: **18 distinct R.drawable references, 18 matching drawable-nodpi files, 0 missing**. Manifest, adaptive icon and color XML parsed successfully. Sniffing source/copy hashes match.
- No APK was built. Android compilation and phone behavior are **not verified**. In particular, onboarding prompts, theme switching, system notification settings, launcher masks and published-file Open/Share need APK/device verification.
- No Rust source, `DownloadNaming.kt`, or `SourceAdapters.kt` was edited. In `DownloadService.kt`, only the notification small icon reference changed.

**Rebrand chunks 1-6 are complete in source. Next step: build the APK outside this task and test onboarding, permissions, themes, launcher/notification icons, Add, details and publication actions on a phone.**