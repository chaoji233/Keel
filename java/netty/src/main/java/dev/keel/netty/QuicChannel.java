package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeException;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.core.nativeio.QuicConnection;
import dev.keel.core.nativeio.QuicConnectionListener;
import dev.keel.core.nativeio.QuicServer;
import dev.keel.core.nativeio.QuicStats;
import dev.keel.netty.chunk.TerrainHistory;
import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;

import javax.crypto.Cipher;
import javax.crypto.ShortBufferException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * One ordered QUIC stream. The assigned event loop owns all session and pipeline state.
 * The game initializer runs only after the peer has accepted our Keel hello.
 */
public final class QuicChannel extends AbstractChannel implements QuicConnectionListener {
    /** Optional transport extension. Legacy Netty keeps the original QUIC-only path. */
    public interface Routes {
        Route open(QuicChannel game) throws IOException;
        default int capabilities() { return Route.CAPABILITY | Route.EARLY_REPLAY | Route.SERVER_POLICY; }
        default void close() {}
    }

    public interface Route extends TcpStatus {
        int CAPABILITY = 1 << 20;
        int EARLY_REPLAY = 1 << 21;
        int SERVER_POLICY = 1 << 22;
        int ALLOW_QUIC = 1, ALLOW_TCP = 2, AUTO = ALLOW_QUIC | ALLOW_TCP;
        void policy(int allowed);
        byte[] fingerprint();
        void pin(byte[] peer);
        boolean tcp();
        boolean send(ByteBuf data) throws IOException;
        void receive(ByteBuf bytes) throws IOException;
        boolean detached();
        void close();
    }

    private Routes routes;
    private volatile Route route;
    private boolean awaitingPin;
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private static final int GATHER_LIMIT = 256 << 10;
    private static final int WRITE_LIMIT = 16 << 20;
    private static final int READ_LIMIT = 16 << 20;
    private final ChannelConfig config = new DefaultChannelConfig(this);
    private final EventLoop loop;
    private final InetSocketAddress remote;
    private final InetSocketAddress local;
    private final ChannelHandler initializer;
    private final ChannelPromise ready;
    private final AtomicInteger queued = new AtomicInteger();
    private volatile boolean open = true;
    private volatile boolean active;
    private volatile QuicConnection connection;
    private volatile long wireBytesSent;
    private volatile long wireBytesReceived;
    private volatile boolean bandwidthLimited;
    private NativeSession session;
    private int capabilities;
    private Cipher decrypt;
    private Cipher encrypt;
    private ScheduledFuture<?> timeout;
    private Burst burst;
    private boolean writePaused;
    private boolean manualRead;
    private BooleanSupplier claim;
    private boolean overflow;

    private QuicChannel(EventLoop loop, InetSocketAddress remote, InetSocketAddress local, ChannelHandler initializer) {
        super(null);
        this.loop = loop;
        this.remote = remote;
        this.local = local;
        this.initializer = initializer;
        this.ready = new DefaultChannelPromise(this, loop);
    }

    /** Register accepted streams on the same child event loops as TCP clients. */
    public static QuicServer.Acceptor acceptor(EventLoopGroup group, InetSocketAddress local,
                                               ChannelHandler initializer, KeelConfig settings) {
        return acceptor(group, local, initializer, settings, null);
    }

    public static QuicServer.Acceptor acceptor(EventLoopGroup group, InetSocketAddress local,
                                               ChannelHandler initializer, KeelConfig settings, ServerMetrics metrics) {
        return acceptor(group, local, initializer, () -> settings, metrics);
    }

    /** Pin negotiation choices at accept time, leaving established streams untouched. */
    public static QuicServer.Acceptor acceptor(EventLoopGroup group, InetSocketAddress local,
                                               ChannelHandler initializer, Supplier<KeelConfig> settings, ServerMetrics metrics) {
        return acceptor(group, local, initializer, settings, metrics, null);
    }

    public static QuicServer.Acceptor acceptor(EventLoopGroup group, InetSocketAddress local, ChannelHandler initializer,
                                               Supplier<KeelConfig> settings, ServerMetrics metrics, Routes routes) {
        TerrainHistory history = settings.get().deltaHistoryEnabled() ? new TerrainHistory() : null;
        ClassLoader current = Thread.currentThread().getContextClassLoader();
        ClassLoader loader = current != null ? current : initializer.getClass().getClassLoader();
        return (connection, host, port) -> {
            // Recovery reuses the existing channel. Only new sessions pass this gate.
            KeelConfig login = settings.get();
            if (!login.quicEnabled()) return null;
            EventLoop loop = group.next();
            if (loop.isShuttingDown()) {
                return null;
            }
            QuicChannel channel = new QuicChannel(loop, new InetSocketAddress(host, port), local, initializer);
            channel.routes = login.tcpEnabled() ? routes : null;
            if (metrics != null) metrics.attach(channel);
            if (history != null) {
                history.attach(channel);
            }
            channel.connection = connection;
            try {
                loop.execute(() -> {
                    // JNI-attached threads have no context loader. If they start a
                    // lazy Netty worker, mod loaders cannot resolve mixin classes.
                    Thread thread = Thread.currentThread();
                    if (thread.getContextClassLoader() == null && loader != null) thread.setContextClassLoader(loader);
                    channel.start(login, () -> true);
                });
                return channel;
            } catch (RejectedExecutionException e) {
                return null; // Native code still owns the handle when acceptance fails.
            }
        };
    }

    static QuicChannel client(EventLoop loop, InetSocketAddress remote, ChannelHandler initializer) {
        return new QuicChannel(loop, remote, null, initializer);
    }

    void routes(Routes routes) { this.routes = routes; }
    Route route() { return route; }
    public boolean usingTcp() { return route != null && route.tcp(); }

    ChannelPromise start(KeelConfig settings, BooleanSupplier claim) {
        this.claim = claim;
        boolean server = local != null;
        try {
            loop.register(this).syncUninterruptibly();
            if (server && NettyTransport.CAN_GATHER) {
                burst = new Burst(settings.batchSmallWrites());
                pipeline().addFirst("keel_burst", burst);
            }
            int deadline = server ? 10000 : settings.quicTimeoutMillis();
            timeout = loop.schedule(() -> fail(new IOException("Keel handshake timeout")), deadline,
                    TimeUnit.MILLISECONDS);
            session = KeelSession.create(settings, server, true,
                    routes == null ? 0 : routes.capabilities());
            if (!server) {
                connection = QuicConnection.connect(remote, settings.congestion(), deadline,
                        settings.resumeGraceSeconds(), this);
                sendWire(session.pendingWire());
            }
        } catch (Exception e) {
            fail(e);
        }
        return ready;
    }

    @Override
    public void onConnected() {
        // Opening the QUIC stream alone does not imply a compatible server.
    }

    @Override
    public void onData(ByteBuffer data) {
        if (!open || overflow) {
            return;
        }
        // JNI lends the buffer only for this callback. Bound both bytes and task count.
        int cost = Math.max(data.remaining(), 256);
        int pending = queued.addAndGet(cost);
        if (pending > READ_LIMIT) {
            overflow = true;
            onClosed("QUIC receive queue full");
            return;
        }
        ByteBuf copy = alloc().directBuffer(data.remaining()).writeBytes(data);
        try {
            loop.execute(() -> {
                try {
                    if (open) {
                        if (route == null) receive(copy);
                        else route.receive(copy);
                    }
                } catch (Exception e) {
                    fail(e);
                } finally {
                    copy.release();
                    queued.addAndGet(-cost);
                }
            });
        } catch (RejectedExecutionException e) {
            copy.release();
        }
    }

    @Override
    public void onWritable() {
        // Always enqueue, even if quinn accepted the write before JNI returned.
        try {
            loop.execute(() -> {
                if (open && writePaused && !usingTcp()) {
                    writePaused = false;
                    ((QuicUnsafe) unsafe()).resumeWrites();
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The event loop is already shutting down.
        }
    }

    @Override
    public void onClosed(String reason) {
        if (open) {
            try {
                loop.execute(() -> {
                    if (open && (route == null || !route.detached())) fail(new IOException(reason));
                });
            } catch (RejectedExecutionException ignored) {
                // The event loop is already shutting down.
            }
        }
    }

    /** Login extensions can run twice or follow vanilla. Never restart an active cipher stream. */
    public boolean encryptionEnabled() {
        if (!loop.inEventLoop()) throw new IllegalStateException("Encryption state belongs to the event loop");
        return decrypt != null && encrypt != null;
    }

    /** Install Minecraft's stream ciphers at the login boundary, outside the zstd session. */
    public void enableEncryption(Cipher decrypt, Cipher encrypt) {
        if (!loop.inEventLoop() || this.encrypt != null || this.decrypt != null) {
            throw new IllegalStateException("Invalid QUIC encryption transition");
        }
        this.decrypt = java.util.Objects.requireNonNull(decrypt);
        this.encrypt = java.util.Objects.requireNonNull(encrypt);
    }

    public void enableInboundEncryption(Cipher cipher) {
        if (!loop.inEventLoop() || decrypt != null) throw new IllegalStateException("Invalid inbound cipher transition");
        decrypt = java.util.Objects.requireNonNull(cipher);
    }

    public void enableOutboundEncryption(Cipher cipher) {
        if (!loop.inEventLoop() || encrypt != null) throw new IllegalStateException("Invalid outbound cipher transition");
        // Protocol 778 writes its cleartext acknowledgement during a read. Flush it
        // past the consolidator before applying the cipher to subsequent writes.
        pipeline().context("keel_flush").flush();
        if (!isOpen() || writePaused) throw new IllegalStateException("Pending QUIC login writes");
        encrypt = java.util.Objects.requireNonNull(cipher);
    }

    private static ByteBuffer transform(Cipher cipher, ByteBuffer input, ByteBuf output) throws IOException {
        int size = input.remaining();
        ByteBuffer dst = output.nioBuffer(0, size);
        try {
            if (cipher.update(input, dst) != size) {
                throw new IOException("Expected a length-preserving Minecraft stream cipher");
            }
        } catch (ShortBufferException e) {
            throw new IOException(e);
        }
        dst.flip();
        return dst;
    }

    void receive(ByteBuf bytes) throws IOException {
        long started = System.nanoTime();
        wireBytesReceived += bytes.readableBytes();
        ByteBuf plain = decrypt == null ? null : alloc().directBuffer(bytes.readableBytes());
        try {
            ByteBuffer input = plain == null ? bytes.nioBuffer() : transform(decrypt, bytes.nioBuffer(), plain);
            receiveChunk(input, started);
            while (open && input.hasRemaining()) {
                receiveChunk(input, System.nanoTime());
            }
        } finally {
            if (plain != null) plain.release();
        }
    }

    private void receiveChunk(ByteBuffer input, long started) throws IOException {
        int count;
        try {
            count = session.readChunk(input);
        } finally {
            if (!active) {
                sendWire(session.pendingWire());
            }
        }
        ConnectionMetrics metrics = ConnectionMetrics.of(this);
        if (metrics != null) metrics.decoded(System.nanoTime() - started);
        if (!active && session.peerAccepted()) {
            timeout.cancel(false);
            if (!claim.getAsBoolean()) {
                close();
                return;
            }
            claim = null;
            capabilities = session.capabilities();
            KeelSession.activate(this, capabilities);
            if (routes != null && supports(Route.CAPABILITY)) {
                route = routes.open(this);
                awaitingPin = true;
                ByteBuffer pin = ByteBuffer.allocateDirect(32);
                pin.put(route.fingerprint()).flip();
                encode(pin, 32, false);
            }
            routes = null;
            // Merge adjacent flushes until read-complete or the next event-loop task.
            // Netty also flushes on close, loss of writability or the 32nd request.
            NettyTransport.initialize(this, initializer, WRITE_LIMIT);
            if (!open) {
                return;
            }
            active = true;
            pipeline().fireChannelActive();
            KeelLog.info("QUIC " + (local == null ? "connected to " : "accepted from ") + remote);
            ready.trySuccess();
            // fireChannelActive starts the first read, including any bytes following the hello.
            return;
        }
        if (count > READ_LIMIT) {
            throw new IOException("QUIC paused read limit exceeded");
        }
        if (open && active && (config.isAutoRead() || manualRead)) {
            deliver(count);
        }
    }

    private void deliver(int count) throws NativeException {
        if (count == 0) {
            return;
        }
        manualRead = false;
        ByteBuf data = alloc().directBuffer(count);
        try {
            data.writerIndex(session.drainApp(data.nioBuffer(0, count), 0, count));
        } catch (Exception e) {
            data.release();
            throw e;
        }
        if (awaitingPin) {
            if (count < 32) {
                data.release();
                throw new NativeException("Incomplete transport fingerprint");
            }
            byte[] pin = new byte[32];
            data.readBytes(pin);
            route.pin(pin);
            awaitingPin = false;
            if (!data.isReadable()) {
                data.release();
                return;
            }
        }
        pipeline().fireChannelRead(data);
        pipeline().fireChannelReadComplete();
    }

    @Override
    protected void doBeginRead() throws NativeException {
        if (!config.isAutoRead()) {
            manualRead = true;
        }
        if (active) {
            deliver(session.pendingApp());
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer out) throws Exception {
        // Netty counts uncompressed writes. ATM9 can queue 57 MiB of server sync
        // data before the first flush drains, even over loopback.
        int queueLimit = serverSide() ? 64 << 20 : WRITE_LIMIT;
        if (NettyTransport.overLimit(out, queueLimit)) {
            String reason = "QUIC outbound queue full (limit " + (queueLimit >> 20) + " MiB)";
            KeelLog.warn(reason + " for " + remote);
            throw new IOException(reason);
        }
        if (!writePaused && burst != null && out.current() != null && burst.defer(out)) return;
        while (!writePaused && out.current() != null) {
            ByteBuf first = (ByteBuf) out.current();
            if (!first.isReadable()) {
                out.remove();
                continue;
            }
            boolean classify = local != null && bandwidthLimited && supports(NativeSession.CAPABILITY_ADAPTIVE_COMPRESSION);
            boolean terrain = classify && isTerrainRecord(first);
            // Gather only already flushed writes. A single larger packet can pass through.
            int length = first.readableBytes();
            if (first.isDirect() && first.nioBufferCount() == 1 && (out.size() == 1 || length >= GATHER_LIMIT)) {
                encode(first.nioBuffer(), length, terrain);
            } else {
                int limit = Math.max(length, GATHER_LIMIT);
                ByteBuf batch = alloc().directBuffer(Math.max(length, 4096), limit);
                try {
                    NettyTransport.gather(out, batch, classify, terrain);
                    length = batch.readableBytes();
                    encode(batch.nioBuffer(), length, terrain);
                } finally {
                    batch.release();
                }
            }
            if (writePaused) {
                NettyTransport.writable(out, false);
            }
            NettyTransport.remove(out, length);
        }
    }

    void registerBatching(ConnectionMetrics metrics) {
        if (burst != null) metrics.registerBatching(burst.initial, burst::drain, timer -> burst.timer = timer);
    }

    private final class Burst extends ChannelOutboundHandlerAdapter {
        final boolean initial;
        BurstTimer timer;

        Burst(boolean initial) { this.initial = initial; }

        boolean defer(ChannelOutboundBuffer out) {
            return timer != null && timer.defer(out.size(), ((ByteBuf) out.current()).readableBytes() <= 512
                    && !NettyTransport.overLimit(out, 4096));
        }

        private void drain() {
            // flush0 never promotes later, unflushed writes.
            if (open && !writePaused) ((QuicUnsafe) unsafe()).flushPending();
        }

        @Override public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            if (timer != null) timer.close();
            ctx.close(promise);
        }
    }

    /** A complete length-prefixed cache record, not arbitrary large mod or login traffic. */
    static boolean isTerrainRecord(ByteBuf packet) {
        int start = packet.readerIndex();
        if (packet.readableBytes() < 16) return false;
        int length = 0;
        for (int i = 0; i < 3; i++) {
            int b = packet.getUnsignedByte(start + i);
            length |= (b & 127) << (7 * i);
            if (b < 128) {
                int pos = start + i + 1;
                return length == packet.writerIndex() - pos && packet.getInt(pos) == -1
                        && packet.getByte(pos + 4) == 15;
            }
        }
        return false;
    }

    private void encode(ByteBuffer data, int length, boolean terrain) throws IOException {
        long started = System.nanoTime();
        if (encrypt == null && route == null) {
            int written = connection.writeSession(session, data, terrain);
            wireBytesSent += Math.abs(written);
            writePaused = written < 0;
        } else {
            if (terrain) session.setBandwidthLimited(true);
            sendWire(session.write(data, 0, length));
        }
        ConnectionMetrics metrics = ConnectionMetrics.of(this);
        if (metrics != null) metrics.encoded(System.nanoTime() - started);
    }

    private void sendWire(int count) throws IOException {
        if (count > 0) {
            ByteBuf wire = alloc().directBuffer(count);
            try {
                ByteBuffer buffer = wire.nioBuffer(0, count);
                session.drainWire(buffer, 0, count);
                if (encrypt == null) {
                    writePaused = sendTransport(wire.writerIndex(count));
                } else {
                    ByteBuf encrypted = alloc().directBuffer(count);
                    try {
                        transform(encrypt, buffer, encrypted);
                        writePaused = sendTransport(encrypted.writerIndex(count));
                    } finally {
                        encrypted.release();
                    }
                }
                wireBytesSent += count;
            } finally {
                wire.release();
            }
        }
    }

    private boolean sendTransport(ByteBuf data) throws IOException {
        return route == null ? connection.send(data.nioBuffer()) : route.send(data);
    }

    boolean sendQuic(ByteBuffer data) throws NativeException { return connection.send(data); }

    void routeWritable(boolean value) {
        if (!open) return;
        writePaused = !value;
        if (value) ((QuicUnsafe) unsafe()).resumeWrites();
        else NettyTransport.writable(unsafe().outboundBuffer(), false);
    }

    /** Negotiated application features, available when the pipeline becomes active. */
    public boolean supports(int feature) {
        return (capabilities & feature) == feature;
    }

    public boolean serverSide() { return local != null; }

    public void setBandwidthLimited(boolean limited) {
        bandwidthLimited = limited;
    }

    /** QUIC transport statistics, or {@code null} before the handshake and after close. Thread-safe. */
    public QuicStats quicStats() {
        return usingTcp() ? null : pathStats();
    }

    QuicStats pathStats() {
        QuicConnection current = connection;
        try {
            return current == null ? null : current.stats();
        } catch (NativeException e) {
            return null;
        }
    }

    /** Keel stream bytes handed to QUIC, including frame headers and the handshake. */
    public long wireBytesSent() {
        return wireBytesSent;
    }

    /** Keel stream bytes received from QUIC, including frame headers and the handshake. */
    public long wireBytesReceived() {
        return wireBytesReceived;
    }

    private void fail(Exception cause) {
        ready.tryFailure(cause);
        if (open) {
            KeelLog.debug("QUIC " + remote + " closed: " + cause);
            close();
        }
    }

    @Override
    protected void doClose() throws NativeException {
        open = false;
        active = false;
        if (route != null) route.close();
        if (burst != null && burst.timer != null) burst.timer.cancel();
        if (!ready.isDone()) {
            ready.tryFailure(new ClosedChannelException());
        }
        if (timeout != null) {
            timeout.cancel(false);
        }
        if (session != null) {
            session.close();
        }
        if (connection != null) {
            connection.close();
        }
    }

    @Override protected AbstractUnsafe newUnsafe() {
        return new QuicUnsafe();
    }

    private final class QuicUnsafe extends AbstractUnsafe {
        void flushPending() { flush0(); }

        void resumeWrites() {
            // flush() would also promote writes for which the application never flushed.
            flush0();
            if (open && !writePaused && outboundBuffer() != null) {
                NettyTransport.writable(outboundBuffer(), true);
            }
        }

        @Override
        public void connect(SocketAddress remote, SocketAddress local, ChannelPromise promise) {
            promise.tryFailure(new UnsupportedOperationException("already attached to a QUIC stream"));
        }
    }

    @Override public boolean isOpen() { return open; }
    @Override public boolean isActive() { return active; }
    @Override public ChannelConfig config() { return config; }
    @Override public ChannelMetadata metadata() { return METADATA; }
    @Override protected boolean isCompatible(EventLoop eventLoop) { return eventLoop == loop; }
    @Override protected SocketAddress localAddress0() { return local; }
    @Override protected SocketAddress remoteAddress0() { return remote; }
    @Override protected void doBind(SocketAddress address) { throw new UnsupportedOperationException(); }
    @Override protected void doDisconnect() throws NativeException { doClose(); }
}
