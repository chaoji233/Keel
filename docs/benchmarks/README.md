# Network benchmarks

[Keel](../../README.md) · [简体中文摘要](../../README.zh-CN.md#性能实测) · [How to measure your server](../measurement.md)

![Keel on Minecraft 1.21.1. Bidirectional stream traffic fell 96.45% at an ATM10 base. During a return visit at 2 Mbps, P95 ping fell 90.4% and load time fell 65.7%.](highlights.svg)

The chart combines two experiments. The ATM10 bars compare application
stream rates in two live sessions, one per transport. They correspond to
the [HUD's stream table](../measurement.md#live-statistics) and exclude
transport and IP overhead. The 2 Mbps results use a separate Fabric setup
with an 80 ms round trip, a returning Keel client and nine runs per mode.
Each pair starts at zero and uses its own scale.

Historical comparisons include the retired Forge 1.12.1 build. See the
[support table](../support.md#loader-versions) for current builds.

| Question | Measurements | Comparison |
|---|---|---|
| What does a server gain and what does it cost? | [8, 16 and 32 players](multiplayer.md#transport-comparison) | Vanilla, Keel QUIC and Keel TCP traffic, load time, CPU, MSPT and memory |
| How does Keel handle busy ticks? | [32-player scheduler tests](multiplayer.md#concurrent-quic-joins) | QUIC startup with and without simulated tick pressure |
| How responsive is Keel TCP during loading? | [Player actions](#loading-during-player-actions) | Load time and action latency |
| When does TCP batching help? | [Small server writes](tcp-batching.md) | Socket flushes, stream bytes and delivery latency |
| How much data does a modpack send? | [All the Mods 10](#all-the-mods-10) | Vanilla and Keel at an industrial base and in a new world |
| How much do streaming and sparse updates save? | [Forge TCP and update replays](updates.md) | Identical inputs with and without each transform |
| How much do small uploads cost? | [Compact uplink](uplink.md) | Original and compact Keel framing on identical packets |
| How long does terrain processing take, and how much memory does the index use? | [Terrain replay](p16.md#follow-up-on-all-15-targets) | Codec timings and sender dictionary arrays across 15 builds and GTNH |
| What happens when packets drop? | [Linux packet loss tests](#packet-loss-on-linux) | Load time, P95 ping and completion rates for vanilla TCP, Keel TCP and QUIC |
| How does Keel handle poor connections? | [Simulated links](#fabric-1211-simulated-links) and [Java 8 outages](p16.md#java-8-outage-recheck) | Traffic, latency and recovery |
| What happens on older Forge versions? | [GT New Horizons](p16.md#gt-new-horizons-284) and [Java 8 sessions](p16.md#live-java-8-sessions) | Login, terrain reuse and TCP compatibility |

Results describe the builds and workloads tested. The ATM10 flight replay,
earlier base test, entity tests and Java 8 tests predate the terrain and
compact upload changes. The simulated links below use the TCP pacing fix.
Live runs can differ in game activity. Replays hold the packet input fixed.

## All the Mods 10

| Test environment | Details |
|---|---|
| Host | AMD Ryzen 9 9950X, 96 GB RAM, Windows 11 x64 |
| Game | Minecraft Java Edition 1.21.1, All the Mods 10 5.3, NeoForge 21.1.215, Microsoft OpenJDK 21.0.6 |
| Network | One client and a dedicated server on the same PC, loopback, no simulated delay or loss |
| Server | View distance 10, simulation distance 10, vanilla compression threshold 256 bytes |
| Keel | Streaming Zstd level 3, 4 MiB window, terrain and play compression enabled, adaptive compression and public payload caching off |

The live tests count application stream bytes including framing. The flight
replay counts downloads only. Stream totals exclude transport headers,
transport handshakes, acknowledgements and retransmissions. Percentages use
unrounded values. The [personal network estimate](../measurement.md#personal-network-estimates)
in newer builds includes additional costs and can show a different saving.

### Industrial base: two live connections

We retested the mid-game industrial base on 2026-12-29 with Keel commit
`f06bd32`. Both sessions started from copies of the same `chaoji` world
and player state. The player stood at (−409.76, 65.69, −506.09) while the
machines ran. Both endpoints disabled `quic.enabled` and `tcp.enabled` for
vanilla TCP. Keel QUIC used the existing client terrain cache.

Each mode ran once. The client sampled its received and sent stream counters every second.
The first 60 seconds covered login and initial loading. The steady window
ran from 60 to 150 seconds after the client network pipeline became active.

| Direction | Vanilla TCP | Keel QUIC | Bytes saved | Rate reduction |
|---|---:|---:|---:|---:|
| Downlink | 27,303,353 B | 969,417 B | 26,333,936 B | 96.45% |
| Uplink | 9,451 B | 1,310 B | 8,141 B | 86.14% |
| **Both directions** | **27,312,804 B** | **970,727 B** | **26,342,077 B** | **96.45%** |

The combined rate fell from **296.37 to 10.53 KiB/s**. Both clients received
84,604 block entity updates and zero full chunks during the window. Each had
already received 453 full chunks. The server recorded the same update counts.
The endpoints sampled independently. Their combined byte totals differed by
16 B on TCP and 630 B on QUIC.

Uplink traffic varied even while the player stood still. In the first 30 seconds
of the window, vanilla sent 6,887 B and Keel sent 88 B. In the final 60 seconds
(90–150 s), uplink fell from 2,564 B to 1,222 B (52.34%) and combined traffic
fell from 18,265,077 B to 772,078 B (95.77%). Across the 18 five-second intervals,
combined savings ranged from 95.20% to 98.12%, with a median of 95.70%.

The [per-second counters](atm10-5.3-bidirectional.csv) are cumulative from the
client's perspective. Subtract the first row of each run from its last row.
For the combined rate, add the changes in `stream_rx` and `stream_tx` and divide
by the elapsed time (89.999 s on TCP and 90.001 s on QUIC). Savings equal
`100 × (1 − QUIC rate / TCP rate)`. The separate UDP counters include QUIC
overhead. The client received 1,065,965 B and sent 70,021 B of UDP payload
in the same window. Only QUIC has these transport counters.

### Earlier industrial base test: downlink

Both runs started from copies of the same world and player state. The TCP run kept
the entire modpack and disabled `quic.enabled` and `tcp.enabled` on both sides.
The QUIC run used Keel with the player's existing terrain cache. Each mode ran once.
The clock started when the client network pipeline became active, before the world rendered.

| Interval | Vanilla TCP | Keel QUIC | Downlink reduction |
|---|---:|---:|---:|
| Login and initial loading, 0–60 s | 462.24 KiB/s | 121.70 KiB/s | 73.67% |
| Machines running, 60–150 s | 293.77 KiB/s | 8.90 KiB/s | **96.97%** |
| Full interval, 0–150 s | 52.90 MiB | 7.91 MiB | **85.04%** |

Both clients received 453 full chunks in the first minute. In the next 90 seconds,
each received **84,600 block entity updates and zero full chunks**. Those updates
accounted for 85.81% of vanilla downlink bytes. Minecraft compresses each eligible
packet separately. Keel can reuse patterns across successive updates.

#### Five-second intervals

We divided the steady 90 seconds into 18 non-overlapping intervals, matching
each QUIC interval with the same elapsed time in the TCP run. Every interval
contained 4,700 block entity updates on each connection. The measured downlink
reduction ranged from **96.51% to 97.26%**, with a median of **97.03%**.
The full interval used 25.82 MiB on TCP and 0.78 MiB on QUIC, a ratio of about 33:1.

The [in-game screenshot](atm10-hud.jpg) comes from a separate session. Its 97.2%
compares a measured 8.26 KiB/s with an estimated 298 KiB/s. For comparison,
at 95–100 seconds in the instrumented QUIC run, the client also received
8.26 KiB/s. Recompressing those packets individually yielded 294.21 KiB/s
and a 97.19% reduction. The screenshot's cumulative values cover a different duration.

The two runs differed slightly in timing and movement. The TCP player moved up to
6.07 blocks from the starting position at the sampled times. Restricting the analysis
to intervals with matching start and end positions within each run gave 96.96% savings.
The QUIC UDP payload rate was 9.93 KiB/s during steady operation, including QUIC overhead.
We did not collect an equivalent TCP transport counter.

#### Checking the vanilla baseline

A temporary client counter recompressed every received game packet with a fresh
Zlib history, accounting for the login compression transition, threshold and VarInt
headers. In the TCP run, all 91 one-second boundaries from 60 through 150 seconds
matched the measured stream byte count. Applying the same calculation to the QUIC
packets gave **96.99%** steady-state savings and **85.04%** over the full run.

| QUIC interval | Full Zlib calculation | HUD estimate | Baseline error |
|---|---:|---:|---:|
| 0–60 s | 458.69 KiB/s | 622.13 KiB/s | +35.63% |
| 60–150 s | 295.96 KiB/s | 296.61 KiB/s | +0.22% |
| 0–150 s | 361.05 KiB/s | 426.82 KiB/s | +18.22% |

The HUD samples large packets. A burst of dissimilar mod data during login skewed
the cumulative baseline. The headline results use measured TCP and QUIC counters.

**Recalculate from the [cumulative counters](atm10-5.3.csv):** subtract the start row
from the end row for each transport, using zero for the connection start. Divide
`stream_rx` by elapsed seconds for each run, then calculate `100 × (1 − QUIC rate / TCP rate)`.
For example, the steady interval contains 27,073,702 TCP bytes in 90.000 s and
820,481 QUIC bytes in 89.999 s. The `*_rx` columns are bytes; `zlib_rx` and `hud_rx`
are the full and sampled vanilla baselines. `block_zlib_rx` covers block entity updates
alone. Blank cells are inapplicable. The live test saved counters only.

### New world: creative flight replay

A separate 98.103-second session covered about 501 horizontal blocks and 1,224 full
chunk deliveries at 1,154 distinct positions. We replayed the same 202,388 downlink
packets through both encoders and checked every Keel decode byte for byte.

| Interval | Vanilla Zlib model (bytes) | Keel replay (bytes) | Reduction |
|---|---:|---:|---:|
| Initial sync, 0–30 s | 13,030,532 | 7,646,260 | 41.32% |
| Stationary, 30–55 s | 962,001 | 301,540 | 68.65% |
| Flight, 55–80 s | 5,133,884 | 1,948,599 | **62.04%** |
| Flight through disconnect, 55–98.103 s | 8,984,833 | 3,713,309 | 58.67% |
| Entire session | 22,977,366 | 11,661,109 | **49.25%** |

The longer flight window includes the shorter one and 309 later chunk deliveries.
The vanilla model used per-packet Zlib level 6. Keel started with an empty cache,
replayed the recorded flushes and split batches at approximately 256 KiB.
The replay excludes the Keel hello and live event-loop timing. A flush can span a
window boundary. These figures compare encodings of a single recording.

## Fabric 1.21.1: simulated links

**At 2 Mbit/s and 80 ms RTT, a returning QUIC player received 249 chunks
in 1.82 s instead of 5.31 s.** During that load, P95 in-game ping fell from
1,917 to 184 ms. On a first visit, with no disk hits, Keel still reduced
bidirectional stream traffic by 41.2% and loaded the terrain in 3.00 s.

| Load time (ms) | Vanilla | QUIC first | QUIC return | Keel TCP first | Keel TCP return |
|---|---:|---:|---:|---:|---:|
| 2 Mbit/s / 80 ms | 5,313 | 2,996 | 1,822 | 3,079 | 2,010 |
| 5 Mbit/s / 120 ms | 2,267 | 1,732 | 1,654 | 1,624 | 1,611 |
| 20 Mbit/s / 50 ms | 1,485 | 1,425 | 1,572 | 1,473 | 1,435 |
| 100 Mbit/s / 10 ms | 1,419 | 1,416 | 1,530 | 1,419 | 1,467 |

| Play ping P95 (ms) | Vanilla | QUIC first | QUIC return | Keel TCP first | Keel TCP return |
|---|---:|---:|---:|---:|---:|
| 2 Mbit/s / 80 ms | 1,917 | 243 | 184 | 298 | 231 |
| 5 Mbit/s / 120 ms | 714 | 175 | 154 | 177 | 143 |
| 20 Mbit/s / 50 ms | 94 | 69 | 124 | 81 | 78 |
| 100 Mbit/s / 10 ms | 62 | 35 | 42 | 53 | 59 |

| Stream bytes | Vanilla | QUIC first | QUIC return | Keel TCP first | Keel TCP return |
|---|---:|---:|---:|---:|---:|
| 2 Mbit/s / 80 ms | 1,156,009 | 680,176 | 260,546 | 680,809 | 265,690 |
| 5 Mbit/s / 120 ms | 1,154,034 | 678,479 | 260,459 | 678,082 | 265,133 |
| 20 Mbit/s / 50 ms | 1,153,671 | 678,131 | 265,862 | 678,050 | 266,022 |
| 100 Mbit/s / 10 ms | 1,153,969 | 678,069 | 261,441 | 678,003 | 265,205 |

Across all 36 loads per mode, vanilla used 41,544,656 stream bytes.
QUIC used **41.18% less** on first visits and **77.26% less** on returns.
Keel TCP saved 41.17% and 76.98% respectively. The totals include
both directions, login, application framing and any cache manifest.
They exclude transport overhead and retransmissions. Uploads can grow
on a return visit because the client advertises cached terrain. On fast
links, fewer bytes do not always mean a faster load.

### Test setup and raw results

The tables above use the 180 [runs](links-1.21.1.csv) labelled `vanilla`
or `fixed`, with nine runs per connection type, cache state and link.

- Windows x64, Ryzen 9 9950X, JDK 21, Fabric Loader 0.17.3. The vanilla
  group had no Keel on the server. Each group ran a dedicated loopback
  server and a separate headless client. Groups ran concurrently.
  The last measurements overlapped a local build. Small timing differences
  can reflect host scheduling.
- Copies of one pregenerated world, seed 74103, creative player at
  (4048.5, 140, 4096.5), view distance 7, simulation distance 4,
  compression threshold 256. Every run decoded 249 distinct chunks at
  the same coordinates. Live contents varied slightly as the world ticked.
- One warmup per group. Only returning clients persisted terrain across
  logins, starting with that warmup. Each client requested nine chunks
  per tick. Each group cycled through the four links for seeds 11–19.
- [Simulator and probe](../measurement.md#weak-network-simulator).
  Fresh proxy per login, 256 KiB queue per direction, half the base RTT
  as one-way delay, symmetric bandwidth, no added jitter or random loss.
  The proxy exposed only the tested transport. TCP read pacing cannot
  model TCP loss recovery.
- Load time starts at the first player position packet and ends at
  chunk 249. It excludes negotiation and rendering. The probe sent play
  pings every 100 ms and waited for outstanding replies. Tables report
  column medians, including the median of per-run P95s.

### Loading during player actions

At 5 Mbit/s and 120 ms RTT, the Keel TCP probe sent a stop-digging action
every 200 ms while loading 249 chunks. Each row shows three-run medians.

| Visit | Load time | Action ACK P95 | Play ping P95 |
|---|---:|---:|---:|
| First | 4.77 s | 185 ms | 141 ms |
| Return | 4.95 s | 185 ms | 140 ms |

### Client cache replay

Decoding 2,048 exact disk hits took **3.81 ms** and allocated **0.48 MB**
on the decoding thread. The replay excluded disk I/O, stream compression
and rendering.

### Entity and light updates

Two clients watched moving animals and changing light on loopback, one with
`compression.play` enabled and one with it disabled. Four of [six paired trials](play-1.21.1.csv)
matched in packet counts and checksums. Trials 1 and 4 had different entity counts.
The matched trials covered 1,600 ticks, 30,323 entity updates and 1,334 light updates
per setting, with no new chunks. Enabling play compression reduced the QUIC downlink
stream from 306,876 to 237,718 bytes (22.54%) and downlink UDP payload from 379,248
to 309,526 bytes (18.38%). Both clients used Keel throughout this test.

## Packet loss on Linux

**Keel TCP loaded fastest at 0% and 1% configured loss. Keel QUIC loaded
fastest at 3%, 5% and 10% and had the lowest P95 play ping at every setting.**
For example, with no added loss, Keel TCP finished 832 ms before QUIC,
while QUIC kept P95 ping at 415 ms compared with 958 ms for Keel TCP.
At 10% loss, Keel TCP took 20.23–38.66 s across the five runs. QUIC took
9.30–10.54 s. The crossover depends on the link and workload.

![Median time to load 249 chunks, P95 play ping and completed runs at five loss settings. At 3% loss, QUIC reduced load time by 66.2% and P95 ping by 93.6% versus vanilla TCP.](netem.svg)

| Configured loss | Vanilla TCP (s) | Keel TCP (s) | Keel QUIC (s) |
|---|---:|---:|---:|
| 0% | 10.27 | **5.44** | 6.27 |
| 1% | 10.32 | **6.14** | 7.06 |
| 3% | 22.32 | 11.53 | **7.53** |
| 5% | 28.50 (4/5) | 14.19 | **8.54** |
| 10% | — (0/5) | 30.15 | **10.12** |

| Configured loss | Vanilla TCP P95 (ms) | Keel TCP P95 (ms) | Keel QUIC P95 (ms) |
|---|---:|---:|---:|
| 0% | 3,517 | 958 | **415** |
| 1% | 4,003 | 1,253 | **443** |
| 3% | 8,881 | 2,841 | **571** |
| 5% | 12,075 (4/5) | 3,379 | **637** |
| 10% | — (0/5) | 6,812 | **833** |

[All 75 attempts (CSV)](netem-1.21.1.csv) include five runs per mode and
loss setting. Both Keel modes completed all 25 runs each. The vanilla
server logged one timeout at 5% and five at 10%. We kept the failures in
the completion counts and used only completed runs for timing medians.
The chart requires at least three completions per point. The 5% vanilla
figures describe only the four runs that finished.

### How we tested packet loss

- Minecraft 1.21.1, NeoForge 21.1.215, [Keel `b0d2f8d`](https://github.com/chaoji233/Keel/commit/b0d2f8da8bebaea1d1c854bcfaebd15d2e5812b6),
  OpenJDK 21.0.13 on an Ubuntu 26.04 x86-64 VM with 16 vCPUs and 30 GiB RAM.
  Five isolated network namespaces ran concurrently. Each had a dedicated
  server and one headless client at a time. Workers `w0`–`w2` ran vanilla
  networking on NeoForge without Keel. Workers `w3`–`w4` ran Keel TCP and
  QUIC with BBR. Each server warmed up once per supported mode without shaping.
- Every server used a copy of the same pregenerated world (seed `491622603`),
  a stationary creative player at (8.5, 180, 8.5), view distance 7, simulation
  distance 4 and compression threshold 256. Each measured connection used a
  fresh client process without disk reuse. All completed runs decoded 249
  distinct chunks with the same coordinate hash. Live content varied slightly.
- Linux 7.0 applied `tc netem` to both protocols on loopback, with MTU 1500,
  segmentation and receive offloads disabled, and separate queues for traffic
  from and to server port 26570. Each queue held up to 400 packets and added
  90 ms delay with no extra jitter. Rates were 1 Mbit/s down and 256 kbit/s up.
  Unlike the [proxy tests](#fabric-1211-simulated-links), the kernel could
  drop TCP segments and ACKs as well as UDP datagrams.
- Each trial recreated both queues with the indicated random loss probability
  **per direction**. Downlink seeds were 71, 179, 293, 409 and 523. Uplink
  seeds were one higher. Keel TCP and QUIC alternated which went first per
  seed. The same seeds do not imply identical drops, since packet counts
  and timing differ. The CSV includes each queue's sent and dropped counts.
  These include setup traffic and may include a few packets from the
  previous connection closing. One completed QUIC session on `w4` was
  still closing when the next client logged in with the same player name.
- The [chunk load probe](../measurement.md#headless-chunk-load-probe) requested
  nine chunks per tick. The local test harness echoed NeoForge's configuration
  ping (packet 5), allowed 60 s for configuration and 180 s for play, and
  gave QUIC 10 s before TCP fallback. We checked the selected transport.
  The game retained its own keepalive deadlines, including Keel's longer
  reply window during QUIC recovery.
- The timer starts at the first player position packet and stops at chunk 249.
  It excludes connection setup and rendering. The probe sent a play ping
  every 100 ms while loading and drained pending replies. Each P95 entry
  is the median of the individual runs' 95th percentiles. Ping includes
  game processing and queueing. It can exceed the base RTT by several seconds.
- In the CSV, `rx` and `tx` are client stream bytes including login and framing.
  They exclude transport overhead and retransmissions. A timeout leaves
  probe measurements blank. Queue counters cover the whole attempt.

## Java 8: login and teleport

This earlier build had no Forge TCP terrain mode or protocol 5 bulk layers.
[Updated login and teleport results](p16.md#live-java-8-sessions) cover both.

We ran graphical clients and dedicated servers on Windows 11 x64, Java 8u451,
AMD Ryzen 9 9950X and 96 GB RAM. Each loader used independent copies of its
saved world, seed `20261227`, view distance 4 and vanilla compression threshold
256 bytes. The player joined at `(256.5, 63, 256.5)`. Four seconds after joining,
the server issued `tp <player> 32 115 32`, then disconnected the player five
seconds later. Each transport ran once per target on loopback with offline test
identities. Both sides had Keel installed. The vanilla run disabled both enhancements
in the client configuration. The Keel runs used Zstd level 6 with a 1 MiB window,
terrain caching and play compression. Each comparison started with an empty cache.

| Minecraft and loader | Vanilla TCP | QUIC | Reduction | Keel TCP | Reduction |
|---|---:|---:|---:|---:|---:|
| 1.7.10 Forge 10.13.4.1614 | 308,818 | 291,632 | 5.57% | — | — |
| 1.12.1 Forge 14.22.1.2485 | 285,964 | 182,940 | 36.03% | — | — |
| 1.12.2 Forge 14.23.5.2864 | 307,887 | 195,705 | 36.44% | — | — |
| 1.16.5 Fabric 0.17.3 | 559,189 | 314,495 | 43.76% | 311,584 | 44.28% |
| 1.16.5 Forge 36.2.42 | 653,900 | 339,673 | 48.05% | 410,882 | 37.16% |

These are downlink stream bytes from connection to disconnect, including framing
and excluding transport overhead. Client and server totals agreed. Dynamic world
updates and batching can vary across runs. This short route gives no estimate of
long-session savings, CPU cost or performance on a lossy network. A server-list
ping uses a separate connection and is excluded.

We then restarted each QUIC client, rejoined the same endpoint and teleported back
to `(256, 115, 256)`. The return leg covered the route in reverse. Disk references
count verified ranges, including repeated uses of the same range. On 1.7.10 a bulk
packet already contains zlib-compressed data. Keel preserves those bytes, which
limits cold-cache savings but permits exact reuse on subsequent visits.

| Target | Return downlink (bytes) | Disk references | Manifest (bytes before Zstd) |
|---|---:|---:|---:|
| 1.7.10 Forge | 159,679 | 37 | 1,413 |
| 1.12.1 Forge | 104,267 | 288 | 8,965 |
| 1.12.2 Forge | 115,193 | 296 | 9,669 |
| 1.16.5 Fabric | 202,619 | 497 | 16,085 |
| 1.16.5 Forge | 223,918 | 498 | 16,085 |

**Same-packet check.** We also replayed 12,716 recorded clientbound packets from
the five vanilla sessions through the Java transforms with and without terrain
caching. All decoded packets matched their original bytes. Using the recorded
flush boundaries and Zstd level 6, the 1.7.10 cold replay grew from 290,669 to
291,094 bytes with terrain records. This 425-byte cost is the trade-off for
enabling reuse. The other four cold replays used fewer bytes with terrain caching.
The replay excludes login negotiation and has no disk offers.

**Codec memory.** On the same host, after compressing, flushing and decoding a
64 KiB block in streaming mode, Zstd 1.6.0 reported 4,449,809 bytes for the
encoder and 1,537,824 for the decoder (`ZSTD_sizeof_CCtx` and `ZSTD_sizeof_DCtx`).
That is 5.71 MiB per endpoint for the two contexts. It excludes JVM memory, Netty
buffers, QUIC state, replay storage, application buffers and terrain dictionaries.
At the end of the cold QUIC sessions the dictionary held 285 KiB on 1.7.10,
1.41 and 1.53 MiB on 1.12.1 and 1.12.2, and 2.63 MiB on both 1.16.5 loaders.
The dictionary is allocated on demand. Its payload limit per connection is 10 MiB
with retention enabled or 8 MiB without it. Snapshot and index memory are separate.

### Java 8: simulated outage

We ran a separate graphical client session for each of the five targets through
`keel-netsim` on loopback. Both directions used an 8 Mbit/s limit, 25 ms delay,
3 ms jitter and 0.5% configured packet loss. After login the simulator dropped
all UDP traffic for 10 seconds, exceeding the default 8-second QUIC idle timeout.
On all five targets, the client and server both reported resuming the same stream.
`/keel stats` reported one resumption per connection. Each player then received
a teleport and terrain updates without logging in again. These runs test a short
outage with an intact server session. Longer outages and real WAN paths can
produce different results.
