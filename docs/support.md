# Minecraft versions and network support

[Installation](../README.md#installation) · [Loader versions](#loader-versions) · [简体中文](../README.zh-CN.md#版本与协议支持) · [Configuration](configuration.md) · [Wire protocol](protocol.md)

Match the Minecraft version and loader on each machine. Keel does not
translate between game versions or loaders.

## Support goals

The development branch covers 98 game and loader combinations across
1.7.10, 1.12.2 and the releases from 1.16.5 through 26.4.1. Check the
[loader table](#loader-versions) for your exact game version. For a published
build, check the files attached to its [release](https://github.com/chaoji233/Keel/releases).

## Build validation

The 1.17–1.20 matrix includes 11 Fabric and 10 Forge builds. Forge starts
at 1.17.1 for this series. All 21 builds passed the same Windows loopback
checks as the builds below.

The 1.20.1–26.4.1 matrix includes 25 Fabric, 23 Forge and 25 NeoForge builds.
The [Forge repository](https://files.minecraftforge.net/net/minecraftforge/forge/maven-metadata.json)
lists no 1.20.5 or 1.21.2 release. Each build targets one exact game version,
even when two releases share a protocol number.

The automated checks inspect packaged mixins and loader metadata, compare
injection points with mapped Minecraft classes and apply the Fabric mixins
through Knot without starting a world.

Windows x86-64 loopback tests covered all 94 combinations from 1.17 through
26.4.1 using production JARs on dedicated servers and graphical clients.
Each combination joined over QUIC,
Keel TCP and ordinary TCP with Keel absent from the client. The tests checked
chunk transmission after movement, a return visit with disk cache, and travel
to the Nether and back. The 26.3 NeoForge client required a separate
low-concurrency retry after Windows terminated the graphical client during
parallel runs. Its early loading window was disabled for the retry. The five
combinations tested before the final shared class-loader fix (1.21.4 Forge and
NeoForge, 1.21.5 Fabric, and 26.1 Fabric and Forge) were retested with current
builds. Other native platforms and network conditions were outside this test
run. The [HUD results](#hud-validation) cover only the combinations in that
test run.

## Loader versions

Use 64-bit Java. A dash means there is no build for that loader. For example, a Fabric server on
Minecraft 1.21.1 needs Fabric Loader 0.15.0 or newer and a Keel JAR
ending in `+1.21.1-fabric.jar`.

| Minecraft | Java | Fabric Loader | Forge | NeoForge |
|---|---:|---|---|---|
| 1.7.10 | 8 | — | 10.13.4.1614 | — |
| 1.12.2 | 8 | — | 14.23.5.2864 | — |
| 1.16.5 | 8 | ≥ 0.14.8 | 36.2.42 | — |
| 1.17 | 16 | ≥ 0.15.0 | — | — |
| 1.17.1 | 16 | ≥ 0.15.0 | ≥ 37.1.0, < 38 | — |
| 1.18 | 17 | ≥ 0.15.0 | ≥ 38.0.0, < 39 | — |
| 1.18.1 | 17 | ≥ 0.15.0 | ≥ 39.0.0, < 40 | — |
| 1.18.2 | 17 | ≥ 0.15.0 | ≥ 40.2.9, < 41 | — |
| 1.19 | 17 | ≥ 0.15.0 | ≥ 41.0.1, < 42 | — |
| 1.19.1 | 17 | ≥ 0.15.0 | ≥ 42.0.5, < 43 | — |
| 1.19.2 | 17 | ≥ 0.15.0 | ≥ 43.2.0, < 44 | — |
| 1.19.3 | 17 | ≥ 0.15.0 | ≥ 44.1.0, < 45 | — |
| 1.19.4 | 17 | ≥ 0.15.0 | ≥ 45.0.0, < 46 | — |
| 1.20 | 17 | ≥ 0.15.0 | ≥ 46.0.1, < 47 | — |
| 1.20.1 | 17 | ≥ 0.15.0 | ≥ 47.2.0, < 48 | ≥ 47.1.100, < 48 |
| 1.20.2 | 17 | ≥ 0.15.0 | ≥ 48.0.0, < 49 | ≥ 20.2.86, < 20.3 |
| 1.20.3 | 17 | ≥ 0.15.0 | ≥ 49.0.1, < 50 | ≥ 20.3.1-beta, < 20.4 |
| 1.20.4 | 17 | ≥ 0.15.0 | ≥ 49.0.3, < 50 | ≥ 20.4.167, < 20.5 |
| 1.20.5 | 21 | ≥ 0.15.11 | — | ≥ 20.5.0-beta, < 20.6 |
| 1.20.6 | 21 | ≥ 0.15.11 | ≥ 50.0.0, < 51 | ≥ 20.6.115, < 20.7 |
| 1.21 | 21 | ≥ 0.15.11 | ≥ 51.0.0, < 52 | ≥ 21.0.143, < 21.1 |
| 1.21.1 | 21 | ≥ 0.15.0 | ≥ 52.0.0, < 53 | ≥ 21.1.1, < 21.2 |
| 1.21.2 | 21 | ≥ 0.16.14 | — | ≥ 21.2.0-beta, < 21.3 |
| 1.21.3 | 21 | ≥ 0.16.14 | ≥ 53.0.0, < 54 | ≥ 21.3.56, < 21.4 |
| 1.21.4 | 21 | ≥ 0.16.14 | ≥ 54.0.0, < 55 | ≥ 21.4.121, < 21.5 |
| 1.21.5 | 21 | ≥ 0.16.14 | ≥ 55.0.0, < 56 | ≥ 21.5.74, < 21.6 |
| 1.21.6 | 21 | ≥ 0.16.14 | ≥ 56.0.0, < 57 | ≥ 21.6.20-beta, < 21.7 |
| 1.21.7 | 21 | ≥ 0.16.14 | ≥ 57.0.0, < 58 | ≥ 21.7.0-beta, < 21.8 |
| 1.21.8 | 21 | ≥ 0.16.14 | ≥ 58.0.0, < 59 | ≥ 21.8.9, < 21.9 |
| 1.21.9 | 21 | ≥ 0.16.14 | ≥ 59.0.0, < 60 | ≥ 21.9.0-beta, < 21.10 |
| 1.21.10 | 21 | ≥ 0.16.14 | ≥ 60.0.20, < 61 | ≥ 21.10.63, < 21.11 |
| 1.21.11 | 21 | ≥ 0.16.14 | ≥ 61.0.0, < 62 | ≥ 21.11.42, < 21.12 |
| 26.1 | 25 | ≥ 0.18.4 | ≥ 62.0.0, < 63 | ≥ 26.1.0.1-beta, < 26.1.1 |
| 26.1.1 | 25 | ≥ 0.18.4 | ≥ 63.0.0, < 64 | ≥ 26.1.1.0-beta, < 26.1.2 |
| 26.1.2 | 25 | ≥ 0.18.4 | ≥ 64.0.0, < 65 | ≥ 26.1.2.61-beta, < 26.1.3 |
| 26.2 | 25 | ≥ 0.19.5 | ≥ 65.0.0, < 66 | ≥ 26.2.0.57, < 26.2.1 |
| 26.3 | 25 | ≥ 0.20.0 | ≥ 66.0.0, < 67 | ≥ 26.3.0.76, < 26.3.1 |
| 26.4 | 25 | ≥ 0.20.0 | ≥ 67.0.0, < 68 | ≥ 26.4.0.0-beta, < 26.4.1 |
| 26.4.1 | 25 | ≥ 0.20.0 | ≥ 68.0.0, < 69 | ≥ 26.4.1.0-beta, < 26.4.2 |

## Game protocols

The protocol numbers below identify Minecraft Java Edition versions.
[Keel's wire protocol](protocol.md) is revision 1.

| Minecraft | Protocol | Loaders | Java | Terrain layout | Nearby chunk priority | Batch ACK, pacing and flight deferral |
|---|---:|---|---:|---|---|---|
| 1.7.10 | 5 | Forge | 8 | Anvil, single and bulk chunks including wide GTNH layers | Per-player bulk list | No |
| 1.12.2 | 340 | Forge | 8 | Palettes with inline light | Shared load and send queues | No |
| 1.16.5 | 754 | Fabric, Forge | 8 | Named NBT heightmaps, masked light packets | Newly tracked positions | No |
| 1.17 | 755 | Fabric | 16 | BitSet section mask, separate light packets | Newly tracked positions | No |
| 1.17.1 | 756 | Fabric, Forge | 16 | BitSet section mask, separate light packets | Newly tracked positions | No |
| 1.18 | 757 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.18.1 | 757 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.18.2 | 758 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.19 | 759 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.19.1 | 760 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.19.2 | 760 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.19.3 | 761 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.19.4 | 762 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.20 | 763 | Fabric, Forge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.20.1 | 763 | Fabric, Forge, NeoForge | 17 | Named NBT heightmaps | Newly tracked positions | No |
| 1.20.2 | 764 | Fabric, Forge, NeoForge | 17 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.20.3 | 765 | Fabric, Forge, NeoForge | 17 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.20.4 | 765 | Fabric, Forge, NeoForge | 17 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.20.5 | 766 | Fabric, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.20.6 | 766 | Fabric, Forge, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21 | 767 | Fabric, Forge, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21.1 | 767 | Fabric, Forge, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21.2 | 768 | Fabric, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21.3 | 768 | Fabric, Forge, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21.4 | 769 | Fabric, Forge, NeoForge | 21 | Unnamed NBT heightmaps | Pending batches | Yes |
| 1.21.5 | 770 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.6 | 771 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.7 | 772 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.8 | 772 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.9 | 773 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.10 | 773 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 1.21.11 | 774 | Fabric, Forge, NeoForge | 21 | Numeric heightmaps, fixed-size palettes | Pending batches | Yes |
| 26.1 | 775 | Fabric, Forge, NeoForge | 25 | Fluid counts, 64 biome cells per section | Pending batches | Yes |
| 26.1.1 | 775 | Fabric, Forge, NeoForge | 25 | Fluid counts, 64 biome cells per section | Pending batches | Yes |
| 26.1.2 | 775 | Fabric, Forge, NeoForge | 25 | Fluid counts, 64 biome cells per section | Pending batches | Yes |
| 26.2 | 776 | Fabric, Forge, NeoForge | 25 | Fluid counts, 64 biome cells per section | Pending batches | Yes |
| 26.3 | 777 | Fabric, Forge, NeoForge | 25 | Fluid counts, 64 biome cells per section | Pending batches | Yes |
| 26.4 | 778 | Fabric, Forge, NeoForge | 25 | Fluid counts, 4,096 biome cells per section | Pending batches | Yes |
| 26.4.1 | 779 | Fabric, Forge, NeoForge | 25 | Fluid counts, 4,096 biome cells per section | Pending batches | Yes |

A [release bundle](native-bundles.md#runtime-requirements)
targets 12 native platforms. A local build normally includes just the build host's
library. A missing native library leaves vanilla TCP available.

## Transport features

| Feature | QUIC over UDP | Forge TCP on 1.7.10 and 1.12.2 | Keel TCP from 1.16.5 | Vanilla TCP |
|---|---|---|---|---|
| Negotiation | QUIC and Keel hello | Forge `REGISTER` and Keel hello | Minecraft login query and Keel hello | Minecraft login |
| Compression | Streaming Zstd | Streaming Zstd | Streaming Zstd | Minecraft defaults |
| [Compact uploads and downloads](protocol.md#compact-uplink) | Yes | Yes | Yes | No |
| [Large clientbound packet fragments](protocol.md#clientbound-packet-fragments) | Yes | Yes | Yes | No |
| [Small server write batching](configuration.md#connection-settings) | Netty 4.1 and later | No | Yes | No |
| [Short-outage recovery](architecture.md#session-recovery) | Up to 15 s after loss detection by default | No | Minecraft 1.17 and later, up to 15 s by default | No |
| Terrain reuse, saved snapshots and regional offers | Yes | Yes | Yes | No |
| Entity updates and repeated mod channel headers | Yes | Yes | Yes | No |
| [Sparse block entity and mod updates](protocol.md#sparse-updates) | Yes | Yes | Yes | No |
| [Short score updates](protocol.md#sparse-updates) | Minecraft 1.17 and later | No | Only after switching from QUIC | No |
| Nearby chunk priority | Yes | Yes | Yes | No Keel scheduling |
| Batch pacing and flight prediction | 764–779 | No | 764–779 | No Keel scheduling |
| Adaptive terrain Zstd | Optional | No | No | No |
| [Personal HUD](measurement.md#personal-network-estimates) on a Keel client | Stream and UDP measured, IP estimated | Stream measured, IP estimated | Stream measured, IP estimated | Stream measured, IP estimated, no savings comparison |
| Remote OP table | Hello bit 10 | Hello bit 10 | Hello bit 10 | No |
| Counted by the LAN host or a Keel server | Yes | Yes | Yes | Yes |

Both peers negotiate compact uploads (bit 12), compact downloads (bit 17),
large packet fragments (bit 18), TCP recovery (bit 19) and [automatic transport switching](architecture.md#automatic-transport-switching)
(bit 20, Minecraft 1.17 and later) independently. With bit 21, switching to
TCP can start replay before confirmation. Bit 22 allows the server to
request a switch during play on an Auto session with bits 10 and 20.
Bit 23 permits short score updates when both peers enable play compression
at QUIC login. Older peers can use the features they share. See
[performance features by version](configuration.md#performance-features-by-version)
for the settings that control score updates and chunk scheduling.
Small-write batching is a server scheduling setting.
It requires no new wire format and adds no wait to uploads.

Keep TCP available for ordinary clients and fallback. Forward UDP on the same
port for QUIC unless both peers set a separate `quic.port`. A TCP-only tunnel
can carry Keel TCP if it preserves the byte stream. A proxy that interprets
Minecraft packets may require [vanilla TCP](configuration.md#common-setups).
Protocol 5 ends the QUIC attempt before starting TCP. Other supported clients
can race the two connections after a default 250 ms head start for QUIC.

- **Forge TCP on 5 and 340** uses [Forge registration](protocol.md#forge-tcp-terrain)
  followed by Keel stream hellos. Choose Auto or TCP with `tcp.enabled=true` on the server.
  Missing markers or incompatible windows keep vanilla TCP active.
- **Keel TCP from 1.16.5** uses a [login query](protocol.md#tcp-login-upgrade) before
  vanilla packet compression starts. A missing or declined query leaves vanilla
  TCP active. Protocols 778 and 779 also have a separate login options acknowledgement.
- **Adaptive compression** defaults to off. Both peers must opt in and enable
  terrain caching. The server must use level 3, the default on all builds.
  Through 1.20.1 the sender samples
  queue depth and RTT. Newer builds use the QUIC batch pacer.
- **Batch scheduling** uses Minecraft's existing ACKs. Keel TCP uses write
  pressure and ACK timing. QUIC also uses congestion window, RTT and queued
  bytes. Both can defer distant chunks behind a flying player for up to ten
  ticks. See [scheduling](architecture.md#scheduling) and [settings](configuration.md#server-chunk-scheduling).

## Who sees server totals?

Open the HUD with `F3` + `K`. A LAN host sees the local server table
after publishing the world. A remote operator sees it below the personal table
when both peers agreed to the [traffic feed](protocol.md#operator-traffic-hud).
The server checks its OP list every second. Allowing commands for LAN guests
alone grants no access. The host needs no subscription.

The server table reports stream totals only. The personal table also estimates
IP traffic, so the two savings figures can differ even with just one guest.
The count is **remote Keel sessions / all remote sessions**. A host with one
guest on ordinary TCP sees **0/1**. The local memory connection contributes
no player or bytes. After a guest disconnects, the count falls and the bytes
remain until the server stops. See [measurement rules and transfer costs](measurement.md#operator-traffic).

## HUD validation

Windows x86-64 tests used isolated world copies, local test identities and
loopback sockets. A probe inspected the graphical client's HUD table while the
server console granted and revoked OP. Each pass required the personal table
before authorization, the added server section with OP, and its removal after
revocation. Java 8 builds also required a second authorized snapshot.

| Build | OP on QUIC | OP on Keel TCP | LAN host, Keel guest | LAN host, vanilla TCP guest |
|---|---|---|---|---|
| 1.7.10 Forge | Pass | Pass | Pass | Pass |
| 1.12.2 Forge | Pass | Pass | Pass | Pass |
| 1.16.5 Fabric | Pass | Pass | Pass | Pass |
| 1.16.5 Forge | Pass | Pass | Pass | — |
| 1.20.1 Fabric | Pass | Pass | — | — |
| 1.20.1 Forge | Pass | Pass | — | — |
| 1.20.1 NeoForge | Pass (1) | Pass (1) | — | — |
| 1.21.1 Fabric | Pass | Pass | — | — |
| 1.21.1 Forge | Pass | Pass | — | — |
| 1.21.1 NeoForge | Pass | Pass | — | — |
| 26.2 Fabric | Pass | Pass | — | — |
| 26.3 Fabric | Pass | Pass | — | — |
| 26.4 Fabric | Pass | Pass | — | — |
| 26.4 NeoForge | Pass | Pass | — | — |

A dash means the scenario was outside this test run.

(1) On NeoForge 47.1.106 the early loading window failed twice in FML's memory
display before login. Both transports passed with `earlyWindowControl=false`
in the isolated client. This setting was specific to the test environment.

The LAN test used real integrated servers and separate graphical clients.
It bound a loopback endpoint and set Minecraft's published flag or port in
the test process. It checked a private world, an empty published world, one
guest with traffic in both directions and zero guests with totals retained
after disconnect. This exercised the host display without LAN discovery,
the publication button or an external port mapping.

All four Java 8 clients listed above stayed on the personal table when given OP over
vanilla TCP. On Forge 1.7.10, Forge 1.12.2 and Fabric 1.16.5, clients also
joined older servers that lacked the feed. Both QUIC and Keel TCP kept the
personal table visible without adding a server section.
