package dev.keel.netty.play;

import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.KeelSession;
import dev.keel.netty.NettyTransport;
import dev.keel.netty.chunk.ChunkCache;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

/** Clientbound transforms on the logical channel, independent of terrain caching. */
public final class PlayCompression {
    static final int ENTITY = 0x80;
    static final int LIGHT = 0xe0;
    /** Extra byte before a multi-byte packet ID that overlaps a play tag. */
    public static final int ESCAPE = 0xe1;
    static final int DEFINE = 0xe2;
    static final int PAYLOAD = 0xe3;
    static final int SEED = 0xe4;
    static final int PATCH = 0xe5;
    static final int LARGE_SEED = 0xe6;
    static final int LARGE_PATCH = 0xe7;
    static final int SPLICE = 0xe8;
    static final int LARGE_SPLICE = 0xe9;
    static final int TILE = 0xea;
    private static final AttributeKey<PlayCompression> KEY = NettyTransport.key("keel:play");

    private EntityCodec entities;
    private LightCodec lights;
    private final boolean indexed;
    private final boolean legacyLight;
    private final int lastTag;
    private final boolean shortUpdates;
    private TileGzip tiles;
    private UpdateDelta.Sender updates;
    private PayloadIndex payloads;

    PlayCompression() {
        this(false);
    }

    PlayCompression(boolean indexed) {
        this(indexed, false);
    }

    PlayCompression(boolean indexed, boolean legacyLight) {
        this(indexed, legacyLight, false);
    }

    PlayCompression(boolean indexed, boolean legacyLight, boolean delta) {
        this(indexed, legacyLight, delta ? PATCH : indexed ? PAYLOAD : ESCAPE);
    }

    PlayCompression(boolean indexed, boolean legacyLight, int lastTag) {
        this(indexed, legacyLight, lastTag, false);
    }

    PlayCompression(boolean indexed, boolean legacyLight, int lastTag, boolean shortUpdates) {
        this.shortUpdates = shortUpdates;
        this.lastTag = lastTag;
        this.indexed = indexed;
        this.legacyLight = legacyLight;
    }

    public static void install(Channel channel, boolean server, String splitter) {
        if (!KeelSession.supports(channel, NativeSession.CAPABILITY_PLAY)) {
            return;
        }
        boolean indexed = KeelSession.supports(channel, NativeSession.CAPABILITY_PAYLOAD_INDEX);
        boolean delta = indexed && KeelSession.supports(channel, NativeSession.CAPABILITY_UPDATE_DELTA);
        boolean extended = delta && KeelSession.supports(channel, NativeSession.CAPABILITY_EXTENDED_UPDATES);
        boolean shortUpdates = extended && KeelSession.supports(channel, NativeSession.CAPABILITY_SHORT_UPDATES);
        boolean tile = extended && NettyTransport.FIXED_ENTITY_IDS
                && KeelSession.supports(channel, NativeSession.CAPABILITY_TILE_GZIP);
        int lastTag = tile ? TILE : extended ? LARGE_SPLICE : delta ? PATCH : indexed ? PAYLOAD : ESCAPE;
        boolean legacyLight = ChunkCache.format(channel) == ChunkCache.Format.HEIGHTMAPS;
        PayloadCache.install(channel, server, splitter);
        if (server) {
            channel.attr(KEY).setIfAbsent(new PlayCompression(indexed, legacyLight, lastTag, shortUpdates));
        } else if (channel.pipeline().get(PlayDecoder.class) == null) {
            channel.pipeline().addAfter(splitter, "keel_play", new PlayDecoder(legacyLight, lastTag, shortUpdates));
        }
    }

    public static void encode(Channel channel, String name, ByteBuf packet) {
        PlayCompression codec = channel.attr(KEY).get();
        if (codec != null) {
            try {
                codec.encode(name, packet);
            } catch (RuntimeException failure) {
                // Never use a partially advanced history for a later write.
                channel.close();
                throw failure;
            }
        }
    }

    void encode(String name, ByteBuf packet) {
        if (!packet.isReadable()) {
            return;
        }
        int start = packet.readerIndex();
        int id = packet.getUnsignedByte(start);
        if (id >= ENTITY) {
            // Preserve multi-byte packet IDs, including ones from modded registries.
            if (id <= lastTag) {
                packet.ensureWritable(1);
                for (int i = packet.writerIndex(); i > start; i--) {
                    packet.setByte(i, packet.getByte(i - 1));
                }
                packet.setByte(start, ESCAPE).writerIndex(packet.writerIndex() + 1);
            }
            return;
        }
        boolean payload = "custom_payload".equals(name);
        boolean score = shortUpdates && "set_score".equals(name) && packet.readableBytes() < UpdateDelta.MIN;
        if (lastTag >= PATCH && (payload || score || "block_entity_data".equals(name))) {
            if (!payload && !score && lastTag == TILE) {
                if (tiles == null) tiles = new TileGzip();
                if (tiles.encode(packet)) return;
            }
            if (updates == null) updates = new UpdateDelta.Sender(lastTag >= LARGE_SPLICE);
            if (updates.encode(packet, payload, score)) return;
        }
        if (indexed && payload) {
            if (payloads == null) {
                payloads = new PayloadIndex();
            }
            payloads.encode(packet);
            return;
        }
        if ("light_update".equals(name)) {
            if (lights == null) {
                lights = new LightCodec(legacyLight);
            }
            lights.encode(packet);
            return;
        }
        EntityCodec.Kind kind = EntityCodec.kind(name);
        if (kind != null) {
            if (entities == null) {
                entities = new EntityCodec();
            }
            entities.encode(kind, packet);
        }
    }
}
