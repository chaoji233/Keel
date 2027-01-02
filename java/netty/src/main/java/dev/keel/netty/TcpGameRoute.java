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
import io.netty.handler.ssl.SslHandler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
            TcpGameCandidate.secure(socket, route, null);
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
    private long previousRx, lastBurst, nextSample, lastCheckRx;
    private long requestedRx, duplicateBytes;
    private boolean drainingQuic;
    private Channel early;
    private int largeReads, skipPadding;
    private volatile long resumptions;
    private volatile boolean tcp, recovering;
    private boolean returning, quicClosed, preparing;
    private int allowed = AUTO;
    private long nextPolicyAttempt;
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
        grace = settings.resumeGraceSeconds();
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
            nextSample = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) + 1000;
            timer = game.eventLoop().scheduleWithFixedDelay(this::check, 250, 250, TimeUnit.MILLISECONDS);
        }
    }

    private static long seconds() { return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()); }

    @Override public void policy(int allowed) {
        if (dial == null || this.allowed == allowed) return;
        this.allowed = allowed;
        returnPing = 0;
        nextPolicyAttempt = 0;
        check();
    }

    private void check() {
        if (!game.isOpen() || returning || recovering || preparing || attempt != null) return;
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
        long now = TimeUnit.MILLISECONDS.toSeconds(millis);
        if (tcp && socket != null && game.config().isAutoRead() && now - lastRead >= 19) {
            failed(socket, true);
            return;
        }
        if (allowed != AUTO) {
            // Both disabled keeps the current carrier. Retry unavailable alternatives
            // slowly, without interrupting the established stream or its recovery.
            if (now < nextPolicyAttempt) return;
            if (!tcp && allowed == ALLOW_TCP) {
                nextPolicyAttempt = now + 30;
                probe();
            } else if (tcp && allowed == ALLOW_QUIC && !quicClosed && quicRx >= discardUntil) {
                QuicStats path = game.pathStats();
                if (path != null && !path.recovering()) {
                    nextPolicyAttempt = now + 5;
                    pingQuic(false);
                }
            }
            return;
        }
        // Regular quality decisions still use whole seconds. Only check more frequently
        // when no application bytes have arrived since the previous sample.
        boolean progressed = quicRx != lastCheckRx;
        lastCheckRx = quicRx;
        if (millis < nextSample && (tcp || progressed)) return;
        QuicStats stats = game.pathStats();
        if (quicClosed || stats == null) return;
        boolean outage = stats.recovering() || quality.stalled(millis, stats.udpBytesReceived(),
                stats.udpBytesSent(), stats.rttMicros());
        if (millis < nextSample && (!outage || quality.outage())) return;
        nextSample = millis + 1000;
        quality.delivery(quicRx - previousRx, largeReads);
        previousRx = quicRx;
        largeReads = 0;
        sample(now, outage, stats.rttMicros(), stats.minRttMicros(),
                stats.sentPackets(), stats.lostPackets(), stats.queuedBytes());
    }

    void sample(long now, boolean outage, long rtt, long minimum, long packets, long losses, long queued) {
        if (allowed != AUTO) return;
        if (!quality.sample(now, tcp, outage, rtt, minimum, packets, losses, queued)) return;
        if (!tcp) {
            probe();
        } else if (now >= nextCheck && quicRx >= discardUntil) {
            nextCheck = now + (probeBytes() == 0 ? 30 : 120);
            pingQuic(probeBytes() != 0);
        }
    }

    private void pingQuic(boolean load) {
        returnPing = System.nanoTime();
        try {
            control(load ? LOAD_PING : PING, returnPing);
        } catch (IOException ignored) {
            returnPing = 0;
        }
    }

    int probeBytes() { return quality.probeBytes(); }

    boolean urgent() { return recovering || (allowed == AUTO && quality.outage()); }

    // No TCP traffic on a healthy QUIC session. A probe cannot move the cursor.
    private void probe() {
        if (dial == null || preparing || attempt != null || !game.isOpen() || (tcp && !recovering)) return;
        // First-use JSSE setup and key parsing can otherwise block the very event loop
        // that must keep delivering QUIC game packets while the probe is in flight.
        preparing = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                return identity.tls(false, peer);
            } catch (GeneralSecurityException | IOException error) {
                throw new CompletionException(error);
            }
        }).whenCompleteAsync((ssl, error) -> {
            preparing = false;
            if (!game.isOpen()) return;
            if (error != null) retry();
            else connect(ssl);
        }, game.eventLoop());
    }

    private void connect(SslHandler ssl) {
        try {
            Channel candidate = dial.clone(game.eventLoop()).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override protected void initChannel(Channel ch) { TcpGameCandidate.dial(ch, TcpGameRoute.this, ssl); }
                    }).connect(target).channel();
            attempt = candidate;
            candidate.closeFuture().addListener(done -> {
                if (attempt == candidate) {
                    attempt = null;
                    if (drainingQuic) {
                        early = null;
                        recovering = true;
                        game.routeWritable(false);
                    }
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

    void begin(Channel candidate, long[] samples, long replayFrom) {
        if (!recovering && allowed == AUTO && quality.outage()) {
            // The old path may have recovered during TCP setup. Do not switch on a stale alarm.
            QuicStats stats = game.pathStats();
            if (stats != null && !stats.recovering() && !quality.stalled(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime()), stats.udpBytesReceived(),
                    stats.udpBytesSent(), stats.rttMicros())) {
                candidate.close();
                return;
            }
        }
        boolean wanted = recovering || allowed == ALLOW_TCP || (allowed == AUTO && quality.better(samples));
        if (candidate != attempt || !candidate.isActive() || !game.isOpen()
                || (replayFrom >= 0 && !history.contains(replayFrom)) || !wanted) {
            candidate.close();
            return;
        }
        // From this point the other end may have committed. Retry only with a higher generation.
        if (!tcp) {
            discardUntil = Long.MAX_VALUE;
            drainingQuic = true;
            tcp = true;
            recovering = allowed == AUTO && quality.outage();
            startDeadline();
            if (replayFrom < 0) game.routeWritable(false);
        }
        requestedRx = game.wireBytesReceived();
        candidate.write(cursor(candidate, ++generation));
        if (replayFrom >= 0) {
            early = candidate;
            replay(candidate, replayFrom);
        }
        candidate.flush();
        if (early == candidate) game.routeWritable(candidate.isWritable());
    }

    private ByteBuf cursor(Channel channel, long number) {
        return channel.alloc().buffer(24).writeLong(number).writeLong(game.wireBytesReceived()).writeLong(quicTx);
    }

    void attach(Channel candidate, long number, long offset, long watermark, long replayFrom) {
        if (!game.isOpen() || !candidate.isActive() || !history.contains(offset) || watermark < 0
                || (listener != null && replayFrom > game.wireBytesReceived())
                || (dial == null ? number <= generation : candidate != attempt || number != generation)) {
            candidate.close();
            return;
        }
        Channel old = socket;
        socket = candidate;
        attempt = null;
        early = null;
        drainingQuic = false;
        // The old path may have delivered more bytes since the replay cursor was sampled.
        // Discard only that prefix, before advancing the cipher or the streaming decoder.
        long start = listener == null ? requestedRx : replayFrom;
        duplicateBytes = start < 0 ? 0 : game.wireBytesReceived() - start;
        generation = number;
        discardUntil = watermark;
        skipPadding = 0;
        control.clear();
        tcp = true;
        if (recovering) resumptions++;
        recovering = false;
        if (deadline != null) deadline.cancel(false);
        if (old != null) old.close();
        if (listener != null) candidate.write(cursor(candidate, number));
        if (listener != null || replayFrom < 0) replay(candidate, offset);
        candidate.flush();
        lastRead = seconds();
        quality.switched(lastRead);
        game.routeWritable(candidate.isWritable());
        KeelLog.info("Keel switched to TCP on " + game.remoteAddress());
    }

    @Override public boolean send(ByteBuf bytes) throws IOException {
        history.append(bytes);
        if (!tcp) {
            quicTx += bytes.readableBytes();
            return game.sendQuic(bytes.nioBuffer());
        }
        Channel current = socket == null ? early : socket;
        if (current == null) return true;
        write(current, bytes.retainedDuplicate());
        current.flush();
        return !current.isWritable();
    }

    private void replay(Channel target, long offset) {
        ByteBuf missing = history.replay(target.alloc(), offset);
        if (missing.isReadable()) write(target, missing);
        else missing.release();
    }

    private void write(Channel target, ByteBuf data) {
        target.write(data).addListener(done -> {
            if (!done.isSuccess()) game.eventLoop().execute(() -> {
                if (target == early) target.close();
                else failed(target, true);
            });
        });
    }

    void pressure(Channel source) {
        if (socket == source || early == source) game.routeWritable(source.isWritable());
    }

    private boolean skipDuplicates(ByteBuf bytes) {
        int skip = (int) Math.min(duplicateBytes, bytes.readableBytes());
        bytes.skipBytes(skip);
        duplicateBytes -= skip;
        return !bytes.isReadable();
    }

    void inbound(Channel source, ByteBuf data) {
        try {
            if (source == socket && game.isOpen()) {
                lastRead = seconds();
                if (skipDuplicates(data)) return;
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
            if (!tcp || drainingQuic) {
                // A single callback can now contain several full UDP payloads.
                largeReads += TcpGameQuality.largeReads(bytes.readableBytes());
                quicRx += bytes.readableBytes();
                if (skipDuplicates(bytes)) return;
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
            long limit = allowed == ALLOW_QUIC ? 1_000_000 : quality.returnLimit();
            if (TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - value) > limit) return;
            // Returning is optional. Prefer a quiet moment to a transfer in the middle of combat.
            ConnectionMetrics metrics = ConnectionMetrics.of(game);
            if (metrics != null && metrics.interacting(500)) return;
            requestedRx = game.wireBytesReceived();
            control(RETURN, requestedRx);
            returning = true;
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
        duplicateBytes = dial == null ? 0 : game.wireBytesReceived() - requestedRx;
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
        recovering = true;
        game.routeWritable(false);
        startDeadline();
        if (dial != null) probe();
    }

    private void startDeadline() {
        backoff = 250;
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
    @Override public long resumptions() { return resumptions; }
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
