package dev.keel.netty;

import dev.keel.core.config.CongestionControl;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.QuicStats;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One game pipeline, one writer at a time. All transitions run on the original game event loop. */
final class TcpGameRoute implements QuicChannel.Route {
    static final int MAGIC = 0x004b5232;
    private static final long PING = -1, PONG = -2, RETURN = -3, ACCEPT = -4, LOAD_PING = -5, PADDING = -6;

    static final class Listener implements QuicChannel.Routes {
        private final Map<ByteBuffer, TcpGameRoute> sessions = new ConcurrentHashMap<>();
        private final KeelConfig config;
        private volatile boolean closed;

        Listener(KeelConfig config) { this.config = config; }

        @Override public QuicChannel.Route open(QuicChannel game) throws IOException {
            if (closed) throw new IOException("TCP listener closed");
            return new TcpGameRoute(game, config, null, null, this);
        }

        @Override public void close() {
            closed = true;
            sessions.values().forEach(route -> route.game.close());
            sessions.clear();
        }

        void accept(Channel socket, ByteBuffer key) throws Exception {
            TcpGameRoute route = sessions.get(key);
            if (closed || route == null || !route.game.isOpen() || !route.handshake.compareAndSet(false, true)) {
                socket.close();
                return;
            }
            TcpGameCandidate.secure(socket, route);
        }
    }

    final QuicChannel game;
    final TcpGameIdentity identity;
    final CongestionControl congestion;
    private final Bootstrap dial;
    private final InetSocketAddress target;
    private final Listener listener;
    private final int grace;
    private final TcpGameHistory history;
    private final TcpGameQuality quality = new TcpGameQuality();
    private final AtomicBoolean handshake = new AtomicBoolean();
    private final ByteBuffer control = ByteBuffer.allocate(24);
    private long quicTx, quicRx, discardUntil = Long.MAX_VALUE;
    private long generation, lastRead, returnPing, nextCheck;
    private long previousRx, lastBurst;
    private int largeReads, skipPadding;
    private volatile long switches;
    private volatile boolean tcp, recovering;
    private boolean returning, quicClosed;
    private int backoff;
    private Channel socket, attempt;
    private ScheduledFuture<?> timer, deadline, retry, returnTimeout;
    private volatile byte[] peer;
    private volatile long wireRx, wireTx;

    TcpGameRoute(QuicChannel game, KeelConfig settings, Bootstrap dial, InetSocketAddress target, Listener listener)
            throws IOException {
        this.game = game;
        this.dial = dial;
        this.target = target;
        this.listener = listener;
        grace = settings.tcpResumeGraceSeconds();
        congestion = CongestionControl.fromName(settings.congestion());
        quicRx = game.wireBytesReceived();
        quicTx = game.wireBytesSent();
        history = new TcpGameHistory(quicTx);
        try {
            identity = new TcpGameIdentity();
        } catch (GeneralSecurityException error) {
            throw new IOException(error);
        }
    }

    @Override public byte[] fingerprint() { return identity.fingerprint; }
    byte[] peer() { return peer; }
    @Override public void pin(byte[] pin) {
        peer = pin;
        if (listener != null) {
            listener.sessions.put(ByteBuffer.wrap(fingerprint()), this);
            if (listener.closed) game.close();
        } else {
            timer = game.eventLoop().scheduleWithFixedDelay(this::check, 1, 1, TimeUnit.SECONDS);
        }
    }

    private static long seconds() { return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()); }

    private void check() {
        if (!game.isOpen() || returning || recovering || attempt != null) return;
        long now = seconds();
        if (tcp && socket != null && game.config().isAutoRead() && now - lastRead >= 19) {
            failed(socket, true);
            return;
        }
        QuicStats stats = game.pathStats();
        if (quicClosed || stats == null) return;
        quality.delivery(quicRx - previousRx, largeReads);
        previousRx = quicRx;
        largeReads = 0;
        boolean outage = stats.recovering() || quality.stalled(stats.udpBytesReceived(), stats.udpBytesSent());
        sample(now, outage, stats.rttMicros(), stats.minRttMicros(),
                stats.sentPackets(), stats.lostPackets(), stats.queuedBytes());
    }

    void sample(long now, boolean outage, long rtt, long minimum, long packets, long losses, long queued) {
        if (!quality.sample(now, tcp, outage, rtt, minimum, packets, losses, queued)) return;
        if (!tcp) {
            probe();
        } else if (now >= nextCheck && quicRx >= discardUntil) {
            nextCheck = now + (probeBytes() == 0 ? 30 : 120);
            returnPing = System.nanoTime();
            try {
                control(probeBytes() == 0 ? PING : LOAD_PING, returnPing);
            } catch (IOException ignored) {
                returnPing = 0;
            }
        }
    }

    int probeBytes() { return quality.probeBytes(); }

    // No TCP traffic on a healthy QUIC session. A probe cannot move the cursor.
    private void probe() {
        if (dial == null || attempt != null || !game.isOpen() || (tcp && !recovering)) return;
        try {
            Channel candidate = dial.clone(game.eventLoop()).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override protected void initChannel(Channel ch) { TcpGameCandidate.dial(ch, TcpGameRoute.this); }
                    }).connect(target).channel();
            attempt = candidate;
            candidate.closeFuture().addListener(done -> {
                if (attempt == candidate) {
                    attempt = null;
                    retry();
                }
            });
        } catch (RuntimeException unavailable) {
            retry();
        }
    }

    private void retry() {
        if (!recovering || !game.isOpen()) return;
        retry = game.eventLoop().schedule(this::probe, backoff, TimeUnit.MILLISECONDS);
        backoff = Math.min(1000, backoff * 2);
    }

    void begin(Channel candidate, long[] samples) {
        if (candidate != attempt || !candidate.isActive() || !game.isOpen() || (!recovering && !quality.better(samples))) {
            candidate.close();
            return;
        }
        // From this point the other end may have committed. Retry only with a higher generation.
        if (!tcp) {
            discardUntil = Long.MAX_VALUE;
            tcp = true;
            suspend();
        }
        candidate.writeAndFlush(cursor(candidate, ++generation));
    }

    private ByteBuf cursor(Channel channel, long number) {
        return channel.alloc().buffer(24).writeLong(number).writeLong(game.wireBytesReceived()).writeLong(quicTx);
    }

    void attach(Channel candidate, long number, long offset, long watermark) {
        if (!game.isOpen() || !candidate.isActive() || !history.contains(offset) || watermark < 0
                || (dial == null ? number <= generation : candidate != attempt || number != generation)) {
            candidate.close();
            return;
        }
        Channel old = socket;
        socket = candidate;
        attempt = null;
        generation = number;
        discardUntil = watermark;
        skipPadding = 0;
        control.clear();
        tcp = true;
        recovering = false;
        if (deadline != null) deadline.cancel(false);
        if (old != null) old.close();
        if (listener != null) candidate.write(cursor(candidate, number));
        ByteBuf missing = history.replay(candidate.alloc(), offset);
        if (missing.isReadable()) write(candidate, missing);
        else missing.release();
        candidate.flush();
        lastRead = seconds();
        quality.switched(lastRead);
        switches++;
        game.routeWritable(candidate.isWritable());
        KeelLog.info("Keel switched to TCP on " + game.remoteAddress());
    }

    @Override public boolean send(ByteBuf bytes) throws IOException {
        history.append(bytes);
        if (!tcp) {
            quicTx += bytes.readableBytes();
            return game.sendQuic(bytes.nioBuffer());
        }
        if (socket == null || returning) return true;
        Channel current = socket;
        write(current, bytes.retainedDuplicate());
        current.flush();
        return !current.isWritable();
    }

    private void write(Channel target, ByteBuf data) {
        target.write(data).addListener(done -> {
            if (!done.isSuccess()) game.eventLoop().execute(() -> failed(target, true));
        });
    }

    void pressure(Channel source) {
        if (socket == source && !returning) game.routeWritable(source.isWritable());
    }

    void inbound(Channel source, ByteBuf data) {
        try {
            if (source == socket && !returning && game.isOpen()) {
                lastRead = seconds();
                if (data.isDirect() && data.nioBufferCount() == 1) {
                    game.receive(data);
                } else {
                    ByteBuf direct = game.alloc().directBuffer(data.readableBytes());
                    try {
                        game.receive(direct.writeBytes(data));
                    } finally {
                        direct.release();
                    }
                }
            }
        } catch (IOException | RuntimeException failure) {
            game.pipeline().fireExceptionCaught(failure);
            game.close();
        } finally {
            data.release();
        }
    }

    @Override public void receive(ByteBuf bytes) throws IOException {
        while (bytes.isReadable()) {
            if (!tcp) {
                if (bytes.readableBytes() >= 900) largeReads++;
                quicRx += bytes.readableBytes();
                game.receive(bytes);
                return;
            }
            // Ignore the old path's tail before touching either cipher or compression state.
            if (quicRx < discardUntil) {
                int count = (int) Math.min(discardUntil - quicRx, bytes.readableBytes());
                bytes.skipBytes(count);
                quicRx += count;
                continue;
            }
            if (skipPadding > 0) {
                int count = Math.min(bytes.readableBytes(), skipPadding);
                bytes.skipBytes(count);
                quicRx += count;
                skipPadding -= count;
                continue;
            }
            int count = Math.min(bytes.readableBytes(), control.remaining());
            control.put(bytes.readSlice(count).nioBuffer());
            quicRx += count;
            if (!control.hasRemaining()) {
                control.flip();
                long command = control.getLong(), number = control.getLong(), value = control.getLong();
                control.clear();
                if (number == generation) standby(command, value);
            }
        }
    }

    private void control(long command, long value) throws IOException {
        ByteBuffer record = ByteBuffer.allocateDirect(24);
        record.putLong(command).putLong(generation).putLong(value).flip();
        game.sendQuic(record);
        quicTx += 24;
    }

    private void standby(long command, long value) throws IOException {
        if (recovering || socket == null) return;
        if (listener != null && (command == PING || command == LOAD_PING)) {
            if (command == LOAD_PING) {
                long now = seconds();
                if (lastBurst != 0 && now - lastBurst < 30) return;
                lastBurst = now;
                control(PADDING, 0);
                game.sendQuic(ByteBuffer.allocateDirect(TcpGameQuality.BURST));
                quicTx += TcpGameQuality.BURST;
            }
            control(PONG, value);
        } else if (dial != null && command == PADDING) {
            skipPadding = TcpGameQuality.BURST;
        } else if (dial != null && command == PONG && returnPing != 0 && returnPing == value && !returning) {
            returnPing = 0;
            if (TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - value) > quality.returnLimit()) return;
            control(RETURN, game.wireBytesReceived());
            returning = true;
            game.routeWritable(false);
            returnTimeout = game.eventLoop().schedule(() -> {
                if (returning) failed(socket, true);
            }, 3, TimeUnit.SECONDS);
        } else if (listener != null && command == RETURN && history.contains(value)) {
            control(ACCEPT, game.wireBytesReceived());
            resumeQuic(value);
        } else if (dial != null && command == ACCEPT && returning && history.contains(value)) {
            resumeQuic(value);
        }
    }

    private void resumeQuic(long offset) throws IOException {
        Channel previous = socket;
        socket = null;
        if (returnTimeout != null) returnTimeout.cancel(false);
        // Do not send a FIN ahead of the QUIC confirmation.
        if (dial != null) previous.close();
        else previous.eventLoop().schedule((Runnable) previous::close, 5, TimeUnit.SECONDS);
        tcp = returning = false;
        quality.switched(seconds());
        ByteBuf missing = history.replay(game.alloc(), offset);
        try {
            quicTx += missing.readableBytes();
            boolean paused = missing.isReadable() && game.sendQuic(missing.nioBuffer());
            game.routeWritable(!paused);
        } finally {
            missing.release();
        }
        KeelLog.info("Keel switched back to QUIC on " + game.remoteAddress());
    }

    void failed(Channel source, boolean interrupted) {
        if (!game.isOpen() || source != socket || source == null) return;
        socket = null;
        if (!interrupted && !returning) {
            game.close();
            return;
        }
        returning = false;
        if (returnTimeout != null) returnTimeout.cancel(false);
        if (source.isOpen()) {
            source.config().setOption(ChannelOption.SO_LINGER, 0);
            source.pipeline().firstContext().close();
        }
        suspend();
        if (dial != null) probe();
    }

    private void suspend() {
        recovering = true;
        backoff = 250;
        game.routeWritable(false);
        deadline = game.eventLoop().schedule((Runnable) game::close, grace, TimeUnit.SECONDS);
    }

    @Override public boolean detached() {
        quicClosed = true;
        if (returning) failed(socket, true);
        return tcp;
    }

    void releaseHandshake() { handshake.set(false); }

    void meter(boolean sent, int count) {
        if (sent) wireTx += count;
        else wireRx += count;
    }

    void batch(boolean sent) {
        if (listener != null) return;
        ConnectionMetrics metrics = ConnectionMetrics.of(game);
        if (metrics == null || metrics.network() == null) return;
        if (sent) metrics.network().flush(wireTx);
        else metrics.network().readComplete(wireRx);
    }

    @Override public boolean tcp() { return tcp; }
    @Override public boolean resumable() { return peer != null; }
    @Override public boolean recovering() { return recovering; }
    @Override public long resumptions() { return switches; }
    @Override public long received() { return wireRx; }
    @Override public long sent() { return wireTx; }

    @Override public void close() {
        if (timer != null) timer.cancel(false);
        if (deadline != null) deadline.cancel(false);
        if (retry != null) retry.cancel(false);
        if (returnTimeout != null) returnTimeout.cancel(false);
        if (listener != null) listener.sessions.remove(ByteBuffer.wrap(fingerprint()), this);
        if (attempt != null) attempt.close();
        if (socket != null) socket.close();
        identity.destroy();
    }
}
