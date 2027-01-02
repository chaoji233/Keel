package dev.keel.netty.chunk;

import dev.keel.netty.chunk.storage.TerrainCell;
import dev.keel.netty.chunk.storage.TerrainRange;
import dev.keel.netty.chunk.storage.TerrainStore;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Select ranges for the next login without running a second compressor on the event loop. */
final class TerrainSelection {
    private static final int MIN_VARIETY = 16;
    private static final int MAX_VARIETY = 256;
    private static final int VARIETY_WEIGHT = 16;

    private static final class Entry {
        final ByteBuffer key;
        final TerrainRange range;
        final long seen;
        final long rank;

        Entry(TerrainRange range, ByteBuffer key, long seen, long rank) {
            this.key = key;
            this.range = range;
            this.seen = seen;
            this.rank = rank;
        }
    }

    private final long[] bitmap = new long[16];
    // Immutable literal views allow exact comparisons without hashing each range
    // during packet restoration. Tree depth stays bounded even for similar inputs.
    private final Map<ByteBuffer, Entry> byContent = new TreeMap<>();
    private final TreeSet<Entry> byRank = new TreeSet<>(Comparator
            .comparingLong((Entry e) -> e.rank).thenComparingLong(e -> e.seen));
    private long sequence;

    boolean contains(TerrainRange range) {
        return !byContent.isEmpty() && byContent.containsKey(ByteBuffer.wrap(range.data()));
    }

    void remember(TerrainCell cell, byte[] data) {
        remember(cell, data, null);
    }

    void remember(TerrainCell cell, byte[] data, TerrainRange pinned) {
        int variety = variety(data);
        if (variety < MIN_VARIETY) {
            return;
        }
        // A large, varied range earns up to 4096 observations of extra lifetime.
        // Repeated observations receive a separate capped bonus.
        long seen = ++sequence;
        long rank = seen + (long) variety * VARIETY_WEIGHT;
        if (byRank.size() == TerrainStore.LIMIT && rank < byRank.first().rank) {
            return;
        }
        TerrainRange range = pinned != null && pinned.data() == data ? pinned.at(cell) : TerrainRange.selected(cell, data);
        ByteBuffer key = ByteBuffer.wrap(data);
        // Replace the key too, so an equal literal cannot keep the old array alive.
        Entry previous = byContent.remove(key);
        // Keep frequently revisited terrain through a short trip without permanently pinning it.
        if (previous != null) {
            long previousBonus = previous.rank - previous.seen - (long) variety * VARIETY_WEIGHT;
            rank += Math.min(2048, 512 + Math.max(0, previousBonus));
        }
        Entry entry = new Entry(range, key, seen, rank);
        byContent.put(entry.key, entry);
        if (previous != null) {
            byRank.remove(previous);
        }
        byRank.add(entry);
        if (byRank.size() > TerrainStore.LIMIT) {
            byContent.remove(byRank.pollFirst().key);
        }
    }

    List<TerrainRange> entries() {
        List<TerrainRange> result = new ArrayList<>(byRank.size());
        for (Entry entry : byRank) {
            result.add(entry.range);
        }
        return result;
    }

    // Count occupied buckets of four-byte words. Collisions affect admission only.
    private int variety(byte[] data) {
        Arrays.fill(bitmap, 0L);
        int count = 0;
        for (int i = 0; i + 3 < data.length; i += 4) {
            int bucket = (31 * data[i] + 7 * data[i + 1] + 13 * data[i + 2] + data[i + 3]) & 1023;
            int word = bucket >>> 6;
            long bit = 1L << (bucket & 63);
            if ((bitmap[word] & bit) == 0) {
                bitmap[word] |= bit;
                if (++count == MAX_VARIETY) {
                    break;
                }
            }
        }
        return count;
    }
}
