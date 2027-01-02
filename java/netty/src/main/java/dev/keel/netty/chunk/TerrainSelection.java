package dev.keel.netty.chunk;

import dev.keel.netty.chunk.storage.TerrainCell;
import dev.keel.netty.chunk.storage.TerrainRange;
import dev.keel.netty.chunk.storage.TerrainStore;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.CRC32;

/** Select ranges for the next login without running a second compressor on the event loop. */
final class TerrainSelection {
    private static final int MIN_VARIETY = 16;
    private static final int MAX_VARIETY = 256;
    private static final int VARIETY_WEIGHT = 16;

    private static final class Entry {
        final Key key;
        final TerrainRange range;
        final long seen;
        final long rank;

        Entry(TerrainRange range, Key key, long seen, long rank) {
            this.key = key;
            this.range = range;
            this.seen = seen;
            this.rank = rank;
        }
    }

    // The CRC only selects a bucket. Keys share the range's immutable bytes.
    private static final class Key implements Comparable<Key> {
        private final byte[] bytes;
        private final int hash;

        Key(byte[] bytes, CRC32 crc) {
            this.bytes = bytes;
            crc.reset();
            crc.update(bytes);
            hash = (int) crc.getValue();
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            return other instanceof Key && Arrays.equals(bytes, ((Key) other).bytes);
        }

        // Keep heavily colliding HashMap buckets searchable as balanced trees.
        @Override public int compareTo(Key other) {
            return ByteBuffer.wrap(bytes).compareTo(ByteBuffer.wrap(other.bytes));
        }
    }

    private final long[] bitmap = new long[16];
    private final CRC32 crc = new CRC32();
    private final Map<Key, Entry> byContent = new HashMap<>();
    private final TreeSet<Entry> byRank = new TreeSet<>(Comparator
            .comparingLong((Entry e) -> e.rank).thenComparingLong(e -> e.seen));
    private long sequence;

    boolean contains(TerrainRange range) {
        return !byContent.isEmpty() && byContent.containsKey(new Key(range.data(), crc));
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
        Key key = new Key(data, crc);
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
        // Keep one complete word from a uniform prefix, then any partial word.
        int prefix = 1;
        while (prefix < data.length && data[prefix] == data[0]) prefix++;
        int start = Math.max(0, (prefix & ~3) - 4);
        if (data.length - start < MIN_VARIETY * 4) return 0;
        Arrays.fill(bitmap, 0L);
        int count = 0;
        for (int i = start; i + 3 < data.length; i += 4) {
            int bucket = (31 * data[i] + 7 * data[i + 1] + 13 * data[i + 2] + data[i + 3]) & 1023;
            int word = bucket >>> 6;
            long bit = 1L << (bucket & 63);
            long previous = bitmap[word];
            bitmap[word] = previous | bit;
            // Count a new bucket only when the old bit was clear.
            count += (int) (~previous >>> (bucket & 63)) & 1;
            if (count == MAX_VARIETY) break;
        }
        return count;
    }
}
