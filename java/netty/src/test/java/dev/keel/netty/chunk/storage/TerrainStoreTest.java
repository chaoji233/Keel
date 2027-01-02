package dev.keel.netty.chunk.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TerrainStoreTest {
    @TempDir Path directory;

    @Test
    void freshInstanceReadsOnlyItsScopeAndRejectsCorruption() throws Exception {
        byte[] terrain = new byte[4096];
        terrain[22] = 42;
        TerrainRange entry = new TerrainRange(TerrainCell.at(-1, 31), terrain);
        new TerrainStore(directory, "server/player").write(Collections.singletonList(entry));
        TerrainStore fresh = new TerrainStore(directory, "server/player");
        assertArrayEquals(terrain, fresh.read().get(0).data());
        assertTrue(new TerrainStore(directory, "server/other").read().isEmpty());
        assertTrue(new TerrainStore(directory, "other/player").read().isEmpty());
        try (Stream<Path> files = Files.list(directory)) {
            Path file = files.findFirst().get();
            byte[] contents = Files.readAllBytes(file);
            assertEquals(0, fresh.read().get(0).cell().distance(TerrainCell.at(-16, 16)));
            contents[8] ^= 1; // Cell metadata is covered by the file checksum.
            Files.write(file, contents);
            assertThrows(IOException.class, fresh::read);
            contents[8] ^= 1;
            contents[contents.length - 1] ^= 1;
            Files.write(file, contents);
            assertThrows(IOException.class, fresh::read);
            Files.write(file, new byte[0]);
            assertThrows(IOException.class, fresh::read);
        }
        fresh.write(Collections.singletonList(entry));
        assertArrayEquals(terrain, fresh.read().get(0).data());
    }

    @Test
    void shortLoginKeepsPreviousRegionsAndRefreshesDuplicateLocations() throws Exception {
        TerrainStore store = new TerrainStore(directory, "host/player");
        List<TerrainRange> previous = new ArrayList<>();
        for (int i = 0; i < TerrainStore.LIMIT; i++) {
            byte[] data = ByteBuffer.allocate(256).putInt(i).array();
            previous.add(new TerrainRange(TerrainCell.at(900, 0), data));
        }
        store.write(previous);
        TerrainCell current = TerrainCell.at(-300, 0);
        List<TerrainRange> visit = new ArrayList<>();
        visit.add(TerrainRange.selected(current, previous.get(54).data().clone()));
        visit.add(TerrainRange.selected(current, ByteBuffer.allocate(256).putInt(-1).array()));
        List<TerrainRange> combined = store.merge(visit);
        assertEquals(4096, combined.size());
        assertArrayEquals(previous.get(1).data(), combined.get(0).data());
        assertEquals(0, combined.get(combined.size() - 2).cell().distance(current));
        assertEquals(4096, combined.stream().map(TerrainRange::identifier).distinct().count());
        store.write(combined);
        assertEquals(4096, store.read().size());
    }

    @Test
    void boundsScopesAndLeavesUnrelatedFilesAlone() throws Exception {
        Files.createFile(directory.resolve("other.kch"));
        for (int i = 0; i < 12; i++) {
            new TerrainStore(directory, "host" + i).write(Collections.singletonList(
                    new TerrainRange(TerrainCell.at(0, 0), new byte[256])));
        }
        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(9, files.count());
        }
        assertTrue(Files.exists(directory.resolve("other.kch")));
        assertEquals(1, new TerrainStore(directory, "host11").read().size());
    }
}
