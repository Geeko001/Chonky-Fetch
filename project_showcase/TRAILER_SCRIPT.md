# Trailer Script

## 60-second trailer

### 0–5s — Opening

**Visual:** Dark Android screen. A URL is pasted into xDM. The interface resolves into a clean Add Download panel.

**On-screen text:** `Downloads should tell you what is happening.`

**Voiceover:** “A download is more than a button and a percentage.”

### 5–13s — Inspect

**Visual:** Tap `Probe URL`. Show type, filename, size and range support appearing under the URL.

**On-screen text:** `Inspect the resource before transfer.`

**Voiceover:** “xDM checks the resource before it starts, so the transfer strategy matches the server.”

### 13–23s — Transfer

**Visual:** Start a large direct file. Show chunk bars, downloaded bytes, speed and active progress.

**On-screen text:** `Bounded workers. Real byte ranges.`

**Voiceover:** “When ranges are available, safe workers download separate byte intervals in parallel.”

### 23–31s — Fallback

**Visual:** A second example shows a single-stream transfer and an indeterminate progress bar.

**On-screen text:** `Range support is optional.`

**Voiceover:** “When a server cannot do ranges, xDM falls back to a sequential stream instead of guessing.”

### 31–40s — Control

**Visual:** Tap Pause, wait, then Resume. Show the current byte position returning.

**On-screen text:** `Pause. Resume. Cancel.`

**Voiceover:** “Pause it, resume validated progress, or cancel cleanly.”

### 40–48s — Background

**Visual:** Leave the screen. Show the Android notification with active progress.

**On-screen text:** `The Activity is not the download.`

**Voiceover:** “The Android service keeps transfer control separate from the screen.”

### 48–56s — Publish

**Visual:** Completed transfer changes to published. Open Android Downloads and show the file.

**On-screen text:** `Transfer complete. File published.`

**Voiceover:** “A completed transfer is verified, published and made visible in Android Downloads.”

### 56–60s — End card

**Visual:** xDM logo/wordmark on dark background.

**On-screen text:** `xDM — Downloads with a control room.`

**Voiceover:** “xDM. Real bytes. Visible state. Recoverable transfers.”

## 30-second cut

“A download is more than a button and a percentage. xDM inspects the resource, checks range support and chooses a safe transfer strategy. Large direct files can use bounded parallel workers. Other servers use a sequential fallback. Pause, resume or cancel the transfer. Leave the screen while the Android service keeps it running. When the bytes are verified, xDM publishes the file into Android Downloads. xDM — downloads with a control room.”

## Trailer guardrails

- Use a direct file URL, not a YouTube or social webpage URL.
- Do not show fake speed, fake quality options or fabricated ETA.
- Do not show a platform resolver screen that does not exist.
- Use a test file whose source and final SHA-256 can be compared off-camera.
- Show the actual Android notification and Downloads destination if available.

