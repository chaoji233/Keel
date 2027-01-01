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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.crypto.Cipher;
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
    @Test void idleTrafficAloneCannotTriggerAnOutage() {
        TcpGameQuality quality = new TcpGameQuality();
        for (int i = 0; i < 10; i++) assertFalse(quality.stalled(500, 500));
        for (int i = 1; i <= 5; i++) assertEquals(i == 5, quality.stalled(500, 500 + i));
        assertFalse(quality.stalled(501, 506));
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
        assertTrue(quality.better(new long[]{1000, 1500, 2000}));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long start = System.nanoTime();
        while (!condition.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(6)) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }

    @Test void encryptedRoundTripAcrossBothCarriersKeepsOneGameInitializer() throws Exception {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
        InetAddress host = InetAddress.getByName("127.0.0.1");
        NioEventLoopGroup loops = new NioEventLoopGroup(3);
        AtomicInteger logins = new AtomicInteger();
        BlockingQueue<QuicChannel> peers = new LinkedBlockingQueue<>();
        BlockingQueue<byte[]> responses = new LinkedBlockingQueue<>();
        KeelConfig config = KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.DELAY, "3000"));
        ChannelInitializer<Channel> init = new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                logins.incrementAndGet();
                QuicChannel game = (QuicChannel) channel;
                ConnectionMetrics.install(game, game.serverSide());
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
        QuicChannel.Routes routes = TcpGameChannel.listen(tcp, config);
        Channel listen = tcp.bind(host, 0).sync().channel();
        int port = ((InetSocketAddress) listen.localAddress()).getPort();
        try (QuicServer server = QuicServer.bind(host, 0, "bbr",
                QuicChannel.acceptor(loops, new InetSocketAddress(host, 0), init, () -> config, null, routes))) {
            KeelConfig client = config.with(Collections.singletonMap(ConfigOption.PORT, Integer.toString(server.port())));
            Bootstrap dial = new Bootstrap().group(loops).channel(NioSocketChannel.class).handler(init);
            QuicChannel game = (QuicChannel) FallbackConnector.connectGame(dial, host, port, client).sync().channel();
            try {
                QuicChannel peer = peers.poll(3, TimeUnit.SECONDS);
                assertNotNull(peer);
                TcpGameRoute route = (TcpGameRoute) game.route();
                assertNotNull(route);
                await(() -> route.resumable() && peer.route().resumable());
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
                for (int phase = 0; phase < 3; phase++) {
                    if (phase == 1) {
                        assertEquals(0, route.sent());
                        game.eventLoop().submit(() -> {
                            for (int i = 0; i < 5; i++) route.sample(now + i, false, 400000, 15000, 20, 0, 0);
                        }).sync();
                        await(() -> game.usingTcp() && peer.usingTcp() && !route.recovering());
                        assertTrue(route.sent() > 0 && route.received() > 0);
                    } else if (phase == 2) {
                        game.eventLoop().submit(() -> {
                            for (int i = 0; i < 10; i++) route.sample(now + 180 + i, false, 10000, 10000, 40, 0, 0);
                        }).sync();
                        await(() -> !game.usingTcp() && !peer.usingTcp());
                    }
                    assertEquals(phase == 1 ? "Keel TCP" : "QUIC", metrics.transport());
                    for (int i = 0; i < 5; i++) {
                        byte[] data = new byte[4096 + i];
                        random.nextBytes(data);
                        game.writeAndFlush(Unpooled.wrappedBuffer(data)).get(3, TimeUnit.SECONDS);
                        assertArrayEquals(data, responses.poll(3, TimeUnit.SECONDS));
                    }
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
