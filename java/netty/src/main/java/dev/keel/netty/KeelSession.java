package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeException;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.play.PlayCompression;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

/** The negotiated application codec is independent of the underlying stream. */
public final class KeelSession {
    private static final AttributeKey<Integer> FEATURES = NettyTransport.key("keel:features");

    private KeelSession() {}

    static NativeSession create(KeelConfig settings, boolean server, boolean quic) throws NativeException {
        return create(settings, server, quic, 0);
    }

    static NativeSession create(KeelConfig settings, boolean server, boolean quic, int transport) throws NativeException {
        int offer = NativeSession.CAPABILITY_COMPACT_UPLINK | NativeSession.CAPABILITY_COMPACT_DOWNLINK
                | NativeSession.CAPABILITY_SERVER_TRAFFIC | NativeSession.CAPABILITY_PACKET_FRAGMENTS;
        if (settings.chunkCacheEnabled()) offer |= NativeSession.CAPABILITY_CHUNK_CACHE;
        if (NettyTransport.FIXED_ENTITY_IDS && settings.chunkCacheEnabled()) {
            offer |= NativeSession.CAPABILITY_ANVIL_LAYERS | NativeSession.CAPABILITY_SINGLE_LAYERS;
        }
        if (NettyTransport.FIXED_ENTITY_IDS && settings.playCompression()) offer |= NativeSession.CAPABILITY_TILE_GZIP;
        if (settings.heightmaps()) offer |= NativeSession.CAPABILITY_HEIGHTMAP;
        if (settings.chunkRetention()) offer |= NativeSession.CAPABILITY_CHUNK_RETENTION;
        if (quic && settings.adaptiveCompression()) offer |= NativeSession.CAPABILITY_ADAPTIVE_COMPRESSION;
        if (settings.playCompression()) offer |= NativeSession.CAPABILITY_PLAY | NativeSession.CAPABILITY_PAYLOAD_INDEX
                | NativeSession.CAPABILITY_UPDATE_DELTA | NativeSession.CAPABILITY_EXTENDED_UPDATES;
        if (quic && !NettyTransport.FIXED_ENTITY_IDS && settings.playCompression()) {
            offer |= NativeSession.CAPABILITY_SHORT_UPDATES;
        }
        if (settings.regionalOffers()) offer |= NativeSession.CAPABILITY_REGIONAL_OFFERS;
        if (settings.playCompression() && !settings.publicChannels().isEmpty()) offer |= NativeSession.CAPABILITY_PAYLOAD_CACHE;
        return NativeSession.create(server, NativeSession.ALGORITHM_ZSTD, settings.compressionLevel(),
                settings.compressionWindowLog(), settings.maxPeerWindowLog(), offer | transport);
    }

    static void activate(Channel channel, int features) {
        channel.attr(FEATURES).set(features);
    }

    /** Install in reverse receive order, immediately after the inner packet splitter. */
    public static void installPacketHandlers(Channel channel, boolean server, String splitter) {
        ChunkCache.install(channel, server, splitter);
        PlayCompression.install(channel, server, splitter);
        TrafficFeed.install(channel, server, splitter);
        PacketFragments.install(channel, server, splitter);
    }

    public static boolean active(Channel channel) {
        return channel != null && channel.attr(FEATURES).get() != null;
    }

    public static boolean supports(Channel channel, int feature) {
        Integer features = channel.attr(FEATURES).get();
        return features != null && (features & feature) == feature;
    }
}
