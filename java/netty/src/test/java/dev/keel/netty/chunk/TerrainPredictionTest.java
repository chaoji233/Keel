package dev.keel.netty.chunk;

import dev.keel.core.nativeio.NativeLibrary;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class TerrainPredictionTest {
    @BeforeAll static void load() {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
    }

    private static final int COUNT = ChunkCache.HEADER - 2;
    private static final int LITERALS = ChunkCache.HEADER + 5 * ChunkCache.TOKEN_BYTES;

    private static byte[] packet(boolean compact, int x, int z, int... maps) {
        ByteBuf out = Unpooled.buffer();
        try {
            out.writeByte(39).writeInt(x).writeInt(z).writeByte(compact ? maps.length : 10);
            Random random = new Random(13);
            for (int m = 0; m < maps.length; m++) {
                int words = maps[m];
                if (compact) {
                    out.writeByte(m).writeByte(words);
                } else {
                    out.writeByte(12).writeShort(1).writeByte('a' + m).writeInt(words);
                }
                for (int w = 0; w < words; w++) {
                    long word = random.nextLong(); // Also exercise padding and opaque arrays.
                    if (m == 0 && words == 37) {
                        for (int j = 0; j < 7 && 7 * w + j < 256; j++) {
                            int cell = 7 * w + j;
                            long height = (511 + 3 * (cell / 16) + cell % 16) & 511;
                            word = (word & ~(511L << (9 * j))) | (height << (9 * j));
                        }
                    }
                    out.writeLong(word);
                }
            }
            if (!compact) {
                out.writeByte(0);
            }
            out.writeByte(0).writeZero(5); // No sections, opaque metadata.
            byte[] light = new byte[2048];
            new Random(931).nextBytes(light);
            out.writeByte(1).writeShort(0x8010).writeBytes(light).writeByte(0);
            return ByteBufUtil.getBytes(out);
        } finally {
            out.release();
        }
    }

    private static final class Session implements AutoCloseable {
        final ChunkStats sent = new ChunkStats();
        final ChunkStats received = new ChunkStats();
        final TerrainSnapshot snapshot = new TerrainSnapshot();
        final ChunkEncoder encoder;
        final EmbeddedChannel client;

        Session(boolean heightmaps) {
            this(heightmaps, false);
        }

        Session(boolean heightmaps, boolean extended) {
            encoder = new ChunkEncoder(new TerrainManifest(sent), null, heightmaps, extended);
            snapshot.activate(ignored -> fail("No snapshot loaded"));
            client = new EmbeddedChannel(new ChunkDecoder(received, snapshot, heightmaps, extended));
        }

        ByteBuf encode(byte[] original, boolean compact) {
            ByteBuf packet = Unpooled.directBuffer().writeShort(123).skipBytes(2).writeBytes(original);
            try {
                ChunkLayout layout = ChunkLayout.parse(packet, 1, 0, compact ? ChunkCache.Format.COMPACT : ChunkCache.Format.NBT);
                assertNotNull(layout);
                encoder.encode(packet, layout, sent);
                assertEquals(123, packet.getShort(0));
                assertEquals(2, packet.readerIndex());
                return packet.copy();
            } finally {
                packet.release();
            }
        }

        byte[] exchange(byte[] original, boolean compact) {
            ByteBuf record = encode(original, compact);
            byte[] wire = ByteBufUtil.getBytes(record);
            CRC32 crc = new CRC32();
            crc.update(original);
            assertEquals(crc.getValue(), record.getUnsignedInt(9));
            assertTrue(client.writeInbound(record));
            ByteBuf restored = client.readInbound();
            try {
                assertArrayEquals(original, ByteBufUtil.getBytes(restored));
                assertEquals(sent.retainedBytes(), received.retainedBytes());
                assertEquals(sent.deltas(), received.deltas());
                assertEquals(sent.hits(), received.hits());
                assertEquals(sent.savedBytes(), received.savedBytes());
                return wire;
            } finally {
                restored.release();
            }
        }

        @Override
        public void close() {
            client.finishAndReleaseAll();
        }
    }

    @Test
    void protocol763PreservesEmptyNbtRootNameDuringPredictionAndReuse() {
        byte[] unnamed = packet(false, 3, -4, 37, 37);
        byte[] legacy = new byte[unnamed.length + 2];
        System.arraycopy(unnamed, 0, legacy, 0, 10);
        System.arraycopy(unnamed, 10, legacy, 12, unnamed.length - 10);
        try (Session session = new Session(true, true)) {
            byte[] first = session.exchange(legacy, false);
            assertNotEquals(0, first[COUNT] & (ChunkHeader.HEIGHTMAP >>> 8));
            assertTrue(session.exchange(legacy, false).length < first.length);
        }
    }

    @Test
    void batchMarkersRequireExactSessionHitsAndMatchingRecordCounts() {
        ChunkStats stats = new ChunkStats();
        stats.record(4, 3, 0, 1, 0, 0);
        stats.record(4, 4, 1, 0, 0, 0);
        assertFalse(stats.allSessionHits(1, 1));
        long start = stats.packets();
        assertFalse(stats.allSessionHits(start, 0));
        stats.record(4, 4, 0, 0, 0, 0);
        stats.record(5, 5, 0, 0, 0, 0);
        assertTrue(stats.allSessionHits(start, 2));
        assertFalse(stats.allSessionHits(start, 1));
        assertFalse(stats.allSessionHits(start, 3));
        assertFalse(stats.allSessionHits(1, 3));
        stats.record(4, 3, 0, 1, 0, 0);
        assertFalse(stats.allSessionHits(start, 3));
    }

    @Test
    void revisitsRespectChangedBytesAndKeepTheNextLoginSnapshot() {
        for (boolean compact : new boolean[]{false, true}) {
            try (Session session = new Session(true, true)) {
                byte[] data = packet(compact, 3, 7, 37);
                session.exchange(data, compact);
                assertFalse(session.received.allSessionHits(0, 1));
                int entries = session.snapshot.entries().size();
                assertTrue(entries > 0);
                byte[] repeat = session.exchange(data, compact);
                assertNotEquals(0, repeat[COUNT] & (ChunkCache.REVISIT >>> 8));
                assertTrue(session.received.allSessionHits(1, 1));
                assertEquals(entries, session.snapshot.entries().size());
                data[data.length - 4] ^= 1;
                byte[] changed = session.exchange(data, compact);
                assertEquals(0, changed[COUNT] & (ChunkCache.REVISIT >>> 8));
                assertFalse(session.received.allSessionHits(2, 1));
                assertTrue(session.exchange(data, compact).length < changed.length);
            }
        }
    }

    @Test
    void coldRowsPreservePaddingOpaqueArraysCrcAndExactReferences() {
        for (boolean compact : new boolean[]{false, true}) {
            byte[] original = packet(compact, -4, 7, 37, 1, 37);
            try (Session predicted = new Session(true); Session plain = new Session(false)) {
                byte[] raw = plain.exchange(original, compact);
                byte[] wire = predicted.exchange(original, compact);
                assertEquals(5, raw[COUNT + 1]);
                assertEquals(0, raw[COUNT]);
                assertEquals(compact ? 0xc0 : 0x80, wire[COUNT] & 255);
                assertEquals(raw.length, wire.length);
                int map = LITERALS + (compact ? 12 : 18);
                ByteBuf data = Unpooled.wrappedBuffer(wire);
                try {
                    for (int i = 0; i < 256; i++) {
                        long word = data.getLong(map + 8 * (i / 7));
                        int residual = (int) (word >>> (9 * (i % 7))) & 511;
                        assertEquals(i == 0 ? 1 : i % 16 == 0 ? 6 : 2, residual);
                    }
                } finally {
                    data.release();
                }
                int opaque = map + 37 * 8;
                int end = opaque + (compact ? 10 : 16);
                assertArrayEquals(Arrays.copyOfRange(raw, opaque, end), Arrays.copyOfRange(wire, opaque, end));
                assertEquals(1, predicted.snapshot.entries().size());
                assertArrayEquals(plain.snapshot.entries().get(0).data(), predicted.snapshot.entries().get(0).data());
                byte[] repeat = predicted.exchange(original, compact);
                assertEquals(LITERALS, repeat.length);
                assertArrayEquals(plain.exchange(original, compact), repeat);
            }
        }
    }

    @Test
    void unsupportedWidthsAndSplitHeadersKeepTheOldWireBytes() {
        int[] many = new int[14];
        Arrays.fill(many, 37);
        for (boolean compact : new boolean[]{false, true}) {
            try (Session predicted = new Session(true); Session plain = new Session(false)) {
                for (int[] maps : new int[][]{new int[0], {32, 43}, many}) {
                    byte[] original = packet(compact, 1, -2, maps);
                    assertArrayEquals(plain.exchange(original, compact), predicted.exchange(original, compact));
                }
            }
        }
    }

    @Test
    void malformedOrUnnegotiatedPredictionsNeverReachMinecraft() {
        for (boolean compact : new boolean[]{false, true}) {
            byte[] original = packet(compact, 4, 7, 37);
            try (Session sender = new Session(true)) {
                ByteBuf record = sender.encode(original, compact);
                try {
                    reject(record.copy(), false);
                    reject(record.copy().setShort(COUNT, 0x4005), true);
                    reject(record.copy().setShort(COUNT, 0x8000 | 513), true);
                    reject(record.copy().setInt(ChunkCache.HEADER + 2, 1), true);
                    reject(record.copy().setShort(ChunkCache.HEADER, record.getUnsignedShort(ChunkCache.HEADER) | 0x8000), true);
                    reject(record.copy().setShort(ChunkCache.HEADER, 16), true);
                    reject(record.copy().setInt(LITERALS + (compact ? 11 : 14), -1), true);
                    reject(record.copy().setInt(LITERALS + 10, -1), true);
                    reject(record.copy().setByte(LITERALS + 53, ~record.getByte(LITERALS + 53)), true);
                    reject(record.copy().writerIndex(LITERALS + 100), true);
                } finally {
                    record.release();
                }
            }
        }
    }

    private static void reject(ByteBuf record, boolean heightmaps) {
        try (Session receiver = new Session(heightmaps)) {
            assertThrows(CorruptedFrameException.class, () -> receiver.client.writeInbound(record));
            assertFalse(receiver.client.isOpen());
            assertNull(receiver.client.readInbound());
            assertEquals(0, receiver.received.packets());
            assertTrue(receiver.snapshot.entries().isEmpty());
        }
    }
}
