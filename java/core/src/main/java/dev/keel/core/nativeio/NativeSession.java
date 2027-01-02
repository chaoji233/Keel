package dev.keel.core.nativeio;

import java.nio.ByteBuffer;

/**
 * Java view of a sans-IO Keel session (handshake, framing and compression).
 *
 * <p>Not thread-safe: confine each instance to one thread, typically a Netty event loop.
 * All buffers must be direct.
 */
public final class NativeSession implements AutoCloseable {
    /** Codec algorithm ordinals shared with native code. */
    public static final int ALGORITHM_IDENTITY = 0;
    public static final int ALGORITHM_ZSTD = 1;

    /** Hello capability for clientbound chunk records on the ordered stream. */
    public static final int CAPABILITY_CHUNK_CACHE = 1;

    /** Hello capability for compact entity and light updates on the ordered stream. */
    public static final int CAPABILITY_PLAY = 2;
    public static final int CAPABILITY_HEIGHTMAP = 4;
    public static final int CAPABILITY_ADAPTIVE_COMPRESSION = 16;
    public static final int CAPABILITY_CHUNK_RETENTION = 32;
    public static final int CAPABILITY_PAYLOAD_INDEX = 64;
    // Bit 7 is retired. Keep subsequent assignments stable for older peers.
    public static final int CAPABILITY_PAYLOAD_CACHE = 256;
    public static final int CAPABILITY_REGIONAL_OFFERS = 512;
    public static final int CAPABILITY_SERVER_TRAFFIC = 1024;
    public static final int CAPABILITY_ANVIL_LAYERS = 2048;
    /** Short serverbound batches use the negotiated native history. */
    public static final int CAPABILITY_COMPACT_UPLINK = 4096;
    public static final int CAPABILITY_UPDATE_DELTA = 8192;
    public static final int CAPABILITY_SINGLE_LAYERS = 16384;
    public static final int CAPABILITY_EXTENDED_UPDATES = 32768;
    public static final int CAPABILITY_TILE_GZIP = 65536;
    /** Compact server-to-client frames, independent of compact uploads. */
    public static final int CAPABILITY_COMPACT_DOWNLINK = 1 << 17;

    /** Split large clientbound packets before Minecraft's 21-bit length prefix. */
    public static final int CAPABILITY_PACKET_FRAGMENTS = 1 << 18;

    /** Permit short records in the negotiated sparse update history. */
    public static final int CAPABILITY_SHORT_UPDATES = 1 << 23;

    private long handle;

    private NativeSession(long handle) {
        this.handle = handle;
    }

    /** Creates a client session; its hello is immediately pending in the wire output. */
    public static NativeSession client(int algorithm, int level, int windowLog, int maxPeerWindowLog)
            throws NativeException {
        return create(false, algorithm, level, windowLog, maxPeerWindowLog, 0);
    }

    /** Creates a server session that waits for the client's hello. */
    public static NativeSession server(int algorithm, int level, int windowLog, int maxPeerWindowLog)
            throws NativeException {
        return create(true, algorithm, level, windowLog, maxPeerWindowLog, 0);
    }

    /** Creates a session advertising the optional features implemented by its application. */
    public static NativeSession create(boolean server, int algorithm, int level, int windowLog,
                                       int maxPeerWindowLog, int capabilities) throws NativeException {
        return new NativeSession(NativeBridge.sessionCreate(server, algorithm, level, windowLog,
                maxPeerWindowLog, capabilities));
    }

    /** Features selected by both peers, or zero before acceptance. */
    public int capabilities() throws NativeException {
        return NativeBridge.sessionCapabilities(handle());
    }

    /** Hint for one negotiated, server-side terrain write. */
    public void setBandwidthLimited(boolean limited) throws NativeException {
        NativeBridge.sessionSetBandwidthLimited(handle(), limited);
    }

    /** Encodes Minecraft bytes; returns the number of wire bytes now pending. */
    public int write(ByteBuffer src, int offset, int length) throws NativeException {
        return NativeBridge.sessionWrite(handle(), src, offset, length);
    }

    /**
     * Decodes peer bytes; returns the number of Minecraft bytes now pending.
     *
     * <p>If the handshake is rejected this throws, but the rejection may still be pending
     * in the wire output and should be flushed before closing.
     */
    public int read(ByteBuffer src, int offset, int length) throws NativeException {
        return NativeBridge.sessionRead(handle(), src, offset, length);
    }

    /**
     * Advances the input position and returns pending output. Drain that output
     * before continuing with any remaining input. A paused reader that leaves
     * output pending still gets the strict buffer limit of {@link #read}.
     */
    public int readChunk(ByteBuffer input) throws NativeException {
        int result = NativeBridge.sessionReadChunk(handle(), input, input.position(), input.remaining());
        input.position(input.limit() + Math.min(result, 0));
        return result < 0 ? pendingApp() : result;
    }

    /** True once the peer hello has been received and validated. */
    public boolean peerAccepted() throws NativeException {
        return NativeBridge.sessionPeerAccepted(handle());
    }

    public int pendingWire() throws NativeException {
        return NativeBridge.sessionPendingWire(handle());
    }

    public int pendingApp() throws NativeException {
        return NativeBridge.sessionPendingApp(handle());
    }

    public int drainWire(ByteBuffer dst, int offset, int length) throws NativeException {
        return NativeBridge.sessionDrainWire(handle(), dst, offset, length);
    }

    public int drainApp(ByteBuffer dst, int offset, int length) throws NativeException {
        return NativeBridge.sessionDrainApp(handle(), dst, offset, length);
    }

    /** Returns {@code [appBytesOut, wireBytesOut, appBytesIn, wireBytesIn]}. */
    public long[] stats() throws NativeException {
        long[] out = new long[4];
        NativeBridge.sessionStats(handle(), out);
        return out;
    }

    @Override
    public void close() {
        long h = handle;
        handle = 0;
        NativeBridge.sessionFree(h);
    }

    long handle() {
        if (handle == 0) {
            throw new IllegalStateException("session is closed");
        }
        return handle;
    }
}
