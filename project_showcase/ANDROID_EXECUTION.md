# Android Execution and Storage Notes

## Activity

`MainActivity` displays the Compose interface and starts recovery/service actions. It is not intended to own the lifetime of an active transfer.

## Foreground service

`DownloadService` is declared with the `dataSync` foreground-service type. It receives commands, initializes the native engine, starts or controls transfers, polls state and updates notifications.

The service also owns completed-file publication and keeps publication work off the main thread.

## Notifications

Notifications should reflect active transfer count, aggregate known-size progress when meaningful, preparation or publication when no active bytes are transferring, and failure/retry information where appropriate.

Unknown-size streams must not be represented as a fabricated completed percentage.

## MediaStore path

On API 29 and later, the service creates a pending row in the Downloads collection, copies the verified source file, checks the destination size, and clears `IS_PENDING` only after the copy is valid.

## Legacy path

On API 26–28, the service uses the permission-gated legacy Downloads path with temporary copy and verification before final rename/media visibility.

## Verification boundary

Source review and Rust host tests do not prove Android behavior. Still required: Android compilation, ARM64 native linking, foreground-service startup, notification permission behavior, Activity removal while downloading, service recreation, process death, MediaStore provider behavior, legacy storage behavior, publication retry and duplicate prevention.

