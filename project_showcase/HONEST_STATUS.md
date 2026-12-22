# Honest Launch Status

## Strong claims you can make

- xDM is a native Android download manager project.
- It uses Kotlin, Jetpack Compose, Rust and JNI.
- The Rust engine supports direct HTTP/HTTPS transfer planning.
- Range responses are validated strictly.
- The engine supports parallel ranged transfer and sequential fallback.
- Pause, resume, cancellation and checkpoint logic exist in the Rust layer.
- The engine rejects common webpage and streaming-manifest false positives.
- The Android service and MediaStore publication paths are implemented in source.
- Host-side Rust verification passes with 33 tests, Cargo check, formatting and Clippy.
- Android Share Sheet URL intake is implemented in source.

## Claims that require qualification

- Android background execution: source implemented; Android build and physical-device verification pending.
- MediaStore publication: source implemented; real provider behavior pending device testing.
- Resume after process death: low-level Rust recovery exists; full Android lifecycle behavior needs device verification.
- “Production-ready”: not yet. This is an alpha project.

## Do not claim yet

- YouTube downloading.
- Facebook downloading from arbitrary posts.
- Instagram downloading from arbitrary posts.
- X/Twitter downloading from arbitrary posts.
- Universal website extraction.
- Adaptive HLS/DASH media assembly.
- BitTorrent support.
- FTP or SFTP support.
- Full persistent queue/history and scheduler.
- Android device verification.
- APK release readiness.

## Why the social-platform claims are limited

Platform page URLs are not direct media resources. A legitimate resolver needs an official API/access path, authorization, account permissions, an expiry strategy and a real test resource. xDM currently has none of those configured. The code therefore fails closed for known platform pages.

## Recommended launch wording

> xDM is an alpha Android download manager focused on reliable direct HTTP/HTTPS transfers. Its native Rust engine validates resources, manages ranged or sequential transfer, persists checkpoints and hands completed files to Android Downloads. Platform media resolvers and full Android release verification are planned separately.

