# Diagnostics and measurement

[Configuration](configuration.md) · [Benchmark results](benchmarks/README.md) · [Architecture](architecture.md)

## Java 8 builds

On 1.7.10, 1.12.2 and 1.16.5, check the launcher or server console.
Forge 1.7.10 also writes `logs/fml-client-latest.log`; Forge 1.12.2 and both
1.16.5 builds write `logs/latest.log`. Some FML log filters omit mod messages.

Look for `QUIC connected to`, `Keel TCP Zstd connected to` (Forge 1.7.10 and
1.12.2) or `Keel TCP connected to` (1.16.5) at login. A server-list
ping can open a separate connection. After disconnecting, search for `stream bytes`
to confirm the transport and the total bytes sent and received at that endpoint.
The line starts with `QUIC`, `Keel TCP` or `Vanilla TCP`. Connections under
16 KiB in both directions combined are omitted. The counters include framing
and exclude transport overhead. Recording packet contents requires explicit opt-in.

The HUD, commands and packet traces below work on Java 8. Chunk counters
refer to transformed packets. A 1.7.10 bulk packet can cover several chunks,
while 1.16.5 sends terrain and light separately.
Batch feedback and acknowledgement timings are unavailable before 1.20.2.

## Live statistics

Press **F3 + K** once for a compact summary, again for the detailed comparison
and a third time to hide the HUD. The summary shows the connection, session
duration and total bandwidth. When a vanilla estimate is available, the
percentage beside Mbps compares recent rates and the percentage beside
saved or extra bytes compares session totals. QUIC also
shows latency and packet loss. The personal section refreshes once a second and shows
a rolling five-second rate. Session totals include traffic while hidden. You can
rebind `K` under Miscellaneous, or under Debug on 1.21.11 through 26.4.1.

In detailed mode, the first table compares the measured stream with an [estimated vanilla
stream](#checking-the-hud-estimate). Download and upload rates use binary
units such as KiB/s. Bandwidth combines both directions in decimal Mbps.
The last three rows of this table show session totals. Vanilla TCP shows
only the current connection. Opening the F3 debug screen hides the HUD.

### Personal network estimates

The payload line shows measured bytes in both directions. TCP payload is the
stream itself. QUIC's UDP payload already includes the stream, QUIC headers,
ACKs, encryption tags, probes and retransmissions. Do not add these counters.

After an automatic TCP probe, the payload row combines observed UDP and TCP
payloads, including TLS setup, probes and replay. The first row shows the
current game transport. Stream totals count each logical byte once across a
handoff. Estimated IP totals include both paths, including QUIC keepalives
while game traffic uses TCP.

The IPv4 or IPv6 table estimates traffic at the IP layer. Read the rows
according to what you want to compare.

| Question | HUD value | Calculation |
|---|---|---|
| How much bandwidth is the connection using? | Total Mbps | Both directions, including estimated protocol overhead, averaged over the sample window. |
| How much traffic is protocol overhead? | Overhead or Overhead total | Estimated IP traffic minus stream traffic for the same interval or session. |
| How much has Keel saved since login? | Est. total savings | Vanilla TCP network total minus the current network total, including overhead on both sides. |

Each percentage uses the vanilla estimate on its own row. An orange negative
percentage means the current value was higher. Overhead can rise even when
total bandwidth falls. A dash marks a zero denominator or an unavailable
overhead value. For example, queued QUIC writes can temporarily push the
stream counter ahead of the UDP counter. The HUD hides the personal savings
summary when it cannot compare cumulative totals.

- For QUIC, Keel adds one UDP header (8 bytes) and one IP header (20 bytes
  for IPv4 or 40 for IPv6) per datagram counted by Quinn.
- For the current TCP connection, the HUD estimates segments from bytes per
  Netty read batch and flush. The vanilla comparison on optimized connections
  instead uses estimated Minecraft frame sizes and vanilla send behavior.
  It groups explicit bundles and chunk batches. From 1.20.2 onward it also
  groups runs of recognized world updates separated by less than 10 ms to
  approximate server tick flushes. Other frames count as separate writes.
  The estimate does not use Keel's flush count or UDP datagram count.
- Both TCP estimates assume a 20-byte TCP header, a 1,500-byte MTU and one
  standalone ACK per pair of segments, rounding up per direction. For Windows
  connections to the same PC, including its own IPv4 and IPv6 interface
  addresses, the model uses a 65,535-byte IP packet limit and one ACK per
  segment. TCP options, connection setup and retransmissions are excluded.

The client cannot recover the original server's exact flush timing. Packet
arrival timing, mod-specific writes, the real path MTU and ACK behavior can
all affect the error. For a direct comparison, measure a separate vanilla run.

Both estimates exclude link-layer headers and tunnel encapsulation.

### Commands

All players can open [settings](configuration.md#in-game-settings) with `/keel gui`.
Server diagnostic commands require permission level 2. All `/keel trace` subcommands,
including `status`, require level 4.

| Command | Use it to check |
|---|---|
| `/keel status` | Native library status, bound UDP ports, TCP upgrade setting and connection counts by transport. |
| `/keel stats` | Each player's transport, connection age, stream totals, average rates, QUIC path and cache statistics. |
| `/keel diagnose` | Server tick time, chunk delivery and stream processing together. Start here for stalls. |
| `/keel chunks` | Time to first encoded chunk, pending chunks, batch acknowledgements, cache hits and encoding times. |
| `/keel performance` | Time spent reading and writing stream batches and the QUIC send backlog. |
| `/keel payloads` | Mod channels ranked by uncompressed bytes across live connections, without recording contents. |
| `/keel packets sent` or `/keel packets received` | Largest packet types by uncompressed bytes since server startup, including closed connections. |
| `/keel trace status` | Whether [packet recording](#packet-traces) is active. |

### Operator traffic

On [all supported builds](support.md), a LAN host reads the integrated server's
immutable snapshot after opening the world to LAN. The server samples once per second. The host sees
the server summary or the full server table because the local connection has no network traffic.
This requires no subscription or extra packets. Remote permissions still apply.

In detailed mode, remote operators see a second section on any Keel TCP or QUIC connection that
negotiated the feed. They need an entry in the server's OP list. Enabling commands
for all LAN guests does not grant access. If the section is missing, check the
transport in the first row, confirm both peers have the feature and check the OP list.

The server counts remote sessions that join play, including their login bytes.
It keeps totals after disconnects and resets them on restart. The connection
count shows current Keel sessions out of all remote sessions. Received and
sent are from the server's perspective.

The server table counts **stream bytes only**. It includes the HUD records
and excludes transport overhead. The server independently [estimates vanilla
traffic](#checking-the-hud-estimate) for Keel connections. Vanilla TCP
contributes its measured bytes to both columns. The server calculates
savings from the combined byte totals, so busy connections carry more weight.

The server checks permissions once per second. Only subscribed operators
receive snapshots, initially on the next check and then about every five
seconds. Leaving detailed mode stops updates. Revoking OP clears the section on
the next check when the channel is writable. Including the packet ID, a toggle
uses 6 bytes, a snapshot 61 and a revocation 5. With the one-byte length these
become 7, 62 and 6 bytes before stream encoding, independent of player count.

#### Transfer cost per viewer

A local QUIC comparison used two runs with the order of the update intervals
reversed. Each run used a hidden baseline and two nominal 20-second windows
with the same background traffic (100 four-byte server messages, 200 ms apart).
Snapshots used changing synthetic counters. The table shows mean increases
over the hidden baseline, excluding the toggles.

| Update interval | Extra stream | Extra UDP server to client | Extra UDP both ways |
|---|---:|---:|---:|
| 1 second | 33.0 B/s | 76.7 B/s | 117.4 B/s |
| 5 seconds | 5.9 B/s | 17.6 B/s | 28.7 B/s |

The five-second setting added about 101 KiB per hour in both directions
combined. Each toggle added 9 stream bytes and about 88 UDP bytes including
the reply. UDP counts include QUIC acknowledgements and exclude IP and UDP
headers. Packet coalescing, compression history and loss affect these numbers.

### Reading the counters

- **Direction:** `rx` means received and `tx` means sent at the reporting endpoint. Server `tx` corresponds to client downlink.
- **Packet bytes** are measured before compression.
- **Stream bytes** include framing. TCP counts bytes on the game connection, including login. QUIC counts the Keel hello and encoded frames. Compare these values across transports.
- **UDP bytes** include QUIC headers, acknowledgements and retransmissions, excluding IP and UDP headers. The HUD combines both directions on its UDP line. A packet declared lost may arrive later, so QUIC loss can exceed a simulator's configured rate.
- **Terrain savings** are calculated before Zstd and account for record and manifest costs. `disk` counts references, including repeated uses of the same entry. A high cache hit rate alone cannot predict final stream size.

### Diagnosing slow chunks

Check `/keel diagnose` while the problem is happening. High **tracking to ready** time
can include disk loads and terrain generation. **Ready to selection** measures how long
ready chunks wait for a batch. Both are sampled with 256 position slots; collisions
can discard samples. Batch acknowledgement times also include serialization, client
processing and tick scheduling. Compare them with RTT, server tick time and queued bytes.

Minecraft 1.20.1 and earlier have no batch acknowledgements. Check the time to first chunk
and the transformed chunk count instead. On Fabric 1.17–1.20.4, packet types without
a Keel name can appear under the loader's intermediary class name.

### Checking a loader build

Use an isolated world and a dedicated server bound to `127.0.0.1`. Install the
matching production JAR on both sides. Check `/keel status`, then join with a
graphical client and confirm the player's transport in `/keel stats`. Repeat
with `network.protocol=tcp` on the client for **Keel TCP**,
then remove Keel from the client for **Vanilla TCP**. On 1.7.10 and 1.12.2
look for `Keel TCP Zstd` in the log. Restart the client between runs.

For a single player, compare the increase in `level_chunk_with_light` from
`/keel packets sent` with the current session's transformed count in
`/keel chunks`. The former includes closed sessions. The latter only counts
eligible chunks with a recognized layout. Include `bulk_chunk` on 1.7.10 and
`light_update` on 1.16.5 when comparing packet counts. Move outside the initial view and
check that more chunks arrive. On a return visit, use the same address, port,
profile and dimension to check disk reuse. The server counters measure encoding;
also check the client for disconnects and rendering errors.

## Checking the HUD estimate

Keel measures the current stream. The vanilla estimate depends on the
Minecraft version.

- **1.7.10.** The baseline counts serialized bytes and framing, including
  the sender's original zlib size. For negotiated single and bulk layers or
  tile updates, the client trace can contain locally reconstructed zlib or
  gzip streams with stored blocks. Use the server trace for bandwidth
  comparisons. To validate a client trace, compare inflated bytes, masks,
  coordinates and the sky flag.
- **1.12.2 and later.** The estimate assumes a 256-byte Minecraft compression
  threshold. Keel counts smaller packets with their headers. For each packet
  type and direction, it samples the first two eligible packets, then one
  random packet per group of eight. For chunk packets that include lighting,
  it samples one per pair for the next 256 packets before switching to one
  per group of eight.

For outgoing server chunks with lighting, the background worker caches
the vanilla frame sizes of up to 512 sampled packets by SHA-256 digest.
Players receiving identical terrain can share a result. Changes to the
packet, including lighting or block entities, require a new estimate.
The cache stores no packet contents and does not change the sampling rate.

Keel groups compressed custom payloads by channel and size range. It tracks
up to 128 combinations per direction and groups the rest by size alone.
For custom payloads of 8 KiB or more, a separate background worker tries
to compress each packet. Across all connections, Keel limits outstanding
packet copies to 16 MiB for the large payload worker and 4 MiB for the
ordinary worker. A new payload group can use the ordinary worker for its
first sample.

During initial sync, the sampler uses zlib level 5 for clientbound custom
payloads of at least 64 KiB. This ends at the first terrain packet or after
30 seconds, whichever comes first. The payload worker caches up to 256
compressed sizes by SHA-256 digest in memory for repeat joins. It keeps no
packet contents in the cache. Play uses separate ratios and the default
compression level. The initial estimate still contributes to session totals.

Unsampled packets use a moving compression ratio. If the sampler cannot
queue a group's first sample, Keel falls back to the packet length.
Login bursts, differences in packet contents, custom compression thresholds
and framing can still affect the estimate. Background results can arrive
after the HUD refreshes.

Use the following procedure to measure stream savings without recording packet
contents. For IP traffic, collect independent network counters for both runs.

1. Use copies of the same world and player state. Keep the modpack, compression threshold, view distance, route and player count fixed.
2. Set `network.protocol=vanilla` on the client. Restart, join and verify **Vanilla TCP** in `/keel stats`.
3. Record client received and sent totals at the start and end of each interval. Separate login from ordinary play. Record chunk counts and activity alongside the totals.
4. Restore the normal settings, restart and repeat with **QUIC** or **Keel TCP**. Note whether a disk cache was available. To measure a return visit, reconnect normally with the same profile and address.
5. Divide each byte difference by the elapsed seconds. Calculate `100 × (1 − Keel rate / vanilla rate)`. Use the same direction and layer for both runs. Displayed counters are rounded.

For bidirectional savings, add the received and sent byte differences for each run
before dividing by its duration. The [ATM10 industrial base test](benchmarks/README.md#industrial-base-two-live-connections)
includes both counters. An [earlier test](benchmarks/README.md#checking-the-vanilla-baseline)
used a separate full zlib calculation to check the HUD estimate.

## Packet traces

> [!CAUTION]
> A trace contains uncompressed game packets, including names, chat and private mod data.
> Record only with participant consent. Keep `.nttrace` files out of public issues and repositories.

`/keel trace start` records current and future connections to this server only.
Opening another world or connecting to a remote server uses the saved setting.
Packet totals for closed connections also stay with their original server.
Check `/keel trace status` and use `/keel trace stop` when finished.

Use the recording switch in `/keel gui` to start or stop current and future
captures on the selected side. Changing only the limit keeps the same files
and preserves the server command's recording state. To capture from startup,
set `trace.enabled=true` before launching. Restore `false` afterwards. Files go to
`keel/traces/` in the game directory. Recording stops at `trace.maxMegabytes` per file.

From `native/`, replace `FILE` with a trace path:

```sh
cargo run --release --locked -p keel-tools --bin keel-trace -- summary FILE
cargo run --release --locked -p keel-tools --bin keel-trace -- bench FILE --threshold 256 --levels 1,3,6 --window-log 22
```

`summary` groups packets by type. `bench` compares framed sizes and encoding
throughput for vanilla zlib and Zstd variants. Prefer the sender's trace for
batch sizes. Inbound reads only approximate sender flushes. The Rust tool omits
Java terrain and play transforms, so it cannot reproduce the full mod's
creative flight replay by itself.

Compare the ordinary Keel row with `Keel compact uplink` in the client's sent
section or `Keel compact downlink` in the server's sent section. The compact
runs check decoded bytes after every flush and exclude the hellos. Only the
uplink includes a switch marker. Use `--levels 3 --window-log 22` for the
current defaults. On 1.7.10, use the raw row as the vanilla reference because
that protocol has no packet compression threshold.
See the [uplink replay](benchmarks/uplink.md) for examples.

## Weak-network simulator

Use an isolated test server on `127.0.0.1:25565`. Keep offline test accounts and the
simulator bound to loopback. From `native/`, start a proxy on port 25566:

```sh
cargo run --release --locked -p keel-tools --bin keel-netsim -- \
  --listen 127.0.0.1:25566 --upstream 127.0.0.1:25565 \
  --delay 40ms --bandwidth 2mbit --queue 256KiB --seed 11
```

Join `127.0.0.1:25566`. Delay applies in both directions, giving 80 ms of base RTT.
Use `--no-udp` for TCP only, `--no-tcp` for QUIC only, and `--shared-downlink` to put
multiple UDP flows behind one outgoing limit. `--jitter 4ms --loss 1%` adds jitter and
random UDP loss. TCP data is delayed during outages; the simulator cannot model TCP loss recovery.
Restart the proxy between trials. Run with `--help` for directional options.

### Recovery and migration

For Keel TCP, run `./gradlew :java:netty:test --tests '*TcpGameChannelTest'`
to exercise repeated recovery, expiry and intentional disconnects on loopback.
Compare a fresh connection with `network.resumeGraceSeconds=0` against a fresh
one with recovery enabled on both peers. Count the initial login, the
uninterrupted stream and the recovered stream separately. A successful
replacement adds TLS setup and replay bytes, then TLS record overhead.
The stream counters exclude TCP/IP headers, kernel retransmissions and
failed replacement handshakes.

For QUIC, add `--blackout 17s --blackout-every 26s` and join before the first interruption.
Look for `recovering` and then `resumed 1` in `/keel stats`. A successful recovery
preserves the connection age, produces a single login and delivers queued messages once.
RTT and MTU describe the current path. Transport counters sum attached paths.

Run the corresponding loopback tests from `native/`:

```sh
cargo test --locked -p keel-tools --test weak_network quic_survives
cargo test --locked -p keel-tools --test weak_network resumes_after
cargo test --locked -p keel-core route_changes
```

## Headless chunk load probe

Use a disposable **Fabric 1.21.1** server with `server-ip=127.0.0.1`, `online-mode=false`,
view distance 7, simulation distance 4 and `network-compression-threshold=256`.
Start the proxy above. From the repository root, choose one command per trial:

```sh
# Vanilla TCP, Keel TCP, then QUIC
./gradlew :java:netty:chunkLoadProbe -PprobeChunks=249 -PprobeVanilla=true
./gradlew :java:netty:chunkLoadProbe -PprobeChunks=249 -PprobeTcp=true
./gradlew :java:netty:chunkLoadProbe -PprobeChunks=249
```

The probe defaults to port 25566 and a player named `KeelProbe`. It requests nine chunks
per tick, times the first position packet through the target chunk, sends play pings
every 100 ms and drains outstanding replies. Check `decoded`, `coords`, `chunk_bytes`
and `content` before comparing loads. Add `rx` and `tx` for combined stream traffic.

| Additional Gradle options | Purpose |
|---|---|
| `-PprobePort=25565` | Connect directly to the local server. |
| `-PprobeCacheDir=build/probe-terrain -PprobeRounds=2` | Compare a fresh directory with a second login by the same Keel player. Check `disk` on the second run. |
| `-PprobePlayers=16` | Connect numbered players and release configuration acknowledgements together. Allow enough server slots and use matching spawn positions. |
| `-PprobePlayers=2 -PprobePlaySeconds=20 -PprobeConfig=build/off.properties -PprobeSecondConfig=build/on.properties` | Compare QUIC clients after loading. Create the files with `compression.play=false` and `compression.play=true` respectively. Match ticks, counts and checksums. |
| `-PprobeFlight=true` | Run a single QUIC flight probe. Check terrain arrival before entering each chunk; this excludes rendering. |
| `-PprobeActions=true` | Include interaction probes during loading. |

For server CPU and heap samples, enable `enable-jmx-monitoring=true`, restart and
pass `-PprobeServerPid=PID` with the Minecraft process ID from `jcmd -l`. This starts
the local management agent and requests GC before and after the load. Use it only on
a test server. Heap deltas exclude native allocations and direct buffers; they do not
measure peak process memory.
