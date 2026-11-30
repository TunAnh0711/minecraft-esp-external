# UDP protocol (v2 envelope / v2.2 payload)

Transport: UDP on `127.0.0.1:42069` (override with overlay `--port <N>` and JVM `-DexternalEsp.port=<N>`).
One JSON object per datagram, UTF-8, no fragmentation. Hard budget: **60,000 bytes**.

## Envelope

```json
{
  "pid": 12345,
  "ts": 1732700000000,
  "v": 2,
  "seq": 42,
  "items": [],
  "trails": []
}
```

| Field | Type | Notes |
|---|---|---|
| `pid` | int | PID of the Minecraft process; the overlay resolves the target window from it. |
| `ts` | long | Sender wall-clock milliseconds. |
| `v` | int | Protocol version. `1` and `2` accepted; anything else is dropped. Missing `v` is treated as legacy v1. |
| `seq` | long | Strictly increasing per sender. Missing `seq` is treated as legacy v1. Replayed or out-of-order frames are dropped by `ParsePacket`. |
| `items` | array | Required. Max 200 emitted by the mod, max 512 accepted by the overlay. |
| `trails` | array | Optional. Max 16 emitted and accepted. |

Legacy v1 senders (no `v`/`seq`) remain byte-for-byte compatible: `EspBridge.serializeJson(...)` keeps the old envelope, while live frames use the versioned overload.

## Item

```json
{
  "x": 0.40, "y": 0.30, "w": 0.10, "h": 0.20,
  "c": "#00FF88", "l": "Steve", "k": "player",
  "d": 12, "hp": 18.5, "mhp": 20.0, "it": "Mace | Totem",
  "p": [0.40,0.50, ... 16 floats ...],
  "e": [0.10,0.40, ... multiple of 4 ...]
}
```

All coordinates are normalized `[0..1]` screen space. `c` is `#RRGGBB` (converted to BGR `COLORREF` by the overlay). `p` is the 8 projected 3D corners (16 floats); `e` is the clipped-edge fallback. Labels are truncated to 64 chars, held-item text to 48 chars. Edges are capped at 96 floats.

`k` drives priority budgeting before the item list is sliced:

| Tier | Kinds |
|---|---|
| 0 | `waypoint`, `player` |
| 1 | `hostile` |
| 2 | `storage`, `block` |
| 3 | `mob`, `item`, unknown |
| 4 | `lava` |

## Trail

```json
{ "c": "#00FFFF", "pts": [0.50,0.86, ... pairs ...], "hit": [0.62,0.42], "hl": "Pearl 24m" }
```

`pts` is a flat list of `[x,y]` pairs, capped at 512 floats by both producer and consumer. `hit` is exactly 2 floats.

## Budget rules (`serializeBoundedJson`)

1. Trails are bounded first: at most 16, each decimated to <= 512 floats, with a byte ceiling of half the datagram budget.
2. Items, already priority-sorted, are then cut by 25% per iteration until the UTF-8 byte length fits.
3. If the envelope is still oversized, trails are dropped entirely and item cutting repeats.
4. `sendUdp` retains a final guard that logs a rate-limited error instead of dropping a frame silently.

Because tier-0 items sit at the head of the list, waypoints and players survive even when trajectories flood the frame.

## Configuration channel

`~/.external-esp-config.json` (26 keys, see `config.schema.json`). The overlay writes it atomically (debounced 150ms on text edits); the MC 26.3 mod polls it asynchronously on a daemon thread at most every 250ms using mtime + size (zero disk I/O on the client tick thread). `--config <path>` and `-DexternalEsp.config=<path>` must currently be set to the same path.

## Stream-proof invariant

Both the overlay window and the Director Menu carry Win32 `WDA_EXCLUDEFROMCAPTURE` (`0x11`). The overlay reads the affinity back every tick; a lost value is restored and re-verified. If restoration fails, the overlay hides and posts `WM_CLOSE` rather than risk a capture leak. Frames older than 250ms are treated as stale and the overlay hides itself.
