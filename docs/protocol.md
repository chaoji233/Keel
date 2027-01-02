# Keel wire protocol (revision 1)

Keel carries one ordered byte stream over QUIC (ALPN `keel/1`) or an
upgraded Minecraft TCP connection. Forge TCP on protocols 5 and 340
uses a [separate negotiation](#forge-tcp-terrain) within Minecraft framing.
See [version and transport support](support.md). Stream framing lives in `keel-core/src/protocol`.
QUIC handoff lives in `keel-core/src/quic/recovery` and [TCP recovery](#tcp-recovery)
in the Netty module.

All integers are big-endian unless noted otherwise. `VarInt` uses Minecraft's
encoding (unsigned LEB128, at most 5 bytes).

## QUIC stream preface

Each physical connection carries one client-opened bidirectional stream.
A new session starts with one zero byte followed by the original Keel hello.
A replacement uses the following exchange before resuming game bytes.

```text
client → server    0x01 | id[16] | request:Proof
server → client    reply:Proof
client → server    0x02
Proof := generation:u64 | received:u64 | tag[32]
```

All exporter contexts are empty. The original TLS channel supplies the
16-byte ID (`EXPORTER-Keel-v1-session-id`) and a 32-byte key
(`EXPORTER-Keel-v1-session-key`). The replacement TLS channel supplies the
32-byte binding (`EXPORTER-Keel-v1-replacement`). Both sides compute
`HMAC-SHA256(key, role || binding || generation || received)` with role byte
1 for requests and 2 for replies. The key stays in memory. Generation starts
at 1 and increases for each new attempt. The reply echoes the request generation.

The server authenticates the request and checks freshness before routing it
to the original session. The client verifies the reply before confirming.
An abandoned attempt cannot deliver game bytes. Each endpoint resumes sending
at the received offset advertised by the other endpoint. Prefaces and proofs
are excluded from offsets. Only contiguous bytes handed to the listener count.
The sender replays the missing suffix of the already encoded stream, then the
pending write and queued writes. No new hello, compression reset or cipher
reset occurs. The replay window is 2 MiB per direction.

### Optional progress reports

After delivering at least another 64 KiB on a path, a receiver may send
a QUIC DATAGRAM containing the cumulative logical receive offset as one
big-endian unsigned 64-bit integer. This permits early release of the
confirmed prefix. Ignore other lengths and offsets outside the retained
range. Reports are scoped to the current physical connection. They never
advance a receive cursor or replace the authenticated resume exchange.
Lost reports delay reclamation until a later report or window eviction.

## TCP login upgrade

TCP starts as vanilla, including authentication and any login encryption.
Protocols 5 and 340 lack login queries and use Forge registration instead.
On protocols 754 and 763–779 the server asks once during login verification,
before enabling vanilla zlib. Both packets below have ordinary Minecraft
length prefixes. `cb a5 02` is the encoded transaction VarInt.

```text
query   := 04 | cb a5 02 | 08 | "keel:tcp" | window_log:u8 | max_peer_window_log:u8
decline := 02 | cb a5 02 | 00
accept  := 02 | cb a5 02 | 01 | ClientHello (15 bytes, no extensions)
```

NeoForge 1.20.2 and 1.20.3 require an index and a repeated channel identifier
at the start of an unknown query payload. Their servers insert
`00 | 08 | "keel:tcp"` immediately before the two window bytes. Keel clients
recognize both forms. Other loaders and versions use the query shown above.

An absent query or a negative answer leaves vanilla framing intact. A Keel
client declines incompatible windows before switching. A positive answer is
the final vanilla frame. The server replies with the unframed ServerHello,
then Keel frames containing ordinary length-prefixed packets. Do not send
the vanilla compression threshold or install zlib on this path. Login ciphers
stay outside the Keel codec throughout. After switching, malformed records
close the connection; never reinterpret them as vanilla data. No QUIC
preface, adaptive level or UDP metrics apply to TCP.

Protocols 778 and 779 announce compression separately from applying the login options.
An active Keel session suppresses both the threshold and the compression flag.
The encryption flag follows Minecraft's normal exchange: the client enables
inbound encryption, sends the options acknowledgement, then enables outbound
encryption. A declining peer retains Minecraft's normal compression settings.

### TCP recovery

With bit 19 negotiated, each direction starts the inner framed stream with
a 37-byte body containing VarInt `-6` followed by the 32-byte SHA-256
fingerprint of a fresh DER certificate for this login. The endpoints
retain the corresponding private keys locally. The usual Minecraft
encryption settings apply to this exchange.

A new socket starts with `00 4b 52 31` and the server fingerprint for
listener-local routing. Both sides must complete TLS 1.3 with the exact
peer certificate pinned during login. Inside TLS, the client sends a
positive, increasing attempt number and its received byte count. The
server echoes that number and sends its own received byte count. Each
value is an eight-byte big-endian nonnegative integer. Cursors count the
original TCP byte stream from byte zero, including login and any Minecraft
encryption, excluding the replacement preface, TLS and cursor exchange.
Each peer replays from the requested offset and then continues the stream
inside TLS. Invalid offsets and stale attempts cannot replace a live socket.

### Transport switching

Bit 20 applies only to a login starting on QUIC. The first 32 decoded
application bytes in each direction are the SHA-256 fingerprint of an
ephemeral DER certificate, consumed before Minecraft sees the stream.
A candidate socket on the original TCP port sends `00 4b 52 32` and the
server fingerprint. It uses the same pinned mutual TLS 1.3 checks as
[TCP recovery](#tcp-recovery). No new Minecraft login runs on this socket.

Inside TLS, control records contain three big-endian 64-bit fields.
A probe sends `(0, index, size)` for indices 0 through 2. The reply echoes
the header followed by `size` zero bytes (0 or 4096). If both peers negotiated
bit 21, the last reply replaces the size field with the server's logical
receive cursor. The padding length still matches the request. A positive
first field requests a handoff. The request and reply each carry the same
generation, the sender's logical receive cursor and the number of raw
stream bytes sent on QUIC. Retries must increase the generation.

The logical cursor counts Keel stream bytes including the original hello,
outside the Minecraft ciphers. With the last probe's cursor the client can
replay the suffix immediately after its request and continue writing on TCP.
Without that cursor (including recovery without probes), the client waits
for the server's handoff reply before replaying. The client continues
reading the old path until confirmation. Both peers discard any overlapping
prefix of a replay before decryption. Bytes arriving late on QUIC up to the announced QUIC boundary are
discarded before decoding. Beyond that boundary, the idle QUIC stream
accepts 24-byte controls carrying a signed command, generation and value.
Ping (`-1`) and load ping (`-5`) request an echoed timestamp (`-2`).
Load replies prepend a padding control (`-6`) and 4096 zero bytes.
Return (`-3`) and acceptance (`-4`) carry the receive cursors for replay
back onto QUIC. Game bytes follow the acceptance in stream order.

## Handshake

On QUIC, all supported Minecraft protocols use the common feature bitmap.
Only protocol 5 uses bulk layers.
The game version determines the layout restored inside each packet. When Minecraft
enables login encryption, its ciphers operate on the compressed frames.

### Forge TCP terrain

Protocols 5 and 340 negotiate streaming TCP during the FML handshake.
The server appends NUL and ASCII `Keel|ZS1xy` to its initial `REGISTER`
list starting with `FML|HS` and NUL. The client appends NUL and
`Keel|ZC1xy` only after a compatible offer. Protocol 5 updates the two-byte
payload length. Missing markers leave vanilla TCP active. Each
letter encodes a window log, A through R for 10 through 27. The first is
the sender window and the second the maximum accepted peer window.
Require both markers and compatible windows. Omit the extension if the
registration would overflow or framing handlers are unavailable.

After writing its registration, the client sends packet ID -4
(`fc ff ff ff 0f`) followed by the 15-byte ClientHello. The server responds
with the same ID and the 12-byte ServerHello. Both use the original packet
compression and framing, without hello extensions. Switch each direction
immediately after its own hello. Preserve encryption and replace any
per-packet zlib with streaming compression. Wrap each native write in an
outer Minecraft VarInt length so the existing splitter can deliver the
hello and later batches in one read. Each write covers 1–262144 bytes of
the inner length-prefixed Minecraft stream. An inner packet may cross
writes. Flush all pending bytes on flush. Close on malformed stream data.

### Java 8 packet layouts

- Protocol 5 keeps the original zlib bytes unless negotiated
  [terrain layers](#protocol-5-bulk-layers) can preserve the inflated data
  and metadata in a smaller record.
  Bulk coordinates follow the data. Entity IDs are 32-bit integers. Before the
  shared entity codec, sign-extend byte movement to shorts, zero-extend fixed-point
  coordinates to 64 bits and supply a zero ground flag. Reverse these steps on receipt.
- Protocol 340 interleaves block palettes, block light and optional sky light.
  Four-bit grids store their width at offset zero. A spatial literal with offset
  zero and length 2048 is a raw light layer. The biome tail is 256 bytes on full
  chunks. Block entity NBT never enters persistent snapshots.
- Protocol 754 adds a full-chunk flag and a section mask before the named NBT
  heightmaps and a biome array on full chunks. Separate light packets carry a
  trust-edges byte and four VarInt masks. Layer counts come from the first two
  masks. When caching is active these packets use terrain records; otherwise
  the play light codec retains the original header and implicit counts.
- Protocols 5 and 340 use case-sensitive custom payload names. `legacy:` is
  a configuration prefix only. It is never added to a Minecraft packet.

### Session negotiation

The client sends its hello first. The protocol permits optimistic data. On QUIC,
the mod waits for an accepted reply before handing the channel to Minecraft
so that a failed negotiation can still fall back to TCP.

The mod uses streaming zstd in both directions. Each side advertises its own
encoder parameters. Identity remains available to library users.

```
ClientHello := magic "\0KEL" | version:u16 | capabilities:u32 | codec | ext_len:u16 | ext
ServerHello := status:u8     | version:u16 | capabilities:u32 | codec | ext_len:u16 | ext
codec       := algorithm:u8 | level:i8 | window_log:u8
```

- `magic` starts with `0x00`. On TCP it is inside the positive login answer,
  not at the start of the socket.
- `codec` describes how the **sender** compresses its own frames. Each direction is
  configured independently.
  - `algorithm` is `0` (identity) or `1` (zstd).
  - For zstd, `level` is in `-7..=19` and `window_log` in `10..=27`.
- The server rejects the client's codec (`status = 2`) if `window_log` exceeds its
  memory limit. A version it does not speak gets `status = 1`. Every status other
  than `0` (accepted) ends the session after the reply is sent.
- The client offers a bit mask. The server returns its intersection with local
  support. Only agreed features apply after acceptance. Bit 0 (`0x00000001`)
  enables chunk records and an optional serverbound terrain manifest.
  Bit 1 (`0x00000002`) enables clientbound play records. Bit 2 (`0x04`) enables
  [predicted heightmaps](#heightmap-prediction) in chunk records. Bit 4 (`0x10`)
  negotiates [adaptive terrain compression](#adaptive-terrain-compression) for level-3
  zstd servers. Bit 5 (`0x20`) extends the session dictionary and enables
  compact revisits with bit 0. Bit 6 (`0x40`) enables indexed payloads with
  bit 1. Bit 7 (`0x80`) is reserved and must remain unset. Bit 8 (`0x100`)
  adds public payload offers with bit 1. Bit 9 (`0x200`) permits
  append-only terrain offers with bit 0. Bit 10 (`0x400`) enables the optional
  [operator traffic HUD](#operator-traffic-hud). Bit 11 (`0x800`) permits protocol 5
  bulk layers with bit 0. Bit 12 (`0x1000`) permits [compact uplink](#compact-uplink).
  Bit 13 (`0x2000`) permits [sparse updates](#sparse-updates) with bits 1 and 6.
  Bit 14 permits single Anvil columns with bits 0 and 11. Bit 15 extends
  bit 13 with large and variable-size updates. Bit 16 adds protocol 5
  tile gzip records with bit 15. Bit 17 (`0x20000`) enables
  [compact downlink batches](#compact-uplink).
  Bit 18 (`0x40000`) enables [clientbound packet fragments](#clientbound-packet-fragments).
  Bit 19 (`0x80000`) enables [TCP recovery](#tcp-recovery) on Minecraft 1.17 and later.
  Bit 20 (`0x100000`) enables [transport switching](#transport-switching) on modern QUIC sessions.
  Bit 21 (`0x200000`) permits early replay with bit 20.
  Bit 22 (`0x400000`) enables server transport requests with bits 10 and 20.
  Bit 23 (`0x800000`) lowers the small [sparse update](#sparse-updates)
  minimum with bits 1, 6, 13 and 15.
  Ignore unknown bits and `ext`.

## Frames

The following layout applies to ordinary frames. Each direction can independently
use [compact framing](#compact-uplink) after negotiation.

```
Frame := length:VarInt | kind:u8 | body[length - 1]
```

| kind | name | body |
|------|------|------|
| `0x01` | DATA | One batch of Minecraft bytes, encoded with the sender's codec |
| `0x02` | RAW | 1 to 16 uncompressed Minecraft stream bytes |

- A frame is at most 8 MiB long.
- Unknown kinds are a protocol error.

### Batches and compression

- A batch contains length-prefixed Minecraft stream bytes. Netty 4.1 and later
  can consolidate up to 32 flush requests in one event-loop turn or inbound
  read. QUIC and Keel TCP servers (TCP from 1.16.5) can also
  [group small updates](architecture.md#quic-data-path)
  across turns. Netty 4.0 drains one buffer at a time. A flush may produce
  several batches.
- Batches of at most 16 bytes use RAW. They bypass both zstd contexts, leaving
  the compression history for subsequent DATA frames unchanged.
- The uncompressed size of a batch is limited to 4 MiB; encoders split larger writes.
- With zstd, each direction normally uses one never-ending zstd stream. With
  adaptive compression negotiated, clientbound DATA can select a second history.
  Every batch ends with
  a flush (`ZSTD_e_flush`), so the receiver can decode it immediately while later
  batches can still reference earlier data. Frames therefore have to be decoded
  strictly in order. The decoder buffers at most 16 MiB of output across batches.
  Streaming readers drain output at frame boundaries before attempting a batch
  that may exceed the remaining space. They then resume with the unread input
  from the same transport read. Paused readers still enforce the buffer limit.

### Clientbound packet fragments

With bit 18 agreed, a server splits a serialized packet of 2 MiB through
8 MiB inclusive into consecutive records before the vanilla length prepender.
An escaped multi-byte play ID may add one byte beyond 8 MiB. The total then
includes the leading escape byte, which the play decoder validates and removes.
Each record fits a three-byte length. On Forge TCP these are inner packets.
The client reassembles them immediately after splitting lengths and before
interpreting any play, terrain or traffic record.

```
Fragment := id:VarInt(-5) | total:u32 | offset:u32 | bytes
```

The ID is `fb ff ff ff 0f`. The two integers are big-endian. Offsets start at
zero and increase by 1 MiB. Each fragment carries exactly the smaller of
1 MiB and the remaining length. Reject any change in total size, missing or
repeated offset, interleaved packet or invalid length. Discard incomplete
data on disconnect. Other sizes, serverbound packets and connections without
bit 18 retain their existing framing.

### Compact uplink

QUIC and streaming Keel TCP negotiate compact framing separately for each
direction. Each direction owns four initially empty history slots.

- **Uplink (bit 12).** After validating the server hello, the client can
  send a single zero byte at an ordinary frame boundary. Subsequent uploads
  use compact framing. Optimistic writes queued before the switch still use
  ordinary frames. Zero is otherwise an invalid ordinary frame length.
- **Downlink (bit 17).** The first server batch after the accepted hello
  already uses compact framing. There is no switch marker.

Recovery resumes at the existing byte offset with both histories intact.
Each compact batch starts with an unsigned VarInt code. A zero code inside
the compact stream repeats slot 0.

| Code | Uplink | Downlink |
|---|---|---|
| 0–3 | Repeat slot `code` without a body. | Same operation on the downlink slot. |
| 4–7 | Patch slot `code - 4` at its current length. | Same operation on the downlink slot. |
| 8–23 | Store and emit `code - 7` literal bytes. | Same operation on the downlink slot. |
| 24–55 | Store and emit `code - 7` literal bytes. | Read `code - 23` encoded bytes and decode them. |
| ≥56 | Read `code - 55` encoded bytes and decode them. | Read `code - 23` encoded bytes and decode them. |

Uplink slots 0–3 hold literal batches of 1–4, 5–16, 17–32 and 33–48 bytes,
including Minecraft length prefixes. Encoded uploads leave the slots unchanged.

Downlink slots 0 and 1 hold literal batches of 1–4 and 5–16 bytes. Slots 2
and 3 hold **encoded** bodies of 1–16 and 17–48 bytes respectively. Longer
encoded bodies leave the slots unchanged. Decode the reconstructed body
even on a repeat or patch of slot 2 or 3 so that the codec history advances.

For a patch of an N-byte slot, read `ceil(N / 8)` mask bytes. Bit 0 of byte
0 refers to offset 0. Read one replacement byte per set bit in ascending
offset order. Reject missing slots, empty masks, bits beyond the slot and
patch bodies of N bytes or more. Apply changes only after the entire body
arrives. Emit the complete reconstructed batch immediately. Literal batches
leave Zstd history untouched. Encoded bodies are limited to 8 MiB, decoded
batches to 4 MiB and total buffered output to 16 MiB across all record types.

### Adaptive terrain compression

With bit 4 negotiated on QUIC and the server using zstd level 3, a clientbound
DATA body of `0x06 | flushed bytes` selects a separate level-6 stream with
`window_log = min(server_window_log, 22)`. Include the selector in the frame
length. Ordinary zstd DATA starts with magic byte `0x28` or, after a flush,
a block header. `0x06` encodes reserved block type 3, so the selector is
unambiguous. Never interpret it on identity data or outside this direction
and negotiation.

Decode in arrival order, updating only the selected history. RAW advances
neither history. Limit level-6 output to 512 KiB per batch and count it
towards the shared 16 MiB output budget. See the [server selection policy](architecture.md#adaptive-terrain-compression).

## Play records

Capability bit 1 reserves first bytes 0x80–0xe1 in clientbound packets.
Apply after chunk encoding and invert before chunk decoding. The outer
length, packet order and flush boundaries are unchanged. An original
multi-byte packet ID starting in that range is escaped with 0xe1 followed
by the complete original packet. The chunk marker starts with 0xff and
passes through. History belongs to the logical session and survives QUIC
replacement. Only play records update it. Close on invalid records, missing
references, trailing bytes or more than 16 MiB reconstructed per read cycle.

### Indexed payloads

When bit 6 is also negotiated, extend the escaped range through `0xe3`.
`0xe2 | slot:u8 | original` defines a previously unused slot and delivers the
original. Its prefix consists of a one-byte packet ID below 128, a one-byte
name length (8-127), and exactly that many name bytes. Store only the prefix.
`0xe3 | slot:u8 | body` restores it before the body. Both forms allow 0-64
body bytes. Reject duplicates, missing slots and invalid lengths. No implicit
insertion or eviction occurs. Both new tags are ordinary packet ID bytes
without negotiation.

### Sparse updates

With bits 1, 6 and 13 negotiated, extend escaping through `0xe5`.
`0xe4 | slot:u8 | original` replaces a slot and delivers the original
96–2048 byte packet. `0xe5 | slot:u8 | (gap:VarInt | delta:u8)*` updates
a defined slot and delivers a copy. Starting at byte zero, skip each
nonnegative gap, add the delta modulo 256 to that byte, then advance
one byte. Accept at most 16 edits and reject out-of-bounds positions.
Both forms require a one-byte packet ID below 128 after reconstruction.
An empty edit list repeats a slot. Ordinary packets leave all slots unchanged.

Each logical connection has 256 slots, up to 512 KiB per endpoint.
The sender predicts equal-length block entity and mod updates by prefix,
checks every changed byte and seeds only after observing a sparse change.
No packet contents enter a shared or persistent cache through this feature.

With bit 15, extend escaping through `0xe9`. Tags `0xe6` and `0xe7`
use the same seed and patch formats for a separate 32-slot history
of 2049–16384 byte packets. Tags `0xe8` (small) and `0xe9` (large)
carry a slot byte, two VarInts for retained prefix and suffix lengths,
and the replacement middle. Reject overlapping ranges and outputs outside
the slot size class. Copy the result back into the slot. An unused seed
costs two bytes. After two unproductive seeds, the sender skips eight
candidates in that slot and then probes again.

With bits 1, 6, 13, 15 and 23 negotiated, accept 12–2048 bytes for small
seeds and reconstructed small patches and splices. The tags, slot count,
16-edit decoder limit and large slot bounds stay unchanged. A session
that switches from QUIC to TCP retains its negotiated limits and history.
Fresh TCP sessions and peers without bit 23 keep the 96-byte minimum.

Keel's sender uses the 12–95 byte range only for `set_score` packets on
Minecraft 1.17 and later. Both peers must enable `compression.play` at
QUIC login. For equal-length scores, the sender limits edits to a quarter
of the packet length or 16, whichever is smaller. This selection rule
places no additional constraints on the decoder.

Bit 16 extends escaping through `0xea` on protocol 5. This tag replaces
S35 ID `0x35` and carries the coordinates, action and original gzip length
followed by inflated compound bytes. Require gzip size 64–16384, inflated
size 4–16384 and at most 8× expansion. The sender validates a single
flag-free member, CRC and length. The client builds a local gzip member
with a stored block and restores the short length. Charge the original
length to the vanilla estimate and the rebuilt packet to the read budget.

### Entity updates

The tag is 0x80 | (kind << 4) | (address << 2) | flags. In order, kinds
0–5 represent position, position with rotation, rotation, motion, head yaw
and teleport. Only canonical nonnegative entity IDs and single-byte packet
IDs are transformed. Flag bit 0 carries the original ground boolean, zero
for motion and head yaw. Bit 1 repeats the previous vector, or selects
body yaw for head yaw. It is zero for rotation and teleport.

Address 3 carries the original packet ID byte and entity ID VarInt. Bind
that packet ID to the kind and reset slot (entity ID mod 256) to this ID
with zeroed fields and no successors. Address 2 carries a slot byte.
Address 0 reuses the last entity. Address 1 selects the last entity's
predicted successor for the current kind, checking the full ID against
the slot. After resolving, remember this ID as that successor and make
the resolved entity current. These predictions only follow entity records.

- Position and motion have separate triplets of signed shorts. Unless
  repeated, a header gives x, y and z width codes in bits 0–1, 2–3 and
  4–5. Codes 0–3 select 0, 8, 12 and 16 bits. Bit 6 selects a delta
  from the previous triplet instead of absolute values. Bit 7 is zero.
  Pack signed values low bits first with zero padding. Add modulo 65536.
- Teleport carries three raw binary64 bit patterns XORed with the previous
  teleport. Each is a byte count 0–8 followed by that many low bytes in
  big-endian order. No floating-point arithmetic is involved.
- Body rotation comes last in kinds 1, 2 and 5. Zero remaining bytes
  repeat yaw and pitch. One carries signed four-bit deltas (yaw high,
  pitch low) modulo 256. Two carry absolute yaw then pitch. Head yaw
  carries one absolute byte unless flag bit 1 is set.

### Standalone light updates

Tag 0xe0 precedes the CRC32 of the original packet and its verbatim
prefix through the four vanilla light masks. Each mask has at most four
64-bit words. Walk set bits in the sky mask then the block mask, low
indices first, for 1–128 layers in total. The masks imply both original
list counts and every layer has a canonical VarInt length of 2048.

Keep a 256-entry access-ordered LRU keyed by chunk x, z, light type and
mask index. Each entry stores the latest reconstructed layer. Mode 0
carries all 2048 bytes. Mode 1 repeats the entry. Mode 2 carries a 32-byte
bitmap followed by eight XOR bytes for each changed eight-byte word.
Bit i % 8 of byte i / 8 selects word i, in increasing order. Modes 1
and 2 require a previous entry. Verify the checksum before delivery.

## Public payloads

All records below use the ordinary Minecraft packet length prefix. The
negative VarInt packet IDs are reserved only after bilateral negotiation.
Fixed-width fields are big-endian. Invalid references, malformed lengths,
trailing bytes or output budget violations close the connection.

With bit 8, a serverbound `FE FF FF FF 0F` record carries one or more
full 32-byte SHA-256 identifiers of 256–4096 byte blocks. Assign tokens
in order from 1, across at most five offers and 128 blocks in total.
The client pins all advertised bytes. Both endpoints must explicitly
allow the public channel. Advertisements disclose which blocks the client
already has. Use only trusted public data. Disabled by default.

The corresponding clientbound `FE FF FF FF 0F` record contains `size:u32`
(4096–1048576), `crc32:u32`, `ceil(size/4096)` one-byte tokens and literal
data in token order. Split the original packet including ID and channel
name into 4096-byte blocks, with a possibly shorter last block. Zero
consumes a literal; any other token refers to an advertised block of the
same size. Check the CRC32, local channel allowlist and a cumulative 16 MiB
reconstruction limit per read cycle. A cold or corrupt file advertises no
blocks. Missing offers never delay or suppress the original packet.

## Chunk records

With capability bit 0, both directions reserve the VarInt encoding of -1
inside a normal Minecraft packet length prefix. Keel handles these records
before stream or packet compression on send and after decompression and length
splitting on receive.
All other packets pass through unchanged.

```text
client → server    FF FF FF FF 0F | rangeId[16] ...
server → client    FF FF FF FF 0F | size:u32 | crc32:u32 | count:u16 | part[count] | literals
part            := descriptor:u16 | token:i32
```

The high two bits of `count` are reserved for [negotiated heightmaps](#heightmap-prediction).
Without negotiation they must both be zero.

With bit 5 negotiated, `count & 0x2000` selects a compact revisit, mutually
exclusive with heightmap flags. The remaining count is 1-512. Replace the
table and literals with one tag per range in order. Tags 2/3 carry an explicit
positive `i32` session ID; tags 0/1 imply the preceding ID plus one and cannot
come first. No other tags are valid. The low bit conveys persistence eligibility.
Resolve lengths from live slots and enforce the ordinary range, output size and
CRC checks. Neither side inserts entries for a revisit.

After login the client may advertise one immutable list of 1–2048 range IDs.
Each ID is the first 16 bytes of SHA-256 over the original range. The enclosing
length determines the number of IDs. With bit 9, up to four lists may
append to the same token space, still limited to 2048 IDs in total.
Otherwise reject a second list. Reject partial IDs and out-of-range counts.
IDs are lookup keys. A client can wait for nearby
terrain before sending a list. Local position hints stay off the wire.
Snapshot files validate each location and payload with a full SHA-256
digest. Chunk delivery never waits for a list.

For ordinary records, size includes the packet ID and excludes the outer length.
For [protocol 5 bulk layers](#protocol-5-bulk-layers), size refers to the packed body.
It must be in 1024–524288 bytes. CRC32 (IEEE) covers those same bytes. Read
1–512 parts in order. Each descriptor stores the original length in its
low 13 bits (1–4096 bytes). Bit 15 marks terrain or lighting eligible for
client storage and requires at least 256 bytes. Bit 14 selects a spatial
grid literal and requires bit 15 and token zero. Bit 13 selects a
delta and requires bit 15, a nonzero token and bit 14 clear. Part lengths
must sum to size.

- Zero consumes a literal, plain or spatial. Insert the original bytes into
  session slot `next % 8192` with ID `next`. Start at 1 and increment after
  insertion, wrapping from 2147483647 to 1. Before insertion evict the oldest
  entries until the slot is free and total payload will fit in 8 MiB (10 MiB
  with bit 5 negotiated).
- Positive tokens reference an exact session ID after the sender compares
  candidate bytes for equality. Negative tokens reference the advertised
  list, starting at -1, and require the terrain bit. The sender looks up
  the ID of the current bytes for exact references or the base for a
  delta. Exact references leave the FIFO unchanged.

Close on invalid references, wrong lengths, truncation, trailing data,
checksum mismatch or more than 16 MiB of reconstructed chunks per Netty
read cycle. Only complete, checked packets reach Minecraft. The checksum
detects inconsistent reconstruction. It provides no authentication.

### Protocol 5 bulk layers

Part-count flag `0x1000` selects an alternate body for S26 and negotiated S21. It can
combine with compact revisits. Reject it without negotiation or with heightmap
flags. The record length and CRC32 cover the packed body. Its prefix is
`0x26 | columns:u16 | rawBytes:u32 | sky:u8 | originalPacketBytes:u32 | adler32:u32`
followed by the original 12 bytes of coordinates and masks for each column.
For S21 use ID `0x21`, one column, and sky bit 1 (value 2) to mark a
partial column without a biome tail. Bit 0 indicates sky light. Infer sky
light from the exact inflated length. Restore the full flag and masks
before the compressed length in S21.
Only column bodies enter snapshots. Integers use network byte order.

There are 1–5 columns. Let S and A be the populations of the primary and Add
masks. Add must be a subset of the primary mask. In a standard column, read
S block planes, then 2S + sky × S + A nibble planes. In the wide layout
used by NotEnoughIDs, read 4S block planes, then S + sky × S nibble planes.
Each pair of wide planes holds alternating bytes of a 16-bit array. Wide
columns have no Add mask. Each full column ends with 256 biome bytes. Accept only
a total size matching one layout for the entire batch, up to 1,639,680 bytes.

A block plane begins with a one-byte palette count. Zero introduces 4096
literal bytes. Otherwise read 1–16 palette bytes. One entry fills the plane.
For multiple entries, read a two-byte grid length and a four-bit spatial grid,
rejecting indices outside the palette. A nibble plane uses tag 0 for 2048
literal bytes, 1 for a repeated byte or 2 for a length-prefixed light grid.
Grid lengths must be 4–2047 bytes. Charge packed and inflated data against
the read budget, consume the complete record and verify the inflated Adler-32
against the original zlib trailer. The client builds a local zlib stream with
stored blocks and restores the coordinate table at the end. Compressed bytes
can differ. The vanilla reader sees the same inflated terrain.

### Heightmap prediction

With bits 0 and 2 negotiated, `count & 0xc000` selects ordinary literals
(`0x0000`), predicted NBT (`0x8000`) or predicted numeric maps (`0xc000`). Reject
`0x4000`, combinations with the compact revisit flag, and prediction without
negotiation. The low 12 bits hold the part count (1–512).

Prediction requires a plain, non-persistent first literal with token zero,
at most 4096 bytes. It contains exactly the packet ID VarInt, chunk x and z
(two i32), heightmaps and section byte length VarInt. Require the section
length to fit the rest of the reconstructed packet. Use nonnegative VarInts
of at most five bytes and validate every count against the available bytes.

- **1.16.5–1.21.4** use an NBT compound (10) of long arrays (12), each with
  a u16 name length, name bytes, i32 word count and big-endian words. End
  with tag zero. Versions through 1.20.1 include an empty root name (two zero bytes after tag 10).
  For 1.16.5 the first literal also includes the flag, mask and optional biome array
  described in [Java 8 packet layouts](#java-8-packet-layouts).
  On 1.17 and 1.17.1 the section mask is a VarInt count of 64-bit words
  after the coordinates. A counted array of biome VarInts follows the NBT.
- **1.21.5–26.4.1** use a VarInt map count followed by numeric ID VarInts, each followed
  by a VarInt word count and big-endian words.

Require at least one 37-word array. Transform every such array and preserve
all other bytes. Split headers, exact references and headers without a matching
array use no prediction flags. Each transformed array holds a fresh 16×16 grid:
scan 256 nine-bit values from the least significant end, seven per word and
four in the last word. Preserve unused bits.

Predict the original left neighbor or, in column zero, the previous row's first
sample (initially zero). Reduce actual minus predicted modulo 512 to [−256, 255],
then zigzag to [0, 511]. To invert, add `(field >>> 1) ^ -(field & 1)` to the
prediction modulo 512. Undo prediction before FIFO insertion, CRC32 and delivery.
Only the transmitted copy changes; part lengths stay fixed.

### Terrain deltas

```text
patch := size:u16 | runs[size]
run   := skip:u16 | length:u16 | replacement[length]
```

Read the patch in literal order. Resolve the token before inserting
anything. The base must be at least 256 bytes long. Copy its trailing
bytes into a separate zeroed result, aligning the ends and copying the
shorter length. Start at offset zero. Each run advances by skip, writes
a positive number of replacement bytes and advances past them. The
runs must consume exactly size bytes and stay inside the result.
Including the two-byte size, a patch may occupy at most 256 bytes and
at most one eighth of the target length. Insert the reconstructed result
as a new session literal. Never change the original base.

### Spatial grid literals

```text
offset:u16 | codedSize:u16 | prefix[offset] | coded[codedSize] | suffix
```

All fixed-width header integers are big-endian. For a block grid the prefix
contains a two-byte count and its block palette width b (4–7). Preserve it verbatim.
Each original 64-bit word holds floor(64/b) indices, least significant
first. The grid occupies enough whole words to hold 4096 indices, with
zero padding in each word. The suffix consists of the bytes remaining
after subtracting the prefix and original grid from the part length.
The coded stream includes a four-byte terminator and, with its two
length fields, must be smaller than the original grid.

Offset 2 is reserved for a 2050-byte light range with prefix `80 10`,
4096 four-bit cells (low nibble first) and no suffix. From the second
plane onward, if the previous 16-cell row equals the one 256 cells back,
read context 232. A one copies the row without any cell decisions.

For each cell in vanilla order take x, z and y from linear lags 1, 16 and
256, treating negative positions as zero. In order: on the first row of
a plane set z=y; at row start set x=z; in the first plane set y=z.
Mask m sets bits 0, 1 and 2 for x=z, x=y and z=y. The block group is
`min(x,7)`. For light use group 0 if x=0, 1 if x=15, otherwise 2 if x<y
or 3 if not. Starting at context `24*group+m`, test x, z and y at offsets
0, 8 and 16, skipping duplicate axes. A one selects a value immediately.

For light, test `max(x,y,z)-1` then `max(x,y,z)+1` at contexts 216+m
and 224+m. Both grid types next test lag 17 at 192+m. Light outside the
first plane also tests lags 257 and 272 at 200+m and 208+m. Skip each
candidate outside the value range or equal to an axis. After all misses
read b bits, most significant first. Start with prefix p=1, use context
233+p for each bit and update p=2p+bit. The result is p minus 2^b.

Each grid starts a fresh inclusive interval [0, 2^32−1]. Every context
starts with one zero and one one. Split at
`low + floor((high - low) * zeros / total)`. Zero keeps the lower
interval through the split, one keeps the rest. Add two to the symbol's
count. At total >=128 halve each count separately, rounding up.
While the top bytes match, emit the shared byte and shift both
bounds left eight bits within 32 bits, filling low with zeros and high
with ones. Finish with the final low bound as a u32. A reader primes
its code with four bytes, selects one when code exceeds the split and
shifts in one byte per normalization. After 4096 indices require code
equal to low and exact consumption of the coded stream.

## Operator traffic HUD

After both peers agree on bit 10, both directions
reserve packet ID -3 (`fd ff ff ff 0f`) inside Minecraft length framing.
The records follow the connection's normal compression and encryption path.
A client sends one byte after the ID
when the HUD opens (1) or closes (0). This controls interest only. Each second
the server checks the player's entry in its OP list and sends the first snapshot to a subscribed
operator, then one every five samples. An empty clientbound body clears the
display after loss of permission.

With bits 10, 20 and 22, a one-byte **clientbound** body carries the server's
transport permissions independently of HUD subscription. Bit 0 allows QUIC
and bit 1 allows Keel TCP. A zero mask keeps the current transport and 3
restores automatic selection. Values above 3 are invalid. The client always
uses its original server addresses and the existing authenticated handoff.

The 56-byte snapshot body holds two big-endian 32-bit counts (remote players,
then those using Keel) followed by six big-endian 64-bit values in server order.
These are received and sent stream bytes, estimated vanilla received and sent
bytes, then combined measured and estimated bytes per second. No player
identifiers are transmitted.

## Security

QUIC provides TLS 1.3, but Minecraft servers have no certificate identity. Clients
accept any certificate and verify only the handshake signatures.

Online-mode sessions therefore still rely on **Minecraft's own login encryption** for
protection against an active man-in-the-middle. Keel retains the vanilla key exchange. The
key response is the last cleartext client batch. At the vanilla encryption
transition, each direction starts applying Minecraft's AES-CFB8 cipher to all
subsequent Keel frame bytes, including length and kind. Receivers decrypt
before parsing frames. Compression contexts continue across the transition.
The replacement proof establishes continuity with the original TLS peer.
It does not authenticate the initial server certificate or replace Minecraft
login authentication. An attacker controlling the initial transport remains
in the trust boundary. Recovery does not bind TLS to the Minecraft shared secret.

Offline-mode servers are as unprotected as they are in vanilla.
