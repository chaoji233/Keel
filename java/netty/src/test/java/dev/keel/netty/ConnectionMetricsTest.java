package dev.keel.netty;

import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.KeelConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionMetricsTest {
    @TempDir
    Path dir;

    @AfterEach
    void reset() {
        ConnectionMetrics.setAutoTrace(null);
    }

    private static ByteBuf bytes(int length) {
        return Unpooled.wrappedBuffer(new byte[length]);
    }

    @Test
    void payloadNamesAreBoundedAndDoNotChangePacketIndices() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.install(channel, true);
        ByteBuf packet = Unpooled.buffer();
        try {
            for (int i = 0; i < 400; i++) {
                byte[] name = ("example:channel_" + i).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                packet.clear().writeInt(0).writeByte(0x80).writeByte(1).writeByte(name.length).writeBytes(name);
                metrics.packetSent("custom_payload", packet, 4, packet.writerIndex() - 4);
                assertEquals(0, packet.readerIndex());
            }
            assertEquals(129, metrics.payloads().size());
            assertEquals(400, metrics.payloads().stream().mapToLong(PacketCounter::sentPackets).sum());
            assertNull(PayloadChannel.name(packet, 4, 2));
            assertNull(PayloadChannel.name(packet, 4, 4));
        } finally {
            packet.release();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void countsStreamBytesAtThePipelineHead() {
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.install(channel, true);
        assertSame(metrics, ConnectionMetrics.install(channel, true));
        assertSame(metrics, ConnectionMetrics.of(channel));
        assertEquals(ConnectionMetrics.HANDLER_NAME, channel.pipeline().names().get(0));
        assertEquals("Vanilla TCP", metrics.transport());
        assertNull(metrics.quicStats());

        channel.writeOutbound(bytes(10));
        channel.writeInbound(bytes(7));
        assertEquals(10, metrics.streamBytesSent());
        assertEquals(7, metrics.streamBytesReceived());
        ((ByteBuf) channel.readOutbound()).release();
        ((ByteBuf) channel.readInbound()).release();
        channel.finishAndReleaseAll();
    }

    @Test
    void countsPacketsPerTypeAndAggregates() {
        EmbeddedChannel a = new EmbeddedChannel();
        EmbeddedChannel b = new EmbeddedChannel();
        ConnectionMetrics first = ConnectionMetrics.install(a, false);
        ConnectionMetrics second = ConnectionMetrics.install(b, false);
        ByteBuf buf = bytes(100);
        first.packetSent("move", buf, 0, 4);
        first.packetSent("move", buf, 0, 6);
        first.packetReceived("chunk", buf, 0, 90);
        second.packetSent("move", buf, 0, 5);

        PacketCounter move = first.packets().stream().filter(c -> c.type().equals("move")).findFirst().get();
        assertEquals(2, move.sentPackets());
        assertEquals(10, move.sentBytes());
        assertEquals(0, move.receivedPackets());

        Map<String, long[]> totals = ConnectionMetrics.aggregate(Arrays.asList(first, second));
        assertArrayEquals(new long[] {3, 15, 0, 0}, totals.get("move"));
        assertArrayEquals(new long[] {0, 0, 1, 90}, totals.get("chunk"));
        a.finishAndReleaseAll();
        b.finishAndReleaseAll();
    }

    @Test
    void keepsTotalsOfClosedConnections() {
        long before = closedSent("closed_only");
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.install(channel, true);
        metrics.packetSent("closed_only", bytes(8), 0, 8);
        channel.close();
        assertEquals(before + 8, closedSent("closed_only"));
        assertNull(ConnectionMetrics.aggregateWithClosed(Arrays.asList(), false).get("closed_only"));
        channel.finishAndReleaseAll();
    }

    private static long closedSent(String type) {
        long[] values = ConnectionMetrics.aggregateWithClosed(Arrays.asList(), true).get(type);
        return values == null ? 0 : values[1];
    }

    @Test
    void recordsTraceUntilTheChannelCloses() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.install(channel, true);
        metrics.startTrace(new ConnectionMetrics.TraceSettings(dir, 1 << 20));
        assertTrue(metrics.tracing());
        metrics.packetSent("hello", bytes(3), 0, 3);
        channel.writeAndFlush(bytes(4));
        channel.close();
        assertFalse(metrics.tracing());

        List<Path> files = traces();
        assertEquals(1, files.size());
        assertTrue(files.get(0).getFileName().toString().startsWith("server-"));
        byte[] content = Files.readAllBytes(files.get(0));
        assertArrayEquals(TraceWriter.MAGIC, Arrays.copyOf(content, 8));
        int pos = 19 + 3 + "hello".length();
        assertEquals(2, content[pos], "packet record follows the type definition");
        pos = skipVarint(content, pos + 1) + 2 + 3;
        assertEquals(4, content[pos], "flush record follows the packet");
        assertEquals(content.length, skipVarint(content, pos + 1));
        channel.finishAndReleaseAll();
    }

    @Test
    void stopsAtTheSizeLimit() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ConnectionMetrics metrics = ConnectionMetrics.install(channel, false);
        metrics.startTrace(new ConnectionMetrics.TraceSettings(dir, 64));
        metrics.packetSent("small", bytes(8), 0, 8);
        assertTrue(metrics.tracing());
        metrics.packetSent("large", bytes(100), 0, 100);
        assertFalse(metrics.tracing());
        metrics.packetSent("ignored", bytes(100), 0, 100);
        assertTrue(Files.size(traces().get(0)) < 200);
        channel.finishAndReleaseAll();
    }

    @Test
    void autoTraceAppliesToNewConnections() throws Exception {
        ConnectionMetrics.setAutoTrace(new ConnectionMetrics.TraceSettings(dir, 1 << 20));
        EmbeddedChannel channel = new EmbeddedChannel();
        assertTrue(ConnectionMetrics.install(channel, false).tracing());
        channel.close();
        assertEquals(1, traces().size());
        channel.finishAndReleaseAll();
    }

    @Test void liveTraceEditsPreserveFilesAndManualServerOverrides() throws Exception {
        ServerMetrics server = new ServerMetrics();
        EmbeddedChannel client = new EmbeddedChannel(), accepted = new EmbeddedChannel();
        try {
            server.attach(accepted);
            ConnectionMetrics local = ConnectionMetrics.install(client, false);
            ConnectionMetrics remote = ConnectionMetrics.install(accepted, true);
            KeelConfig enabled = KeelConfig.DEFAULTS.with(Collections.singletonMap(ConfigOption.TRACE, "true"));
            ConnectionMetrics.TraceSettings settings = new ConnectionMetrics.TraceSettings(dir, 1024);
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE), enabled, settings, null);
            assertTrue(local.tracing());
            assertFalse(remote.tracing());
            server.setTrace(settings);
            local.packetSent("sample", bytes(100), 0, 100);
            remote.packetReceived("sample", bytes(100), 0, 100);
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE_LIMIT), enabled,
                    new ConnectionMetrics.TraceSettings(dir, 2048), server);
            assertTrue(local.tracing());
            assertTrue(remote.tracing());
            assertEquals(2, traces().size());
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE_LIMIT), enabled,
                    new ConnectionMetrics.TraceSettings(dir, 64), server);
            assertFalse(local.tracing());
            assertFalse(remote.tracing());
            assertEquals(2, traces().size());
            server.setTrace(null);
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE_LIMIT), enabled, settings, server);
            assertFalse(server.recordingNewConnections());
            assertFalse(local.tracing());
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE), enabled, settings, server);
            assertTrue(local.tracing());
            assertTrue(remote.tracing());
            ConnectionMetrics.applySettings(Collections.singleton(ConfigOption.TRACE), KeelConfig.DEFAULTS, settings, server);
            assertFalse(local.tracing());
            assertFalse(remote.tracing());
            assertNull(ConnectionMetrics.autoTrace());
        } finally {
            client.finishAndReleaseAll();
            accepted.finishAndReleaseAll();
        }
    }

    @Test void serverCommandAndClosedTotalsStayWithOneWorld() throws Exception {
        ServerMetrics first = new ServerMetrics();
        EmbeddedChannel a = new EmbeddedChannel(), b = new EmbeddedChannel();
        EmbeddedChannel client = new EmbeddedChannel(), next = new EmbeddedChannel();
        try {
            first.attach(a);
            ConnectionMetrics existing = ConnectionMetrics.install(a, true);
            assertEquals(1, first.setTrace(new ConnectionMetrics.TraceSettings(dir, 1 << 20)));
            first.attach(b);
            assertTrue(ConnectionMetrics.install(b, true).tracing());
            assertEquals(2, first.recordingCount());
            assertFalse(ConnectionMetrics.install(client, false).tracing());
            ServerMetrics second = new ServerMetrics();
            second.attach(next);
            assertFalse(ConnectionMetrics.install(next, true).tracing());
            existing.packetSent("login", Unpooled.EMPTY_BUFFER, 0, 0);
            assertEquals(1, first.packets().get("login")[0]);
            a.close();
            assertEquals(1, first.packets().get("login")[0]);
            assertTrue(second.packets().isEmpty());
            assertEquals(1, first.setTrace(null));
            assertFalse(ConnectionMetrics.of(b).tracing());
            existing.startTrace(new ConnectionMetrics.TraceSettings(dir, 1 << 20));
            assertFalse(existing.tracing(), "a queued start cannot reopen a closed channel");
            assertEquals(2, traces().size());
        } finally {
            a.finishAndReleaseAll();
            b.finishAndReleaseAll();
            client.finishAndReleaseAll();
            next.finishAndReleaseAll();
        }
    }

    @Test void stoppingServerTracePreservesStartupDefaults() {
        ConnectionMetrics.setAutoTrace(new ConnectionMetrics.TraceSettings(dir, 1 << 20));
        ServerMetrics first = new ServerMetrics();
        first.setTrace(null);
        EmbeddedChannel host = new EmbeddedChannel(), client = new EmbeddedChannel();
        try {
            first.attach(host);
            assertFalse(ConnectionMetrics.install(host, true).tracing());
            assertTrue(ConnectionMetrics.install(client, false).tracing());
            assertTrue(new ServerMetrics().recordingNewConnections());
        } finally {
            host.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    private static int skipVarint(byte[] bytes, int pos) {
        while ((bytes[pos] & 0x80) != 0) {
            pos++;
        }
        return pos + 1;
    }

    private List<Path> traces() throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.collect(Collectors.toList());
        }
    }
}
