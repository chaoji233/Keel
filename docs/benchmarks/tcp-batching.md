# Small server writes on Keel TCP

The [batching setting](../configuration.md#connection-settings) helps when
small updates reach the encoder in several flushes close together. The first
flush goes through immediately. A short wait on the next flush can save work
if another update arrives. A single update per tick has nothing to combine.

## Measurement

A Windows x64 loopback probe used JDK 25, Netty 4.1.97, the Keel TCP login
query, TCP recovery enabled and native level-3 Zstd. It checked the order
and contents of every decoded packet. The control disabled
`network.batchSmallWrites` and kept Netty's same-turn flush consolidation.
The first two experiments counted outbound flush calls at the physical
socket pipeline and bytes written to the TCP stream. The
[packet capture](#bidirectional-ipv4-capture) below measures headers and
ACKs separately.

Delivery time runs from submission on the sender to the decoded packet on
the receiver. It includes event-loop scheduling and codec work. A sleeping
daemon thread in the probe emulated a game JVM with fine timer resolution.
Keel itself makes no change to system timer resolution.

## Controlled bursts

Each run started with 32 warm-up ticks. The sender then submitted 24-byte
packets with a fixed packet ID and seeded random payloads every 0.33 ms
within each 50 ms tick. The table shows one off/on pair after the build
finished. Each cell lists the control first.

| Updates per tick | Ticks | Socket flushes | Stream bytes | P95 delivery |
|---|---:|---:|---:|---:|
| 1 | 40 | 40 → 40 | 1,115 → 1,115 | 0.42 → 0.27 ms |
| 2 | 40 | 80 → 80 | 2,237 → 2,237 | 0.23 → 0.21 ms |
| 10 | 100 | 1,000 → 400 | 27,910 → 26,486 | 0.26 → 0.85 ms |
| 15 | 100 | 1,498 → 600 | 41,854 → 39,793 | 0.21 → 0.82 ms |
| 10 submitted together | 40 | 41 → 40 | 10,203 → 10,200 | 0.41 → 0.26 ms |

The 0.75 ms TCP timer traded about 0.6 ms of P95 latency for 60% fewer
flushes in the two dense bursts. P99 went from 0.35 to 1.20 ms for ten
updates and from 0.28 to 1.09 ms for fifteen. With pairs, there was no
saving and the slowest packet took 1.80 ms instead of 0.29 ms. Keel can
wait for another packet before it learns a recurring pair. The requested
timer duration is not a bound on callback latency.

With a health update marked as the last packet of each ten-packet burst,
P95 delivery for that packet was 0.12 ms off and 0.15 ms on (80 ticks).
With a simulated attack at the start of every tick, P95 for all packets
was 0.21 ms off and 0.16 ms on. Both controls show normal scheduling
variation. A separate enabled run without the sleeping thread also produced
400 and 600 flushes for ten and fifteen updates, with P95 of 0.89 and
0.83 ms respectively. Other machines can fail the timer precision check
and skip the extra wait entirely.

## Terrain replay

The probe replayed 1,405 clientbound packets from the first chunk in a
16-second Minecraft 1.21.1 recording. It preserved the recorded flush
boundaries and paced them by timestamp. The replay used play compression
without simulating a terrain cache. The local recording is excluded from
the repository.

| Setting | Socket flushes | Stream bytes | P95 delivery |
|---|---:|---:|---:|
| Off, two runs | 572 each | 2,911,882 each | 2.31–2.71 ms |
| On, three runs | 571, 272, 271 | 2,911,873, 2,910,849, 2,910,851 | 2.44–2.74 ms |

The first enabled run saved one flush. The other two saved about half.
Even in the best case, stream bytes fell by only 0.04% because most of
the data came from large terrain writes. The results give no reliable
estimate of bandwidth savings on a wide-area network.

## Bidirectional IPv4 capture

The follow-up kept the same Keel TCP settings and recorded only the test
connection's headers with Npcap on Windows loopback. It summed IPv4 lengths
in both directions, including standalone ACKs, after warm-up and before
disconnect. All ten captures reported zero drops. TCP payload totals matched
the application stream counters separately in each direction. The receiver
checked each packet against the input in both directions.

| Workload | Off, bytes | On, bytes | Reduction |
|---|---:|---:|---:|
| Three Minecraft 1.21.1 terrain replays | 7,281,074 | 7,254,447 | 0.37% |
| Seven synthetic cases, two runs per setting | 836,675 | 670,579 | 19.85% |
| All captures combined | 8,117,749 | 7,925,026 | 2.37% |

The combined figure weights these specific samples by bytes. It cannot
predict a server's workload. Of 192,723 bytes saved, 186,960 came from
fewer TCP/IP headers, including ACKs. The server-to-client direction alone
fell from 7,738,090 to 7,636,692 bytes (1.31%). Loopback allows large TCP
segments and frequently acknowledges each one. A remote path can have a
different MTU, ACK policy, loss rate and packet timing.

The three recordings contained 1,405, 1,208 and 431 clientbound packets
from the first chunk. Replays used the recorded server flushes and submitted
client packets at their server-side receipt timestamps. Each recording ran
once per setting. The individual reductions were 0.84%, 0.01% and 0.10%.
The first recording accounted for 24,910 of the 26,627 bytes saved.

Synthetic traffic added one 24-byte client upload per 50 ms tick. The
server sent 24-byte updates at 0.33 ms intervals except in the simultaneous
and variable cases. The two runs reversed the order of settings.

| Server updates per tick | Ticks per run | Off, bytes | On, bytes | Reduction |
|---|---:|---:|---:|---:|
| 1 | 40 | 17,110 | 17,070 | 0.23% |
| 2 | 50 | 31,984 | 32,146 | −0.51% |
| 10 | 80 | 187,923 | 110,222 | 41.35% |
| 15 | 60 | 203,619 | 117,584 | 42.25% |
| 10 submitted together | 40 | 35,040 | 34,162 | 2.51% |
| 10 at varying intervals from 0 to 2.1 ms | 80 | 173,237 | 170,713 | 1.46% |
| 10 during simulated attacks | 80 | 187,762 | 188,682 | −0.49% |

In the dense 10- and 15-update cases, P95 delivery rose from 0.16–0.27 ms
to 0.81–0.87 ms. With pairs, P99 rose from 0.29–0.68 ms to 1.52–1.86 ms.
During attacks, P95 stayed within 0.15–0.21 ms. The attack runs had identical
TCP payload totals and data segment counts across settings. The 920-byte
difference came from 23 extra ACKs. Simultaneous writes also showed no
consistent reduction in data segments.

## Event-loop stalls

A separate stress test issued two explicit flushes on a warmed connection,
then deliberately blocked the server's network event loop immediately after
the second flush. With an 8 ms stall the first held update took 8.33 ms
to arrive, compared with 0.19 ms when disabled. With a 15 ms stall it took
15.31 ms, compared with 0.13 ms. The timer detected the late callback and
paused batching. The next four second updates in each case took under
0.16 ms even as the stalls continued. Marking the second packet as a health
update kept it below 0.13 ms in all five 8 ms trials.

This test isolates a possible delay and cannot establish how often it
occurs during play. Servers with frequent network-thread stalls can set
`network.batchSmallWrites=false` in the editor for current and new connections on both transports.
