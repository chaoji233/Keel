package dev.keel.netty;

import java.util.concurrent.TimeUnit;

/** Event-loop state for grouping closely spaced server updates after login. */
final class BurstWindow {
    static final long WAIT_NANOS = TimeUnit.MICROSECONDS.toNanos(1450);
    static final long TCP_WAIT_NANOS = TimeUnit.MICROSECONDS.toNanos(750);
    private static final long GAP = TimeUnit.MICROSECONDS.toNanos(1800);
    private static final long MAX_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);
    static final long LATE = TimeUnit.MILLISECONDS.toNanos(4);
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(2);
    private long previous, started, pausedAt;
    private int initial, pending, misses;
    private int writes, lastSize, repeats;
    private int batches, fewestBatches, target;
    private boolean recent, paused;
    private int timelyProbes;

    // Probe without holding real writes. Some systems round idle timers to
    // a whole scheduler tick, much longer than the requested burst deadline.
    boolean calibrated() { return timelyProbes == 4; }

    boolean mayProbe(long now) {
        return !paused || now - pausedAt >= COOLDOWN;
    }

    void probeFinished(long start, long now) {
        // One timer can coincide with an unrelated I/O wakeup. Require
        // several consecutive timely callbacks before trusting the clock.
        paused = now - start >= LATE;
        timelyProbes = paused ? 0 : timelyProbes + 1;
        pausedAt = now;
        resetPattern();
    }

    private void resetPattern() {
        recent = false;
        writes = lastSize = repeats = 0;
        batches = fewestBatches = target = 0;
    }

    // Learn the length of recurring bursts without relying on a particular
    // tick rate. Count new buffers only: a flush may include the entire
    // pending prefix, or repeat it without adding any new data.
    private boolean ready(long now, int added, long waitNanos) {
        long gap = now - previous;
        if (gap >= MAX_INTERVAL) resetPattern();
        if (recent && gap >= GAP) {
            repeats = writes == lastSize ? Math.min(3, repeats + 1) : 1;
            fewestBatches = writes == lastSize ? Math.min(batches, fewestBatches) : batches;
            batches = target = 0;
            lastSize = writes;
            writes = 0;
        }
        if (pending == 0) {
            // Keep the first flush immediate. After three equal bursts,
            // spread the rest across the fewest batches seen for that size.
            int remaining = fewestBatches - batches;
            target = 0;
            if (repeats == 3 && batches > 0 && remaining > 1) {
                target = writes + (lastSize - writes + remaining - 1) / remaining;
            }
            batches++;
        }
        writes += added;
        if (writes > lastSize) repeats = 0;
        if (repeats != 3) return false;
        if (writes == lastSize) return true;
        if (target == 0 || writes < target) return false;
        // A faster burst may fit in fewer batches. Let it keep gathering.
        target = 0;
        return pending != 0 && now - started >= waitNanos / 2;
    }

    boolean defer(long now, int count, boolean eligible, boolean immediate) {
        return defer(now, count, eligible, immediate, WAIT_NANOS);
    }

    boolean defer(long now, int count, boolean eligible, boolean immediate, long waitNanos) {
        boolean small = eligible && count < 16;
        boolean adjacent = recent && now - previous < GAP;
        // A priority update drains its prefix but is still part of the burst.
        boolean end = small && ready(now, count - pending, waitNanos);
        if (!small) resetPattern();
        previous = now;
        recent = small;
        if (pending != 0) {
            pending = count;
            if (small && !immediate && !end && now - started < waitNanos) return true;
            expire(now);
            return false;
        }
        if (!small || !adjacent || immediate || end) return false;
        if (!mayProbe(now)) return false;
        paused = false;
        started = now;
        initial = pending = count;
        return true;
    }

    void expire(long now) {
        misses = pending > initial ? 0 : misses + 1;
        pending = 0;
        if (now - started >= LATE) timelyProbes = 0;
        if (now - started >= LATE || misses >= 4) {
            paused = true;
            pausedAt = now;
            misses = 0;
        }
    }
}
