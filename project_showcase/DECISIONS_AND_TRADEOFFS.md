# Architecture Decisions and Tradeoffs

## Native Rust transfer engine

Decision: keep low-level HTTP transfer in Rust.

Reason: bounded workers, strict byte-range validation, checkpointing and cancellation are easier to keep independent from Android UI lifecycle.

Tradeoff: JNI contracts and Android native packaging add integration complexity.

## Kotlin owns Android behavior

Decision: keep service, notification, lifecycle and MediaStore work in Kotlin.

Reason: those responsibilities depend on Android APIs and should not make Rust the owner of user-facing application state.

Tradeoff: transfer and publication state must be reconciled across two layers.

## Fail closed for platform pages

Decision: reject known platform webpage URLs when no authorized resolver exists.

Reason: downloading a page and calling it a video creates false completion and misleading files.

Tradeoff: users cannot download platform media until a legitimate API/access integration is configured.

## Sequential fallback

Decision: fall back to one stream when ranges are not reliable.

Reason: a slower correct file is preferable to an incorrectly assembled file.

## Separate transfer and publication

Decision: do not equate Rust `completed` with Android Downloads availability.

Reason: copying, verifying and finalizing a MediaStore row can fail independently.

## No fake BitTorrent mode

Decision: HTTP range workers are not presented as BitTorrent.

Reason: BitTorrent requires real piece verification, peer transport, trackers/DHT and separate lifecycle semantics.

