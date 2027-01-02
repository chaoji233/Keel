package dev.keel.netty;

import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.QuicServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.protobuf.ProtobufVarint32FrameDecoder;
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.crypto.Cipher;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
class TcpGameRouteTest {
    @Test void coalescedDownloadsStillTriggerTheCapacityProbe() {
        assertEquals(0, TcpGameQuality.largeReads(899));
        assertEquals(1, TcpGameQuality.largeReads(900));
        assertEquals(1, TcpGameQuality.largeReads(1452));
        assertEquals(8, TcpGameQuality.largeReads(8 * 1400));
        TcpGameQuality quality = new TcpGameQuality();
        for (int i = 1; i <= 5; i++) {
            quality.delivery(2 * 8192, 2 * TcpGameQuality.largeReads(8192));
            assertEquals(i == 5, quality.sample(i, false, false, 45_000, 20_000, i * 16, 0, 0));
        }
        assertEquals(TcpGameQuality.BURST, quality.probeBytes());
    }

    @Test void idleTrafficAloneCannotTriggerAnOutage() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int i = 0; i < 10; i++) assertFalse(quality.stalled(i * 250, 500, 500, 30000));
        for (int i = 1; i <= 5; i++) assertEquals(i >= 4, quality.stalled(2250 + i * 250, 500, 500 + i, 30000));
        assertFalse(quality.stalled(3750, 501, 506, 30000));
        assertFalse(quality.stalled(4000, 501, 507, 400000));
        assertFalse(quality.stalled(5000, 501, 508, 400000));
        assertTrue(quality.stalled(6000, 501, 509, 400000));
        assertFalse(quality.stalled(6250, 502, 510, 400000));
    }

    @Test void noProbeOnSpikesAndNoSwitchWithoutClearImprovement() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int i = 1; i <= 100; i++) {
            assertFalse(quality.sample(i, false, false, i % 3 == 0 ? 300000 : 35000, 30000, i * 10, 0, 0));
        }
        for (int i = 101; i <= 105; i++) {
            assertEquals(i == 105, quality.sample(i, false, false, 150000, 30000, i * 10, 0, 0));
        }
        assertFalse(quality.better(new long[]{112000, 120000, 130000}));
        assertFalse(quality.better(new long[]{50000, 58000, 175000}));
        assertTrue(quality.better(new long[]{78000, 59000, 80000}));
        assertFalse(quality.sample(106, false, false, 170000, 30000, 1060, 0, 0));
        assertTrue(quality.sample(107, false, true, 170000, 30000, 1060, 0, 0));
        assertFalse(quality.sample(108, false, true, 170000, 30000, 1060, 0, 0));
        assertTrue(quality.sample(109, false, true, 170000, 30000, 1060, 0, 0));
        quality.switched(110);
        for (int i = 111; i <= 230; i++) {
            assertEquals(i == 230, quality.sample(i, true, false, 33000, 30000, i * 10, 0, 0));
        }
    }

    @Test void onlyProbeSustainedBusyDownloadsWithExcessDelay() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int second = 1; second <= 10; second++) {
            quality.delivery(49152, 35);
            long rtt = second <= 5 ? 11000 : 35000;
            assertEquals(second == 10, quality.sample(second, false, false, rtt, 10000, second * 20, 0, 0));
        }
        assertEquals(4096, quality.probeBytes());
        assertFalse(quality.better(new long[]{80000, 90000, 85000}));
        assertFalse(quality.better(new long[]{34000, 35000, 43000}));
        assertTrue(quality.better(new long[]{34000, 35000, 39000}));
        assertTrue(quality.better(new long[]{1000, 1500, 2000}));
    }

    @Test void fasterBurstMustStillOfferEnoughBandwidth() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int second = 1; second <= 5; second++) {
            quality.delivery(98304, 48);
            quality.sample(second, false, false, 60000, 20000, second * 20, 0, 0);
        }
        assertFalse(quality.better(new long[]{50000, 51000, 59000}));
        assertTrue(quality.better(new long[]{50000, 51000, 54000}));
    }

    @Test void downloadComparisonToleratesOneQuietSampleButRespectsCurrentLatency() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int second = 1; second <= 5; second++) {
            quality.delivery(49152, 35);
            quality.sample(second, false, false, second == 5 ? 50000 : 70000, 20000, second * 20, 0, 0);
        }
        assertTrue(quality.better(new long[]{58000, 61000, 64000}));
        assertFalse(quality.better(new long[]{60000, 62000, 70000}));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long start = System.nanoTime();
        while (!condition.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(6)) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }

    @Test void encryptedRoundTripAcrossBothCarriersKeepsOneGameInitializer() throws Exception {
        roundTrip(true, false);
    }

    @Test void switchingStillWorksWithTheOriginalProbeFormat() throws Exception {
        roundTrip(false, false);
    }

    @Test void serverEditsMoveEncryptedGameTrafficInBothDirectionsWithoutRelogging() throws Exception {
        roundTrip(true, true);
    }

    private static void streamDuringSwitch(QuicChannel game, BlockingQueue<byte[]> responses,
                                           Random random, BooleanSupplier complete) throws Exception {
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        ByteArrayOutputStream actual = new ByteArrayOutputStream();
        // Keep writing through negotiation, including while replies from the old
        // path are in flight. Compression and replay may change read boundaries.
        for (int i = 0; i < 500 && (i < 30 || !complete.getAsBoolean()); i++) {
            byte[] data = new byte[127 + random.nextInt(1024)];
            random.nextBytes(data);
            expected.write(data);
            game.writeAndFlush(Unpooled.wrappedBuffer(data));
            Thread.sleep(1);
        }
        await(complete);
        while (actual.size() < expected.size()) {
            byte[] part = responses.poll(3, TimeUnit.SECONDS);
            assertNotNull(part);
            actual.write(part);
        }
        assertArrayEquals(expected.toByteArray(), actual.toByteArray());
    }

    private static void roundTrip(boolean earlyReplay, boolean policy) throws Exception {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
        InetAddress host = InetAddress.getByName("127.0.0.1");
        NioEventLoopGroup loops = new NioEventLoopGroup(3);
        AtomicInteger logins = new AtomicInteger();
        ServerMetrics owner = new ServerMetrics();
        BlockingQueue<QuicChannel> peers = new LinkedBlockingQueue<>();
        BlockingQueue<byte[]> responses = new LinkedBlockingQueue<>();
        KeelConfig config = KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.DELAY, "3000"));
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                logins.incrementAndGet();
                QuicChannel game = (QuicChannel) channel;
                ConnectionMetrics.install(game, game.serverSide());
                if (policy || !earlyReplay) {
                    game.pipeline().addLast("splitter", new ProtobufVarint32FrameDecoder());
                    game.pipeline().addLast("prepender", new ProtobufVarint32LengthFieldPrepender());
                    TrafficFeed.install(game, game.serverSide());
                }
                if (game.serverSide()) peers.add(game);
                game.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf bytes) {
                        if (game.serverSide()) ctx.writeAndFlush(bytes.retain());
                        else responses.add(ByteBufUtil.getBytes(bytes));
                    }
                });
            }
        };
        ServerBootstrap tcp = new ServerBootstrap().group(loops).channel(NioServerSocketChannel.class).childHandler(init);
        QuicChannel.Routes listener = TcpGameChannel.listen(tcp, config);
        AtomicInteger attempts = new AtomicInteger();
        if (policy) {
            ChannelHandler accept = tcp.config().childHandler();
            tcp.childHandler(new ChannelInitializer<Channel>() {
                @Override protected void initChannel(Channel socket) {
                    if (attempts.incrementAndGet() == 1) socket.pipeline().addLast(accept);
                    else socket.close();
                }
            });
        }
        QuicChannel.Routes routes = earlyReplay ? listener : new QuicChannel.Routes() {
            @Override public int capabilities() { return QuicChannel.Route.CAPABILITY; }
            @Override public QuicChannel.Route open(QuicChannel game) throws java.io.IOException {
                return listener.open(game);
            }
            @Override public void close() { listener.close(); }
        };
        Channel listen = tcp.bind(host, 0).sync().channel();
        int port = ((InetSocketAddress) listen.localAddress()).getPort();
        try (QuicServer server = QuicServer.bind(host, 0, "bbr",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, () -> config, owner, routes))) {
            KeelConfig client = config.with(Collections.singletonMap(ConfigOption.PORT, Integer.toString(server.port())));
            Bootstrap dial = new Bootstrap().group(loops).channel(NioSocketChannel.class).handler(init);
            QuicChannel game = (QuicChannel) FallbackConnector.connectGame(dial, host, port, client).sync().channel();
            try {
                QuicChannel peer = peers.poll(3, TimeUnit.SECONDS);
                assertNotNull(peer);
                TcpGameRoute route = (TcpGameRoute) game.route();
                assertNotNull(route);
                await(() -> route.resumable() && peer.route().resumable());
                assertEquals(earlyReplay, game.supports(QuicChannel.Route.EARLY_REPLAY));
                assertEquals(earlyReplay, peer.supports(QuicChannel.Route.EARLY_REPLAY));
                assertEquals(earlyReplay, game.supports(QuicChannel.Route.SERVER_POLICY));
                assertEquals(earlyReplay, peer.supports(QuicChannel.Route.SERVER_POLICY));
                peer.eventLoop().submit(() -> ConnectionMetrics.of(peer)
                        .packetSent("level_chunk_with_light", Unpooled.EMPTY_BUFFER, 0, 0)).sync();
                for (QuicChannel end : new QuicChannel[]{game, peer}) {
                    end.eventLoop().submit(() -> {
                        end.enableEncryption(QuicChannelTest.cipher(Cipher.DECRYPT_MODE),
                                QuicChannelTest.cipher(Cipher.ENCRYPT_MODE));
                        return null;
                    }).sync();
                }
                ConnectionMetrics metrics = ConnectionMetrics.of(game);
                Random random = new Random(311);
                long now = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime());
                if (!earlyReplay || policy) owner.setProtocols(false, false);
                for (int phase = 0; phase < 3; phase++) {
                    if (phase == 1) {
                        assertEquals(0, route.sent());
                        if (policy) ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.QUIC),
                                config.with(Collections.singletonMap(ConfigOption.QUIC, "false")), null, owner);
                        else game.eventLoop().submit(() -> {
                            for (int i = 0; i < 5; i++) route.sample(now + i, false, 400000, 15000, 20, 0, 0);
                        }).sync();
                        streamDuringSwitch(game, responses, random, () -> game.usingTcp() && peer.usingTcp());
                        assertFalse(route.recovering());
                        assertEquals(0, route.resumptions());
                        assertTrue(route.sent() > 0 && route.received() > 0);
                    } else if (phase == 2) {
                        if (policy) ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TCP),
                                config.with(Collections.singletonMap(ConfigOption.TCP, "false")), null, owner);
                        // Continue the simulated clock if a busy event loop delays the
                        // first ping past the RTT limit or the old QUIC tail is still draining.
                        AtomicInteger second = new AtomicInteger(180);
                        java.util.concurrent.ScheduledFuture<?> samples = policy ? null
                                : game.eventLoop().scheduleWithFixedDelay(() -> {
                                    if (!game.usingTcp()) return;
                                    int start = second.getAndAdd(31);
                                    for (int i = 0; i < 10; i++) {
                                        route.sample(now + start + i, false, 10000, 10000, 40, 0, 0);
                                    }
                                }, 0, 100, TimeUnit.MILLISECONDS);
                        try {
                            streamDuringSwitch(game, responses, random, () -> !game.usingTcp() && !peer.usingTcp());
                        } finally {
                            if (samples != null) samples.cancel(false);
                        }
                    }
                    assertEquals(phase == 1 ? "Keel TCP" : "QUIC", metrics.transport());
                    for (int i = 0; i < 5; i++) {
                        byte[] data = new byte[4096 + i];
                        random.nextBytes(data);
                        game.writeAndFlush(Unpooled.wrappedBuffer(data)).get(3, TimeUnit.SECONDS);
                        assertArrayEquals(data, responses.poll(3, TimeUnit.SECONDS));
                    }
                }
                if (policy) {
                    // A server request cannot strand the player when TCP is unavailable.
                    owner.setProtocols(false, true);
                    await(() -> attempts.get() == 2);
                    streamDuringSwitch(game, responses, random, () -> !game.usingTcp() && !peer.usingTcp());
                }
                assertEquals(2, logins.get());
            } finally {
                game.close().sync();
            }
        } finally {
            listen.close().sync();
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }
}
