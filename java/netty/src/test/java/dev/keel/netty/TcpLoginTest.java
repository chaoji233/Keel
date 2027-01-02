package dev.keel.netty;

import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.play.PlayCompression;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.MessageToMessageDecoder;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.netty.handler.codec.protobuf.ProtobufVarint32FrameDecoder;
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class TcpLoginTest {
    private final ServerMetrics owner = new ServerMetrics();
    private final EmbeddedChannel client = channel(false);
    private final EmbeddedChannel server = channel(true);

    @BeforeAll static void load() {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
    }

    private EmbeddedChannel channel(boolean server) {
        EmbeddedChannel channel = new EmbeddedChannel();
        if (server) owner.attach(channel);
        ConnectionMetrics.install(channel, server);
        channel.pipeline().addLast("splitter", new ProtobufVarint32FrameDecoder());
        channel.pipeline().addLast("prepender", new ProtobufVarint32LengthFieldPrepender());
        return channel;
    }

    @AfterEach void close() {
        client.finishAndReleaseAll();
        server.finishAndReleaseAll();
    }

    static void encrypt(io.netty.channel.Channel channel) throws Exception {
        Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
        Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");
        SecretKeySpec key = new SecretKeySpec(new byte[16], "AES");
        IvParameterSpec iv = new IvParameterSpec(new byte[16]);
        decrypt.init(Cipher.DECRYPT_MODE, key, iv);
        encrypt.init(Cipher.ENCRYPT_MODE, key, iv);
        channel.pipeline().addBefore("splitter", "decrypt", new MessageToMessageDecoder<ByteBuf>() {
            @Override protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                out.add(Unpooled.wrappedBuffer(decrypt.update(ByteBufUtil.getBytes(in))));
            }
        });
        channel.pipeline().addBefore("prepender", "encrypt", new MessageToMessageEncoder<ByteBuf>() {
            @Override protected void encode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                out.add(Unpooled.wrappedBuffer(encrypt.update(ByteBufUtil.getBytes(in))));
            }
        });
    }

    @Test void compressionInstalledBeforeTheQueryKeepsVanillaFraming() {
        for (String name : new String[]{"compress", "decompress"}) {
            CompletableFuture<Void> pending = TcpLogin.query(server, KeelConfig.DEFAULTS);
            server.pipeline().addLast(name, new io.netty.channel.ChannelInboundHandlerAdapter());
            server.runPendingTasks();
            assertTrue(pending.isDone());
            assertFalse(KeelSession.active(server));
            assertNull(server.readOutbound());
            assertTrue(server.isOpen());
            assertEquals("compression already active", ConnectionMetrics.of(server).tcpFallback());
            server.pipeline().remove(name);
        }
    }

    @Test void missingFramingHandlersLeaveTcpLoginToMinecraft() {
        server.pipeline().remove("prepender");
        CompletableFuture<Void> waiting = TcpLogin.query(server, KeelConfig.DEFAULTS);
        server.runPendingTasks();
        assertTrue(waiting.isDone());
        assertNull(server.readOutbound());
        assertTrue(server.isOpen());
        assertEquals("missing packet framing handlers", ConnectionMetrics.of(server).tcpFallback());

        client.pipeline().remove("splitter");
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertTrue(client.isOpen());
        assertEquals("missing packet framing handlers", ConnectionMetrics.of(client).tcpFallback());
    }

    @Test void clientRechecksPipelineBeforeAcceptingAnUpgrade() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        query();
        client.pipeline().remove("prepender");
        assertTrue(client.writeInbound(wire(server)));
        ByteBuf query = client.readInbound();
        try {
            assertEquals(4, query.getUnsignedByte(query.readerIndex()));
        } finally {
            query.release();
        }
        assertFalse(KeelSession.active(client));
        assertTrue(client.isOpen());
        assertNull(client.readOutbound());
        assertEquals("missing packet framing handlers", ConnectionMetrics.of(client).tcpFallback());
    }

    private CompletableFuture<Void> query() {
        CompletableFuture<Void> waiting = TcpLogin.query(server, KeelConfig.DEFAULTS);
        server.runPendingTasks();
        assertFalse(waiting.isDone());
        return waiting;
    }

    private static ByteBuf wire(EmbeddedChannel channel) {
        channel.runPendingTasks();
        ByteBuf combined = Unpooled.buffer();
        ByteBuf next;
        while ((next = channel.readOutbound()) != null) {
            combined.writeBytes(next);
            next.release();
        }
        assertTrue(combined.isReadable());
        return combined;
    }

    @Test void encryptedNegotiationHandlesFragmentsCoalescedHelloAndLargeBatches() throws Exception {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        encrypt(client);
        encrypt(server);
        CompletableFuture<Void> waiting = query();
        ByteBuf query = wire(server);
        assertFalse(client.writeInbound(query.readRetainedSlice(3)));
        assertFalse(client.writeInbound(query));
        assertFalse(server.writeInbound(wire(client)));
        assertTrue(waiting.isDone());
        assertTrue(KeelSession.active(server));
        assertFalse(KeelSession.active(client));
        byte[] data = new byte[300000];
        new Random(41).nextBytes(data);
        data[0] = 23;
        server.writeOutbound(Unpooled.buffer().writeByte(2), Unpooled.wrappedBuffer(data));
        ByteBuf reply = wire(server);
        assertFalse(client.writeInbound(reply.readRetainedSlice(5)));
        assertTrue(client.writeInbound(reply));
        assertTrue(KeelSession.supports(client, NativeSession.CAPABILITY_CHUNK_CACHE | NativeSession.CAPABILITY_PLAY));
        assertTrue(KeelSession.supports(client, NativeSession.CAPABILITY_COMPACT_UPLINK));
        assertTrue(KeelSession.supports(server, NativeSession.CAPABILITY_COMPACT_UPLINK));
        assertTrue(KeelSession.supports(client, NativeSession.CAPABILITY_COMPACT_DOWNLINK));
        assertTrue(KeelSession.supports(server, NativeSession.CAPABILITY_COMPACT_DOWNLINK));
        assertFalse(KeelSession.supports(client, NativeSession.CAPABILITY_SHORT_UPDATES));
        assertFalse(KeelSession.supports(server, NativeSession.CAPABILITY_SHORT_UPDATES));
        assertNotNull(ChunkCache.stats(client));
        assertEquals("Keel TCP", ConnectionMetrics.of(client).transport());
        assertNull(ConnectionMetrics.of(client).quicStats());
        assertPacket(client, new byte[]{2});
        assertPacket(client, data);
        client.writeOutbound(Unpooled.buffer().writeZero(4096));
        ByteBuf upload = wire(client);
        assertTrue(upload.readableBytes() < 100);
        assertTrue(server.writeInbound(upload));
        assertPacket(server, new byte[4096]);
        assertEquals(ConnectionMetrics.of(client).streamBytesSent(), ConnectionMetrics.of(server).streamBytesReceived());
    }

    private static void assertPacket(EmbeddedChannel channel, byte[] expected) {
        ByteBuf packet = channel.readInbound();
        try {
            assertArrayEquals(expected, ByteBufUtil.getBytes(packet));
        } finally {
            packet.release();
        }
    }

    @Test void coalescedLoginBurstKeepsVanillaFrameLengthsAndPacketOrder() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        // The protobuf test prepender accepts four bytes. Enforce Minecraft's limit here.
        server.pipeline().addAfter("prepender", "check_length", new MessageToMessageEncoder<ByteBuf>() {
            @Override protected void encode(ChannelHandlerContext ctx, ByteBuf packet, List<Object> out) {
                assertTrue(packet.readableBytes() < (1 << 21));
                out.add(packet.retain());
            }
        });
        int[] sizes = {(1 << 21) - 1, 1 << 21, (3 << 20) + 17, 8 << 20, 1 << 20, 5};
        for (int size : sizes) {
            server.writeOutbound(Unpooled.buffer(size).writeByte(1).writeZero(size - 5).writeInt(size));
        }
        ByteBuf combined = wire(server);
        assertTrue(combined.readableBytes() < 65536);
        assertTrue(client.writeInbound(combined));
        for (int size : sizes) {
            ByteBuf packet = client.readInbound();
            try {
                assertEquals(size, packet.readableBytes());
                assertEquals(1, packet.readByte());
                assertEquals(size, packet.getInt(packet.writerIndex() - 4));
            } finally {
                packet.release();
            }
        }
        assertTrue(ConnectionMetrics.of(client).decodeBatches() >= 2);
        assertNull(client.readInbound());
    }

    @Test void playEscapeDoesNotReduceTheMaximumModdedPacketSize() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        int size = 8 << 20;
        ByteBuf packet = Unpooled.buffer(size + 1).writeShort(0x8101).writeZero(size - 3).writeByte(42);
        PlayCompression.encode(server, "modded", packet);
        assertEquals(size + 1, packet.readableBytes());
        server.writeOutbound(packet);
        assertTrue(client.writeInbound(wire(server)));
        ByteBuf received = client.readInbound();
        try {
            assertEquals(size, received.readableBytes());
            assertEquals(0x8101, received.readUnsignedShort());
            assertEquals(42, received.getByte(received.writerIndex() - 1));
        } finally {
            received.release();
        }
    }

    @Test void fragmentsRejectInvalidLengthsOffsetsAndInterleaving() {
        for (int fault = 0; fault < 4; fault++) {
            EmbeddedChannel channel = channel(false);
            try {
                KeelSession.activate(channel, NativeSession.CAPABILITY_PACKET_FRAGMENTS);
                KeelSession.installPacketHandlers(channel, false, "splitter");
                ChannelHandlerContext splitter = channel.pipeline().context("splitter");
                if (fault >= 2) {
                    splitter.fireChannelRead(fragment(2 << 20, 0, 1 << 20));
                    assertNull(channel.readInbound());
                }
                ByteBuf invalid = fault == 0 ? fragment((8 << 20) + 1, 0, 1 << 20)
                        : fault == 1 ? fragment(2 << 20, 0, 100)
                        : fault == 2 ? fragment(2 << 20, 0, 1 << 20)
                        : Unpooled.buffer().writeByte(42);
                splitter.fireChannelRead(invalid);
                assertThrows(CorruptedFrameException.class, channel::checkException);
                assertFalse(channel.isOpen());
                assertNull(channel.readInbound());
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    private static ByteBuf fragment(int length, int offset, int size) {
        return Unpooled.buffer(13 + size).writeInt(0xfbffffff).writeByte(15)
                .writeInt(length).writeInt(offset).writeZero(size);
    }

    @Test void olderClientKeepsOriginalPacketFraming() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        ByteBuf answer = wire(client);
        // Six bytes of login envelope, then magic, version and capability bitmap.
        int pos = answer.readerIndex() + 12;
        answer.setInt(pos, answer.getInt(pos) & ~NativeSession.CAPABILITY_PACKET_FRAGMENTS);
        assertFalse(server.writeInbound(answer));
        assertFalse(client.writeInbound(wire(server)));
        for (EmbeddedChannel side : new EmbeddedChannel[]{client, server}) {
            assertTrue(KeelSession.active(side));
            assertNull(side.pipeline().get("keel_fragments"));
        }
        server.writeOutbound(Unpooled.wrappedBuffer(new byte[]{1, 2}));
        assertTrue(client.writeInbound(wire(server)));
        assertPacket(client, new byte[]{1, 2});
    }

    @Test void operatorTrafficUsesTheNegotiatedEncryptedStream() throws Exception {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        encrypt(client);
        encrypt(server);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        assertFalse(client.writeInbound(wire(server)));
        assertNull(TrafficFeed.view(client, true));
        assertFalse(server.writeInbound(wire(client)));
        ServerTraffic.Snapshot stats = new ServerTraffic.Snapshot(3, 2, 11, 12, 25, 26, 7, 9);
        TrafficFeed.publish(server, true, stats);
        server.writeOutbound(Unpooled.buffer().writeByte(3));
        assertTrue(client.writeInbound(wire(server)));
        assertEquals(3, TrafficFeed.view(client, true).online);
        assertPacket(client, new byte[]{3});
    }

    @Test void onlyNegotiatedServerboundActionsTriggerTheHold() {
        ConnectionMetrics metrics = ConnectionMetrics.of(server);
        metrics.packetReceived("player_action", Unpooled.EMPTY_BUFFER, 0, 0);
        assertFalse(metrics.interacting(3000));
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        assertTrue(metrics.tcpQueryNanos() > 0);
        metrics.packetReceived("move_player_pos", Unpooled.EMPTY_BUFFER, 0, 0);
        assertFalse(metrics.interacting(3000));
        metrics.packetReceived("player_action", Unpooled.EMPTY_BUFFER, 0, 0);
        assertTrue(metrics.interacting(3000));
        assertFalse(metrics.interacting(0));
    }

    private BurstTimer startBurst() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        assertFalse(client.writeInbound(wire(server)));
        assertNull(client.pipeline().get(TcpStream.Encoder.class).timer);
        BurstTimer timer = server.pipeline().get(TcpStream.Encoder.class).timer;
        // Drive the four clock probes explicitly, independent of host timer resolution.
        timer.clock = () -> 1L;
        ConnectionMetrics.of(server).packetSent("level_chunk_with_light", Unpooled.EMPTY_BUFFER, 0, 0);
        assertTrue(update(1).isSuccess());
        for (int i = 0; i < 4; i++) {
            timer.cancel();
            timer.run();
        }
        assertTrue(update(2).isSuccess());
        assertFalse(update(3).isDone());
        return timer;
    }

    private ChannelFuture update(int value) {
        // Separate application flushes, bypassing the same-turn consolidator.
        return server.pipeline().context("keel_flush").writeAndFlush(Unpooled.buffer(2).writeByte(1).writeByte(value));
    }

    @Test void timerCombinesOnlyFlushedWritesAndPreservesEncryptedPacketOrder() throws Exception {
        encrypt(client);
        encrypt(server);
        BurstTimer timer = startBurst();
        ChannelFuture combined = update(4);
        assertFalse(combined.isDone());
        ChannelHandlerContext head = server.pipeline().context("keel_flush");
        ChannelFuture later = head.write(Unpooled.buffer(2).writeByte(1).writeByte(5));
        long batches = ConnectionMetrics.of(server).encodeBatches();
        timer.drainNow();
        assertTrue(combined.isSuccess());
        assertEquals(batches + 1, ConnectionMetrics.of(server).encodeBatches());
        assertFalse(later.isDone());
        assertTrue(client.writeInbound(wire(server)));
        for (int i = 1; i <= 4; i++) assertPacket(client, new byte[]{(byte) i});
        assertNull(client.readInbound());
        head.flush();
        timer.drainNow();
        assertTrue(later.isSuccess());
        assertTrue(client.writeInbound(wire(server)));
        assertPacket(client, new byte[]{5});
    }

    @Test void disablingLiveBatchingDrainsOnlyTheFlushedPrefixAndReenablingReprobes() {
        BurstTimer timer = startBurst();
        ChannelFuture pending = update(4);
        ChannelHandlerContext head = server.pipeline().context("keel_flush");
        ChannelFuture later = head.write(Unpooled.buffer(2).writeByte(1).writeByte(5));
        owner.setBatching(false);
        assertNull(server.pipeline().get(TcpStream.Encoder.class).timer);
        assertTrue(pending.isSuccess());
        assertFalse(later.isDone());
        assertTrue(client.writeInbound(wire(server)));
        for (int i = 1; i <= 4; i++) assertPacket(client, new byte[]{(byte) i});
        assertNull(client.readInbound());
        head.flush();
        assertTrue(later.isSuccess());
        owner.setBatching(true);
        BurstTimer next = server.pipeline().get(TcpStream.Encoder.class).timer;
        assertNotNull(next);
        assertNotSame(timer, next);
        assertNull(client.pipeline().get(TcpStream.Encoder.class).timer);
        assertTrue(update(6).isSuccess());
        assertTrue(client.writeInbound(wire(server)));
        assertPacket(client, new byte[]{5});
        assertPacket(client, new byte[]{6});
    }

    @Test void healthAndPlayerActionsBypassTheTcpWait() {
        startBurst();
        ConnectionMetrics metrics = ConnectionMetrics.of(server);
        metrics.packetSent("set_health", Unpooled.EMPTY_BUFFER, 0, 0);
        assertTrue(update(4).isSuccess());
        assertFalse(update(5).isDone());
        metrics.packetReceived("attack", Unpooled.EMPTY_BUFFER, 0, 0);
        assertTrue(update(6).isSuccess());
        assertTrue(update(7).isSuccess());
        assertTrue(client.writeInbound(wire(server)));
        for (int i = 1; i <= 7; i++) assertPacket(client, new byte[]{(byte) i});
    }

    @Test void crossingTheEncodingThresholdDoesNotFlushTheLargeWriteEarly() {
        startBurst();
        ChannelHandlerContext head = server.pipeline().context("keel_flush");
        ChannelFuture later = head.write(Unpooled.directBuffer().writeZero(256 << 10));
        assertFalse(later.isDone());
        assertTrue(client.writeInbound(wire(server)));
        for (int i = 1; i <= 3; i++) assertPacket(client, new byte[]{(byte) i});
        assertNull(client.readInbound());
        head.flush();
        assertTrue(later.isSuccess());
    }

    @Test void closeDrainsThePendingPrefixAndFailsOnlyUnflushedWrites() {
        startBurst();
        ChannelFuture pending = update(4);
        ByteBuf data = Unpooled.directBuffer().writeInt(5);
        ChannelFuture later = server.pipeline().context("keel_flush").write(data);
        server.close().syncUninterruptibly();
        assertTrue(pending.isSuccess());
        assertInstanceOf(java.nio.channels.ClosedChannelException.class, later.cause());
        assertEquals(0, data.refCnt());
    }

    @Test void removalCancelsTheTimerAndFailsTheHeldPrefix() {
        BurstTimer timer = startBurst();
        ChannelFuture pending = update(4);
        server.pipeline().remove("keel_encode");
        timer.drainNow();
        assertInstanceOf(java.nio.channels.ClosedChannelException.class, pending.cause());
        assertTrue(server.isOpen());
    }

    @Test void serverCanDisableTcpBatching() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        TcpLogin.query(server, KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.BATCH, "false")));
        assertFalse(client.writeInbound(wire(server)));
        assertFalse(server.writeInbound(wire(client)));
        assertNull(server.pipeline().get(TcpStream.Encoder.class).timer);
    }

    @Test void removingEncoderFailsQueuedWritesAndReleasesDirectBuffers() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        assertFalse(client.writeInbound(wireAfterQuery()));
        assertFalse(server.writeInbound(wire(client)));
        ByteBuf pending = Unpooled.directBuffer().writeZero(1024);
        io.netty.channel.ChannelFuture write = server.pipeline().context("prepender").write(pending);
        assertFalse(write.isDone());
        server.pipeline().remove("keel_encode");
        assertInstanceOf(java.nio.channels.ClosedChannelException.class, write.cause());
        assertEquals(0, pending.refCnt());
        server.close().syncUninterruptibly();
        assertNull(ChunkCache.stats(server));
    }

    @Test void vanillaDeclineKeepsOriginalFramingAndUnrelatedAnswersPassThrough() {
        CompletableFuture<Void> waiting = query();
        ByteBuf query = wire(server);
        int transaction = query.getUnsignedMedium(2);
        query.release();
        assertTrue(server.writeInbound(Unpooled.buffer().writeByte(3).writeByte(2).writeByte(1).writeByte(0)));
        assertPacket(server, new byte[]{2, 1, 0});
        assertFalse(waiting.isDone());
        assertFalse(server.writeInbound(Unpooled.buffer().writeByte(5).writeByte(2).writeMedium(transaction).writeByte(0)));
        assertTrue(waiting.isDone());
        assertFalse(KeelSession.active(server));
        assertNull(ChunkCache.stats(server));
        assertEquals("Vanilla TCP", ConnectionMetrics.of(server).transport());
        server.writeOutbound(Unpooled.buffer().writeByte(3).writeShort(0x8002));
        assertTrue(client.writeInbound(wire(server)));
        assertPacket(client, new byte[]{3, (byte) 128, 2});
    }

    @Test void earlyNeoForgeQueryContainsItsRequiredEnvelopeAndNegotiates() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        CompletableFuture<Void> waiting = TcpLogin.query(server, KeelConfig.DEFAULTS, true);
        ByteBuf query = wire(server);
        ByteBuf inspect = query.duplicate();
        assertEquals(25, inspect.readUnsignedByte());
        assertEquals(4, inspect.readUnsignedByte());
        assertEquals(0xcba502, inspect.readUnsignedMedium());
        byte[] id = new byte[inspect.readUnsignedByte()];
        inspect.readBytes(id);
        assertEquals("keel:tcp", new String(id, java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals(0, inspect.readUnsignedByte());
        byte[] nestedId = new byte[inspect.readUnsignedByte()];
        inspect.readBytes(nestedId);
        assertArrayEquals(id, nestedId);
        assertEquals(2, inspect.readableBytes());
        assertFalse(client.writeInbound(query));
        assertFalse(server.writeInbound(wire(client)));
        assertTrue(waiting.isDone());
        assertTrue(KeelSession.active(server));
        assertFalse(client.writeInbound(wire(server)));
        assertTrue(KeelSession.active(client));
    }

    @Test void earlyNeoForgeQueryAcceptsAClientThatDeclinesIt() {
        CompletableFuture<Void> waiting = TcpLogin.query(server, KeelConfig.DEFAULTS, true);
        ByteBuf query = wire(server);
        int transaction = query.getUnsignedMedium(2);
        query.release();
        assertFalse(server.writeInbound(Unpooled.buffer().writeByte(5).writeByte(2).writeMedium(transaction).writeByte(0)));
        assertTrue(waiting.isDone());
        assertFalse(KeelSession.active(server));
        assertEquals("Vanilla TCP", ConnectionMetrics.of(server).transport());
    }

    @Test void vanillaServerAndForeignLoginQueriesNeverSwitchTheClient() {
        TcpLogin.listen(client, KeelConfig.DEFAULTS);
        ByteBuf foreign = wireAfterQuery();
        foreign.setByte(6, 'z');
        byte[] original = ByteBufUtil.getBytes(foreign.skipBytes(1));
        assertTrue(client.writeInbound(foreign.readerIndex(0)));
        assertPacket(client, original);
        assertTrue(client.writeInbound(Unpooled.buffer().writeByte(3).writeByte(3).writeShort(0x8002)));
        assertPacket(client, new byte[]{3, (byte) 128, 2});
        assertNull(client.pipeline().get(TcpLogin.class));
        assertFalse(KeelSession.active(client));
    }

    private ByteBuf wireAfterQuery() {
        query();
        return wire(server);
    }

    @Test void incompatibleWindowDeclinesBeforeChangingThePipeline(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        Files.write(file, Collections.singletonList("compression.maxPeerWindowLog=16"));
        TcpLogin.listen(client, KeelConfig.load(file));
        CompletableFuture<Void> waiting = query();
        assertFalse(client.writeInbound(wire(server)));
        assertFalse(server.writeInbound(wire(client)));
        assertTrue(waiting.isDone());
        assertFalse(KeelSession.active(client));
        assertFalse(KeelSession.active(server));
    }

    @Test void tcpAndQuicCanBeDisabledIndependently(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        assertTrue(KeelConfig.load(file).tcpEnabled());
        assertTrue(Files.readAllLines(file).contains("tcp.enabled=true"));
        Files.write(file, Collections.singletonList("tcp.enabled=false"));
        KeelConfig disabled = KeelConfig.load(file);
        assertTrue(disabled.quicEnabled());
        assertFalse(TcpLogin.enabled(server, disabled));
        TcpLogin.listen(client, disabled);
        assertNull(client.pipeline().get(TcpLogin.class));
        Files.write(file, Collections.singletonList("quic.enabled=false"));
        assertTrue(TcpLogin.enabled(server, KeelConfig.load(file)));
    }

    @Test void invalidPositiveAnswerDoesNotContinueLogin() {
        ByteBuf query = wireAfterQuery();
        int transaction = query.getUnsignedMedium(2);
        query.release();
        ByteBuf answer = Unpooled.buffer().writeByte(5).writeByte(2).writeMedium(transaction).writeByte(1);
        assertThrows(CorruptedFrameException.class, () -> server.writeInbound(answer));
        assertFalse(server.isOpen());
    }
}
