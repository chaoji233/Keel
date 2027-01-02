# Configuration and troubleshooting

[Installation](../README.md#installation) · [Diagnostics](measurement.md) · [Native platforms](native-bundles.md#runtime-requirements)

Keel creates `config/keel.properties` on first launch. Each client and server has
its own file. For LAN play, the host's file also controls the integrated server.
Edit or add a key, save the file and restart the affected game or server.
The defaults use TCP and UDP on the game port.

Missing keys use their defaults, so you can keep an existing file after an
upgrade. Boolean values accept `true` or `false` in any letter case. Keel trims
surrounding whitespace. An invalid boolean logs a warning and selects `false`.
Malformed or out-of-range integers revert to the default for that key.

**Java 8 builds** use the same default compression level and window as modern
builds. On Forge 1.7.10 and 1.12.2, use Auto or TCP with a server running `tcp.enabled=true` for
streaming Zstd over TCP. Missing registration markers or incompatible windows
leave vanilla TCP active. On 1.7.10, the client ends a pending QUIC attempt
before starting TCP when `connect.tcpDelayMillis` expires. If upgrading from
a transport-only test build, check `chunkCache.enabled` and `compression.play`.
See [Java 8 diagnostics](measurement.md#java-8-builds).

## In-game settings

Run `/keel gui` on any supported version to edit your client settings. No operator permission is needed.
If the server does not advertise this command, the client opens its own editor.
In a local world the host edits the shared client and LAN file. Guests can only
edit their own file, even when the host enables commands.

In **Network**, click **Client protocol** to cycle through **Auto → TCP → QUIC**.
Click **Apply** and reconnect. This choice belongs to the player. A LAN host
can independently set the two server permissions in the same editor.

On a dedicated server with the editor installed on both ends, operators with
permission level 2 or higher also get a server tab. Server packet recording
controls require level 4. The server console has no GUI.

On 1.7.10, 1.12.2 and 1.16.5, type the full command even if chat does not
suggest it. The client opens the local page immediately and requests the
server page over the play connection. Use the arrow buttons to turn pages.
Click a number to replace it, then type the new value. On newer versions,
scroll the list and use the sliders for small ranges. All versions use the same
configuration keys. A setting only affects features supported by that
[game protocol](support.md#game-protocols).

Filter by category or search by name or property key. Searching for BBR,
CUBIC or NewReno finds the shared congestion control setting. Network settings
show which transport to enable. You can edit them while it is off.
Hover over a setting
for its description and default. Reset a single row or all matching settings.
Resets only change the draft. **Apply** validates and saves all edits on the
current tab, including settings hidden by a filter. Cancel or press Esc to
discard changes.

| Timing | Effect |
|---|---|
| Immediate | Server chunk scheduling, small-write batching, server transport permissions and recording on either side update during play. See the transport limits below. |
| Next connection | Client protocol selection and connection timing, compression and negotiated cache features apply to new sessions. |
| On restart | Server port, congestion control, recovery time, terrain delta history and the public channel list retain their running values. Enabling a server transport that was off at startup also requires a restart. Hover over a pending option to see its running value. Restart the game for a LAN host. |

The server checks permissions again on save. If another operator saved first,
reopen the screen to get the current values. After manual edits to the file,
restart the affected process before saving through the editor.

## Common setups

| Goal | Settings |
|---|---|
| Use only TCP on a host without UDP | Set `network.protocol=tcp` on clients. On the server use `quic.enabled=false` and `tcp.enabled=true`. |
| Put QUIC on a separate port | Set `quic.port=25566` on both sides and allow UDP 25566. Forward that port if needed. Players still join the usual Minecraft address and TCP port. |
| Use Sable on NeoForge 1.21.1 | With Sable's UDP pipeline active on the game port, Keel skips QUIC probes and negotiates Keel TCP. To use both UDP transports, set a separate `quic.port` on both sides. |
| Use Simple Voice Chat on a LAN world | Leave `quic.port=0`. On modern builds, when QUIC owns the LAN port, Keel keeps the existing voice socket open. Simple Voice Chat tells joining clients which UDP port to use. |
| Use a proxy that parses Minecraft packets | Unless the proxy explicitly supports Keel, set `network.protocol=vanilla` on the client. |
| Keep caching in memory only | On the client set `chunkCache.persistent=false` and leave `payloadCache.channels=` empty. |
| Reduce per-connection memory | Disable `chunkCache.retention` to lower the terrain dictionary limit, or `chunkCache.enabled` to turn it off. Set `network.resumeGraceSeconds=0` to disable recovery and its replay storage. |

On a LAN host, `/keel status` shows the separate voice port if Keel prevented
a port conflict. Allow that UDP port through the host firewall if needed.
The port can change when reopening a world. Dedicated servers and hosts using
a different QUIC port keep Simple Voice Chat's usual port selection. For
voice chat versions without the LAN hook, use a separate QUIC port on both sides.

### Krypton compatibility

On encrypted QUIC connections, Keel applies Minecraft's login ciphers to the
compressed stream once, including when Krypton handles login on both peers.
TCP connections keep Krypton's encryption handlers. No configuration change is
needed. On modern servers, `/keel status` reports when the server used the
Krypton or Pluto encryption hook. It also reports skipped TCP upgrades when
compression was already active or the expected framing handlers were missing.

When both peers negotiate [packet fragments](protocol.md#clientbound-packet-fragments),
Keel sends large clientbound sync packets (2–8 MiB) as smaller frames on QUIC
and Keel TCP. This works with the vanilla length encoder.

For compatibility with older peers on Minecraft 1.16.5 and later,
Keel clients also handle four-byte packet lengths with
Krypton, Krypton Reno, Krypton FNP or Pluto when Packet Fixer is installed or
Krypton's variable-length encoder is active. This covers sync packets from 2 MiB
through 8 MiB on QUIC and Keel TCP. Vanilla connections and packets sent to the
server keep their existing length checks.

## Connection settings

| Key | Default | Effect |
|---|---|---|
| `network.protocol` | `auto` | Client preference for the next connection. Choose `auto`, `tcp` or `quic`. |
| `quic.enabled` | `true` | Allow incoming QUIC connections on the server. |
| `quic.port` | `0` | Follow the TCP port number, or specify a UDP port from 1 to 65535. |
| `tcp.enabled` | `true` | Allow Keel TCP on the server. Disabling it leaves the vanilla TCP listener open. |
| `network.resumeGraceSeconds` | `15` | Seconds to retain a session after detecting a disconnect, from 0 to 15. Applies to QUIC and Keel TCP. Zero disables recovery and in-game transport switching. Keel TCP recovery requires Minecraft 1.17 or later on both ends. |
| `connect.tcpDelayMillis` | `250` | Client head start for QUIC, 0–30000 ms. Zero starts both together except on 1.7.10. An early QUIC failure starts TCP immediately. |
| `connect.quicTimeoutMillis` | `1500` | Client deadline for QUIC plus Keel negotiation, 100–30000 ms. |
| `network.congestion` | `bbr` | Outgoing controller for QUIC and Keel TCP. Select `bbr`, `cubic` or `newreno`. |
| `network.batchSmallWrites` | `true` | Server only. Group small updates after the first chunk on QUIC (Netty 4.1 and later) and Keel TCP (Minecraft 1.16.5 and later). Turning it off releases pending flushed updates and removes the extra wait on current and new connections. |

**Auto** gives QUIC a head start. On Minecraft 1.17 and later, a session
that started on QUIC can move to TCP during play if both peers negotiate
[transport switching](architecture.md#automatic-transport-switching).
This requires both listeners on the same server and a nonzero recovery
time on both ends. Older versions and sessions that started
on TCP keep their original transport. A failed probe does not start a new login.

**TCP** skips UDP. **QUIC** waits for QUIC negotiation without an early
TCP race. Neither manual choice switches during play. A failed negotiation
can still use vanilla TCP at login. For a vanilla-only connection use
`network.protocol=vanilla` in the file.

Files without `network.protocol` inherit the previous client choice from
`quic.enabled` and `tcp.enabled`. Both on selects Auto, a single enabled
transport selects that transport, and both off preserves vanilla-only mode.
Saving records the client preference separately.

**Server transport switches.** Turning off a transport in the editor immediately
blocks new Keel logins on that transport. Existing logins finish negotiation.
If one transport remains enabled, compatible Auto sessions try to move to it.
Both peers must support server requests and have negotiated switching at login.
Direct TCP logins, manual selections and older clients stay connected.
Returning to QUIC needs the original QUIC path. Players keep their current
transport if the alternate path fails its probe or both switches are off.
Enabling both restores automatic selection on compatible sessions.

This preserves recovery and keeps the UDP port bound. Vanilla TCP remains
available. Restart with QUIC off to release its port. You can re-enable a
transport that was active at startup without restarting.

**Disconnect recovery time.** The shared setting applies on the next client
connection or server restart. If `network.resumeGraceSeconds` is absent,
Keel reads `quic.resumeGraceSeconds` and `tcp.resumeGraceSeconds`. A single
old value applies to both transports. If they differ, the shorter time wins
so that zero stays disabled. The next in-game save replaces both old keys.

**Congestion control.** Each endpoint chooses its own outgoing algorithm.
For example, the server controls chunk downloads. The client controls uploads.
A server change takes effect on restart. A client change applies on the next
connection. An existing `quic.congestion` value is used when the new key is
absent. The next in-game save writes the shared key and removes the old one.

QUIC uses its own controller. Keel TCP requests the corresponding Linux
controller on each negotiated socket, including replacement sockets. Linux uses
`reno` for the NewReno choice. This requires Netty's native Linux transport with
raw socket options and a controller the process is allowed to use. Other
platforms, Java NIO and unsupported kernels keep their system TCP settings.
The game does not change the host default or vanilla TCP connections. On Linux,
check `ss -tin` during play to see the controller on each end.

With [small-write batching](architecture.md#quic-data-path), the first flush
in a burst goes through immediately. Later flushes can share a timer of
1.45 ms on QUIC or 0.75 ms on Keel TCP, including after a transport switch.
Keel can send earlier for recurring bursts or recognized player interactions.
Scheduling delays can extend the wait. This setting leaves client uploads,
vanilla TCP, legacy Forge TCP and the chunk scheduler unchanged.
An existing `quic.batchSmallWrites` value applies to both transports when
the shared key is absent. The next in-game save migrates the old key.

The normal QUIC idle timeout is 8 seconds. Recovery needs both endpoints to retain
the session and can replay up to 2 MiB per direction. Game timeouts and queue limits
still apply. The active connection can migrate within one IP family. See
[session recovery](architecture.md#session-recovery) for limits.

Keel TCP uses the existing TCP port. A forwarding service must pass raw
bytes through to the same running server. A proxy that ends the connection
with a clean FIN or requires a Minecraft handshake on each new socket can
prevent recovery. Each endpoint can retain up to 2 MiB of outgoing stream
data. Replacement sockets use mutual TLS for the rest of that login.

## Compression and terrain

Both endpoints negotiate compression features when connecting. Keep defaults until
you have [measured a representative session](measurement.md#checking-the-hud-estimate).

| Key | Default | Effect |
|---|---|---|
| `compression.level` | `3` | Outgoing Zstd level, −7 to 19. Higher levels generally cost more CPU. |
| `compression.windowLog` | `22` | Outgoing Zstd history window as a power of two in bytes, 10–27. Defaults to 4 MiB on all targets. |
| `compression.maxPeerWindowLog` | `24` | Largest peer window accepted, 10–27. Default 16 MiB. A larger requested window prevents negotiation. |
| `compression.play` | `true` | Lossless entity movement, rotation, velocity, teleport, standalone light, repeated mod channel headers and sparse block entity or custom payload updates. Also enables [short score updates](#performance-features-by-version) on compatible QUIC sessions. |
| `compression.adaptive` | `false` | Allow Zstd level 6 on selected bandwidth-limited QUIC terrain batches. Requires both peers to opt in, chunk caching, server level 3 and a bandwidth signal. Uses extra CPU and memory. |
| `chunkCache.enabled` | `true` | Reuse terrain and light data on Keel connections. Disabling it also disables dependent terrain features. |
| `chunkCache.retention` | `true` | Allow compact revisit records and up to 10 MiB of session dictionary payload per side per connection. Otherwise the limit is 8 MiB. |
| `chunkCache.delta` | `true` | Server: send sparse edits against known ranges. Each listener shares up to 32 MiB of terrain and light history across connections. |
| `chunkCache.heightmaps` | `true` | Predict nearby heights before compression and restore the original values on receipt. |
| `chunkCache.persistent` | `true` | Client: store terrain and light between visits and offer matching content IDs. |
| `chunkCache.regionalOffers` | `true` | Allow up to four terrain offers as the player travels, sharing one limit of 2,048 IDs. |

These limits count cached payload. They exclude metadata, compression workspaces,
buffers and other game memory. Minecraft still decides which chunks to unload.

## Performance features by version

| Feature | Minecraft | Transport | Requirements |
|---|---|---|---|
| [Receive batching](architecture.md#quic-data-path) | All supported versions | QUIC | Automatic. Only joins fragments already available, even with `network.batchSmallWrites=false`. |
| [Small-window recovery](architecture.md#bbr-after-a-path-change) | All supported versions | QUIC | The sender uses `network.congestion=bbr`. Independent of chunk prioritization. |
| [Short score updates](protocol.md#sparse-updates) | 1.17 and later | QUIC at login | Both peers support short updates and enable `compression.play`. A session that switches to TCP keeps this feature. |
| [Larger client batch requests](architecture.md#batch-pacing) | 1.20.2 and later | QUIC or Keel TCP | Both peers negotiate the cache with `chunkCache.enabled=true`. Three consecutive fast batches qualify. Exact session hits can qualify for a higher limit. |
| [Adaptive terrain budget](architecture.md#batch-pacing) | 1.20.2 and later | QUIC | Server uses `network.congestion=bbr` and `chunks.prioritize=true`. Adjusts to sustained RTT increases and probes for spare capacity on short paths. |
| [Deferred unload retries](architecture.md#unload-retries-on-121-and-1211) | 1.21 and 1.21.1 only | QUIC or Keel TCP | Server enables `chunks.prioritize`. A Keel tracking request activates the limit for 40 ticks in that level. |

Setting `chunks.prioritize=false` on the server disables server pacing and
ranking. Clients can still request larger batches. To restore vanilla
requests, set `chunkCache.enabled=false` on either peer and reconnect.
This also disables terrain and light reuse for that connection.

## Server chunk scheduling

On 1.7.10, `chunks.prioritize` orders the player's pending bulk list. On 1.12.2
it ranks the shared load and send queues. From 1.16.5 through 1.20.1 it orders
newly tracked positions within the same server call. Batch pacing and flight
deferral require the chunk acknowledgements introduced in 1.20.2.

On 1.21 and 1.21.1, the [unload retry limit](architecture.md#unload-retries-on-121-and-1211)
affects the level's shared queue, including chunks outside the requesting
player's view. Mandatory backlog processing and explicit saves still run.

Through 1.20.1, `compression.adaptive` can use QUIC queue depth and round-trip
time (RTT) at server level 3. Interaction awareness suspends this extra
compression work after player actions. Its hold time is independent of
`network.batchSmallWrites`.

| Key | Default | Effect |
|---|---|---|
| `chunks.prioritize` | `true` | Rank pending chunks for QUIC and Keel TCP. On 1.20.2 and later, also enable batch pacing and the scheduling policies below. |
| `chunks.flightDeferral` | `true` | During steady flight, defer distant chunks behind the player for up to 10 ticks. On a clear, low-latency QUIC path using BBR, also [retain the terrain rate](architecture.md#batch-pacing) across short gaps. |
| `chunks.interactionAware` | `true` | Reduce terrain bursts after attacks, block actions, item use and container clicks. |
| `chunks.interactionHoldMillis` | `500` | How long this policy stays active after an interaction, 50–3000 ms. |
| `chunks.targetQueueMillis` | `40` | Soft queue target for terrain during interaction, 10–200 ms. Actual latency depends on the path and server load. |

## Storage and privacy

**Terrain.** The client keeps up to eight snapshots in `.keel/terrain/`, each containing
up to 16 MiB of terrain and light data. Snapshots are scoped by server, player,
protocol and dimension. Coarse positions stay local. The client can send up to
32 KiB of identifiers per session, which may reveal areas it has visited.
Disable `chunkCache.persistent` to stop reading, writing and advertising terrain snapshots.

**Public mod data.** `payloadCache.channels` is empty by default. Only enable it for
channels you have verified carry public, identical data for all players. With
`compression.play=true`, list the same trusted IDs on both ends, for example:

```properties
payloadCache.channels=example:public_recipes,example:public_tags
```

Keel accepts up to 64 channel IDs. For 1.7.10 and 1.12.2, prefix the exact,
case-sensitive channel name with `legacy:` (for example, `legacy:PublicRecipes`).
Leave handshake and multiplexed channels such as `FML|HS` off the list.
The client may store up to 512 KiB of block data
per snapshot in `.keel/terrain/public/` and sends content IDs to the server. Never
include credentials, personal data, player-specific channels or multiplexed channels
such as `neoforge:split`. Clear the list to opt out independently of terrain storage.
To remove both kinds of snapshot, close the game and delete `.keel/terrain/`.

**Packet recordings.** `trace.enabled=false` keeps automatic recording off.
`trace.maxMegabytes=512` limits each file to 512 MiB (range 1–65536).
Changing the limit updates each open file in place. Reaching or exceeding
the limit stops that file. Raising the limit leaves stopped files closed.
[Traces](measurement.md#packet-traces) contain private data and live in `keel/traces/`, outside the cache directory.

## Troubleshooting

| Symptom | What to check |
|---|---|
| The traffic HUD shows Keel TCP when UDP is open | Run `/keel status` and confirm the bound UDP port. Check host firewall, router and provider rules. TCP may win the connection race even on a working UDP path. |
| The traffic HUD shows Vanilla TCP | Verify both JARs and settings. Check `latest.log` on both sides and `native: loaded` in `/keel status`. Confirm [JVM architecture and library requirements](native-bundles.md#runtime-requirements). |
| QUIC appears in logs but gameplay uses TCP | Server-list pings also open connections. Check the logged-in player with `/keel stats`. |
| A large modpack disconnects during login | Check both logs. `QUIC outbound queue full` refers to the [pending write limit](architecture.md#quic-data-path). Large initial syncs in All the Mods 9 exposed this issue. For `VarInt too big` during terrain loading, check [packet sizes and Krypton compatibility](#krypton-compatibility). |
| The HUD shows negative savings | Check the row label. Protocol overhead can rise while total network traffic falls. See [personal network estimates](measurement.md#personal-network-estimates). |
| A NeoForge LAN entry is only visible on the host | With `advertiseDedicatedServerToLan=true`, a server bound to `127.0.0.1` advertises locally. Other bindings use NeoForge's LAN multicast. |
| The HUD is hidden | Close menus and the F3 debug screen, restore the GUI with `F1` if hidden, then press `F3` + `K`. Rebind under Controls → Key Binds. Local single-player worlds have no remote traffic. |
| Terrain arrives late | Check `/keel diagnose` for server tick time, tracking to readiness, queue time and batch acknowledgements. |

For a bug report, include both loader versions, operating systems, JVMs, active transport
and the relevant log lines. Remove private addresses, names and tokens before sharing.
