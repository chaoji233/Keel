package dev.keel.netty;

import dev.keel.core.chunk.BatchFeedback;
import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.core.nativeio.QuicStats;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.chunk.ChunkStats;
import dev.keel.netty.play.PayloadCache;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Traffic counters of one remote Minecraft connection, optionally recording a trace.
 *
 * <p>Three layers are measured:
 * <ul>
 *   <li><b>packets</b>: uncompressed packet bytes per type, reported by the platform's
 *       packet encoder and decoder hooks;</li>
 *   <li><b>stream</b>: Keel frames on QUIC or bytes at the TCP pipeline head;</li>
 *   <li><b>transport</b>: for QUIC, UDP bytes (see {@link QuicChannel}).</li>
 * </ul>
 * Counters are written on the channel's event loop and may be read from any thread.
 */
public final class ConnectionMetrics {
    /** Name of the counting handler, installed first in the pipeline. */
    public static final String HANDLER_NAME = "keel_metrics";
    private static final AttributeKey<ConnectionMetrics> KEY = NettyTransport.key("keel:metrics");
    private static final AtomicInteger TRACE_SEQUENCE = new AtomicInteger();
    private static volatile TraceSettings autoTrace;
    private static final Set<ConnectionMetrics> CLIENTS = ConcurrentHashMap.newKeySet();
    /** Per-type totals of closed connections on each side. */
    private static final Map<String, long[]> CLOSED_CLIENT = new TreeMap<>();
    private static final Map<String, long[]> CLOSED_SERVER = new TreeMap<>();

    private final Channel channel;
    private final boolean server;
    private final ServerMetrics owner;
    private final long openedMillis = System.currentTimeMillis();
    private final Map<String, PacketCounter> packets = new ConcurrentHashMap<>();
    private final Map<String, PacketCounter> payloads;
    private volatile BatchFeedback feedback;
    private volatile long firstChunkMillis = -1;
    private volatile long encodeNanos;
    private volatile long encodeBatches;
    private volatile long decodeNanos;
    private volatile long decodeBatches;
    private volatile long peakEncodeNanos;
    private final VanillaTraffic vanillaRx;
    private final VanillaTraffic vanillaTx;
    private final NetworkTraffic network;
    private volatile long streamBytesSent;
    private volatile long streamBytesReceived;
    private int originalTileBytes;
    private long nextPressureSample;
    private volatile long lastInteraction;
    private BurstTimer burstTimer;
    private Consumer<BurstTimer> installTimer;
    private Runnable drainBurst;
    private volatile long tcpQueryNanos;
    private volatile String tcpFallback;
    private volatile boolean extensionEncryption;
    private TraceWriter trace;
    private TraceSettings traceSettings;
    private volatile boolean tracing;
    private boolean legacyPayloads;

    public void legacyPayloads() { legacyPayloads = true; }
    public boolean hasLegacyPayloads() { return legacyPayloads; }

    private ConnectionMetrics(Channel channel, boolean server, boolean compare) {
        this.channel = channel;
        this.server = server;
        owner = server ? ServerMetrics.of(channel) : null;
        payloads = server ? new ConcurrentHashMap<>() : java.util.Collections.emptyMap();
        network = server ? null : new NetworkTraffic(channel.remoteAddress());
        vanillaRx = compare ? new VanillaTraffic(server ? null : network.vanillaRx) : null;
        vanillaTx = compare ? new VanillaTraffic(server ? null : network.vanillaTx, server) : null;
    }

    /** Vanilla servers since 1.20.2 defer world updates until the end of a tick. */
    public void enableVanillaTickBatches() {
        if (network != null) network.vanillaRx.enableTickBatches();
    }

    /** Where traces are written and how large each file may grow. */
    public static final class TraceSettings {
        private final Path directory;
        private final long maxBytes;

        public TraceSettings(Path directory, long maxBytes) {
            this.directory = directory;
            this.maxBytes = maxBytes;
        }

        public Path directory() {
            return directory;
        }
    }

    /**
     * Starts measuring {@code channel}. Call once the channel is active and Minecraft's
     * handlers are in place. Idempotent.
     */
    public static ConnectionMetrics install(Channel channel, boolean server) {
        return install(channel, server, false);
    }

    /** Enable server-side estimates for the operator traffic feed. */
    public static ConnectionMetrics install(Channel channel, boolean server, boolean serverTraffic) {
        ConnectionMetrics existing = channel.attr(KEY).get();
        if (existing != null) {
            return existing;
        }
        ConnectionMetrics metrics = new ConnectionMetrics(channel, server, !server || serverTraffic);
        channel.attr(KEY).set(metrics);
        channel.pipeline().addFirst(HANDLER_NAME, metrics.new Handler());
        if (!server) {
            CLIENTS.add(metrics);
            channel.closeFuture().addListener(ignored -> CLIENTS.remove(metrics));
        }
        TraceSettings auto = metrics.owner == null ? autoTrace : metrics.owner.opened(metrics);
        if (server && channel instanceof QuicChannel) ((QuicChannel) channel).registerBatching(metrics);
        if (auto != null) {
            metrics.startTrace(auto);
        }
        return metrics;
    }

    /** The metrics of {@code channel}, or {@code null} if it is not measured. */
    public static ConnectionMetrics of(Channel channel) {
        return channel == null ? null : channel.attr(KEY).get();
    }

    /** Startup default for clients and newly created servers. Commands use ServerMetrics. */
    public static void setAutoTrace(TraceSettings settings) {
        autoTrace = settings;
    }

    /** Settings used for new connections, or {@code null} if they are not recorded. */
    public static TraceSettings autoTrace() {
        return autoTrace;
    }

    /** Called after a successful GUI save. A limit-only edit never opens another file. */
    public static void applySettings(Set<ConfigOption> edits, KeelConfig config, TraceSettings settings,
                                     ServerMetrics server) {
        if (server != null && edits.contains(ConfigOption.BATCH)) server.setBatching(config.batchSmallWrites());
        if (server != null && (edits.contains(ConfigOption.QUIC) || edits.contains(ConfigOption.TCP))) {
            server.setProtocols(config.quicEnabled(), config.tcpEnabled());
        }
        boolean toggle = edits.contains(ConfigOption.TRACE);
        if (!toggle && !edits.contains(ConfigOption.TRACE_LIMIT)) return;
        TraceSettings recording = config.traceEnabled() ? settings : null;
        setAutoTrace(recording);
        for (ConnectionMetrics client : CLIENTS) {
            if (!toggle) client.updateTraceLimit(settings);
            else if (recording == null) client.stopTrace();
            else client.startTrace(recording);
        }
        if (server != null) {
            if (toggle) server.setTrace(recording);
            else server.setTraceLimit(settings);
        }
    }

    void registerBatching(boolean initial, Runnable drain, Consumer<BurstTimer> install) {
        if (!server) return;
        drainBurst = drain;
        installTimer = install;
        setBatching(owner == null ? initial : owner.batching(initial));
    }

    void unregisterBatching() {
        if (burstTimer != null) burstTimer.cancel();
        burstTimer = null;
        drainBurst = null;
        installTimer = null;
    }

    void updateProtocols() {
        if (route() != null) onEventLoop(() -> TrafficFeed.sendPolicy(channel, owner.allowed()));
    }

    void updateBatching() {
        onEventLoop(() -> {
            if (channel.isOpen() && installTimer != null) setBatching(owner.batching(false));
        });
    }

    private void setBatching(boolean enabled) {
        if (enabled == (burstTimer != null)) return;
        BurstTimer previous = burstTimer;
        burstTimer = enabled ? new BurstTimer(channel, drainBurst) : null;
        installTimer.accept(burstTimer);
        // Detach before draining. QUIC re-enters doWrite synchronously.
        if (previous != null) previous.close();
    }

    /** Called by the packet encoder hook after a packet was serialized. Event loop only. */
    public void packetSent(String type, ByteBuf buf, int index, int length) {
        if (burstTimer != null) {
            burstTimer.priority.observe(type, buf, index, length);
        } else if (!server && route() != null && route().tcp()) {
            observeInteraction(type);
        }
        packet(true, type, buf, index, length);
    }

    /** Called by the packet decoder hook for every decoded packet. Event loop only. */
    public void packetReceived(String type, ByteBuf buf, int index, int length) {
        if (server && optimized()) observeInteraction(type);
        packet(false, type, buf, index, length);
    }

    private void observeInteraction(String type) {
        switch (type) {
            case "attack":
            case "interact":
            case "player_action":
            case "use_item":
            case "use_item_on":
            case "container_click":
                lastInteraction = System.nanoTime();
                break;
            default:
                break;
        }
    }

    public boolean interacting(int holdMillis) {
        long last = lastInteraction;
        return last != 0 && System.nanoTime() - last < TimeUnit.MILLISECONDS.toNanos(holdMillis);
    }

    /** Without batch ACKs use the transport's current queue and RTT, at most once per tick. */
    public void sampleTerrainPressure(KeelConfig config) {
        QuicChannel quic = quic();
        if (quic == null || !quic.supports(NativeSession.CAPABILITY_ADAPTIVE_COMPRESSION)) return;
        if (config.interactionAware() && interacting(config.interactionHoldMillis())) {
            quic.setBandwidthLimited(false);
            return;
        }
        long now = System.nanoTime();
        if (now - nextPressureSample < 0 && nextPressureSample != 0) return;
        nextPressureSample = now + 50000000L;
        QuicStats stats = quic.quicStats();
        quic.setBandwidthLimited(stats != null && !stats.recovering() && terrainPressure(stats.queuedBytes(),
                stats.minRttMicros(), stats.rttMicros(), config.targetQueueMillis()));
    }

    static boolean terrainPressure(long queued, long minimum, long rtt, int targetMillis) {
        return queued >= 3072 || minimum > 0 && rtt - minimum > targetMillis * 500L;
    }

    /** Server thread only, shared between tracking and the corresponding sender. */
    public BatchFeedback trackBatches() {
        if (feedback == null) feedback = new BatchFeedback();
        return feedback;
    }
    public BatchFeedback feedback() { return feedback; }
    public PayloadCache payloadCache() { return PayloadCache.of(channel); }
    public List<PacketCounter> payloads() { return new ArrayList<>(payloads.values()); }
    public long firstChunkMillis() { return firstChunkMillis; }
    public long encodeBatches() { return encodeBatches; }
    public long decodeBatches() { return decodeBatches; }
    public long encodeNanos() { return encodeNanos; }
    public long decodeNanos() { return decodeNanos; }
    public long peakEncodeNanos() { return peakEncodeNanos; }

    void encoded(long nanos) {
        encodeNanos += nanos;
        encodeBatches++;
        peakEncodeNanos = Math.max(peakEncodeNanos, nanos);
    }

    void decoded(long nanos) {
        decodeNanos += nanos;
        decodeBatches++;
    }

    void tcpQueryNanos(long elapsed) {
        tcpQueryNanos = elapsed;
    }

    /** Time to answer the uncompressed login query, before any terrain was sent. */
    public long tcpQueryNanos() {
        return tcpQueryNanos;
    }

    /** Original compressed size before reconstructing the local protocol 5 gzip member. */
    public void originalTileBytes(int length) { originalTileBytes = length; }

    private void packet(boolean sent, String type, ByteBuf buf, int index, int length) {
        PacketCounter counter = packets.get(type);
        if (counter == null) {
            counter = packets.computeIfAbsent(type, PacketCounter::new);
        }
        // Protocol 5 uses a local stored zlib stream for Minecraft. Charge the original
        // compressed packet to the HUD, but record actual readable bytes in traces.
        int measured = length;
        if (!sent && ("bulk_chunk".equals(type) || "level_chunk_with_light".equals(type))) {
            ChunkStats stats = chunkStats();
            if (stats != null && stats.originalAnvilSize() != 0) measured = stats.originalAnvilSize();
        }
        if (!sent && originalTileBytes != 0) {
            if ("block_entity_data".equals(type)) measured = originalTileBytes;
            originalTileBytes = 0;
        }
        counter.record(sent, measured);
        boolean compare = vanillaRx != null && (!vanillaRx.compressed() || optimized());
        String channelName = null;
        if ("custom_payload".equals(type)) {
            if (server || (compare && length >= VanillaTraffic.THRESHOLD && vanillaRx.compressed())) {
                channelName = legacyPayloads ? PayloadChannel.legacyName(buf, index, length)
                        : PayloadChannel.name(buf, index, length);
            }
            if (server) {
                String name = channelName;
                if (name == null || (payloads.size() >= 128 && !payloads.containsKey(name))) name = "<other>";
                payloads.computeIfAbsent(name, PacketCounter::new).record(sent, length);
            }
        } else if (firstChunkMillis < 0 && ("level_chunk_with_light".equals(type) || "bulk_chunk".equals(type))) {
            firstChunkMillis = System.currentTimeMillis() - openedMillis;
        }
        if (compare) {
            if (sent == server && ("game_profile".equals(type) || "login_finished".equals(type))) {
                vanillaRx.enableCompression(!server);
                vanillaTx.enableCompression(server);
            }
            (sent ? vanillaTx : vanillaRx).record(type, buf, index, measured, channelName);
        }
        if (trace != null) {
            try {
                trace.packet(sent, type, buf, index, length);
                checkTraceLimit();
            } catch (IOException e) {
                traceFailed(e);
            }
        }
    }

    void updateTraceLimit(TraceSettings settings) {
        onEventLoop(() -> {
            traceSettings = settings;
            checkTraceLimit();
        });
    }

    private void checkTraceLimit() {
        if (trace != null && trace.bytesWritten() >= traceSettings.maxBytes) {
            KeelLog.warn("Trace size limit reached for " + channel.remoteAddress());
            closeTrace();
        }
    }

    /** Starts recording to a new file in {@code settings.directory()}, replacing a running trace. */
    public void startTrace(TraceSettings settings) {
        onEventLoop(() -> {
            closeTrace();
            if (!channel.isActive()) return;
            try {
                Files.createDirectories(settings.directory());
                Path file = settings.directory().resolve(traceFileName());
                OutputStream out = Files.newOutputStream(file);
                trace = new TraceWriter(out, server, System.currentTimeMillis(), System::nanoTime);
                traceSettings = settings;
                tracing = true;
                KeelLog.debug("Recording trace of " + channel.remoteAddress() + " to " + file);
            } catch (IOException e) {
                traceFailed(e);
            }
        });
    }

    /** Stops a running trace and closes its file. */
    public void stopTrace() {
        onEventLoop(this::closeTrace);
    }

    /** Whether a trace is being recorded. */
    public boolean tracing() {
        return tracing;
    }

    /** True for connections accepted by the specified server instance. */
    public boolean belongsTo(ServerMetrics scope) { return owner != null && owner == scope; }

    /** Whether this side accepted the connection. */
    public boolean server() {
        return server;
    }

    NetworkTraffic network() { return network; }

    public boolean optimized() {
        return KeelSession.active(channel);
    }

    void tcpFallback(String reason) { tcpFallback = reason; }
    public String tcpFallback() { return tcpFallback; }

    public void markExtensionEncryption() { extensionEncryption = true; }
    public boolean extensionEncryption() { return extensionEncryption; }

    /** The client HUD subscribes only on negotiated channels. */
    public ServerTraffic.Snapshot serverTraffic(boolean visible) {
        return TrafficFeed.view(channel, visible);
    }

    public String transport() {
        return quic() != null ? "QUIC" : optimized() ? "Keel TCP" : "Vanilla TCP";
    }

    /** The QUIC channel, or {@code null} for TCP connections. */
    public QuicChannel quic() {
        if (!(channel instanceof QuicChannel)) return null;
        QuicChannel game = (QuicChannel) channel;
        return game.usingTcp() ? null : game;
    }

    QuicChannel.Route route() {
        return channel instanceof QuicChannel ? ((QuicChannel) channel).route() : null;
    }

    QuicStats physicalQuicStats() {
        return channel instanceof QuicChannel ? ((QuicChannel) channel).pathStats() : null;
    }

    TcpStatus tcpStatus() {
        return channel instanceof TcpStatus ? (TcpStatus) channel : route();
    }

    /** QUIC transport statistics, or {@code null} for TCP or a closed connection. */
    public QuicStats quicStats() {
        QuicChannel quic = quic();
        return quic == null ? null : quic.quicStats();
    }

    /** Session-local chunk counters, or null when the feature is inactive. */
    public ChunkStats chunkStats() {
        return ChunkCache.stats(channel);
    }

    public SocketAddress remoteAddress() {
        return channel.remoteAddress();
    }

    public boolean isOpen() {
        return channel.isOpen();
    }

    public long openedMillis() {
        return openedMillis;
    }

    /** Estimated vanilla stream bytes for optimized clients, otherwise the measured stream. */
    public long vanillaBytesReceived() {
        return vanillaRx == null || !optimized() ? streamBytesReceived() : vanillaRx.bytes();
    }

    public long vanillaBytesSent() {
        return vanillaTx == null || !optimized() ? streamBytesSent() : vanillaTx.bytes();
    }

    boolean samplesPending() {
        return vanillaRx != null && (vanillaRx.pending() || vanillaTx.pending());
    }

    /** Bytes sent on the reliable stream, including framing and the Keel hello. */
    public long streamBytesSent() {
        if (channel instanceof TcpStatus) return ((TcpStatus) channel).sent();
        return channel instanceof QuicChannel ? ((QuicChannel) channel).wireBytesSent() : streamBytesSent;
    }

    /** Bytes received on the reliable stream, including framing and the Keel hello. */
    public long streamBytesReceived() {
        if (channel instanceof TcpStatus) return ((TcpStatus) channel).received();
        return channel instanceof QuicChannel ? ((QuicChannel) channel).wireBytesReceived() : streamBytesReceived;
    }

    /** A snapshot of the per-type counters, in no particular order. */
    public List<PacketCounter> packets() {
        return new ArrayList<>(packets.values());
    }

    /**
     * Sums packets and uncompressed bytes per packet type over several connections.
     *
     * @return {@code type -> [sentPackets, sentBytes, receivedPackets, receivedBytes]}
     */
    public static Map<String, long[]> aggregate(Collection<ConnectionMetrics> connections) {
        Map<String, long[]> totals = new TreeMap<>();
        for (ConnectionMetrics metrics : connections) {
            metrics.addTo(totals);
        }
        return totals;
    }

    /** Like {@link #aggregate}, plus closed standalone connections without a server owner. */
    public static Map<String, long[]> aggregateWithClosed(Collection<ConnectionMetrics> connections, boolean server) {
        Map<String, long[]> totals = aggregate(connections);
        Map<String, long[]> closed = server ? CLOSED_SERVER : CLOSED_CLIENT;
        synchronized (closed) {
            closed.forEach((type, values) -> {
                long[] sum = totals.computeIfAbsent(type, k -> new long[4]);
                for (int i = 0; i < sum.length; i++) {
                    sum[i] += values[i];
                }
            });
        }
        return totals;
    }

    void addTo(Map<String, long[]> totals) {
        for (PacketCounter counter : packets.values()) {
            long[] sum = totals.computeIfAbsent(counter.type(), k -> new long[4]);
            sum[0] += counter.sentPackets();
            sum[1] += counter.sentBytes();
            sum[2] += counter.receivedPackets();
            sum[3] += counter.receivedBytes();
        }
    }


    private String traceFileName() {
        String time = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        SocketAddress remote = channel.remoteAddress();
        String peer = remote instanceof InetSocketAddress
                ? ((InetSocketAddress) remote).getHostString() + "_" + ((InetSocketAddress) remote).getPort()
                : "local";
        return (server ? "server" : "client") + "-" + time + "-" + peer.replaceAll("[^A-Za-z0-9._-]", "_")
                + "-" + TRACE_SEQUENCE.incrementAndGet() + ".nttrace";
    }

    private void closeTrace() {
        if (trace != null) {
            TraceWriter closing = trace;
            trace = null;
            tracing = false;
            try {
                closing.close();
                KeelLog.debug("Trace of " + channel.remoteAddress() + " closed (" + closing.bytesWritten() + " bytes)");
            } catch (IOException e) {
                KeelLog.warn("Could not finish trace of " + channel.remoteAddress() + ": " + e);
            }
        }
    }

    private void traceFailed(IOException e) {
        KeelLog.warn("Trace recording failed for " + channel.remoteAddress() + ": " + e);
        if (trace != null) {
            try {
                trace.close();
            } catch (IOException ignored) {
                // Already failing.
            }
            trace = null;
        }
        tracing = false;
    }

    private void onEventLoop(Runnable task) {
        if (channel.eventLoop().inEventLoop()) {
            task.run();
        } else {
            try {
                channel.eventLoop().execute(task);
            } catch (RejectedExecutionException shuttingDown) {
                // A channel can disappear between the registry snapshot and dispatch.
                if (!channel.eventLoop().isShuttingDown()) throw shuttingDown;
            }
        }
    }

    /** Counts stream bytes and records batch boundaries. */
    private final class Handler extends ChannelDuplexHandler {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (quic() == null && tcpStatus() == null && msg instanceof ByteBuf) {
                streamBytesReceived += ((ByteBuf) msg).readableBytes();
            }
            super.channelRead(ctx, msg);
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            if (network != null && quic() == null && tcpStatus() == null) network.readComplete(streamBytesReceived);
            if (trace != null) {
                try {
                    trace.readComplete();
                    checkTraceLimit();
                } catch (IOException e) {
                    traceFailed(e);
                }
            }
            super.channelReadComplete(ctx);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (quic() == null && tcpStatus() == null && msg instanceof ByteBuf) {
                streamBytesSent += ((ByteBuf) msg).readableBytes();
            }
            super.write(ctx, msg, promise);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) throws Exception {
            if (network != null && quic() == null && tcpStatus() == null) network.flush(streamBytesSent);
            if (trace != null) {
                try {
                    trace.flush();
                    checkTraceLimit();
                } catch (IOException e) {
                    traceFailed(e);
                }
            }
            super.flush(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            closeTrace();
            if (owner != null) {
                owner.closed(ConnectionMetrics.this);
            } else {
                Map<String, long[]> closed = server ? CLOSED_SERVER : CLOSED_CLIENT;
                synchronized (closed) {
                    addTo(closed);
                }
            }
            super.channelInactive(ctx);
        }
    }
}
