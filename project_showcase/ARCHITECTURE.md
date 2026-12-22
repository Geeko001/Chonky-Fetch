# Architecture Overview

## System flow

```text
URL input / Share Sheet
        |
        v
Kotlin URL classifier and source gate
        |
        v
Rust JNI probe: status, final URL, type, filename, size, range support
        |
        v
Rust transfer planner
        |
        +--> parallel byte-range workers when safe
        |
        +--> sequential stream fallback
        |
        v
Partial file + JSON checkpoint
        |
        v
pause / resume / cancel / recovery controls
        |
        v
Android foreground DownloadService
        |
        v
transfer completion
        |
        v
MediaStore or legacy Downloads publication
        |
        v
visible completed file
```

## Android application layer

### `MainActivity.kt`

Owns the Compose interface:

- Downloads list.
- Add Download screen.
- Transfer details.
- Settings.
- URL probe feedback.
- Pause, resume, cancel and publication-retry actions.
- Shared URL intake from Android's `ACTION_SEND` flow.

### `DownloadService.kt`

Owns Android execution around the transfer engine:

- foreground service lifecycle;
- command serialization;
- native engine initialization;
- transfer start/control calls;
- polling and notification updates;
- completed-file publication;
- MediaStore pending rows;
- publication retry records.

### `NativeEngine.kt`

Defines the Kotlin-facing JNI calls for initialization, probing, creation, start, pause, resume, cancel, listing, shutdown and clearing finished records.

### `SourceAdapters.kt`

Provides a fail-closed URL classification boundary. Direct HTTP/HTTPS resources continue to the generic engine. Known platform page hosts are rejected with a clear message when no authorized media resolver is configured.

## Rust engine

`rust/src/lib.rs` contains the JNI exports, transfer records, HTTP client, probing, range validation, worker coordination, checkpoints, pause/cancel signaling, recovery validation and host-side tests.

The Rust engine uses Reqwest with Rustls, Tokio for asynchronous network operations and bounded worker coordination. It does not identify files by extension. It uses response metadata and transfer behavior instead.

## Resource inspection

The probe stage follows redirects and records:

- final URL;
- HTTP status outcome;
- content type;
- Content-Disposition filename;
- known length;
- range support;
- validators used for recovery.

It rejects HTML webpages and unsupported HLS/DASH manifests as direct media transfers. Explicitly requested HTML files can still be downloaded as documents.

## Transfer strategies

### Parallel ranged transfer

Used when the resource has a known size and verified range support. Byte intervals are bounded, disjoint and written to their intended offsets. Worker counts are capped.

### Sequential fallback

Used when the server rejects or ignores range requests, or when the resource has an unknown length. The engine tracks actual bytes and only completes after the stream ends successfully.

### Recovery

Rust persists transfer state and partial-file progress. Resume revalidates the resource before reusing saved progress. Changed validators or inconsistent checkpoints prevent unsafe continuation.

## Publication

Transfer completion and Android publication are separate states. The service copies a verified source file into a pending MediaStore Downloads entry on supported Android versions, verifies the destination size, then finalizes the row. Older supported Android versions use a permission-gated Downloads path.

## Ownership boundaries

| Concern | Owner |
|---|---|
| HTTP requests and byte transfer | Rust |
| Range validation and chunk writes | Rust |
| Checkpoint and low-level recovery | Rust |
| Android service lifecycle | Kotlin/Android |
| Notifications | Kotlin/Android |
| User-facing state and controls | Kotlin/Compose |
| MediaStore publication | Kotlin/Android |
| Platform-specific media resolution | Future authorized source adapters |

