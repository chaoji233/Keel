package dev.keel.netty;

import dev.keel.core.config.CongestionControl;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeLibrary;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.CorruptedFrameException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Stable Minecraft pipeline. Only its event loop can replace the physical connection. */
public final class TcpGameChannel extends AbstractChannel implements TcpStatus {
    static final int CAPABILITY = 1 << 19;
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    private final ChannelConfig config = new DefaultChannelConfig(this);
    private final EventLoop loop;
    private final SocketAddress local;
    private final InetSocketAddress remote;
    private final Map<ByteBuffer, TcpGameChannel> registry;
    private final Bootstrap dial;
    private final int grace;
    private volatile boolean open = true;
    private volatile boolean active;
    private volatile boolean recovering;
    private volatile long resumptions;
    private volatile long wireRx, wireTx;
    private long rx, tx;
    private long suspendedAt;
    private long lastRead;
    private long generation;
    private Channel socket;
    private CongestionControl congestion;
    private Channel attempt;
    private ScheduledFuture<?> deadline, retry, watchdog;
    private int backoff;
    private TcpGameHistory history;
    private TcpGameIdentity identity;
    private volatile byte[] peer;

    private TcpGameChannel(Channel socket, Bootstrap dial, Map<ByteBuffer, TcpGameChannel> registry, int grace) {
        super(socket.parent());
        this.loop = socket.eventLoop();
        this.local = socket.localAddress();
        this.remote = (InetSocketAddress) socket.remoteAddress();
        this.socket = socket;
        this.registry = registry;
        this.dial = dial;
        this.grace = grace;
        config.setAllocator(socket.alloc());
    }

    static boolean clientEnabled(KeelConfig settings) {
        return settings.clientTcpEnabled() && settings.tcpResumeGraceSeconds() > 0 && NativeLibrary.isAvailable();
    }

    /** Save the original initializer separately for the QUIC listener. */
    public static QuicChannel.Routes listen(ServerBootstrap server, KeelConfig settings) {
        if (!settings.tcpEnabled() || settings.tcpResumeGraceSeconds() == 0 || !NativeLibrary.isAvailable()) return null;
        ChannelHandler initializer = server.config().childHandler();
        Map<ByteBuffer, TcpGameChannel> sessions = new ConcurrentHashMap<>();
        TcpGameRoute.Listener routes = new TcpGameRoute.Listener(settings);
        server.childHandler(new ChannelInitializer<Channel>() {
            @Override protected void initChannel(Channel ch) {
                TcpGameLink.accept(ch, sessions, routes, () -> new TcpGameChannel(ch, null, sessions,
                        settings.tcpResumeGraceSeconds()).start(initializer));
            }
        });
        return settings.resumeGraceSeconds() == 0 ? null : routes;
    }

    static TcpGameChannel client(Channel socket, Bootstrap bootstrap, int grace) {
        TcpGameChannel channel = new TcpGameChannel(socket, bootstrap.clone(), null, grace);
        channel.start(bootstrap.config().handler());
        return channel;
    }

    private void start(ChannelHandler initializer) {
        socket.config().setOption(ChannelOption.TCP_NODELAY, true);
        socket.config().setAutoRead(false);
        ServerMetrics metrics = ServerMetrics.of(socket);
        if (metrics != null) metrics.attach(this);
        socket.pipeline().addLast(new TcpGameLink(this, false));
        loop.register(this).syncUninterruptibly();
        pipeline().addLast(initializer);
        if (!open) return;
        active = true;
        pipeline().fireChannelActive();
    }

    /** Runs inside the negotiated compression stream, including Minecraft's login ciphers. */
    void negotiate() throws IOException {
        try {
            identity = new TcpGameIdentity();
        } catch (java.security.GeneralSecurityException error) {
            throw new IOException(error);
        }
        history = new TcpGameHistory(tx);
        pipeline().addAfter("splitter", "keel_tcp_pin", new SimpleChannelInboundHandler<ByteBuf>() {
            @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                if (msg.readableBytes() != 37 || msg.readInt() != 0xfaffffff || msg.readByte() != 15) {
                    throw new CorruptedFrameException("Missing TCP recovery fingerprint");
                }
                byte[] pin = new byte[32];
                msg.readBytes(pin);
                peer = pin;
                ctx.pipeline().remove(this);
                if (registry != null) {
                    registry.put(ByteBuffer.wrap(identity.fingerprint), TcpGameChannel.this);
                    parent().closeFuture().addListener(parentClose);
                } else {
                    // Normal Minecraft keepalives arrive every 15s. Never add polling frames.
                    watchdog = loop.scheduleWithFixedDelay(() -> {
                        if (socket != null && config.isAutoRead()
                                && System.nanoTime() - lastRead > TimeUnit.SECONDS.toNanos(19)) {
                            interrupt();
                        }
                    }, 1, 1, TimeUnit.SECONDS);
                }
            }
        });
        pipeline().context("prepender").writeAndFlush(alloc().buffer(38).writeByte(37)
                .writeInt(0xfaffffff).writeByte(15).writeBytes(identity.fingerprint))
                .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    }

    private final ChannelFutureListener parentClose = ignored -> close();

    void congestion(CongestionControl controller) {
        congestion = controller;
        TcpCongestion.apply(socket, controller);
    }

    void interrupt() {
        if (socket != null) lost(socket, true);
    }

    void inbound(Channel source, ByteBuf data) {
        if (socket != source || !open) {
            data.release();
            return;
        }
        rx += data.readableBytes();
        lastRead = System.nanoTime();
        pipeline().fireChannelRead(data);
    }

    void readComplete(Channel source) {
        if (source == socket && open) pipeline().fireChannelReadComplete();
    }

    void pressure(Channel source) {
        if (source == socket && open) writable(source.isWritable());
    }

    private void writable(boolean value) {
        ChannelOutboundBuffer out = unsafe().outboundBuffer();
        if (out != null) NettyTransport.writable(out, value);
    }

    void lost(Channel source, boolean interrupted) {
        if (!open || source != socket) return;
        if (!interrupted || peer == null || (parent() != null && !parent().isOpen())) {
            close();
            return;
        }
        socket = null;
        suspendedAt = tx;
        recovering = true;
        writable(false);
        if (source.isOpen()) {
            // A stale route is a transport failure. A TLS close_notify would tell the
            // other endpoint to terminate the game session even if a new path works.
            source.config().setOption(ChannelOption.SO_LINGER, 0);
            source.pipeline().firstContext().close();
        }
        deadline = loop.schedule(() -> {
            if (recovering) close();
        }, grace, TimeUnit.SECONDS);
        if (dial != null) {
            backoff = 250;
            reconnect();
        }
    }

    private void reconnect() {
        if (!open || !recovering) return;
        long next = ++generation;
        try {
            ChannelFuture connecting = dial.clone(loop).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override protected void initChannel(Channel ch) {
                            TcpGameLink.dial(ch, TcpGameChannel.this, next);
                        }
                    }).connect(remote);
            attempt = connecting.channel();
            attempt.closeFuture().addListener(done -> {
                if (attempt == connecting.channel()) {
                    attempt = null;
                    retry();
                }
            });
        } catch (RuntimeException error) {
            retry();
        }
    }

    private void retry() {
        if (!recovering || !open) return;
        retry = loop.schedule(this::reconnect, backoff, TimeUnit.MILLISECONDS);
        backoff = Math.min(1000, backoff * 2);
    }

    // Called only after the TLS engine authenticated the pinned peer and decrypted its cursor.
    void replace(Channel next, long number, long offset) {
        if (!open || !next.isActive() || peer == null || !history.contains(offset)
                || (dial == null ? number <= generation : next != attempt || number != generation)) {
            next.close();
            return;
        }
        Channel old = socket;
        socket = next;
        TcpCongestion.apply(next, congestion);
        generation = number;
        attempt = null;
        if (old != null) old.close();
        if (deadline != null) deadline.cancel(false);
        if (dial == null) writeSocket(next, next.alloc().buffer(16).writeLong(number).writeLong(rx));
        ByteBuf missing = history.replay(next.alloc(), offset);
        if (missing.isReadable()) writeSocket(next, missing);
        else missing.release();
        next.flush();
        recovering = false;
        resumptions++;
        lastRead = System.nanoTime();
        pressure(next);
        if (config.isAutoRead()) next.read();
        KeelLog.debug("Keel TCP recovered on " + remote);
    }

    private void writeSocket(Channel target, ByteBuf data) {
        target.write(data).addListener(done -> {
            if (!done.isSuccess()) loop.execute(() -> lost(target, true));
        });
    }

    @Override protected void doWrite(ChannelOutboundBuffer out) throws IOException {
        while (out.current() != null) {
            ByteBuf data = (ByteBuf) out.current();
            if (recovering && tx - suspendedAt + data.readableBytes() > TcpGameHistory.LIMIT) {
                throw new IOException("TCP recovery window exceeded");
            }
            if (history != null) history.append(data);
            tx += data.readableBytes();
            if (socket != null) {
                writeSocket(socket, data.retainedDuplicate());
                // A completion listener on the last packet can immediately close the game channel.
                if (out.size() == 1) socket.flush();
            }
            out.remove();
        }
    }

    @Override protected void doBeginRead() {
        if (socket != null) socket.read();
    }

    @Override protected void doClose() {
        open = active = recovering = false;
        if (deadline != null) deadline.cancel(false);
        if (watchdog != null) watchdog.cancel(false);
        if (retry != null) retry.cancel(false);
        if (attempt != null) attempt.close();
        if (socket != null) socket.close();
        if (identity != null) {
            if (registry != null) {
                registry.remove(ByteBuffer.wrap(identity.fingerprint), this);
                parent().closeFuture().removeListener(parentClose);
            }
            identity.destroy();
        }
        history = null;
    }

    byte[] peer() { return peer; }
    TcpGameIdentity identity() { return identity; }
    long cursor() { return rx; }
    void wire(boolean sent, int bytes) {
        if (sent) wireTx += bytes;
        else wireRx += bytes;
    }

    void batch(boolean sent) {
        if (dial == null) return;
        ConnectionMetrics metrics = ConnectionMetrics.of(this);
        if (metrics == null) return;
        if (sent) metrics.network().flush(wireTx);
        else metrics.network().readComplete(wireRx);
    }

    public static boolean canResume(Channel channel) {
        return channel instanceof TcpGameChannel && ((TcpGameChannel) channel).resumable();
    }

    @Override public boolean resumable() { return peer != null && open; }
    @Override public boolean recovering() { return recovering; }
    @Override public long resumptions() { return resumptions; }
    @Override public long sent() { return wireTx; }
    @Override public long received() { return wireRx; }
    @Override public boolean isOpen() { return open; }
    @Override public boolean isActive() { return active; }
    @Override public ChannelConfig config() { return config; }
    @Override public ChannelMetadata metadata() { return METADATA; }
    @Override protected boolean isCompatible(EventLoop eventLoop) { return eventLoop == loop; }
    @Override protected SocketAddress localAddress0() { return local; }
    @Override protected SocketAddress remoteAddress0() { return remote; }
    @Override protected void doBind(SocketAddress address) { throw new UnsupportedOperationException(); }
    @Override protected void doDisconnect() { doClose(); }
    @Override protected AbstractUnsafe newUnsafe() {
        return new AbstractUnsafe() {
            @Override public void connect(SocketAddress address, SocketAddress local, ChannelPromise promise) {
                promise.tryFailure(new UnsupportedOperationException("TCP already connected"));
            }
        };
    }
}
