package dev.keel.netty;

import io.netty.channel.Channel;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One event-loop deadline per connection. The transport owns the flushed prefix. */
final class BurstTimer implements Runnable {
    final BurstPriority priority = new BurstPriority();
    LongSupplier clock = System::nanoTime;
    private final BurstWindow window = new BurstWindow();
    private final Channel channel;
    private final Runnable drain;
    private ScheduledFuture<?> wakeup;
    private boolean closing, draining, probing;
    private long probeStart;

    BurstTimer(Channel channel, Runnable drain) {
        this.channel = channel;
        this.drain = drain;
    }

    boolean defer(int count, boolean small) {
        if (closing || draining) return false;
        boolean immediate = priority.take();
        if (probing) return false;
        ConnectionMetrics metrics = ConnectionMetrics.of(channel);
        TcpStatus status = metrics == null ? null : metrics.tcpStatus();
        boolean eligible = small && metrics != null && metrics.firstChunkMillis() >= 0
                && !metrics.interacting(250) && channel.isWritable() && (status == null || !status.recovering());
        long now = clock.getAsLong();
        if (!window.calibrated()) {
            if (eligible && window.mayProbe(now)) probe(now);
            return false;
        }
        long wait = waitNanos();
        if (window.defer(now, count, eligible, immediate, wait)) {
            if (wakeup == null) schedule(wait);
            return true;
        }
        cancel();
        return false;
    }

    private void probe(long now) {
        probing = true;
        probeStart = now;
        schedule(waitNanos());
    }

    private long waitNanos() {
        return channel instanceof QuicChannel && !((QuicChannel) channel).usingTcp()
                ? BurstWindow.WAIT_NANOS : BurstWindow.TCP_WAIT_NANOS;
    }

    private void schedule(long wait) {
        wakeup = channel.eventLoop().schedule(this, wait, TimeUnit.NANOSECONDS);
    }

    void cancel() {
        if (wakeup != null) {
            wakeup.cancel(false);
            wakeup = null;
        }
    }

    void drainNow() {
        if (wakeup != null && !probing) {
            cancel();
            run();
        }
    }

    void close() {
        closing = true;
        drainNow();
        cancel();
    }

    @Override public void run() {
        wakeup = null;
        long now = clock.getAsLong();
        if (probing) {
            window.probeFinished(probeStart, now);
            probing = false;
            if (channel.isOpen() && !closing && !window.calibrated() && window.mayProbe(now)) probe(now);
            return;
        }
        window.expire(now);
        // QUIC re-enters doWrite via flush0. Never start another wait for this prefix.
        draining = true;
        try {
            drain.run();
        } finally {
            draining = false;
        }
    }
}
