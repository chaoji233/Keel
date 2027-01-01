package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.protobuf.ProtobufVarint32FrameDecoder;
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class TcpGameChannelTest {
    @TempDir Path dir;
    private final NioEventLoopGroup loops = new NioEventLoopGroup(3);
    private final AtomicInteger logins = new AtomicInteger();
    private final BlockingQueue<byte[]> uplink = new LinkedBlockingQueue<>();
    private final BlockingQueue<byte[]> downlink = new LinkedBlockingQueue<>();
    private Channel listener;
    private volatile Channel server;
    private Channel client;
    private boolean encrypted;

    @BeforeAll static void load() {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
    }

    @AfterEach void close() {
        if (client != null) client.close().syncUninterruptibly();
        if (listener != null) listener.close().syncUninterruptibly();
        loops.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long start = System.nanoTime();
        while (!condition.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(8)) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean());
    }

    private ChannelInitializer<Channel> initializer(boolean host, KeelConfig config) {
        return new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel channel) {
                ConnectionMetrics.install(channel, host);
                channel.pipeline().addLast("splitter", new ProtobufVarint32FrameDecoder());
                channel.pipeline().addLast("prepender", new ProtobufVarint32LengthFieldPrepender());
                if (host) {
                    server = channel;
                    logins.incrementAndGet();
                } else {
                    TcpLogin.listen(channel, config);
                }
                channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
                        if (host && !KeelSession.active(channel)) {
                            if (encrypted) TcpLoginTest.encrypt(channel);
                            TcpLogin.query(channel, config);
                        } else {
                            (host ? uplink : downlink).add(ByteBufUtil.getBytes(msg));
                        }
                    }
                });
            }
        };
    }

    private void connect(int grace) throws Exception {
        Path file = dir.resolve("tcp.properties");
        Files.write(file, Arrays.asList("quic.enabled=false", "network.resumeGraceSeconds=" + grace));
        KeelConfig config = KeelConfig.load(file);
        InetAddress host = InetAddress.getByName("127.0.0.1");
        ServerBootstrap tcp = new ServerBootstrap().group(loops).channel(NioServerSocketChannel.class)
                .childHandler(initializer(true, config));
        TcpGameChannel.listen(tcp, config);
        listener = tcp.bind(host, 0).sync().channel();
        Bootstrap dial = new Bootstrap().group(loops).channel(NioSocketChannel.class).handler(initializer(false, config));
        int port = ((InetSocketAddress) listener.localAddress()).getPort();
        client = FallbackConnector.connectGame(dial, host, port, config).sync().channel();
        client.eventLoop().submit(() -> {
            client.writeAndFlush(Unpooled.buffer().writeByte(1));
            if (encrypted) TcpLoginTest.encrypt(client);
            return null;
        }).sync();
        await(() -> KeelSession.active(client) && (grace == 0
                || (TcpGameChannel.canResume(server) && TcpGameChannel.canResume(client))));
    }

    private static void send(Channel source, byte[] message) throws Exception {
        source.writeAndFlush(Unpooled.wrappedBuffer(message)).get(5, TimeUnit.SECONDS);
    }

    @Test void replacementReplaysEachDirectionOnceAndPreservesTheLogin() throws Exception {
        encrypted = true;
        connect(15);
        TcpGameChannel link = (TcpGameChannel) client;
        Channel original = server;
        for (int round = 1; round <= 2; round++) {
            int target = round;
            byte[] up = new byte[30000], down = new byte[120000];
            new Random(31 + round).nextBytes(up);
            new Random(48 + round).nextBytes(down);
            up[0] = down[0] = 23;
            link.eventLoop().submit(link::interrupt).sync();
            send(client, up);
            send(server, down);
            await(() -> link.resumptions() == target);
            assertArrayEquals(up, uplink.poll(5, TimeUnit.SECONDS));
            assertArrayEquals(down, downlink.poll(5, TimeUnit.SECONDS));
            assertFalse(link.recovering());
            assertSame(original, server);
        }
        assertEquals(1, logins.get());
        client.close().sync();
        assertTrue(server.closeFuture().await(3, TimeUnit.SECONDS));
    }

    @Test void deadlineClosesBothEndsWhenNoNewSocketIsAccepted() throws Exception {
        connect(1);
        listener.eventLoop().submit(() -> listener.config().setAutoRead(false)).sync();
        TcpGameChannel link = (TcpGameChannel) client;
        link.eventLoop().submit(link::interrupt).sync();
        assertTrue(link.recovering());
        assertTrue(client.closeFuture().await(4, TimeUnit.SECONDS));
        assertTrue(server.closeFuture().await(4, TimeUnit.SECONDS));
        assertEquals(0, link.resumptions());
        assertEquals(1, logins.get());
    }

    @Test void finalPacketLeavesBeforeAnIntentionalClose() throws Exception {
        connect(15);
        server.writeAndFlush(Unpooled.buffer().writeByte(23)).addListener(ChannelFutureListener.CLOSE);
        assertArrayEquals(new byte[]{23}, downlink.poll(3, TimeUnit.SECONDS));
        assertTrue(client.closeFuture().await(3, TimeUnit.SECONDS));
        assertEquals(0, ((TcpGameChannel) client).resumptions());
    }

    @Test void disabledUsesOrdinaryTcp() throws Exception {
        connect(0);
        assertInstanceOf(NioSocketChannel.class, client);
        assertFalse(TcpGameChannel.canResume(server));
        send(client, new byte[]{3});
        assertArrayEquals(new byte[]{3}, uplink.poll(3, TimeUnit.SECONDS));
    }

    @Test void replayWindowRejectsMissingAndFutureBytes() {
        byte[] body = new byte[TcpGameHistory.LIMIT + 777];
        new Random(143).nextBytes(body);
        ByteBuf data = Unpooled.wrappedBuffer(body);
        try {
            TcpGameHistory history = new TcpGameHistory(91);
            history.append(data);
            history.append(data.slice(0, 17));
            long end = 91L + body.length + 17;
            assertFalse(history.contains(end - TcpGameHistory.LIMIT - 1));
            assertFalse(history.contains(end + 1));
            assertTrue(history.contains(end));
            ByteBuf replay = history.replay(data.alloc(), end - TcpGameHistory.LIMIT);
            try {
                assertEquals(TcpGameHistory.LIMIT, replay.readableBytes());
                assertEquals(data.slice(794, body.length - 794), replay.readSlice(body.length - 794));
                assertEquals(data.slice(0, 17), replay);
            } finally {
                replay.release();
            }
        } finally {
            data.release();
        }
    }
}
