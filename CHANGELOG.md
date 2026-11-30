# Changelog

## 2.3.0 (2026-12-01)

### Added
- **Event-driven Overlay Repaint (`WM_ESP_FRAME`):** UDP thread immediately wakes the Win32 UI thread via coalesced `PostMessageW` + `UpdateWindow`, reducing input-to-overlay latency from 16–31ms timer polling down to `< 1ms`.
- **240Hz Bridge Cadence (MC 26.3):** Raised `EspBridge` send cap from 120Hz to 240Hz with zero-allocation JSON/UTF-8 encoding (`StringBuilder` + `CharsetEncoder` + reusable `DatagramPacket`).
- **Incremental Per-Chunk Block Scanner (MC 26.3):** `BlockScanner` now caches scanned chunks and budgets at most 6 stale/new chunks per render frame (nearest-first) with cached `fullCube` metadata to eliminate large-radius frame stutters.
- **Auto Shield (`autoShield`, MC 26.3):** Detects incoming projectiles, swelling creepers, close hostiles, and swinging players; automatically raises a shield from offhand or hotbar (slots 0–8) and restores the previous hotbar slot (e.g. torch) once safe. Exposed in the F9 Director Menu (EN/VI) and HUD (`SHD`).
- **Axe-First Combat Swap & Efficiency-Aware Mining (`AutoSwapTool`, MC 26.3):** Swaps to the strongest weapon on `MultiPlayerGameMode.attack` prioritizing Axes over Swords (and stays on the Axe for follow-up hits); mining scorer now includes vanilla Efficiency bonus (`eff^2 + 1`), Axe tie preference, and Fortune/Silk Touch tie-breaking.
- **MC 26.3 Spear / Piercing Weapon Hitbox Expansion (`ProjectileUtilMixin`):** Extends client-side hitbox margin expansion to `ProjectileUtil.getHitEntitiesAlong` / `getManyEntityHitResult` while respecting `hitboxPlayersOnly`.
- **Expanded Trajectories (MC 26.3):** Added Wind Charge, Splash/Lingering Potions (`-20°` pitch offset), Experience Bottles, Crossbow Multishot (3-arc spread), and in-flight tracking for Wind Charges, Potions, XP Bottles, Snowballs, and Eggs.
- **Overlay Visual & UX Upgrades:** Back-to-front depth sorting (Painter's Algorithm), screen-space label collision decluttering, DPI-aware font scaling (`GetDpiForWindow`), hostile mini HP bars, sneaking `[S]` player indicator, compact stream-proof Status HUD (`showHud`), configurable `maxEspDistance` (16–512), and `tracerOrigin` (`bottom` / `center`).
- **Zero-Allocation Overlay UDP & JSON Parser:** Switched `UdpLoop` to a reusable 64KB buffer and `ParsePacket` to `Utf8JsonReader` directly over `ReadOnlySpan<byte>`.

### Fixed
- **Minecraft Restart Reconnect Bug:** `ParsePacket` now tracks `(pid, seq)` so restarting Minecraft with a new PID resets the sequence tracker cleanly instead of dropping all subsequent frames.
- **Async Config Polling (MC 26.3):** `EspConfig.tickPoll()` now signals a daemon worker thread instead of doing synchronous disk I/O on the client tick thread.
- **Director Menu Resource & Disk Polish:** Disposed all GDI `Font` instances in `SettingsForm.Dispose`, and added 150ms debounced saving for text inputs.

---

## 1.2.1

### Fixed
- UDP frame budgeting: `trails` are capped at 16 entries / 512 floats each and decimated before low-priority items are cut, ensuring frames always fit within the 60,000 byte datagram limit.
- Continuous fail-closed stream-proof verification: `GetWindowDisplayAffinity` is read back every tick for both the Overlay and Director Menu.
- Documented resolved Loom builds (`1.18.4` / `1.17.21`) alongside `*-SNAPSHOT` coordinates.

### Added
- Envelope fields `v` (protocol version) and `seq` (monotonic frame counter) with replay/out-of-order rejection.
- `EspBridgeBudgetTest`, `EspConfigTest` schema-drift checks, `config.schema.json`, `PROTOCOL.md`, `LICENSE` (MIT), `.gitignore`, and Windows CI workflow.
