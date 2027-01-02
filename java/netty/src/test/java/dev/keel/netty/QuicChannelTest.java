package dev.keel.netty;

import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.core.nativeio.QuicServer;
import dev.keel.core.nativeio.QuicStats;
import dev.keel.netty.chunk.ChunkCache;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class QuicChannelTest {
    private final InetAddress host = InetAddress.getLoopbackAddress();
    private final NioEventLoopGroup loops = new NioEventLoopGroup(2);
    private final AtomicInteger initialized = new AtomicInteger();

    @BeforeAll
    static void load() {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()), () -> "load failed: " + NativeLibrary.failure());
    }

    @AfterEach
    void stop() {
        loops.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private ChannelFuture connect(int port, Consumer<Channel> init) {
        return connect(port, init, KeelConfig.DEFAULTS);
    }

    private ChannelFuture connect(int port, Consumer<Channel> init, KeelConfig settings) {
        Bootstrap bootstrap = new Bootstrap().group(loops).channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override protected void initChannel(Channel channel) {
                        initialized.incrementAndGet();
                        init.accept(channel);
                    }
                });
        return FallbackConnector.connect(bootstrap, host, port, settings);
    }

    @Test void pausingQuicRejectsNewSessionsAndLeavesExistingStreamsUsable() throws Exception {
        AtomicReference<KeelConfig> settings = new AtomicReference<>(KeelConfig.DEFAULTS);
        ServerMetrics owner = new ServerMetrics();
        CompletableFuture<Channel> accepted = new CompletableFuture<>();
        CompletableFuture<Integer> received = new CompletableFuture<>();
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel ch) {
                ConnectionMetrics.install(ch, true);
                accepted.complete(ch);
            }
        };
        QuicServer.Acceptor gate = QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, settings::get, owner);
        try (QuicServer server = QuicServer.bind(host, 0, "cubic", gate)) {
            Channel client = connect(server.port(), ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                    received.complete((int) data.readUnsignedByte());
                }
            })).sync().channel();
            try {
                Channel existing = accepted.get(3, TimeUnit.SECONDS);
                settings.set(KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.QUIC, "false")));
                try (ServerSocket tcp = new ServerSocket(0, 1, host)) {
                    KeelConfig target = KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.PORT,
                            Integer.toString(server.port())));
                    Channel fallback = connect(tcp.getLocalPort(), ch -> {}, target).sync().channel();
                    try {
                        assertInstanceOf(NioSocketChannel.class, fallback);
                    } finally {
                        fallback.close().sync();
                    }
                }
                owner.setBatching(false);
                existing.writeAndFlush(Unpooled.buffer(1).writeByte(42)).sync();
                assertEquals(42, received.get(3, TimeUnit.SECONDS).intValue());
                settings.set(KeelConfig.DEFAULTS);
                owner.setBatching(true);
                Channel another = connect(server.port(), ch -> {}).sync().channel();
                try {
                    assertInstanceOf(QuicChannel.class, another);
                    assertTrue(existing.isActive());
                } finally {
                    another.close().sync();
                }
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void acceptedChannelRestoresContextLoaderOnLazyWorker() throws Exception {
        ClassLoader expected = Thread.currentThread().getContextClassLoader();
        assertNotNull(expected);
        NioEventLoopGroup serverLoops = new NioEventLoopGroup(1, task -> {
            Thread thread = new Thread(task, "keel-test-null-context");
            thread.setContextClassLoader(null);
            return thread;
        });
        CompletableFuture<ClassLoader> context = new CompletableFuture<>();
        ChannelInitializer<Channel> initializer = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                context.complete(Thread.currentThread().getContextClassLoader());
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(serverLoops, new InetSocketAddress(host, 0), initializer, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), channel -> {}).sync().channel();
            try {
                assertSame(expected, context.get(5, TimeUnit.SECONDS));
            } finally {
                client.close().syncUninterruptibly();
            }
        } finally {
            serverLoops.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void terrainClassificationRequiresAnEntireLengthPrefixedRecord() {
        ByteBuf buf = Unpooled.buffer().writeByte(0).skipBytes(1);
        try {
            buf.writeByte(0x80).writeByte(1).writeInt(-1).writeByte(15).writeZero(123);
            assertTrue(QuicChannel.isTerrainRecord(buf));
            assertEquals(1, buf.readerIndex());
            buf.setByte(7, 14);
            assertFalse(QuicChannel.isTerrainRecord(buf));
            buf.setByte(7, 15).writeByte(0);
            assertFalse(QuicChannel.isTerrainRecord(buf));
            buf.clear().writeZero(2);
            assertFalse(QuicChannel.isTerrainRecord(buf));
        } finally {
            buf.release();
        }
    }

    @Test void preBatchPressureRequiresQueueOrExcessRtt() {
        assertFalse(ConnectionMetrics.terrainPressure(0, 0, 99000, 40));
        assertFalse(ConnectionMetrics.terrainPressure(3071, 45000, 65000, 40));
        assertTrue(ConnectionMetrics.terrainPressure(3072, 0, 0, 40));
        assertTrue(ConnectionMetrics.terrainPressure(0, 45000, 65001, 40));
        assertFalse(ConnectionMetrics.terrainPressure(0, 45000, 65001, 50));
    }

    @Test
    void negotiatedTerrainAndControlsPreserveEncryptedOrder(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keel.properties");
        Files.write(file, java.util.Arrays.asList("compression.adaptive=true",
                "chunks.interactionHoldMillis=3000"));
        KeelConfig all = KeelConfig.load(file);
        int features = NativeSession.CAPABILITY_HEIGHTMAP
                | NativeSession.CAPABILITY_ADAPTIVE_COMPRESSION;
        byte[] terrain = new byte[8194];
        new Random(11).nextBytes(terrain);
        ByteBuffer.wrap(terrain).put((byte) 0x80).put((byte) 64).putInt(-1).put((byte) 15);
        byte[] expected = ByteBuffer.allocate(terrain.length * 2 + 2).put((byte) 7).put(terrain).put(terrain)
                .put((byte) 9).array();
        for (KeelConfig local : new KeelConfig[]{all, KeelConfig.DEFAULTS}) {
            CompletableFuture<QuicChannel> accepted = new CompletableFuture<>();
            CompletableFuture<byte[]> result = new CompletableFuture<>();
            ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
                @Override protected void initChannel(Channel ch) throws Exception {
                    QuicChannel quic = (QuicChannel) ch;
                    quic.enableEncryption(cipher(Cipher.DECRYPT_MODE), cipher(Cipher.ENCRYPT_MODE));
                    ConnectionMetrics.install(ch, true);
                    accepted.complete(quic);
                }
            };
            try (QuicServer server = QuicServer.bind(host, 0, "bbr",
                    QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, all))) {
                Cipher decrypt = cipher(Cipher.DECRYPT_MODE);
                Cipher encrypt = cipher(Cipher.ENCRYPT_MODE);
                Channel client = connect(server.port(), ch -> {
                    ((QuicChannel) ch).enableEncryption(decrypt, encrypt);
                    ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                        final ByteBuffer received = ByteBuffer.allocate(expected.length);
                        @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                            received.put(data.nioBuffer());
                            if (!received.hasRemaining()) result.complete(received.array());
                        }
                    });
                }, local).sync().channel();
                try {
                    QuicChannel sender = accepted.get(3, TimeUnit.SECONDS);
                    assertEquals(local == all, sender.supports(features));
                    assertEquals(local == all, ((QuicChannel) client).supports(features));
                    assertTrue(sender.supports(NativeSession.CAPABILITY_HEIGHTMAP));
                    sender.eventLoop().submit(() -> {
                        ConnectionMetrics metrics = ConnectionMetrics.of(sender);
                        metrics.packetReceived("move_player_pos", Unpooled.EMPTY_BUFFER, 0, 0);
                        assertFalse(metrics.interacting(all.interactionHoldMillis()));
                        metrics.packetReceived("attack", Unpooled.EMPTY_BUFFER, 0, 0);
                        assertTrue(metrics.interacting(all.interactionHoldMillis()));
                        sender.setBandwidthLimited(true);
                        sender.write(Unpooled.buffer().writeByte(7));
                        sender.write(Unpooled.wrappedBuffer(terrain));
                        sender.write(Unpooled.wrappedBuffer(terrain));
                        sender.writeAndFlush(Unpooled.buffer().writeByte(9));
                    }).sync();
                    assertArrayEquals(expected, result.get(4, TimeUnit.SECONDS));
                } finally {
                    client.close().sync();
                }
            }
        }
    }

    @Test
    void eitherEndpointCanDisableChunkCachingWithoutLosingQuic(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keel.properties");
        Files.write(file, java.util.Collections.singletonList("chunkCache.enabled=false"));
        KeelConfig off = KeelConfig.load(file);
        KeelConfig on = KeelConfig.DEFAULTS;
        for (KeelConfig serverSettings : new KeelConfig[]{on, off}) {
            for (KeelConfig clientSettings : new KeelConfig[]{on, off}) {
                CompletableFuture<Channel> accepted = new CompletableFuture<>();
                ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
                    @Override protected void initChannel(Channel channel) {
                        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
                        ChunkCache.install(channel, true, "splitter");
                        accepted.complete(channel);
                    }
                };
                try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                        QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, serverSettings))) {
                    Channel client = connect(server.port(), channel -> {
                        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
                        ChunkCache.install(channel, false, "splitter");
                    }, clientSettings).sync().channel();
                    try {
                        assertInstanceOf(QuicChannel.class, client);
                        boolean expected = serverSettings == on && clientSettings == on;
                        QuicChannel quic = (QuicChannel) client;
                        assertTrue(quic.supports(NativeSession.CAPABILITY_PLAY | NativeSession.CAPABILITY_PAYLOAD_INDEX));
                        assertEquals(expected, quic.supports(NativeSession.CAPABILITY_CHUNK_RETENTION));
                        assertEquals(expected, quic.supports(NativeSession.CAPABILITY_REGIONAL_OFFERS));
                        assertFalse(quic.supports(NativeSession.CAPABILITY_PAYLOAD_CACHE));
                        assertEquals(expected, ChunkCache.stats(client) != null);
                        assertEquals(expected, ChunkCache.stats(accepted.get(3, TimeUnit.SECONDS)) != null);
                    } finally {
                        client.close().sync();
                    }
                }
            }
        }
    }

    @Test
    void playCompressionNegotiatesIndependentlyOfTerrain(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keel.properties");
        Files.write(file, java.util.Arrays.asList("compression.play=false", "chunkCache.retention=false"));
        KeelConfig disabled = KeelConfig.load(file);
        KeelConfig enabled = KeelConfig.DEFAULTS;
        for (KeelConfig settings : new KeelConfig[]{enabled, disabled}) {
            ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
                @Override protected void initChannel(Channel channel) {
                    channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                }
            };
            try (QuicServer server = QuicServer.bind(host, 0, "bbr",
                    QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, settings))) {
                for (KeelConfig local : new KeelConfig[]{enabled, disabled}) {
                    Channel channel = connect(server.port(), ignored -> {}, local).sync().channel();
                    try {
                        QuicChannel quic = assertInstanceOf(QuicChannel.class, channel);
                        boolean both = settings == enabled && local == enabled;
                        assertEquals(both, quic.supports(NativeSession.CAPABILITY_PLAY));
                        assertFalse(quic.supports(0x80), "Retired capability must stay disabled");
                        assertEquals(both, quic.supports(NativeSession.CAPABILITY_PAYLOAD_INDEX));
                        assertEquals(both, quic.supports(NativeSession.CAPABILITY_SHORT_UPDATES));
                        assertEquals(both, quic.supports(NativeSession.CAPABILITY_CHUNK_RETENTION));
                        assertTrue(quic.supports(NativeSession.CAPABILITY_CHUNK_CACHE));
                    } finally {
                        channel.close().sync();
                    }
                }
            }
        }
    }

    @Test
    void exchangesFragmentedDataAndResumesPausedReads() throws Exception {
        CompletableFuture<Channel> echoed = new CompletableFuture<>();
        byte[] sent = new byte[512 * 1024];
        new Random(731).nextBytes(sent);
        byte[] received = new byte[sent.length];
        CompletableFuture<Void> complete = new CompletableFuture<>();
        ChannelInitializer<Channel> echo = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ctx.writeAndFlush(msg).addListener(done -> echoed.complete(channel));
                    }
                });
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), echo, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> {
                ch.config().setAutoRead(false);
                ConnectionMetrics.install(ch, false);
                ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    private int position;

                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                        int len = data.readableBytes();
                        data.readBytes(received, position, len);
                        position += len;
                        if (position == received.length) {
                            complete.complete(null);
                        }
                    }
                });
            }).sync().channel();
            try {
                assertInstanceOf(QuicChannel.class, client);
                assertEquals(1, initialized.get());
                client.write(Unpooled.wrappedBuffer(sent, 0, 7));
                client.writeAndFlush(client.alloc().directBuffer().writeBytes(sent, 7, sent.length - 7)).sync();
                Channel peer = echoed.get(5, TimeUnit.SECONDS);
                assertFalse(complete.isDone());
                client.config().setAutoRead(true);
                complete.get(5, TimeUnit.SECONDS);
                assertArrayEquals(sent, received);
                QuicChannel quic = (QuicChannel) client;
                assertTrue(quic.wireBytesSent() > sent.length, "hello and frame headers are counted");
                assertTrue(quic.wireBytesReceived() > sent.length);
                QuicStats stats = quic.quicStats();
                assertNotNull(stats);
                assertTrue(stats.udpBytesSent() > quic.wireBytesSent(), "UDP adds QUIC overhead");
                assertTrue(stats.udpDatagrams() > 0);
                TrafficMonitor monitor = new TrafficMonitor();
                ConnectionMetrics metrics = ConnectionMetrics.of(client);
                monitor.sample(metrics, false, 1000);
                monitor.cycleMode();
                monitor.layout((key, args) -> key, metrics);
                TrafficTable table = monitor.table();
                assertEquals("Keel (QUIC)", table.row(0).cell(0));
                assertEquals("keel.traffic.latency", table.row(1).cell(0));
                assertEquals("keel.traffic.loss", table.row(1).cell(1));
                assertEquals("keel.traffic.network_bandwidth", table.row(2).cell(0));
                assertTrue(table.size() <= 4);
                monitor.cycleMode();
                monitor.layout((key, args) -> key, metrics);
                assertEquals("keel.traffic.udp", table.row(9).cell(0));
                assertEquals("QUIC", table.row(10).cell(2));
                assertEquals("keel.traffic.network_total", table.row(14).cell(0));
                assertNotEquals("0 B", table.row(14).cell(2));
                client.close().sync();
                assertNull(quic.quicStats());
                assertTrue(peer.closeFuture().await(5, TimeUnit.SECONDS));
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void serverDrainsModpackLoginBurstButRejectsOversizedBacklogs() throws Exception {
        ServerMetrics owner = new ServerMetrics();
        CompletableFuture<Channel> accepted = new CompletableFuture<>();
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel ch) {
                ConnectionMetrics.install(ch, true);
                accepted.complete(ch);
            }
        };
        // ATM9 queued about 57 MiB before compression. Keep enough unique data per
        // block to exercise native backpressure without sending 57 MiB on the wire.
        int blocks = 57;
        byte[][] data = new byte[8][1 << 20];
        Random random = new Random(43);
        byte[] prefix = new byte[64 << 10];
        for (byte[] block : data) {
            random.nextBytes(prefix);
            System.arraycopy(prefix, 0, block, 0, prefix.length);
        }
        CRC32 expected = new CRC32();
        for (int i = 0; i < blocks; i++) expected.update(data[i % data.length]);
        CompletableFuture<Long> received = new CompletableFuture<>();
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, KeelConfig.DEFAULTS, owner))) {
            Channel client = connect(server.port(), ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                final CRC32 crc = new CRC32();
                int remaining = blocks << 20;

                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf bytes) {
                    remaining -= bytes.readableBytes();
                    crc.update(bytes.nioBuffer());
                    if (remaining == 0) received.complete(crc.getValue());
                }
            })).sync().channel();
            try {
                Channel sender = accepted.get(3, TimeUnit.SECONDS);
                assertTrue(ConnectionMetrics.of(sender).belongsTo(owner));
                assertTrue(KeelSession.supports(sender, NativeSession.CAPABILITY_COMPACT_DOWNLINK));
                assertTrue(KeelSession.supports(client, NativeSession.CAPABILITY_COMPACT_DOWNLINK));
                writeBurst(sender, data, blocks).sync();
                assertEquals(expected.getValue(), received.get(8, TimeUnit.SECONDS).longValue());
                assertTrue(sender.isActive());
                assertQueueFull(sender, data, 65);
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void clientRetainsSmallerOutboundLimit() throws Exception {
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {}
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> {}).sync().channel();
            try {
                assertQueueFull(client, new byte[1][1 << 20], 17);
            } finally {
                client.close().sync();
            }
        }
    }

    private static ChannelFuture writeBurst(Channel sender, byte[][] data, int blocks) throws Exception {
        return sender.eventLoop().submit(() -> {
            ChannelFuture first = sender.write(Unpooled.wrappedBuffer(data[0]));
            for (int i = 1; i < blocks; i++) sender.write(Unpooled.wrappedBuffer(data[i % data.length]));
            sender.flush();
            return first;
        }).get(3, TimeUnit.SECONDS);
    }

    private static void assertQueueFull(Channel sender, byte[][] data, int blocks) throws Exception {
        ChannelFuture first = writeBurst(sender, data, blocks);
        assertTrue(first.await(3, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, first.cause());
        assertTrue(first.cause().getMessage().contains("QUIC outbound queue full"));
        assertTrue(sender.closeFuture().await(3, TimeUnit.SECONDS));
    }

    @Test
    void nativePressurePausesThenResumesFlushedWritesInOrder() throws Exception {
        byte[] payload = new byte[2 << 20];
        new Random(43).nextBytes(payload);
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        ChannelInitializer<Channel> sink = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    private final byte[] data = new byte[payload.length];
                    private int offset;

                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf bytes) {
                        int length = bytes.readableBytes();
                        bytes.readBytes(data, offset, length);
                        offset += length;
                        if (offset == data.length) {
                            received.complete(data);
                        }
                    }
                });
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), sink, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> {}).sync().channel();
            try {
                CompletableFuture<Boolean> paused = new CompletableFuture<>();
                CompletableFuture<Boolean> drained = new CompletableFuture<>();
                client.eventLoop().execute(() -> {
                    // Raise the ordinary Netty watermark to isolate the native signal.
                    client.config().setWriteBufferWaterMark(new io.netty.channel.WriteBufferWaterMark(3 << 20, 4 << 20));
                    client.write(Unpooled.wrappedBuffer(payload, 0, 1 << 20)).addListener(done ->
                            paused.complete(done.isSuccess() && !client.isWritable()));
                    client.writeAndFlush(Unpooled.wrappedBuffer(payload, 1 << 20, 1 << 20)).addListener(done ->
                            drained.complete(done.isSuccess()));
                });
                assertTrue(paused.get(5, TimeUnit.SECONDS));
                assertTrue(drained.get(5, TimeUnit.SECONDS));
                assertArrayEquals(payload, received.get(8, TimeUnit.SECONDS));
                assertTrue(client.eventLoop().submit(client::isWritable).sync().getNow());
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void serverBurstDrainsFlushedBytesOnlyAndPreservesOrder() throws Exception {
        CompletableFuture<Channel> accepted = new CompletableFuture<>();
        CompletableFuture<Integer> received = new CompletableFuture<>();
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                ConnectionMetrics.install(channel, true);
                accepted.complete(channel);
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                int count, value;
                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                    while (data.isReadable()) {
                        value = value << 8 | data.readUnsignedByte();
                        if (++count == 4) received.complete(value);
                    }
                }
            })).sync().channel();
            try {
                Channel sender = accepted.get(3, TimeUnit.SECONDS);
                assertNull(client.pipeline().get("keel_burst"));
                assertNotNull(sender.pipeline().get("keel_burst"));
                ChannelFuture[] writes = sender.eventLoop().submit(() -> {
                    ConnectionMetrics.of(sender).packetSent("level_chunk_with_light", Unpooled.EMPTY_BUFFER, 0, 0);
                    // Bypass the ordinary same-turn consolidator for separate flushes.
                    ChannelHandlerContext head = sender.pipeline().context("keel_flush");
                    head.writeAndFlush(Unpooled.buffer().writeByte(1));
                    head.writeAndFlush(Unpooled.buffer().writeByte(2));
                    ChannelFuture third = head.writeAndFlush(Unpooled.buffer().writeByte(3));
                    ChannelFuture fourth = head.write(Unpooled.buffer().writeByte(4));
                    return new ChannelFuture[]{third, fourth};
                }).get(3, TimeUnit.SECONDS);
                assertTrue(writes[0].await(3, TimeUnit.SECONDS));
                assertTrue(writes[0].isSuccess());
                assertFalse(writes[1].isDone());
                sender.flush();
                assertEquals(0x01020304, received.get(3, TimeUnit.SECONDS).intValue());
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void mergesAdjacentFlushesAndDrainsTheLastWriteWithoutAnotherTick() throws Exception {
        CompletableFuture<Long> sent = new CompletableFuture<>();
        CompletableFuture<Integer> received = new CompletableFuture<>();
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    private int value;
                    private int count;

                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                        while (data.isReadable()) {
                            value = (value << 8) | data.readUnsignedByte();
                            if (++count == 3) {
                                received.complete(value);
                            }
                        }
                    }
                });
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, KeelConfig.DEFAULTS))) {
            QuicChannel client = (QuicChannel) connect(server.port(), ch -> {}).sync().channel();
            try {
                client.eventLoop().execute(() -> {
                    long before = client.wireBytesSent();
                    client.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {1}));
                    client.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {2}));
                    client.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {3})).addListener(done ->
                            sent.complete(client.wireBytesSent() - before));
                });
                assertEquals(5L, sent.get(5, TimeUnit.SECONDS).longValue());
                assertEquals(0x010203, received.get(5, TimeUnit.SECONDS).intValue());
            } finally {
                client.close().sync();
            }
        }
    }

    static Cipher cipher(int mode) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
        byte[] key = new byte[16];
        cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return cipher;
    }

    @Test
    void splitLoginOptionsFlushCleartextAcknowledgementBeforeOutboundEncryption() throws Exception {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        ChannelInitializer<Channel> serverInit = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel ch) {
                ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override public void channelActive(ChannelHandlerContext ctx) {
                        ctx.writeAndFlush(ctx.alloc().buffer().writeByte(1));
                    }

                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
                        if (data.readableBytes() != 1 || data.readByte() != 2) {
                            result.completeExceptionally(new IOException("Missing cleartext acknowledgement"));
                            return;
                        }
                        ((QuicChannel) ch).enableEncryption(cipher(Cipher.DECRYPT_MODE), cipher(Cipher.ENCRYPT_MODE));
                        ctx.writeAndFlush(ctx.alloc().buffer().writeByte(3));
                    }
                });
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), serverInit, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
                    int value = data.readUnsignedByte();
                    if (value == 1) {
                        QuicChannel quic = (QuicChannel) ch;
                        assertFalse(quic.encryptionEnabled());
                        quic.enableInboundEncryption(cipher(Cipher.DECRYPT_MODE));
                        assertFalse(quic.encryptionEnabled());
                        ctx.writeAndFlush(ctx.alloc().buffer().writeByte(2));
                        quic.enableOutboundEncryption(cipher(Cipher.ENCRYPT_MODE));
                        assertTrue(quic.encryptionEnabled());
                    } else {
                        result.complete(value);
                    }
                }
            })).sync().channel();
            try {
                assertEquals(3, result.get(5, TimeUnit.SECONDS));
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void compressesBeforeLoginEncryptionAndAccountsForWireBytes() throws Exception {
        CompletableFuture<byte[]> reply = new CompletableFuture<>();
        byte[] payload = new byte[128 * 1024];
        java.util.Arrays.fill(payload, (byte) 73);
        ChannelInitializer<Channel> echo = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
                        QuicChannel quic = (QuicChannel) channel;
                        if (!quic.encryptionEnabled()) {
                            if (data.readableBytes() != 1 || data.readByte() != 42) {
                                throw new IOException("Invalid cleartext marker");
                            }
                            quic.enableEncryption(cipher(Cipher.DECRYPT_MODE), cipher(Cipher.ENCRYPT_MODE));
                            ctx.writeAndFlush(Unpooled.wrappedBuffer(payload));
                        } else {
                            ctx.writeAndFlush(data.retain());
                        }
                    }
                });
            }
        };
        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), echo, KeelConfig.DEFAULTS))) {
            Channel client = connect(server.port(), ch -> {
                ConnectionMetrics.install(ch, false);
                ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    private boolean first = true;

                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) {
                        if (first) {
                            first = false;
                            ctx.write(data.readRetainedSlice(17));
                            ctx.writeAndFlush(data.retain());
                        } else {
                            byte[] bytes = new byte[data.readableBytes()];
                            data.readBytes(bytes);
                            reply.complete(bytes);
                        }
                    }
                });
            }).sync().channel();
            try {
                Cipher decrypt = cipher(Cipher.DECRYPT_MODE);
                Cipher encrypt = cipher(Cipher.ENCRYPT_MODE);
                // Register before dispatch so a fast loopback reply cannot overtake the cipher switch.
                ChannelPromise login = client.newPromise();
                login.addListener(done -> {
                    if (done.isSuccess()) ((QuicChannel) client).enableEncryption(decrypt, encrypt);
                    else reply.completeExceptionally(done.cause());
                });
                client.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {42}), login);
                assertArrayEquals(payload, reply.get(10, TimeUnit.SECONDS));
                ConnectionMetrics metrics = ConnectionMetrics.of(client);
                assertEquals(((QuicChannel) client).wireBytesReceived(), metrics.streamBytesReceived());
                assertTrue(metrics.streamBytesSent() < 1024);
                assertTrue(metrics.streamBytesReceived() < 1024);
            } finally {
                client.close().sync();
            }
        }
    }

    @Test
    void serverWindowLimitRejectsBeforeStartingMinecraft(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("keel.properties");
        Files.write(file, java.util.Collections.singletonList("compression.maxPeerWindowLog=20"));
        AtomicInteger accepted = new AtomicInteger();
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                accepted.incrementAndGet();
            }
        };
        try (ServerSocket tcp = new ServerSocket(0, 1, host);
             QuicServer server = QuicServer.bind(host, 0, "cubic",
                     QuicChannel.acceptor(loops, new InetSocketAddress(host, tcp.getLocalPort()), init,
                             KeelConfig.load(file)))) {
            verifyTcp(tcp, server.port(), dir);
            assertEquals(0, accepted.get());
        }
    }

    @Test
    void refusedStreamFallsBackWithoutSendingHelloOverTcp(@TempDir Path dir) throws Exception {
        try (ServerSocket tcp = new ServerSocket(0, 1, host);
             QuicServer refused = QuicServer.bind(host, 0, "cubic", (c, h, p) -> null)) {
            verifyTcp(tcp, refused.port(), dir);
        }
    }

    @Test
    void silentUdpFallsBackToVanilla(@TempDir Path dir) throws Exception {
        try (ServerSocket tcp = new ServerSocket(0, 1, host);
             DatagramSocket silent = new DatagramSocket(0, host)) {
            verifyTcp(tcp, silent.getLocalPort(), dir);
        }
    }

    private void verifyTcp(ServerSocket tcp, int quicPort, Path dir) throws Exception {
        // The ephemeral TCP port may already belong to an unrelated UDP listener.
        Path file = dir.resolve("client.properties");
        Files.write(file, java.util.Collections.singletonList("quic.port=" + quicPort));
        tcp.setSoTimeout(5000);
        Channel client = connect(tcp.getLocalPort(), ch -> {}, KeelConfig.load(file)).sync().channel();
        try (Socket peer = tcp.accept()) {
            peer.setSoTimeout(5000);
            assertInstanceOf(NioSocketChannel.class, client);
            assertEquals(1, initialized.get());
            client.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {42})).sync();
            assertEquals(42, peer.getInputStream().read());
        } finally {
            client.close().sync();
        }
    }

    private static KeelConfig raceConfig(Path dir, int quicPort) throws IOException {
        Path file = dir.resolve("keel.properties");
        Files.write(file, java.util.Arrays.asList("connect.quicTimeoutMillis=10000",
                "connect.tcpDelayMillis=0", "quic.port=" + quicPort));
        return KeelConfig.load(file);
    }

    @Test
    void tcpCanWinWhileQuicStillHasTimeLeft(@TempDir Path dir) throws Exception {
        // An ephemeral TCP port may already be in use by an unrelated UDP listener.
        try (ServerSocket tcp = new ServerSocket(0, 1, host);
             DatagramSocket silent = new DatagramSocket(0, host)) {
            AtomicInteger active = new AtomicInteger();
            ChannelFuture attempt = connect(tcp.getLocalPort(), channel ->
                    channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                        @Override public void channelActive(ChannelHandlerContext ctx) {
                            active.incrementAndGet();
                            ctx.fireChannelActive();
                        }
                    }), raceConfig(dir, silent.getLocalPort()));
            assertTrue(attempt.await(3, TimeUnit.SECONDS), "TCP waited for the 10s QUIC timeout");
            Channel winner = attempt.sync().channel();
            try (Socket peer = tcp.accept()) {
                assertInstanceOf(NioSocketChannel.class, winner);
                assertEquals(1, initialized.get());
                assertEquals(1, active.get());
                winner.close().sync();
                peer.setSoTimeout(1000);
                assertEquals(-1, peer.getInputStream().read(), "TCP must carry no Keel handshake");
            }
        }
    }

    @Test
    void failedTcpDoesNotAbortQuic(@TempDir Path dir) throws Exception {
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {}
        };
        // A random UDP port can have a live TCP listener. Reserve an independent
        // non-listening TCP port so the failure is deterministic.
        try (Socket reserved = new Socket();
             QuicServer server = QuicServer.bind(host, 0, "cubic",
                     QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, KeelConfig.DEFAULTS))) {
            reserved.bind(new InetSocketAddress(host, 0));
            Channel winner = connect(reserved.getLocalPort(), channel -> {}, raceConfig(dir, server.port()))
                    .sync().channel();
            try {
                assertInstanceOf(QuicChannel.class, winner);
                assertEquals(1, initialized.get());
            } finally {
                winner.close().sync();
            }
        }
    }

    @Test
    void bothFailuresCompleteWithoutInitializingMinecraft(@TempDir Path dir) throws Exception {
        int tcpPort;
        try (ServerSocket reserved = new ServerSocket(0, 1, host)) {
            tcpPort = reserved.getLocalPort();
        }
        try (QuicServer refused = QuicServer.bind(host, 0, "cubic", (c, h, p) -> null)) {
            Path file = dir.resolve("keel.properties");
            Files.write(file, java.util.Arrays.asList("connect.tcpDelayMillis=0",
                    "quic.port=" + refused.port()));
            ChannelFuture attempt = connect(tcpPort, channel -> {}, KeelConfig.load(file));
            assertTrue(attempt.await(8, TimeUnit.SECONDS));
            assertNotNull(attempt.cause());
            assertEquals(0, initialized.get());
        }
    }

    @Test
    void cancellationDoesNotStartTcp() throws Exception {
        try (DatagramSocket silent = new DatagramSocket(0, host)) {
            ChannelFuture attempt = connect(silent.getLocalPort(), ch -> {});
            assertTrue(attempt.cancel(false));
            assertTrue(attempt.channel().closeFuture().await(5, TimeUnit.SECONDS));
            assertEquals(0, initialized.get());
        }
    }
}
