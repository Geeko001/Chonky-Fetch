# Queue, History and Persistence Plan

## Current state

Rust persists low-level transfer records and checkpoints. Kotlin uses SharedPreferences for publication metadata and preferences. There is not yet a Kotlin-owned durable queue/history database or a global scheduler.

## Target ownership

Kotlin should own stable user-facing download IDs, source URL and display metadata, queue order, user-facing state, retry policy, publication state, history/removal policy and global concurrency limits.

Rust should retain active transfer workers, byte-range state, partial payload/checkpoint details, low-level transfer errors and resource revalidation.

## Reconciliation requirements

After startup, Kotlin should reconcile each durable record with native state: missing Rust record, interrupted native transfer, completed transfer awaiting publication, publication completed but Kotlin update interrupted, stale/invalid checkpoint and cancelled record with leftover temporary data.

## Suggested record fields

- stable ID;
- original URL;
- final URL;
- display name;
- MIME type;
- total bytes nullable;
- downloaded bytes;
- transfer state;
- publication state;
- error code/message;
- created/updated timestamps;
- retry count;
- source adapter ID nullable;
- selected format ID nullable;
- expiration timestamp nullable.

## Scheduler rules

- Global active-download limit.
- Per-download worker limit.
- FIFO or explicit user priority.
- No duplicate active jobs for one stable ID.
- Bounded retry with backoff.
- No retry for permanent authorization or invalid-resource failures.

