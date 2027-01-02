package dev.keel.netty.chunk;

import dev.keel.netty.chunk.storage.TerrainCell;
import dev.keel.netty.chunk.storage.TerrainRange;
import dev.keel.netty.chunk.storage.TerrainStore;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class TerrainSelectionTest {
    private final TerrainCell cell = TerrainCell.at(0, 0);
    private final TerrainSelection selection = new TerrainSelection();
    private final Random random = new Random(16);

    private byte[] range(int length) {
        byte[] data = new byte[length];
        random.nextBytes(data);
        return data;
    }

    @Test
    void skipsUniformLightAndDeduplicatesRepeatedObservations() {
        selection.remember(cell, new byte[2050]);
        byte[] terrain = range(4096);
        selection.remember(cell, terrain);
        selection.remember(cell, terrain.clone());
        assertEquals(1, selection.entries().size());
        assertArrayEquals(terrain, selection.entries().get(0).data());
    }

    @Test
    void selectionComparesWholeLiteralsAndKeepsTheLatestCellAndContentId() {
        byte[] first = range(4096);
        byte[] second = first.clone();
        second[second.length - 1] ^= 1;
        selection.remember(cell, first);
        selection.remember(cell, second);
        TerrainCell moved = TerrainCell.at(96, 32);
        byte[] copy = first.clone();
        selection.remember(moved, copy);
        assertEquals(2, selection.entries().size());
        TerrainRange latest = selection.entries().get(1);
        assertSame(copy, latest.data());
        assertSame(moved, latest.cell());
        TerrainRange fromDisk = new TerrainRange(cell, first);
        assertTrue(selection.contains(fromDisk));
        assertEquals(fromDisk.identifier(), latest.identifier());
        assertTrue(latest.identifier().isReadOnly());
        assertEquals(fromDisk.identifier(), latest.at(cell).identifier());
        assertFalse(selection.contains(new TerrainRange(cell, range(4096))));
    }

    @Test
    void collidingContentKeysStillMatchOnlyExactLiterals() {
        // A payload followed by its little-endian CRC has a fixed CRC residue.
        CRC32 crc = new CRC32();
        byte[][] literals = new byte[32][];
        for (int i = 0; i < literals.length; i++) {
            byte[] data = literals[i] = range(512);
            crc.reset();
            crc.update(data, 0, data.length - 4);
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(data.length - 4, (int) crc.getValue());
            crc.update(data, data.length - 4, 4);
            assertEquals(0x2144df1cL, crc.getValue());
            assertFalse(selection.contains(new TerrainRange(cell, data)));
            selection.remember(cell, data);
        }
        for (byte[] data : literals) {
            assertTrue(selection.contains(new TerrainRange(cell, data.clone())));
            selection.remember(cell, data.clone());
        }
        assertEquals(literals.length, selection.entries().size());
    }

    @Test
    void uniformPrefixAndPartialWordCountTowardsTheAdmissionThreshold() {
        byte[] data = new byte[256];
        // The repeated prefix represents one bucket. Fifteen different
        // trailing words first diverge on the final byte of a word.
        for (int i = 1; i <= 14; i++) data[data.length - 4 * i + 3] = (byte) i;
        selection.remember(cell, data);
        assertTrue(selection.entries().isEmpty());
        data[data.length - 4 * 15 + 3] = 15;
        selection.remember(cell, data);
        assertEquals(1, selection.entries().size());
    }

    @Test
    void variedRangesOutliveSmallOnesButEventuallyAgeOut() {
        byte[] varied = range(4096);
        selection.remember(cell, varied);
        for (int i = 0; i < TerrainStore.LIMIT; i++) {
            selection.remember(cell, range(256));
        }
        assertEquals(TerrainStore.LIMIT, selection.entries().size());
        assertTrue(selection.entries().stream().anyMatch(entry -> entry.data() == varied));
        for (int i = 0; i < 4096; i++) {
            selection.remember(cell, range(256));
        }
        assertFalse(selection.entries().stream().anyMatch(entry -> entry.data() == varied));
    }

    @Test
    void fullManifestFitsThirtyTwoKiBAndResolvesPinnedOrder() {
        for (int i = 0; i < TerrainManifest.MAX_ENTRIES; i++) {
            selection.remember(cell, range(512));
        }
        byte[] ids = TerrainManifest.identifiers(selection.entries());
        assertEquals(32768, ids.length);
        ChunkStats stats = new ChunkStats();
        TerrainManifest manifest = new TerrainManifest(stats);
        EmbeddedChannel server = new EmbeddedChannel(manifest);
        try {
            assertFalse(server.writeInbound(Unpooled.buffer().writeInt(-1).writeByte(15).writeBytes(ids)));
            assertEquals(32773, stats.manifestBytes());
            int token = -1;
            for (TerrainRange range : selection.entries()) {
                assertEquals(token--, manifest.lookup(range.data()));
            }
            assertEquals(0, manifest.lookup(range(1024)));
        } finally {
            server.finishAndReleaseAll();
        }
    }

    @Test
    void negotiatedOffersAppendTokensWithinOneSharedBudget() {
        ChunkStats stats = new ChunkStats();
        TerrainManifest manifest = new TerrainManifest(stats, true);
        EmbeddedChannel server = new EmbeddedChannel(manifest);
        try {
            byte[] bytes = range(1024);
            for (int i = 0; i < 4; i++) {
                assertFalse(server.writeInbound(Unpooled.buffer().writeInt(-1).writeByte(15)
                        .writeBytes(TerrainStore.digest(bytes), 0, 16).writeZero(511 * 16)));
                assertEquals(-1 - 512 * i, manifest.lookup(bytes));
            }
            assertEquals(32768 + 20, stats.manifestBytes());
            assertThrows(CorruptedFrameException.class, () -> server.writeInbound(
                    Unpooled.buffer().writeInt(-1).writeByte(15).writeZero(16)));
            assertFalse(server.isOpen());
        } finally {
            server.finishAndReleaseAll();
        }
    }

    @Test
    void malformedIdentifierLengthsCloseTheChannel() {
        for (int length : new int[]{0, 15, 17, 32768 + 16}) {
            EmbeddedChannel server = new EmbeddedChannel(new TerrainManifest(new ChunkStats()));
            try {
                assertThrows(CorruptedFrameException.class, () ->
                        server.writeInbound(Unpooled.buffer().writeInt(-1).writeByte(15).writeZero(length)));
                assertFalse(server.isOpen());
            } finally {
                server.finishAndReleaseAll();
            }
        }
    }
}
