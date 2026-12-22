# Security and Privacy Notes

## Data ownership

xDM is designed as a local-first application. Direct-download state and low-level checkpoints are stored locally. There is no required cloud backend in the current architecture.

## Sensitive data

URLs may contain signed parameters or access credentials. They should be treated as sensitive. Logs, errors, screenshots and reports must redact query parameters when they could carry authorization.

Platform integrations may eventually need OAuth tokens or request metadata. Those must not be embedded in source code, committed to Git, printed in logs or placed in plain project documentation.

## File safety

- Display names must be sanitized before filesystem or MediaStore use.
- Temporary files must not be published as completed downloads.
- Publication must verify the destination before finalizing visibility.
- Cancellation must not remove the only valid recoverable copy before publication succeeds.

## Access rules

xDM must download only resources the user is authorized to access. It must not bypass DRM, private-account restrictions, paywalls or authentication controls.

## Logging rules

Useful diagnostics include error category, HTTP status, transfer ID, byte counts and retry state. Avoid logging complete signed URLs, cookies, Authorization headers, refresh tokens or personal account identifiers.

