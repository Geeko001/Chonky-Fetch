# Complete Project Context

## Identity

XpressDownloadManager, shortened to xDM, is an Android download-manager project. The current application is an alpha direct-download client. Its long-term direction is a reliable local-first download command center with a native Android interface and a low-level Rust transfer engine.

## Product vision

xDM should let a user submit a legitimate resource URL, inspect what the server offers, choose a reliable transfer strategy, monitor actual progress, pause/resume/cancel the transfer, recover after interruption, and find the finished file in Android Downloads.

Reliability is the central product value. A file should not be marked complete because an HTTP request ended. Completion must reflect validated transfer state, and publication must remain separate from transfer completion.

## Current product boundary

The current codebase supports the foundation for direct HTTP/HTTPS resources. It does not yet provide a complete queue database, a global scheduler, platform-media resolvers, adaptive-stream assembly, FTP/SFTP, BitTorrent or a full download-history system.

## Intended user journey

1. User enters or shares a URL.
2. xDM validates the URL.
3. xDM classifies the URL as a direct resource or a known unsupported page.
4. xDM probes the resource.
5. xDM shows type, filename, size and range support where available.
6. User starts the transfer.
7. Rust downloads using ranged workers or sequential fallback.
8. Android service keeps execution independent of the Activity.
9. User sees real transfer state and controls.
10. Rust confirms transfer completion.
11. Android verifies and publishes the file.
12. The file becomes visible in Android Downloads.

## Core principles

- Never invent progress, speed, ETA, size or quality.
- Never treat a webpage as the requested media file.
- Never combine bytes from an unvalidated resource version.
- Never hide an error that affects transfer or publication.
- Keep Android-specific ownership in Kotlin and low-level transfer ownership in Rust.
- Prefer a safe sequential transfer over unsafe parallelism.
- Keep credentials out of source code and logs.
- Do not call a platform integration supported until it resolves and downloads an authorized real resource.

## Vocabulary

| Term | Meaning |
|---|---|
| Resource | The remote HTTP/HTTPS object being inspected or downloaded |
| Probe | Metadata and capability inspection before transfer |
| Range | A byte interval requested with HTTP `Range` |
| Chunk | One planned byte interval owned by a worker |
| Checkpoint | Persisted low-level progress used for recovery |
| Transfer complete | Rust validated all required bytes or a valid unknown-length EOF |
| Publication | Copying the completed local source into Android Downloads |
| Published | Destination copy passed verification and was finalized |
| Resolver | A source-specific component that turns a page URL into authorized resource options |

