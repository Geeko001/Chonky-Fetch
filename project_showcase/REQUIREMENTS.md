# Product and Engineering Requirements

## Functional requirements

### Direct downloads

- Accept valid HTTP and HTTPS URLs.
- Preserve query parameters, including signed URL parameters.
- Follow normal redirects.
- Handle servers that reject HEAD.
- Use GET-based inspection when required.
- Detect content type, filename and size when available.
- Detect whether byte ranges are genuinely supported.
- Download arbitrary binary resources without extension-specific assumptions.

### Transfer execution

- Plan non-overlapping byte intervals.
- Bound worker concurrency.
- Validate every ranged response.
- Fall back to sequential transfer when ranges are unavailable.
- Track actual bytes written.
- Detect truncated and oversized responses.
- Propagate worker failures.
- Support pause, resume and cancellation.
- Persist and validate recovery checkpoints.

### Android execution

- Keep downloads independent of the Activity screen.
- Use a foreground service for current background execution.
- Avoid blocking the Android main thread with transfer or publication work.
- Show notifications based on actual state.
- Reconcile native results with Android-visible state.

### Publication

- Keep transfer and publication states distinct.
- Verify source existence and size before copying.
- Use MediaStore Downloads on supported versions.
- Keep pending entries private until verified.
- Retry failed publication without silently duplicating files.
- Handle legacy Downloads publication on older supported APIs.

## Quality requirements

- No false successful completion.
- No duplicate or overlapping ranged writes.
- No unbounded worker or retry creation.
- No credential leakage in logs.
- No destructive cleanup before a recoverable copy exists.
- Errors must be actionable enough for the user or developer to diagnose.

## Explicit non-requirements for the current foundation

- Website scraping.
- DRM circumvention.
- Paywall or access-control bypass.
- Automatic YouTube/social-media extraction.
- Cloud synchronization.
- A remote backend.
- Local APK building in the development environment.

