# Changelog

## Unreleased

### Performance

- During steady flight on low-latency QUIC connections using BBR, servers on Minecraft 1.20.2 and later can send neighboring chunks closer together. This reduces repeated mesh builds on the client.
- Clients with persistent terrain caching enabled spend less CPU time selecting ranges for the next login. The cache still checks the full contents of each match.
- On Minecraft 1.20.2 and later, clients using the chunk cache can request larger batches after three fast batches in a row. They account for terrain restoration that can run alongside game work, helping initial loads and simultaneous movement on QUIC and Keel TCP.
- On low-latency QUIC connections using BBR, servers on Minecraft 1.20.2 and later can increase terrain throughput when the client acknowledges a batch before the next tick. Small batches of cache references also let the server send more chunks on revisits.
- On Minecraft 1.17 and later, compatible peers with `compression.play` enabled at QUIC login can send short scoreboard changes as compact updates. Every score still arrives in order.
- Keel groups QUIC fragments that are already available to reduce calls into Java. Ordinary packets also skip unnecessary buffer operations during decoding.

### Fixed

- After a sustained increase in latency, QUIC senders using BBR can probe for more capacity if the congestion window stays unusually small. On Minecraft 1.20.2 and later, the server also adjusts terrain pacing and batch acknowledgement timing while retaining the limit on outstanding batches.
- On Minecraft 1.21 and 1.21.1, repeated chunk unload attempts could consume the rest of a server tick. With `chunks.prioritize` enabled, the server defers repeat attempts during active chunk tracking while still processing mandatory work.

See [performance features by version](docs/configuration.md#performance-features-by-version) for settings and transport requirements.

## 0.2.0 — 2027-01-02

### Added

- Choose Auto, TCP or QUIC under Client protocol in `/keel gui`. On Minecraft 1.17 and later, compatible peers in Auto can move a struggling QUIC session to TCP and return to QUIC without another login.
- Open `/keel gui` on every supported version to search, edit and reset settings. Operators can also edit dedicated server settings when both sides have Keel.
- Keel TCP on Minecraft 1.17 and later can resume the same game session after a short network interruption. Both endpoints must support recovery.
- The traffic HUD now estimates protocol overhead and total bandwidth for vanilla TCP, Keel TCP and QUIC. Personal savings include protocol overhead. The HUD recognizes same-PC connections on Windows, including those using a LAN address.
- The traffic HUD uses shadowed text without background panels and separates current rates from session totals.

### Changed

- QUIC and Keel TCP share one disconnect recovery time, `network.resumeGraceSeconds`. The default is 15 seconds. Zero disables recovery and in-game switching. The shorter of two old limits carries over.
- Apply small-write batching and packet recording changes during play. Changing the recording limit preserves the current file.
- Pause new QUIC or Keel TCP logins from the server editor. Compatible Auto sessions try to move to the remaining transport. Re-enabling a transport disabled at startup requires a restart.
- QUIC and Keel TCP share `network.congestion`, defaulting to BBR. Supported Linux TCP sockets apply it after negotiation and on recovery. Existing `quic.congestion` choices carry over.
- The settings screen separates client protocol preference from server listeners, accepts algorithm names in search and shows automatic ports, window sizes and transport requirements.
- Keel no longer adds network statistics to the F3 debug screen. Press F3 + K once for a compact traffic summary, twice for the detailed HUD and a third time to hide it.

### Performance

- Auto keeps game traffic moving during protocol changes and reacts sooner when UDP stops responding.
- Reduced CPU work when estimating large mod sync packets during login and repeat joins.
- Servers reuse vanilla size estimates for identical chunk packets when players load the same terrain.
- Servers group small updates on QUIC (Netty 4.1 and later) and Keel TCP (Minecraft 1.16.5 and later). Player interactions and knockback take priority. Set `network.batchSmallWrites=false` to disable batching. Existing `quic.batchSmallWrites` choices carry over.

### Fixed

- Fixed crashes when using settings buttons on Forge builds that use SRG mappings, including Minecraft 1.20.1.
- Fixed startup on NeoForge 26.1.2.61-beta with MixinExtras 0.5.4.
- Fixed inflated vanilla traffic and savings estimates when joining large modpacks. The traffic HUD also samples more chunks during initial terrain loading.
- Boolean settings and `quic.congestion` now ignore surrounding whitespace. Invalid boolean values log a warning and remain disabled.
- Fixed a misleading chunk tracking warning when older versions could not adjust the keepalive timeout.
- Fixed QUIC disconnects when joining large modpacks such as All the Mods 9.
- Fixed QUIC binding and connection failures when Java includes a scope ID in an IPv6 address, such as `::%0` on Linux.
- Fixed QUIC login failures with Krypton, Krypton Reno and Krypton FNP.
- Fixed `VarInt too big` disconnects when loading terrain with Krypton or its ports, including setups with Packet Fixer.
- Restored Keel TCP compression with Forgified Fabric API on NeoForge 1.21.1. Keel also skips QUIC probes when Sable uses the game's UDP port.

## 0.1.0 — 2026-12-30

Initial release for Minecraft 1.7.10, 1.12.2 and 1.16.5 through 26.4.1.

- Connect over QUIC or Keel TCP with streaming Zstd compression. QUIC can resume a session after a short outage.
- Reuse cached terrain across visits and load nearby chunks first. Keel also compresses entity movement, block entity updates and mod data.
- Check connection and traffic statistics with F3, F3 + K and the `/keel` commands.

See [version support](docs/support.md) for the 98 Fabric, Forge and NeoForge builds, Java requirements and test coverage.

### Known issues

- Fabric 1.20.1 occasionally timed out before the TCP upgrade in loopback tests.
- NeoForge 47.1.106 required disabling the FML early loading window in the HUD test environment.
