# Build and CI Reference

## Local source verification

The lightweight verification path is Rust-only:

```text
cargo test --manifest-path rust/Cargo.toml
cargo check --manifest-path rust/Cargo.toml
cargo fmt --manifest-path rust/Cargo.toml -- --check
cargo clippy --manifest-path rust/Cargo.toml --all-targets -- -D warnings
```

## Android build environment

The Android module is configured for Java/Kotlin JVM target 17, compile/target SDK 35, min SDK 26 and ARM64 native packaging.

The repository's GitHub Actions workflow installs Android platform 35, Android NDK `27.2.12479018`, Rust stable with `aarch64-linux-android`, `cargo-ndk` and Gradle Android build dependencies. It builds the native library and then the debug APK artifact.

## Local restriction

The current development machine is not used for APK generation. Android compilation, native ARM64 linking and device tests must be performed through the user's chosen CI/device workflow.

## Release evidence to collect

- CI workflow success.
- APK artifact checksum.
- Installed package ID.
- Android version/device model.
- Direct-download test result.
- Pause/resume result.
- Background continuation result.
- Publication result.
- Failure/retry result.

