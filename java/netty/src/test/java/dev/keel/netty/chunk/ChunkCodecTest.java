package dev.keel.netty.chunk;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static dev.keel.netty.chunk.ChunkDictionary.BLOCK_SIZE;
import static org.junit.jupiter.api.Assertions.*;

class ChunkCodecTest {
    private final ChunkEncoder encoder = new ChunkEncoder(new TerrainManifest(new ChunkStats()));
    private final ChunkStats sent = new ChunkStats();
    private final ChunkStats received = new ChunkStats();
    private final EmbeddedChannel client = new EmbeddedChannel(new ChunkDecoder(received, null));

    @AfterEach
    void close() {
        client.finishAndReleaseAll();
    }

    @Test void ordinaryPacketsBypassRestorationAndClearLegacySize() {
        received.originalAnvilSize = 4096;
        ByteBuf packet = Unpooled.buffer().writeByte(1).writeLong(42);
        assertTrue(client.writeInbound(packet));
        ByteBuf delivered = client.readInbound();
        try {
            assertSame(packet, delivered);
            assertEquals(1, delivered.refCnt());
            assertEquals(0, received.originalAnvilSize());
            assertEquals(0, received.transformNanos());
        } finally {
            delivered.release();
        }
    }

    private ByteBuf encode(byte[] data) {
        ByteBuf packet = Unpooled.directBuffer().writeShort(42).writeBytes(data).skipBytes(2);
        encoder.encode(packet, ChunkTestData.layout(packet), sent);
        assertEquals(42, packet.getShort(0));
        assertEquals(2, packet.readerIndex());
        return packet;
    }

    private int exchange(byte[] data) {
        return deliver(encode(data), data);
    }

    private int deliver(ByteBuf record, byte[] data) {
        int length = record.readableBytes();
        assertTrue(client.writeInbound(record));
        ByteBuf restored = client.readInbound();
        try {
            assertArrayEquals(data, ByteBufUtil.getBytes(restored));
            assertEquals(sent.hits(), received.hits());
            assertEquals(sent.savedBytes(), received.savedBytes());
            assertEquals(sent.retainedBytes(), received.retainedBytes());
        } finally {
            restored.release();
        }
        return length;
    }

    @Test
    void exactAndPartialHitsIncludeShortTailAndPreservePacketBytes() {
        byte[] data = new byte[2 * BLOCK_SIZE + 13];
        new Random(31).nextBytes(data);
        int header = ChunkCache.HEADER + 3 * ChunkCache.TOKEN_BYTES;
        assertEquals(data.length + header, exchange(data));
        assertEquals(header, exchange(data));
        data[BLOCK_SIZE + 1] ^= 1;
        assertEquals(header + BLOCK_SIZE, exchange(data));
        data[data.length - 1] ^= 1;
        assertEquals(header + 13, exchange(data));
        assertEquals(7, received.hits());
        assertEquals(12, received.blocks());
    }

    @Test
    void identicalBlocksWithinOnePacketShareStorage() {
        byte[] data = new byte[512 << 10];
        exchange(data);
        assertEquals(BLOCK_SIZE, received.retainedBytes());
        assertEquals(data.length / BLOCK_SIZE - 1, received.hits());
    }

    @Test
    void outOfRangePacketsPassThroughWithoutTouchingHistory() {
        for (int length : new int[]{1, 1023, (512 << 10) + 1}) {
            assertEquals(length, exchange(new byte[length]));
        }
        assertEquals(0, sent.packets());
        assertEquals(0, received.packets());
    }

    @Test
    void fifoWrapsWithoutReusingStaleIds() {
        byte[] first = new byte[BLOCK_SIZE];
        exchange(first);
        ByteBuf stale = encode(first);
        try {
            deliver(stale.retainedDuplicate(), first);
            Random random = new Random(85);
            byte[] burst = new byte[512 << 10];
            for (int i = 0; i < ChunkDictionary.BYTE_LIMIT / burst.length; i++) {
                random.nextBytes(burst);
                exchange(burst);
            }
            assertEquals(8 << 20, received.retainedBytes());
            assertTrue(exchange(first) > first.length);
            reject(stale.retain());
        } finally {
            stale.release();
        }
    }

    @Test
    void indexTracksCollidingSlotsAcrossFifoEvictions() {
        ChunkDictionary dictionary = new ChunkDictionary(true);
        // Distinct CRC32 keys with the same folded bucket.
        byte[] older = {96, 3};
        byte[] newer = {0, 8};
        assertEquals(0, dictionary.intern(older));
        assertEquals(0, dictionary.intern(newer));
        assertEquals(1, dictionary.lookup(older));
        assertEquals(2, dictionary.lookup(newer));
        for (int i = 0; i < ChunkDictionary.SLOTS - 1; i++) {
            assertEquals(0, dictionary.intern(new byte[]{1, (byte) i, (byte) (i >>> 8)}));
        }
        assertEquals(0, dictionary.lookup(older));
        assertEquals(2, dictionary.lookup(newer));
        assertThrows(CorruptedFrameException.class, () -> dictionary.resolve(1));
        assertSame(newer, dictionary.resolve(2));
    }

    @Test
    void relativeLinksReachTheOldestLiveSlotAndStopAtEviction() {
        ChunkDictionary dictionary = new ChunkDictionary(false);
        byte[] older = {96, 3};
        byte[] newer = {0, 8};
        dictionary.intern(older);
        byte[] filler = {1};
        for (int i = 2; i < ChunkDictionary.SLOTS; i++) dictionary.acceptLiteral(filler);
        dictionary.intern(newer);
        assertEquals(1, dictionary.lookup(older));
        assertEquals(ChunkDictionary.SLOTS, dictionary.lookup(newer));
        dictionary.acceptLiteral(filler);
        assertEquals(0, dictionary.lookup(older));
        for (int i = 0; i < 65536; i++) dictionary.acceptLiteral(filler);
        assertEquals(0, dictionary.intern(older));
        assertEquals(0, dictionary.lookup(newer));
        assertSame(older, dictionary.resolve(dictionary.lookup(older)));
    }

    @Test
    void extendedHistorySurvivesTheOldLimitAndEvictsAtTheNewLimit() {
        ChunkDictionary legacy = new ChunkDictionary(false);
        ChunkDictionary extended = new ChunkDictionary(true);
        byte[] first = new byte[BLOCK_SIZE];
        legacy.intern(first);
        extended.intern(first);
        Random random = new Random(92);
        for (int size = BLOCK_SIZE; size < ChunkDictionary.EXTENDED_LIMIT; size += BLOCK_SIZE) {
            byte[] next = new byte[BLOCK_SIZE];
            random.nextBytes(next);
            legacy.intern(next);
            extended.intern(next);
        }
        assertEquals(ChunkDictionary.BYTE_LIMIT, legacy.retainedBytes());
        assertEquals(ChunkDictionary.EXTENDED_LIMIT, extended.retainedBytes());
        assertEquals(0, legacy.lookup(first));
        assertEquals(1, extended.lookup(first));
        extended.intern(new byte[]{1});
        assertThrows(CorruptedFrameException.class, () -> extended.resolve(1));
    }

    @Test
    void compactRevisitsKeepMixedReferencesAndRejectMalformedTokens() {
        byte[] data = new byte[3 * BLOCK_SIZE];
        new Random(53).nextBytes(data);
        System.arraycopy(data, 0, data, 2 * BLOCK_SIZE, BLOCK_SIZE);
        for (int damage = 0; damage < 5; damage++) {
            ChunkEncoder sender = new ChunkEncoder(new TerrainManifest(sent), null, false, true);
            EmbeddedChannel peer = new EmbeddedChannel(new ChunkDecoder(new ChunkStats(), null, false, true));
            try {
                for (int pass = 0; pass < 2; pass++) {
                    ByteBuf packet = Unpooled.buffer().writeShort(123).skipBytes(2).writeBytes(data);
                    sender.encode(packet, ChunkTestData.layout(packet), sent);
                    if (pass > 0) {
                        assertEquals(ChunkCache.HEADER + 11, packet.readableBytes());
                        int token = packet.readerIndex() + ChunkCache.HEADER;
                        assertEquals(0, packet.getByte(token + 5));
                        if (damage == 1) packet.setByte(token, 0);
                        if (damage == 2) packet.setInt(token + 1, -1);
                        if (damage == 3) packet.writerIndex(packet.writerIndex() - 1);
                        if (damage == 4) packet.writeByte(0);
                        if (damage != 0) {
                            assertThrows(CorruptedFrameException.class, () -> peer.writeInbound(packet));
                            assertFalse(peer.isOpen());
                            continue;
                        }
                        reject(packet.retainedDuplicate());
                    }
                    assertTrue(peer.writeInbound(packet));
                    ByteBuf decoded = peer.readInbound();
                    assertArrayEquals(data, ByteBufUtil.getBytes(decoded));
                    decoded.release();
                }
            } finally {
                peer.finishAndReleaseAll();
            }
        }
    }

    @Test
    void referencesCannotCrossConnections() {
        encode(new byte[BLOCK_SIZE]).release();
        reject(encode(new byte[BLOCK_SIZE]));
    }

    @Test
    void corruptLiteralNeverReachesPacketDecoder() {
        ByteBuf record = encode(new byte[BLOCK_SIZE]);
        record.setByte(record.writerIndex() - 1, 1);
        reject(record);
    }

    @Test
    void rejectsTruncatedTable() {
        ByteBuf record = encode(new byte[BLOCK_SIZE]);
        reject(record.writerIndex(record.readerIndex() + ChunkCache.HEADER + 3));
    }

    @Test
    void rejectsOversizedExpansionBeforeAllocating() {
        ByteBuf record = encode(new byte[BLOCK_SIZE]);
        reject(record.setInt(record.readerIndex() + 5, Integer.MAX_VALUE));
    }

    @Test
    void rejectsTrailingBytes() {
        reject(encode(new byte[BLOCK_SIZE]).writeByte(1));
    }

    @Test
    void limitsAggregateExpansionWithinOneRead() {
        byte[] data = new byte[512 << 10];
        exchange(data);
        ByteBuf repeated = encode(data);
        try {
            for (int i = 0; i < 32; i++) {
                client.pipeline().fireChannelRead(repeated.retainedDuplicate());
                ByteBuf packet = client.readInbound();
                assertEquals(data.length, packet.readableBytes());
                packet.release();
            }
            reject(repeated.retainedDuplicate());
        } finally {
            repeated.release();
        }
    }

    @Test
    void nonQuicChannelsNeverInstallOrTransform() {
        EmbeddedChannel tcp = new EmbeddedChannel();
        try {
            ChunkCache.install(tcp, false, "missing");
            assertNull(ChunkCache.stats(tcp));
            ByteBuf packet = Unpooled.buffer().writeZero(BLOCK_SIZE);
            try {
                ChunkCache.encode(tcp, packet, 0, 0, ChunkCache.Format.NBT);
                assertEquals(BLOCK_SIZE, packet.readableBytes());
                assertEquals(0, packet.getInt(0));
            } finally {
                packet.release();
            }
        } finally {
            tcp.finishAndReleaseAll();
        }
    }

    private void reject(ByteBuf record) {
        long before = received.transformNanos();
        assertThrows(CorruptedFrameException.class, () -> client.writeInbound(record));
        assertEquals(before, received.transformNanos());
        assertFalse(client.isOpen());
        assertNull(client.readInbound());
    }
}
