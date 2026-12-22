# Product Brief

## Product

**Name:** XpressDownloadManager  
**Short name:** xDM  
**Category:** Native Android download manager  
**Current release language:** Alpha  
**Primary platform:** Android, arm64-v8a

## The problem

Many download tools hide the important parts of a transfer. A user sees a button and a percentage, but not whether the server supports ranges, whether a paused transfer can recover, whether the response is the requested file, or whether the finished bytes were actually published to Android storage.

xDM is being built around those details.

## The product idea

xDM turns downloads into a visible command center. It inspects a remote resource before transfer, chooses a safe strategy, shows real progress, keeps work alive through an Android service, and separates transfer completion from file publication.

## Core promise

**A download should be understandable, controllable and recoverable.**

## Audience

- Android users who regularly download large files.
- Developers and technical users who care about transfer behavior.
- People moving archives, installers, datasets, media files and documents to a phone.
- Users who want direct downloads to continue while the interface is closed.

## What makes the project interesting

- Native Android application using Kotlin and Jetpack Compose.
- Rust transfer engine connected through JNI.
- HTTP range detection and strict `Content-Range` validation.
- Parallel workers when the server supports safe ranged transfer.
- Sequential fallback for servers that do not support ranges.
- Pause, resume and cancellation signaling.
- Checkpoint persistence and recovery validation.
- HTML/webpage and unsupported streaming-manifest rejection.
- Foreground-service execution and notification updates.
- MediaStore publication into Android Downloads with copy-size checks and retry state.

## Visual/product tone

Technical, calm and trustworthy. The interface should feel like a control room rather than a toy downloader: dark surfaces, high-contrast status colors, compact metadata, clear actions and no fake numbers.

## Short description

> xDM is a native Android download manager for reliable direct HTTP/HTTPS transfers. It combines a Compose command center with a Rust engine that understands ranges, workers, checkpoints, pause/resume, cancellation and Android Downloads publication.

## Tagline options

1. **Downloads with a control room.**
2. **Real bytes. Visible state. Recoverable transfers.**
3. **A serious download manager for Android.**
4. **Inspect the resource. Control the transfer. Keep the file.**
5. **Built for the transfer behind the button.**

