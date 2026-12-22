# Kotlin/Rust JNI Contract

## Native library

Kotlin loads the native library named `dm_engine`. Rust exports JNI functions matching the `com.dm.app.NativeEngine` object.

## Current Kotlin declarations

```text
init(privateDirectory: String): String
probe(url: String): String
create(url: String, name: String, workers: Int, resumable: Boolean): String
start(id: String): String
pause(id: String): String
resume(id: String): String
cancel(id: String): String
list(): String
shutdown(): String
clearFinished(): String
```

## Contract expectations

- All methods return serialized JSON strings rather than throwing application-level errors across the boundary.
- `init` prepares the private native state directory and recovery scan.
- `probe` returns an `ok` result or a meaningful error, with size, range support, content type, filename and final URL when successful.
- `create` probes before accepting a transfer and clamps worker counts to the engine limit.
- `start`, `pause`, `resume` and `cancel` identify one transfer by stable ID.
- `list` returns transfer records, chunk details and current progress.
- `shutdown` stops native runtime activity safely.
- `clearFinished` removes only records eligible for cleanup according to native policy.

## Compatibility rules

- Preserve package name `com.dm.app`.
- Preserve object name `NativeEngine`.
- Preserve JNI export names unless a deliberate migration is documented.
- Keep serialized field names stable for Kotlin consumers.
- Add optional JSON fields compatibly; do not silently change the meaning of existing fields.
- Do not pass access tokens, cookies or credentials through logs.

## Future contract extensions

Source-aware downloads may eventually need a request description rather than a URL-only `create` call. A safe extension would add optional request metadata such as headers and expiry information while keeping the existing direct-download API working. Any such change needs explicit redaction and persistence rules.

