# Architecture

[Configuration](configuration.md) · [Wire protocol](protocol.md) · [Measurements](measurement.md)

The platform layer connects Minecraft's packet handlers and chunk scheduler to
loader-independent Java modules. Rust owns the QUIC transport and stream codec.

```
┌──────────────────────────────────────────────────────────────────────┐
│ platform/      Stonecutter nodes per <minecraft>-<loader>            │
│                entrypoints, mixins and LaunchWrapper hooks           │
├──────────────────────────────────────────────────────────────────────┤
│ java/netty     Netty integration (Java 8, Netty API from Minecraft)  │
│                QuicChannel · FallbackConnector · ConnectionMetrics   │
├──────────────────────────────────────────────────────────────────────┤
│ java/core      config · logging facade · native loader · JNI wrappers│
├──────────────────────── JNI (RegisterNatives) ───────────────────────┤
│ keel-jni       handles, panic guard, log bridge, callbacks           │
│ keel-core      protocol · codec · sans-IO session · QUIC             │
└──────────────────────────────────────────────────────────────────────┘
```

## In-game settings

`ConfigOption` defines the editable schema. Add a key there, wire its runtime
value in `KeelConfig` and add its label and help to the shared language files.
The screens enumerate the visible schema. They do not keep per-version option
lists. See [settings](configuration.md#in-game-settings) for user behavior.

- `ConfigEditor` owns a draft, filter, scope, validation and save state.
  `ConfigService` projects snapshots and applies access rules. `ConfigStore`
  commits one validated revision and preserves restart-only runtime values.
- `ConfigCodec` encodes the same `keel:config_v1` records on Netty 4.0 and 4.1+.
  Keep enum ordinals append-only. A loader adapter handles the custom payload
  envelope. The server looks up the connection's current OP entry for each
  edit. Remote messages cannot write client preferences.
- `ConfigScreen` and `ConfigWidgets` bind that model to the mapped Minecraft
  controls. `LegacyConfigScreen` adapts production names and paged controls
  for Java 8. Its compile-only screen descriptors stay out of the mod JAR.
  Bind new game APIs at these boundaries, keeping editor rules in Java 8.

## Java 8 targets

On Forge 1.7.10 the remote initializer normally publishes a network manager
before Netty binds its channel. A tick in that interval sees a closed connection,
removes it and stops draining login packets. This can happen even after the
transport accepts a connection. Keel defers that insertion until the normal
return from `NetworkManager.channelActive`, after Minecraft has set the channel,
address and handshake state. The original synchronized list still owns the
connection. TCP and QUIC share this path. Local channels and newer versions
keep their original registration order.

Forge 1.7.10 and 1.12.2 use an FML core plugin. On 1.16.5, Fabric and Forge
use production-name mixins. All reuse Minecraft's initializers, loader handshakes
and login ciphers. `LegacyPackets` measures serialized bytes before applying the
negotiated transforms. It scopes snapshots by protocol, virtual host, endpoint,
player name and dimension. `TrackingOrder` sorts the pending per-player list on
1.7.10 and the shared load and delivery queues on 1.12.2. On 1.16.5 it defers
only additions until the current tracking call returns. No packets are held
across ticks. The game has no chunk batch acknowledgements on these versions.
QUIC and streaming TCP on Java 8 default to Zstd level 3 with a 4 MiB window
in each direction. Forge 1.7.10 and 1.12.2 negotiate [terrain and Zstd](protocol.md#forge-tcp-terrain)
during registration. The original splitter delimits encoded batches so that
one read can safely span the last vanilla packet and the first compressed
batch. A second splitter handles inner Minecraft packets. See the
[Java 8 measurements](benchmarks/README.md#java-8-login-and-teleport) for context sizes.

Each player list owns one `ServerTraffic` accumulator. LaunchWrapper injects
the join and tick hooks on protocols 5 and 340. Mixins supply them on
754 and later. The server thread samples remote sessions once a second and
retains closed totals until that server stops. Only an immutable snapshot
crosses to the LAN host's render thread. Remote viewers use the negotiated
[`TrafficFeed`](protocol.md#operator-traffic-hud). The server checks its OP
list directly because some versions treat all LAN guests as command users.
If a legacy permission lookup fails, that viewer receives no totals.

Minecraft supplies Netty. On 4.0.10, `NettyTransport` accounts for writes on
enqueue, drains one buffer at a time and fires the registration event for the
late initializer. `FallbackConnector` releases a pending QUIC channel before
starting TCP because this Netty version cannot clone a bootstrap onto a chosen
event loop. On Netty 4.1, the candidates share an event loop and can race.

## QUIC data path

```
Minecraft packet handlers ↔ chunk cache ↔ play compression ↔ vanilla framing
                          ↔ QuicChannel ↔ NativeSession (streaming zstd)
                          ↔ Minecraft login ciphers when enabled
                          ↔ one bidirectional QUIC stream
```

The QUIC reader takes up to eight ordered fragments that are already available
in one poll. It joins a group of at most 16 KiB in reusable scratch space
before crossing JNI. Single fragments and larger groups go directly to the
listener, one fragment at a time. The reader never waits for a second fragment.
This receive path runs independently of `network.batchSmallWrites`.

### BBR after a path change

Quinn can retain a low minimum RTT from login after the path becomes
slower. Its BBR window can then stay near four datagrams. On all supported
versions, Keel checks for a window below 16 path MTUs and a smoothed RTT
of at least 50 ms and at least four times the minimum. RTT samples must
stay within an 8 ms range.

Each round requires a full window of acknowledged bytes, an ACK for a
packet sent since the round began and at least one RTT. Starting with
the third round, Keel adds one MTU per round to the current BBR window,
up to a combined 16 MTUs. A larger window from BBR is never capped.
Loss, ECN, an MTU change, unstable RTT, a round lasting over three times
the lowest observed RTT or a recovered window clears the extra allowance.
Quinn continues to process every congestion event. This transport check
runs independently of [terrain pacing](#batch-pacing).

### Channel flow control

The channel copies borrowed JNI buffers before returning from native callbacks.
Its Netty event loop serializes session operations and pipeline events, including
manual reads while auto-read is disabled. Transport statistics can be read
concurrently with compression. Closing the connection waits for both writers
and statistics readers before freeing the native handle.

The outbound path has two independent limits per connection. Exceeding either
limit closes the connection.

- **Netty** counts pending writes before Keel compression. On Netty 4.1 and
  later, the server allows 64 MiB so that a large modpack can queue its
  initial sync before the first flush. The client allows 16 MiB. Netty 4.0
  checks a 16 MiB limit on enqueue in both directions.
- **Native transport** allows 16 MiB of queued encoded data per peer,
  charging at least 256 bytes per write until Quinn accepts it.

The QUIC send window limits unacknowledged data to 1 MiB. Once the native
queue reaches 256 KiB of charged writes, the channel marks itself unwritable
and leaves subsequent buffers in Netty. The write that crosses the threshold
can be larger. Once Quinn accepts that batch, a native callback schedules a
retry of already flushed writes on the event loop. No polling is needed.
The packet-based loss threshold is 12 to tolerate reordering under jitter.

On QUIC the server skips the login compression packet, so neither side installs
vanilla zlib. Netty 4.1 and later consolidate up to 32 flushes, draining at read completion,
on the next event-loop task outside reads, on lost writability or on close.

After the first chunk is encoded, [`network.batchSmallWrites`](configuration.md#connection-settings)
can group small server writes across those flushes on Netty 4.1 and later.
The first flush in a burst goes through immediately. Later flushes share a
1.45 ms timer on QUIC or a 0.75 ms timer after switching to TCP.
New arrivals cannot extend its deadline, but scheduling can
delay the callback. After three bursts of the same size, Keel uses the
observed write and batch counts to send earlier.

Recognized player interactions suppress the extra wait for 250 ms. Position
corrections, health updates and recognized damage or velocity updates for the
receiving player also drain earlier flushed writes in order. The timer never
promotes unflushed data. Keel checks timer precision before enabling the
delay and pauses batching after a late timer or repeated unsuccessful waits.

`QuicChannel` gathers flushed writes up to 256 KiB on Netty 4.1 and later,
passing larger buffers individually. Netty 4.0 processes one buffer at a time.
The channel hands encoded frames to the transport
before completing writes. The key exchange write can therefore complete in
cleartext before the login listener enables the ciphers for subsequent frames.

### Adaptive terrain compression

With `compression.adaptive` negotiated, a bandwidth-limited server can send
eligible terrain batches through a [second Zstd history](protocol.md#adaptive-terrain-compression).
On versions with batch acknowledgements the scheduler suppresses this hint during
interactions and sustained tick or ACK pressure. Versions through 1.20.1 sample QUIC
queue depth and RTT at most once per 50 ms during terrain writes. They suppress
the hint during interactions and recovery. `QuicChannel` sets the hint immediately before the native write. The
next write consumes it, even if ineligible, and it expires after 250 ms.

Only writes of 4–512 KiB qualify. If a level-6 encode takes longer than 2 ms,
including context creation and flush, the encoder finishes the write and waits
one second before trying again. Each negotiated connection can use one extra
compressor and decoder with up to 4 MiB of additional history plus workspace.
The histories persist between switches. The encoder shares its scratch buffer
and never queues a batch to test a second encoding.

### Enhanced TCP

`TcpLogin` handles the [login query](protocol.md#tcp-login-upgrade) after
the splitter, before vanilla discards unknown query bodies. Only a client
that sends a login hello arms the handler. The server suspends verification,
not the server thread or the vanilla login timeout. A negative answer keeps
the ordinary compression negotiation intact. When accepted, `TcpStream`
reads after decryption and before splitting; it writes after length framing
and before encryption. The client installs negotiated packet transforms
before delivering the first decoded bytes, even if the server hello and the
first compressed frame arrived together. A channel owns one native session.
Pending write promises follow their compressed batches through Netty's
coalescing queue. The queue drains at 256 KiB or flush. With small-write
batching enabled, the server can hold a flushed prefix for 0.75 ms before
compression, using the same interaction and timer checks as QUIC. Each
additional flush can contribute up to 512 bytes, with at most 4 KiB and
fewer than 16 queued writes eligible for delay. The timer removes only the
bytes covered by the last flush. Backpressure, close and the 256 KiB
encoding threshold release that prefix immediately. TCP_NODELAY stays on.

With Fabric Networking API on 1.17–26.3, the first query tick can enable
zlib before Minecraft verifies login. ServerTick Reforged on Forge 1.19.2
bundles a relocated copy of this API. Keel hooks the matching addon on
each loader to negotiate before this tick. Both login sites share
one result, including a decline. An active Keel session skips the early
compression packet and its callback. If a TCP pipeline already contains
`compress` or `decompress` when the query task runs, it keeps the existing
framing and sends no Keel query. Protocols 778 and 779 use a separate options exchange.

## Play compression

`dev.keel.netty.play` operates between packet serialization and length
framing. The platform supplies the vanilla packet name after recording the
original bytes. `PlayDecoder` reverses one record at a time before Minecraft
sees it. The transforms never wait for another update, combine ticks, alter
tracking distances or call game logic. The Keel hello negotiates this feature
independently of terrain caching on both transports.

Entity history has 256 direct-mapped slots. Slot collisions cost a literal.
Prediction uses the actual previous wire fields, including relative movement
values, with no simulation of client physics. Even entity ID reuse is safe
because prediction depends only on earlier records. The independent light
history holds up to 512 KiB of layer payload per connection. Only standalone
updates enter it. Empty masks, unknown layouts and oversized updates can
pass through without changing either side's state. Both histories are lazy,
event-loop confined and discarded with the logical channel.

For small clientbound `custom_payload` packets, the sender tracks up to 256
distinct byte prefixes. A prefix includes the packet ID, so protocol changes
cannot silently swap the outer packet type. In each 32-sample window the
sender marks channels whose observed successor changed in a 64-bit bitmap.
At least eight marked buckets allow indexing repeated prefixes until the next
decision. Fixed-order traffic tends to compress better without this transform.
The receiver needs only explicitly defined prefixes, not the predictor or a
mod registry. The dictionary is never shared across connections.

On Minecraft 1.17 and later, the server can use the existing sparse history
for 12–95 byte `set_score` packets if both peers negotiate
[short updates](protocol.md#sparse-updates) at QUIC login. The predictor
compares packets of the same size and ID, so a patch can describe changes
to both the score holder and the value. Dense changes fall back to ordinary
stream compression. The client still receives every score in order.

Large public payloads use a separate [opt-in cache](protocol.md#public-payloads).
Each endpoint checks its own channel allowlist. The client can pin up to 128
blocks and advertise their content IDs. Changing the allowlist changes the disk
scope. A full cache keeps its entries until disconnect so that references in
flight stay valid. See [storage and privacy](configuration.md#storage-and-privacy).

## Chunk deduplication

The platform identifies `ClientboundLevelChunkWithLightPacket` by class. The
server records the original bytes and passes the serialized packet to the
cache before length framing. The client restores the packet after length
splitting.
For [protocol 5 terrain layers](protocol.md#protocol-5-bulk-layers) the client
builds a local zlib stream with stored blocks. The Minecraft decoder sees
the same inflated terrain. Client trace bytes may differ from the server's.
A single idle inflation buffer of up to 1,639,680 bytes can be reused by
the next sender. Active senders always have separate buffers.

### Semantic ranges

On 1.17 and 1.17.1, `ChunkLayout` counts the sections in the BitSet,
skips the biome array and reads block palettes. Separate light packets
carry four BitSets and two counted lists of light layers.

From 1.18, `ChunkLayout` scans a view of the combined packet. It skips the heightmap
long arrays and walks the block-state and biome palettes of each vertical
section. It preserves 1.20.1's trailing zero padding. From 1.21.5, the
palette width determines the packed array size. A single-value section can
take just six bytes. Version 26.1 adds a two-byte fluid count. The biome
palette covers 64 cells per section through 26.3 and 4,096 on 26.4 and 26.4.1.
It groups adjacent tiny sections. The platform supplies sky and
block light array counts, allowing the parser to locate the two lists from
the end without interpreting block entities. Each light layer starts a fresh
range. Ranges larger than 4 KiB split locally. A palette growing in one
section therefore leaves later sections aligned. Unknown layouts bypass
the transform before either dictionary changes.

`ChunkEncoder` and `ChunkDecoder` share the [record format](protocol.md#chunk-records).
The channel owns an 8192-slot FIFO limited to 8 MiB of payload per side plus
metadata, or 10 MiB with `chunkCache.retention` negotiated. This retains
serialized ranges, not live chunks or tickets. Unloads, tracking and simulation
are unchanged. Fully reused session ranges can omit lengths and consecutive
IDs. The server indexes candidates by CRC32 and compares exact bytes.
The FIFO grows its slot array from 256 to 8192 entries. Live IDs form a
contiguous interval from the oldest retained ID up to the next insertion,
wrapping from 2,147,483,647 to 1. Range checks replace the full ID array.
Senders keep 2048 bucket heads. Each slot stores a 32-bit key and the
16-bit distance to its predecessor. Distances of 8192 or more can only
refer to evicted slots. Zero ends the chain. Bucket heads reset at ID wrap,
so a link never needs to cross that boundary.
Chains run newest first. A stale ID ends the search because
FIFO eviction invalidates all older entries. A 16-probe limit bounds work
on collisions. A miss sends a literal; receivers need no hash index.
Transport recovery replays missing stream bytes in order, preserving this FIFO.
A new login starts with an empty session dictionary. Reported FIFO bytes
are logical payload per channel, not a count of distinct heap allocations.

### Spatial coding

After both cache lookups miss, `PaletteCodec` can encode the packed
indices of a single 4–7 bit block palette or a 4-bit light layer. The parser records the word
offset only for exact array lengths and unsplit sections. The encoder
samples adjacent indices every eight words. Fewer than five matches,
nonzero padding or less than 25% grid savings including the subheader
keep the literal unchanged. The two-byte prefix on a complete light layer
selects low-nibble-first decoding. Standalone light updates are unaffected.

Rust `codec::grid` models axis and diagonal matches and adapts to changing
local distributions by halving counts. Counts stay below 128, so a small
constant reciprocal table and the high half of a product compute the exact
same split as integer division. The format stays the same.
Light rows can repeat a previous row or predict a level one step from the
brightest neighbour. Java handles
framing and the density check. Each `PaletteCodec` reuses an 8 KiB direct
buffer split into separate input and output halves. One JNI call transforms
the packed grid with fresh stack-local history and counters. A zero result
keeps a literal on encode but rejects the stream on decode. No native handle
or packet buffer is retained across calls. The client restores the
packed words before storing the range or checking the packet CRC. This
keeps session references and on-disk identifiers independent of the
encoder's choice.

### Sparse terrain updates

With `chunkCache.delta=true`, each TCP or QUIC listener shares a bounded
`TerrainHistory` across its channels. Chunk coordinates and range ordinal
select a bucket of eight immutable versions. The 1024 buckets hold at most
32 MiB of payload combined. Bucket replacement is atomic. Concurrent writers,
different dimensions and changes in section layout can cost a prediction.
A candidate still needs an exact session lookup or a matching 128-bit ID
in this connection's manifest. No channel can use another player's tokens.

For a matching position and ordinal, the sender compares every byte of the
serialized range before reusing the immutable array in the channel FIFO.
Only persistent terrain and light qualify, not headers or block entity data.
On a literal miss, the same grid offset also permits reuse of the spatial
encoding. A version publishes the finished array via a volatile reference;
concurrent misses may compute twice but never block one another. The raw
range and any distinct cached encoding must fit together in 4096 bytes.
Otherwise only the raw range is retained. No pooled packet buffer or encoder
is shared. An evicted version's raw bytes can still be held by live FIFOs;
its encoded bytes are not pinned by those FIFOs. Delta selection, heightmaps,
checksums, packet order, stream compression and encryption remain per channel.

After both exact lookups miss, `DeltaCodec` aligns the ends of the old
and new ranges so a longer palette header need not invalidate the packed
grid. It coalesces changes separated by at most four unchanged bytes.
The encoder compares the bounded patch against the selected literal,
including spatial coding. Only a smaller patch is sent. The client copies
the base, applies the runs and inserts the result in the session FIFO.
The original base remains immutable. A server restart or a history eviction
leaves exact lookups and literal coding available. The same whole-packet
CRC and reconstruction budget apply to all formats.

### Cross-login snapshots

After login acknowledgement (on 1.17–1.20.1, when the client receives the play login packet), `ChunkLogin` scopes a client file by game
protocol, requested host and port, resolved endpoint and player identity.
Each dimension has its own snapshot scope.
Changing dimension saves the old selection and discards stale read callbacks.
Queued and active saves share a 16 MiB input payload budget. If the worker
is saturated, the optional save is skipped. No game save files are involved.
`TerrainStore` uses a single worker with a bounded queue. It checks every
entry before advertising the snapshot. Missing, corrupt or unavailable
files give a cold start. A busy worker may skip a load or save. No disk
operation blocks the Netty loop.

The client reads up to 4096 ranges (16 MiB of payload), pins up to
2048 advertised entries and independently selects up to 4096 ranges
for the next login. Only verified records update the selection. Each
saved range carries the last 16×16 chunk
cell where it was observed. The file checksum for each range covers both
cell and data. The disk worker validates the checksum and computes the
content-only ID. Files without location hints are treated as cold caches.

`TerrainSnapshot` waits until a verified chunk is in the same cell as a
saved range or one of its eight neighbors. It advertises only ranges within
two cells on both axes, including an extra ring for travel. Under the
2048-ID upload cap, the trigger area takes precedence over the outer
ring. Within each area the highest-priority ranges win. A late load
checks the most recent cell. The client skips IDs already in the current
dimension's verified selection and sends no empty offers. Exact disk hits
reuse verified digests. Patched ranges are treated as new literals.
Moving into a familiar area can trigger the
offer later. When both peers support regional offers, the first offer reserves
512 slots if distant candidates exist. At most four offers can append within
the same 2048-slot budget. Each advertised index remains fixed until disconnect, including across
transport recovery. Coordinates stay local. Different dimensions or a
changed world can share coordinates, so proximity is only a hint. The
server still looks up each range by content and the client verifies the
reconstructed packet before delivery.

`TerrainSelection` uses CRC32 to select a local hash bucket, then compares
the full bytes of verified ranges. Keys share the immutable literal arrays.
Refreshing a duplicate replaces both key and entry so the old array can
be released. The disk worker computes content IDs for fresh literals only
when merging a previous snapshot. File checksums and advertised IDs still
use SHA-256.

The client estimates how much a range would cost to transmit by
counting distinct buckets for four-byte words in a reusable 1024-bit bitmap.
It counts identical leading words once and keeps any partial word aligned.
It skips ranges with fewer than 16 occupied buckets, such as uniform light.
Each remaining observation ranks by sequence number plus 16 times the
occupied bucket count, capped at 256 buckets. Repeat visits add 512 points
per refresh up to a 2048-point bonus. This favors varied terrain
without permanently pinning stale data. The estimate only affects eviction.
The session dictionary still deduplicates all eligible ranges.
On disconnect the worker fills any remaining slots with unique ranges
from the previous file, taking the highest-ranked entries first. It
atomically replaces the file under `.keel/terrain/` and keeps up to eight
scopes. A process exit before the background write completes may lose
that update. The manifest can reveal which terrain the client has seen. Disable `chunkCache.persistent` on the client
to skip both disk operations and manifest transmission.

### Scheduling

On 1.17–1.20.1, `TrackingOrderMixin` sorts newly tracked positions by distance and
view direction during join and movement. Unloads keep their normal order, and
the server completes all additions before the tracking call returns. That
protocol has no chunk batch ACK. The following batch policies apply to later targets.

`PlayerChunkSenderMixin` changes the comparators used to select pending
Keel chunks. The center and its eight neighbors have strict priority.
At walking speed the view direction discounts squared distance by at most
45%. `ChunkMotion` smooths horizontal position deltas measured on server
ticks. It drops stale samples after a gap, teleport or reversal. Above 0.55
blocks per tick it projects a path up to five chunks ahead using 12 ticks
plus up to eight ticks of RTT. In flight, ACK delay above RTT and pending
work can add six ticks within the five-chunk cap. `ChunkPriority` ranks distance to that segment
with a small cost for travel along it. The server only reorders pending
chunks inside the existing view distance. It never forces terrain generation.
Every eighth selection from an oversubscribed queue uses
vanilla distance. Backpressure and recovery pause new batches.

#### Flight deferral

After two consecutive airborne flight steps of at least two horizontal blocks
per tick, the server may defer recently queued chunks behind the player. A turn
over 30 degrees, slowdown, steep descent, tick gap, teleport-sized step, landing
or dimension change clears the flight history. Looking sideways does not change
the motion estimate.

Only candidates outside the central 7×7 that would leave the tracking view
after advancing one or two chunks qualify. The filter uses Minecraft's tracking
view and skips batches with an unknown or mismatched center. It runs before
selection on both full and constrained batches. Minecraft retains ownership
of the pending set and removes chunks that leave the view.

The sender tracks 256 positions in 3 KiB of primitive arrays. A collision makes
the displaced chunk eligible. Duplicate marks never extend the delay. At ten
ticks the chunk competes normally; actual delivery still depends on readiness,
quota and backpressure. A player looking back may see distant gaps.

#### Unload retries on 1.21 and 1.21.1

While generation holds a chunk, a completed save future can immediately
enqueue another unload attempt. Repeatedly running the same callbacks can
consume the rest of the tick. For 40 ticks after a Keel tracking request,
`ChunkMapMixin` limits the optional queue drain in that level to the queue
size observed at the start of the pass. Callbacks added during the pass
stay queued in order. The game still handles the mandatory backlog, save
checks and explicit save-all calls. This runs only with `chunks.prioritize`.
Later versions changed the retry condition.

#### Batch pacing

On 1.20.2 and later, a client that negotiated the chunk cache can adjust
the requested chunks per tick in Minecraft's batch ACK. This works on
QUIC and Keel TCP independently of the server's `chunks.prioritize` setting.
The server still applies its own limits to the request.

`ChunkBatchDemand` estimates receive time per chunk from the interval
between batch markers. Restoration on the Netty thread can overlap game
work. For intervals up to 14 ms, the client discounts measured restoration
time by at most half the interval. Both markers must run on the decoder's
event loop and the decoded record count must match the batch size.
Network waits still count in full. For three consecutive batches the
resulting cost per chunk must be below 7 ms divided by the vanilla request.
For the first qualifying streak, the first fast batch seeds the estimate
so that it excludes one-time login costs. Later streaks start from the
vanilla cost estimate to retain the effect of recent stalls. Each update
gives the new sample 25% weight and the estimate never falls below the
latest sample. The client can then request up to twice the vanilla rate,
capped at 20 chunks per tick. A sample at or above the cost threshold,
an invalid sample or a vanilla rate of at least 20 restores vanilla
feedback immediately and restarts the three-batch check.

On a revisit the client can raise the ordinary request cap after three
consecutive fast batches that each take at most 7 ms and consist entirely
of exact session references. The 7 ms check uses the full interval and
requires the same event-loop and record-count checks.
The additional request is bounded by the measured cost, 24 chunks per
tick, three times the vanilla request and twice the latest batch size.
Any literal, patch, disk reference or count mismatch ends this extra
allowance. Server limits still apply.

`BatchFeedback` tracks the last 16 batch starts. Pressure builds when mean
tick time reaches 45 ms or batches are outstanding and the smoothed ACK
time exceeds the threshold. The pressure counter rises by one per busy tick,
falls by two per clear tick and resets after a scheduling gap. At three it
caps batches at eight chunks and at six it caps them at four. During
interactions, pressure caps batches at two. The sender suppresses adaptive
high compression during sustained pressure or interactions.

QUIC allows 100 ms above the minimum path RTT. When BBR learns a new
terrain baseline as described below, the batch ACK timer uses that
baseline with the same 100 ms margin. Keel TCP estimates the
unloaded round trip from the login query, capped at 350 ms so that even
a slow login leaves room below the 500 ms ACK sample ceiling. During
ordinary loading it allows 100 ms above this estimate. Once the four-chunk
cap applies, the margin falls to 20 ms until the queue drains. The threshold
never drops below 100 ms. Missing query timing retains the 100 ms threshold.

During [TCP interactions](benchmarks/README.md#loading-during-player-actions),
the threshold starts at 100 ms. If login RTT and minimum batch ACK both
reach 125 ms, three consecutive ACKs within 25 ms of the minimum raise
the threshold to `min(login RTT + 50 ms, minimum ACK + 25 ms)`. While
batches are outstanding, this allows up to three chunks per batch.
A slower ACK or idle sender resets the streak.

`ChunkPacer` caps vanilla's selection count before pending chunks are
removed. It estimates bytes per tick as the current congestion window
times 50 ms divided by smoothed RTT. Dividing by the estimated encoded
chunk size and rounding up gives the window-based limit. The size
estimate starts at 3 KiB for BBR and 6 KiB otherwise. Each new sample
gets 25% weight. The estimate uses the stream byte delta over the
following tick, including concurrent traffic. Samples are clamped to 512 B–64 KiB per chunk. Idle
gaps and ticks without new stream bytes do not update the estimate.

Serverbound attacks, interactions, player actions, item use and container clicks
start a per-player hold (`chunks.interactionAware=true`, `chunks.interactionHoldMillis=500`,
range 50-3000 ms). On QUIC, during the hold or when the native send queue is nonempty,
limit new terrain to a soft serialization target (`chunks.targetQueueMillis=40`,
range 10-200 ms). Use smoothed outgoing UDP bytes per tick capped by the
window estimate, allowing a probe on clear paths to avoid self-throttling.
Subtract charged native writes still waiting for Quinn; this does not measure
the router queue or all bytes in flight. Above the delay target during the hold,
reduce the grant by a further quarter. Round up to whole chunks, allow an
oversized chunk when the queue clears and never bypass existing limits.

BBR can grow its probing window well beyond a tick's worth of useful
capacity. For BBR only, `TerrainBudget` adds a second limit per player.
It starts at 12 KiB per tick. A first login with a base RTT of up to
60 ms and less than 10 ms excess delay starts at 32 KiB per tick.
The budget charges the measured stream delta after each batch. The server
rounds **down** to whole chunks here. A shortfall can defer a batch. At
most one estimated chunk of credit or debt carries over. A scheduling gap
clears this balance and normally resets the rate to 12 KiB per tick.

After a batch of at least two chunks averages at most 256 stream bytes
per chunk, BBR can try a lower cost for the next tick's terrain budget.
It halves the smoothed cost with a 512 B floor. This helps when small
revisit references follow large literals. The batch must drain by the
next tick with UDP progress, no native backlog or interaction hold,
RTT at most 5 ms and mean tick time below 35 ms. The smoothed estimate
and congestion window calculation stay unchanged.

During [steady flight](#flight-deferral), adjacent strips of terrain may
arrive 2–8 ticks apart. Keeping the previous rate up to 32 KiB per tick
can reduce repeated mesh builds as neighboring chunks arrive. Both ends
of the gap must show UDP progress, no outstanding batch or native backlog,
smoothed RTT at most 5 ms and average tick time below 35 ms. The earlier
observation must also follow an active tick with actual stream output.
Interaction holds, cooldown and a learned RTT baseline prevent reuse.

The local refill rate ranges from 2 to 512 KiB per tick. Smoothed RTT minus
minimum RTT approximates extra delay, including jitter and serialization.
On a variable path the minimum can be a brief trough. The local budget
discounts the largest recent fall from a decaying RTT peak, capped at
one third of the minimum RTT or 50 ms, whichever is smaller. Both the
peak and the allowance decay by 1 ms per tick and reset after a scheduling gap.
Repeated small falls do not add up. This jitter discount applies only to
the local budget.

QUIC can retain a low minimum RTT after a route change. On 1.20.2 and
later, the server's BBR terrain scheduler can learn a higher baseline
once per continuous run of scheduled ticks. All three conditions must hold.

- Smoothed RTT is at least twice the path minimum and exceeds it by more
  than 45 ms. Its range stays within 8 ms as the rate falls to 6 KiB per
  tick or less.
- At least six samples cover at least three times the highest smoothed RTT
  in the range, counting 50 ms per sample. A sample requires stream and
  UDP progress and a batch acknowledgement. Ticks spent waiting for ACKs
  check the range without adding samples.
- There is no interaction hold or native send backlog. Either one resets
  an observation still in progress.

The local and shared terrain budgets and the batch ACK timer use the
lowest smoothed RTT in that range as their baseline. Once learned, it can
only fall. An interaction hold or native backlog temporarily restores the
path minimum for all three checks. A scheduling gap clears the learned
baseline entirely.
While a learned baseline exists, the local rate can grow by at most 25%
per tick. The congestion window still caps every grant.

A steady external queue can resemble a route change. The maximum number
of outstanding batches still uses the original path minimum. Interaction
pacing and the pacer's bandwidth estimate also use the original path
statistics. The learned baseline never changes Quinn's RTT samples.

Below 30 ms of adjusted delay the rate can grow when a batch used at least
70% of its budget. On the original baseline, the normal increase is 100%
below 10 ms, 10% below 18 ms and 3.5% otherwise, using delay before the
jitter discount. Above 45 ms of adjusted delay the rate falls, with a
larger cut above 75 ms. After a cut the scheduler waits one smoothed RTT
for feedback.

On a short path, serializing a batch can account for most of the extra
delay. If the batch drains before the next tick, the server can try 125%
of the smaller of the previous rate and the bytes used, capped at 32 KiB
per tick. It keeps the larger of this and the normal increase. This
requires UDP progress, no outstanding batches, no native backlog or
interaction hold, and no learned baseline. The minimum RTT must be at
most 5 ms, smoothed RTT below 25 ms and mean tick time below 35 ms.
The same growth conditions, cooldown and shared budget still apply.

Vanilla acknowledges whole batches. To limit the queue in front of
interactive traffic, Keel defers new batches at the minimum observed RTT
in ticks rounded up plus two ticks for client and server scheduling.
Vanilla's own lower limits still apply. The server keeps vanilla packet
order, acknowledgements and batch boundaries. Set `chunks.prioritize=false`
on the server to disable both pacing and ranking. Vanilla TCP is unaffected.
Keel TCP ranks chunks and respects Netty backpressure. Without QUIC path
statistics it measures the first batch ACK after the queue drains and caps
outstanding batches at `clamp(1 + floor(elapsed_ms / 50), 3, 10)`. This
includes client and tick processing, not just network RTT. Vanilla's own
batch limits always apply.

During the interaction hold, `TcpChunkPacer` leaves the first
`clamp(1 + floor(login_query_ms / 50), 1, 10)` outstanding batches alone.
The query is an unloaded round-trip estimate, not a live bandwidth sample.
At that depth the next two grants are capped at six and five chunks by
default, then the sender waits for an ACK. The smaller grant is
`ceil(chunks.targetQueueMillis / 8)` using a nominal 2 KiB per chunk at
2 Mbit/s. The first gets one extra chunk for tick alignment. Neither grant
can bypass the existing ACK window, backpressure or vanilla quota. Expiry
restores the ordinary window without catch-up credit or packet reordering.

#### Shared BBR scheduling

Each server connection listener owns a `TerrainPool`. The server tick
clock aligns players who joined at different times. Writable BBR senders
with pending terrain and valid path stats contribute one sample per tick,
including ticks deferred by batch acknowledgements. The pool stores
only counters and rate estimates. Work per sample and memory per server
are constant. An idle tick or fewer than two senders in the previous
tick restores individual pacing.

The next tick divides the aggregate refill by the previous sender count.
The estimate starts at 6 KiB per sender and is bounded to 1–512 KiB
per sender per tick. Every sender sees the same base share regardless of
iteration order. Each keeps its own fractional credit and encoded cost,
so an expensive chunk can accumulate several ticks of credit. Changes
in membership redistribute the aggregate without a per-player queue.

A sender can keep its local refill up to 32 KiB per tick while the
shared estimate grows. This requires RTT at most 5 ms and server mean
tick time below 35 ms, both on the current sample and on every sample
from the previous tick. A busy tick or slower path removes the floor
immediately for that sender and for the whole group on the next tick.
Backoff also disables the floor. The pool still accounts for actual
bytes sent. The server reads the same tick average for this decision
and for the existing batch pressure check.

The pool estimates pressure from the mean excess RTT, clipping each
sample at 60 ms. Above 32 ms it reduces the aggregate if fewer than
half the paths have under 15 ms excess delay. It waits three ticks
after a cut. Below 22 ms or when at least half the paths are clear,
using over 55% of the budget permits growth. A path above 60 ms also
caps its refill at its local rate. Congestion windows, vanilla quotas
and outstanding batch limits still apply. This is a heuristic for
shared egress. It cannot identify which routes actually share a queue.

## Connection setup

**Server.** After TCP bind, the mod uses the actual bound address and port to open
a QUIC endpoint. Each accepted stream uses the TCP bootstrap's child event loop
group and channel initializer. A valid Keel hello is required before creating
a game connection. Stopping the listener closes its QUIC endpoints too.

**NeoForge dedicated server discovery.** A LAN announcement contains a port;
the client takes the host address from the UDP sender. For a loopback-bound
game port, the dedicated server binds its announcement socket to that same
loopback address and sends directly to the local detector on UDP 4445. This
keeps the room visible on the host without advertising an unreachable network
interface to other machines. NeoForge still controls whether to announce.
Other bindings and integrated servers keep their normal multicast behavior.

**Client.** The client sends its Keel hello immediately. The combined QUIC and
Keel handshake has a deadline of `connect.quicTimeoutMillis` (default 1500 ms).
In Auto mode on Netty 4.1 and later, the client starts TCP with a temporary handler after
`connect.tcpDelayMillis` (default 250 ms) or immediately on QUIC failure. Both candidates use
one event loop. TCP can claim the game initializer at channel activation and
QUIC can claim it after validating the Keel reply. The winner closes the
other channel before Minecraft starts. Cancellation closes both candidates.
A TCP failure leaves a pending QUIC attempt alive until its own deadline.

### Automatic transport switching

On modern builds, `network.protocol=auto` can negotiate [bit 20](protocol.md#transport-switching)
when both peers enable recovery and the server accepts Keel TCP.
`QuicChannel` continues to own the game pipeline, ciphers, codec and event loop.
`TcpGameRoute` retains up to 2 MiB of additional outgoing stream history
per endpoint for cross-transport replay. The normal QUIC stream has no
additional per-packet fields. Each peer sends one certificate fingerprint
at setup. No standby TCP connection is maintained while QUIC is healthy.

The client evaluates QUIC quality once a second. For download detection,
it estimates the number of large reads from the byte count of each
callback, since one callback can contain several QUIC fragments.
Five consecutive samples with high RTT, growing delay during a
sustained download, a large send queue
or substantial recent loss can trigger a TCP test. When game data stops
arriving, the client also checks existing UDP counters every 250 ms.
Two or more intervals with outgoing traffic and no incoming bytes for
five RTTs (bounded to 1–5 seconds) indicate a possible outage. The client
tries the original TCP address even if UDP uses a different port. Failed
probes are normally spaced at least 30 seconds apart, or two seconds
during an outage.

The client prepares TLS off the game event loop. After mutual authentication
it checks whether a suspected outage or QUIC recovery is still in progress.
If so, it can request a handoff immediately. Otherwise, normal quality tests
require three replies. For a latency improvement, every reply must beat
QUIC and the median must improve by at least 30% and 15 ms.

During a sustained download, the reference RTT is the median of five
QUIC samples. Each TCP reply carries 4 KiB. Timing the last two together
also allows a switch for over 1.5 times the recent delivery rate, provided
the slowest reply exceeds the reference by at most 20% and 10 ms and
exceeds the latest sample by at most 15 ms. A failed test leaves QUIC active.
These measurements cannot identify ISP policies or predict future performance.

The client keeps reading QUIC until TCP confirms the handoff. With
[bit 21](protocol.md#transport-switching), the final probe reply lets
the client start sending game data on TCP without waiting for confirmation.

On TCP the existing QUIC path can still exchange keepalives or recover.
After at least 120 seconds on TCP and ten healthy samples, a round trip
on that path must confirm recovery before moving game traffic back.
The client defers a return within 500 ms of actions such as attacks,
item use and inventory clicks. TCP stays active until QUIC accepts the return.
A download-related switch also checks a 4 KiB reply. If the original QUIC
session expires, TCP continues for the rest of the login. A fresh TCP login
does not initiate a QUIC upgrade. Both modes respect the game's own deadlines.

Server permission changes use a negotiated [control record](protocol.md#operator-traffic-hud)
on the active game stream. When only TCP is allowed, the client probes the
original TCP address and can switch after authenticated replies regardless
of relative latency. Failed attempts retry after 30 seconds. When only QUIC
is allowed, the client checks the standby path immediately and then every
five seconds while still on TCP. A reply within one second and a quiet
interaction window permit the existing return handshake. Neither operation
changes the session keys, framing, login state or recovery deadlines.

## Short outages and route changes

The transport requests a QUIC keepalive after 500 ms of inactivity. This can
elicit an acknowledgement sooner after an outage. Keepalives contribute to
[UDP payload and IP traffic](measurement.md#personal-network-estimates) even
when the game stream is idle. The transport idle timeout is 8 s. The keepalive
interval places no upper bound on the probe timeout.

Once per second an established client asks the OS for the source IP it would
use to reach the server. The temporary UDP socket sends no packets. A source
IP change or return of a previously unavailable route triggers endpoint
rebinding with a fresh ephemeral port. The server allows QUIC path validation
and migration. The same stream, compression history and login state survive.
The native peer address follows the path. Minecraft retains the login address.

The server address and IP family remain fixed. A switch that preserves the
source IP without a sampled outage may rely on ordinary routing and NAT
rebinding. Migration cannot restore an already closed session.

## TCP congestion control

[The shared controller preference](configuration.md#connection-settings)
applies only after the peer accepts Keel framing. `TcpStream` and
`ForgeStream` use the same per-socket helper. It looks up Netty's optional
`RawUnixChannelOption` once, checks the current Linux `TCP_CONGESTION`
value and avoids resetting an active controller when it already matches.
A rejected option leaves transport negotiation intact. A resumable
`TcpGameChannel` retains the preference and applies it to each authenticated
replacement socket before replay. No part of this runs on the per-packet path.

## Session recovery

### Keel TCP

On Minecraft 1.17 and later, `TcpGameChannel` keeps the Minecraft pipeline,
login ciphers and compression state on their original event loop. The
listener distinguishes a [replacement preface](protocol.md#tcp-recovery)
from a new Minecraft handshake before initializing the game. Only a
negotiated connection retains a replay history. Each endpoint stores the
last 2 MiB of outgoing bytes in lazily allocated pages. A reconnect
requires the requested byte offset to be in that window.

An I/O interruption starts a local deadline, 15 seconds by default.
The client also checks for 19 seconds without inbound data while reads
are enabled. Existing Minecraft traffic supplies this signal without
extra heartbeat packets. The client retries on the original TCP address
with a delay increasing from 250 ms to 1 second between failures.
During recovery the game channel reports backpressure. A clean FIN,
explicit close or listener shutdown ends the session. No recovery
attempt opens another Minecraft login.

The first socket continues to use Minecraft's normal login security.
Each side pins the peer's ephemeral certificate during the original
exchange. This provides continuity with that connection, including its
trust limitations on offline servers. Replacement sockets use mutual
TLS 1.3 throughout. TLS handshake bytes, replay and subsequent TLS
records add traffic after an interruption. A normal uninterrupted
connection carries no extra per-packet recovery fields.

### QUIC

The Java channel owns the game pipeline, ciphers and streaming codec for the
entire login. The Rust handle owns the outbound queue and publishes statistics.
Both survive loss of a physical QUIC connection. The native task that called
the original listener remains the sole owner of both byte offsets.

```text
                       route change
                     ┌──────────────┐
                     ▼              │
fresh login ─────► active ──────────┘
                     │  ▲
      timeout/reset  │  │ authenticated replacement + replay
                     ▼  │
                  recovering ──────► closed
                       deadline, cancellation or listener shutdown
```

The recovery implementation lives under
[`quic/recovery`](../native/crates/keel-core/src/quic/recovery).

| Module | Responsibility |
| --- | --- |
| `dial.rs` | Client retry budget, backoff and reply verification |
| `accept.rs` | Admission and exclusive handoff to the original task |
| `registry.rs` | Per-listener lookup, generation checks, bounded mailbox and cleanup |
| `auth.rs` | TLS exporter labels, directional proofs and verification |
| `stream.rs` | Delivery cursor, pending write and permit ownership |
| `history.rs` | Bounded byte history and replay position validation |

**Lifetime.** After an idle timeout or stateless reset, an established session
can wait for 15 s by default. Each client attempt has a 2 s budget. Backoff starts at
250 ms and doubles up to 1 s. A valid handoff can arrive before the server
detects the outage. New attempts share the same deadline until confirmation.
Voluntary close, FIN, explicit application close and protocol failures are
terminal. The registry is in memory and scoped to one listening endpoint.

**Limits.** Each sending side keeps up to 2 MiB of recent stream bytes in
addition to its normal send queue. Cumulative progress reports release confirmed
bytes and allow large allocations to shrink after bursts. Setting
`network.resumeGraceSeconds=0` skips replay storage locally. Each endpoint enforces
its own deadline. New writes during an outage remain subject
to the existing pressure and memory limits. If the requested offset is outside
the retained range, the session cannot continue. No replacement starts a new
Minecraft login or falls back to TCP.

The server keeps the 15 s challenge cadence and allows 30 s for an outstanding
keepalive reply on QUIC and resumable Keel TCP. Minecraft's read and login
deadlines remain independent, so the grace period is an upper bound. Players
remain in the world while suspended and can still take damage.

## Native library

Keel bundles QUIC and Zstd in one library to avoid dependency clashes with
other mods. The JVM selects the library by operating system and architecture.

The JNI layer registers its natives explicitly and caches every class and method ID in
`JNI_OnLoad`. Callbacks from I/O threads therefore never touch a class loader, which
matters under mod loaders. Panics become `NativeException`s. If the library fails
to load, Minecraft can still use vanilla TCP.

## Repository layout

| Path | Contents |
|------|----------|
| `native/crates/keel-core` | Wire protocol, codec, sans-IO session, QUIC transport |
| `native/crates/keel-jni`  | JNI bindings (`cdylib`) |
| `native/crates/keel-tools` | Weak-network simulator, trace reader and benchmark (not shipped in the mod) |
| `native/build.gradle.kts`    | Builds JNI libraries and packs [per-CPU archives](native-bundles.md) under `natives/keel/` |
| `java/core`                  | Loader-independent runtime, Java 8 |
| `java/netty`                 | Netty integration, Java 8 |
| `platform/modern`            | Fabric, Forge and NeoForge entrypoints, mixins and resources |
| `platform/legacy`            | Java 8 Forge and Fabric entrypoints, LaunchWrapper transformers and 1.16.5 mixins |
| `build-logic`                | Gradle convention plugins |
