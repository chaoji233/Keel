package dev.keel.core.chunk;

/**
 * Server-thread feedback for BBR players requesting terrain. Each tick uses
 * the previous tick's totals, so the first player cannot exhaust a common
 * bucket. No references to players or connections survive a tick.
 */
public final class TerrainPool {
    private static final int START_SHARE = 6 << 10;
    private static final long FAST_RTT_MICROS = 5_000;
    // Leave 15 ms for login, terrain and other work before reaching the 50 ms tick budget.
    private static final long FAST_TICK_NANOS = 35_000_000;
    private static final int MIN_SHARE = 1024;
    private static final long MAX_DELAY_MICROS = 60_000;
    private static final int SETTLE_TICKS = 3;

    private int tick;
    private int players;
    private int clearPaths;
    private boolean allFast;
    private boolean fastStart;
    private long delay;
    private long used;

    private double capacity;
    private double share;
    private int cooldown;

    static boolean fastPath(long rttMicros, long tickNanos) {
        return rttMicros > 0 && rttMicros <= FAST_RTT_MICROS && tickNanos < FAST_TICK_NANOS;
    }

    /** One sample per eligible sender per server tick, including deferred batches. */
    double share(int now, long bytes, long extraMicros, double local, long rttMicros, long tickNanos) {
        if (now != tick) {
            if (now - tick != 1 || players < 2) {
                capacity = 0;
                share = 0;
                cooldown = 0;
            } else {
                update();
            }
            // A fast group may keep its initial grant while the aggregate
            // estimate ramps up. Never inflate the estimate with the grant itself.
            fastStart = share > 0 && allFast && cooldown == 0;
            allFast = true;
            tick = now;
            players = 0;
            clearPaths = 0;
            delay = 0;
            used = 0;
        }
        players++;
        boolean fast = fastPath(rttMicros, tickNanos);
        allFast &= fast;
        if (extraMicros < 15_000) {
            clearPaths++;
        }
        delay += Math.min(MAX_DELAY_MICROS, extraMicros);
        used += bytes;
        if (share == 0) {
            return local;
        }
        if (fastStart && fast) {
            return Math.max(share, Math.min(local, TerrainBudget.CLEAR_START_RATE));
        }
        // A congested last mile can require a smaller grant than the shared exit.
        return extraMicros > MAX_DELAY_MICROS ? Math.min(local, share) : share;
    }

    private void update() {
        long average = delay / players;
        if (capacity == 0) {
            capacity = (double) START_SHARE * players;
        } else if (cooldown > 0) {
            cooldown--;
        } else if (average > 32_000 && clearPaths * 2 < players) {
            capacity *= average > 46_000 ? 0.8 : 0.93;
            cooldown = SETTLE_TICKS;
        } else if ((average < 22_000 || clearPaths * 2 >= players) && used > capacity * 0.55) {
            // Isolated slow paths must not stop other players probing for spare capacity.
            capacity *= average < 10_000 ? 1.3 : 1.06;
        }
        // Keep the aggregate estimate across joins and departures. Scaling the
        // estimate itself on each membership change would penalize churn.
        capacity = Math.max((double) MIN_SHARE * players,
                Math.min((double) TerrainBudget.MAX_RATE * players, capacity));
        share = capacity / players;
    }
}
