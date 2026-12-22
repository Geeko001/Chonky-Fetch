# Feature Matrix

Status meanings:

- **Host verified:** tested with available host-side checks.
- **Implemented, Android pending:** source exists but Android build/device behavior is not verified here.
- **Planned:** architecture or product direction exists, implementation is not present.
- **Blocked:** requires external authorization, credentials or infrastructure.

| Capability | Status | Showcase wording |
|---|---|---|
| Direct HTTP/HTTPS downloads | Host verified | Download arbitrary direct resources over HTTP or HTTPS |
| Redirect following | Host verified | Follow normal redirect chains to the final resource |
| Resource probing | Host verified | Inspect type, filename, size and range support before transfer |
| HTTP byte ranges | Host verified | Use byte ranges when the server supports them |
| Parallel workers | Host verified | Split safe resources across bounded workers |
| Sequential fallback | Host verified | Continue safely when ranges are unavailable |
| Dynamic tail splitting | Host verified | Keep workers productive without overlapping ranges |
| Pause/resume | Host verified; Android pending | Pause active work and resume validated progress |
| Cancellation | Host verified; Android pending | Stop work and clean up the partial payload |
| Checkpoints | Host verified | Persist low-level transfer progress for recovery |
| Unknown-length streams | Host verified | Track actual bytes without fabricated percentages |
| HTML/webpage rejection | Host verified | Avoid presenting a webpage as a completed media file |
| HLS/DASH manifest rejection | Host verified | Explain when a stream needs a resolver/assembler |
| Foreground service | Implemented, Android pending | Keep transfer control outside the Activity |
| Notifications | Implemented, Android pending | Surface active transfer state in Android |
| MediaStore publication | Implemented, Android pending | Publish completed files into Android Downloads |
| Publication retry | Implemented, Android pending | Retain failed publication state for retry |
| Android Share Sheet intake | Implemented, Android pending | Send a URL from another app into xDM |
| Kotlin-owned queue database | Planned | Persistent queue/history is a later milestone |
| Format selection | Planned | Show only options returned by an authorized resolver |
| YouTube resolver | Blocked | Requires an authorized, policy-compliant access path |
| Facebook resolver | Blocked | Requires Meta app permissions and authorized media |
| Instagram resolver | Blocked | Requires eligible account/API permissions |
| X resolver | Blocked | Requires X API entitlement, OAuth and authorized media |
| Adaptive media assembly | Planned | Requires a tested, maintainable assembly pipeline |
| FTP/SFTP | Planned | Not implemented in the current transport layer |
| BitTorrent | Planned | Not implemented; HTTP ranges are not BitTorrent |

