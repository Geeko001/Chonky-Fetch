# Testing and Verification Plan

## Host Rust checks

```text
cargo test --manifest-path rust/Cargo.toml
cargo check --manifest-path rust/Cargo.toml
cargo fmt --manifest-path rust/Cargo.toml -- --check
cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings
git diff --check
```

Current reported result: 33 Rust tests pass; Cargo check, formatting, Clippy and diff checks pass.

## Rust behavior matrix

- Normal known-size binary download.
- Redirect to a final resource.
- HEAD rejection with GET fallback.
- Valid range response.
- Range ignored/rejected with sequential fallback.
- Malformed `Content-Range`.
- Truncated response.
- Oversized response.
- Unknown-length binary stream.
- Unknown-length HTML response.
- Misleading binary MIME with HTML prefix.
- Explicit text/HTML file download.
- HLS/DASH manifest rejection.
- Exact parallel range assembly.
- Pause during slow I/O.
- Resume from a saved offset.
- Cancellation cleanup.
- Changed validator.
- Checkpoint round trip.
- Unknown-length recovery.

## Android source checks

Source inspection can verify Kotlin declarations and Rust JNI symbols appear aligned, manifest declarations exist, commands are wired from UI to service to native methods, and publication code has separate pending/finalization paths.

Source inspection cannot prove Kotlin compilation, Android resource linking, JNI loading on ARM64, service behavior under real lifecycle events, notification rendering, MediaStore provider behavior or process-death recovery on a device.

## Device test matrix

1. Start direct known-size download.
2. Start unknown-size download.
3. Pause and resume.
4. Cancel during transfer.
5. Remove Activity task.
6. Kill and reopen app.
7. Observe foreground notification.
8. Verify publication in Downloads.
9. Force publication failure and retry.
10. Test duplicate destination names.
11. Test API 29+ MediaStore.
12. Test API 26–28 legacy path if supported hardware exists.

