# Rust Transfer Engine Notes

## Responsibilities

Rust owns HTTP probing, transfer requests, redirect-aware response inspection, range validation, worker/chunk planning, offset writes, progress/speed calculation, checkpoint serialization, pause/cancel signaling, recovery validation and transfer errors.

Rust does not own Android notifications, Compose state, MediaStore decisions or the user-facing queue/history model.

## Probe behavior

The probe records final URL, content type, Content-Disposition filename, known length, validators and range capability. It rejects HTML pages masquerading as direct resources, unsupported HLS manifests, unsupported DASH manifests, malformed ranged responses and invalid status responses.

It preserves legitimate explicit HTML/text document downloads when the response indicates an intentional file resource.

## Range behavior

Each `206 Partial Content` response must agree with the requested start/end and resource total. A response that ignores or changes the requested range cannot be written as if it were the requested interval.

## Parallel behavior

Workers use disjoint intervals and write at assigned offsets. Worker count is bounded. Dynamic tail splitting is constrained to remaining unowned bytes.

## Sequential behavior

Unknown-length resources and resources without safe range support use a single stream. Completion requires successful EOF and actual byte accounting. The UI must treat the total as unknown instead of converting received bytes into a fake percentage.

## Recovery

Checkpoint files are written through a temporary state file, synced and renamed. Recovery checks state consistency against the partial payload. Resume revalidates resource identity and does not reuse unsafe progress after a validator or size change.

## Current test evidence

The host suite covers probing, redirects, range acceptance/rejection, malformed responses, sequential fallback, unknown-length streams, HTML rejection, manifest rejection, exact multi-range assembly, pause, cancellation, retry from an offset, changed validators, checkpoint round trips and recovery.

