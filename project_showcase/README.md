# xDM Project Showcase Kit

This folder is the launch and presentation kit for **XpressDownloadManager (xDM)**.

It contains copy and project facts for:

- a video trailer;
- a product landing page;
- a GitHub project overview;
- a technical architecture page;
- a feature/status page;
- a demo recording;
- launch preparation.

The copy is based on the current repository. It describes the strong parts of the project without claiming Android-device or platform-resolver behavior that has not been verified.

## Files

| File | Purpose |
|---|---|
| `PRODUCT_BRIEF.md` | Product story, positioning, audience and value proposition |
| `ARCHITECTURE.md` | Kotlin, Android service, JNI, Rust and publication architecture |
| `FEATURE_MATRIX.md` | Feature inventory with honest implementation status |
| `TRAILER_SCRIPT.md` | 60-second and 30-second trailer scripts with scene direction |
| `WEBSITE_COPY.md` | Landing page copy, sections, calls to action and FAQ |
| `DEMO_FLOW.md` | A reliable screen-recording plan for the current build |
| `HONEST_STATUS.md` | Launch-safe claims, limitations and verification notes |
| `TECHNICAL_FACTS.md` | Repository facts for a technical project page |

## Product in one sentence

xDM is a native Android download command center that combines a Compose interface with a Rust transfer engine for resumable, range-aware, parallel HTTP/HTTPS downloads and reliable Android Downloads publication.

## Current positioning

Present xDM as a serious direct-download manager in alpha. The best current story is reliability engineering: resource inspection, strict range validation, bounded workers, pause/resume/cancel controls, recovery checkpoints, background execution and verified publication logic.

Do not present YouTube, Facebook, Instagram or X page URLs as working media resolvers. The current source gate deliberately rejects those pages when no authorized resolver is configured.

## Suggested showcase order

1. Show the clean command-center interface.
2. Paste a real direct file URL.
3. Probe the resource and show type, size and range support.
4. Start the transfer and show progress/chunk activity.
5. Pause and resume it.
6. Show background notification behavior.
7. Show the completed file in Android Downloads.
8. End on the reliability message: **real bytes, visible state, recoverable transfers**.

