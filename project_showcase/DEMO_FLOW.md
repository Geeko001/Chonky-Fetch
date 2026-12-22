# Demo and Screen-Recording Flow

## Goal

Produce a convincing demo using only behaviors that can be shown accurately in the current alpha.

## Recommended test resource

Use a direct URL to a large, non-sensitive binary file hosted by a server you control or are authorized to use. Prepare two endpoints:

1. A known-length resource that supports `Range: bytes=` and returns correct `206` responses.
2. A resource that does not support ranges, for sequential fallback.

Keep a local copy of the source file and calculate its SHA-256 before recording.

## Recording sequence

1. Launch xDM and show the Downloads screen.
2. Open Add Download.
3. Paste the direct URL.
4. Tap Probe URL.
5. Show the content type, size and range-support result.
6. Start the download.
7. Show the active card and detail view.
8. Show chunk ranges and current bytes for the known-size resource.
9. Pause the transfer.
10. Resume it and show progress continuing.
11. Leave the Activity or switch apps.
12. Show the foreground notification.
13. Return to xDM.
14. Show the completed transfer and publication state.
15. Open Android Downloads and show the final file.
16. Verify the final file hash off-camera.

## Optional failure scene

Paste a normal webpage URL or an HLS/DASH manifest. Show xDM explaining that it is not a direct downloadable resource instead of creating a false completed video.

## Do not show

- A YouTube watch page as if it were a direct video file.
- Fake quality selectors.
- Fake speed or ETA values.
- A completed status before publication is confirmed.
- A platform resolver that is not implemented.
- A device/build result that has not actually been tested.

