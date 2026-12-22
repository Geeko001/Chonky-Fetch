# State Model

## Transfer states

The Rust engine exposes string states through its JSON list. The intended meanings are:

| State | Meaning | User action |
|---|---|---|
| `queued` | Transfer exists but has not begun | Start or wait |
| `downloading` | Workers are actively transferring bytes | Pause or cancel |
| `paused` | Transfer stopped with preserved valid progress | Resume or cancel |
| `interrupted` | Work stopped because the process/service ended | Resume when recovery is valid |
| `completed` | Rust validated transfer completion | Wait for or inspect publication |
| `failed` | Transfer failed with an error | Retry or cancel |
| `cancelled` | User cancelled and partial payload cleanup ran | Remove/history action later |

## Publication states

Publication is stored on the Android side and must not be inferred solely from Rust `completed`.

| Publication state | Meaning |
|---|---|
| `not_started` | Transfer is not ready or publication has not begun |
| `publishing` | Source is being copied to the destination |
| `published` | Destination passed verification and was finalized |
| `failed` | Copy/finalization failed and may be retried |
| `retry_wait` | Automatic retry is scheduled |

## Combined user-facing states

The UI should derive a clear label from both layers:

- Downloading
- Paused
- Interrupted
- Failed
- Transfer complete, publishing
- Publication failed
- Completed and available
- Cancelled

## Important transition rules

```text
queued -> downloading -> completed -> publishing -> published
                     \-> failed
                     \-> paused -> downloading
                     \-> cancelled
completed -> publication failed -> publishing -> published
```

- `completed` does not mean `published`.
- A failed publication must not turn into a transfer failure.
- A cancelled transfer must not publish later.
- A completed transfer must not expose Resume as a transfer action.
- An unknown-length transfer must not display a fabricated percentage.

