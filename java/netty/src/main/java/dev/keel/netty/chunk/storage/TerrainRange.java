package dev.keel.netty.chunk.storage;

import java.nio.ByteBuffer;

/** Immutable-by-ownership payload with a local hint about its last use. */
public final class TerrainRange {
    private final TerrainCell cell;
    private final byte[] data;
    private final ByteBuffer digest;

    public TerrainRange(TerrainCell cell, byte[] data) {
        this(cell, data, ByteBuffer.wrap(TerrainStore.digest(data)).asReadOnlyBuffer());
    }

    /** A newly selected literal only needs a content ID if the disk worker merges it. */
    public static TerrainRange selected(TerrainCell cell, byte[] data) {
        return new TerrainRange(cell, data, null);
    }

    private TerrainRange(TerrainCell cell, byte[] data, ByteBuffer digest) {
        this.cell = cell;
        this.data = data;
        this.digest = digest;
    }

    /** The content ID is independent of the location saved for the next visit. */
    public TerrainRange at(TerrainCell location) {
        return cell.distance(location) == 0 ? this : new TerrainRange(location, data, digest);
    }

    public TerrainCell cell() {
        return cell;
    }

    /** Shared literal. Callers must never mutate these bytes. */
    public byte[] data() {
        return data;
    }

    public ByteBuffer identifier() {
        return digest == null ? ByteBuffer.wrap(TerrainStore.digest(data)).asReadOnlyBuffer() : digest.duplicate();
    }
}
