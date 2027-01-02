package dev.keel.core.chunk;

import dev.keel.core.config.CongestionControl;

/** Per-player limits applied before vanilla removes chunks from its pending set. */
public final class ChunkPacer {
    static final long TICK_MICROS = 50_000;
    private static final int INITIAL_COST = 6 << 10;
    private static final int BBR_INITIAL_COST = 3 << 10;
    private static final int MIN_COST = 512;
    private static final int MAX_COST = 64 << 10;

    private final TerrainBudget budget;
    private final int queueMicros;
    private long previousUdp;
    private int previousTick;
    private int previousPending;
    private double egressPerTick;
    private int limitedTicks;
    private long feedbackBaseMicros;
    private double cost;
    private int lastTick;
    private long lastBytes;
    private int lastCount;

    public ChunkPacer(String congestion, TerrainPool pool) {
        this(congestion, pool, 40);
    }

    public ChunkPacer(String congestion, TerrainPool pool, int targetQueueMillis) {
        queueMicros = targetQueueMillis * 1000;
        budget = CongestionControl.fromName(congestion) == CongestionControl.BBR ? new TerrainBudget(pool) : null;
        // BBR has a separate byte cap during startup. Begin with a typical
        // spatially encoded chunk and adapt to the actual world.
        cost = budget == null ? INITIAL_COST : BBR_INITIAL_COST;
    }

    /** Remember the stream cursor before the batch enters the asynchronous packet encoder. */
    public void sent(int tick, long wireBytes, int count) {
        lastTick = tick;
        lastBytes = wireBytes;
        lastCount = count;
    }

    /**
     * Estimate one tick's share of the congestion window. The game acknowledges
     * whole batches, so also bound the number in flight using the unloaded RTT.
     * Zero defers this tick. A positive limit can only reduce the vanilla quota.
     */
    public int limit(int tick, long wireBytes, long rttMicros, long minRttMicros, long window, int pendingAcks) {
        return limit(tick, wireBytes, rttMicros, minRttMicros, window, pendingAcks, false, 0, 0);
    }

    public boolean bandwidthLimited() {
        return limitedTicks > 0;
    }

    /** RTT reference for the batch ACK latency check after this tick's limit calculation. */
    public long feedbackBaseMicros() {
        return feedbackBaseMicros;
    }

    public int limit(int tick, long wireBytes, long rttMicros, long minRttMicros, long window,
                     int pendingAcks, boolean interacting, long queued, long udpSent) {
        return limit(tick, wireBytes, rttMicros, minRttMicros, window, pendingAcks, interacting, queued, udpSent, 0);
    }

    public int limit(int tick, long wireBytes, long rttMicros, long minRttMicros, long window,
                     int pendingAcks, boolean interacting, long queued, long udpSent, long tickNanos) {
        return limit(tick, wireBytes, rttMicros, minRttMicros, window, pendingAcks, interacting, queued, udpSent,
                tickNanos, false);
    }

    public int limit(int tick, long wireBytes, long rttMicros, long minRttMicros, long window,
                     int pendingAcks, boolean interacting, long queued, long udpSent, long tickNanos, boolean steadyFlight) {
        // After sending a batch, a flat or falling pending count means at least
        // one ACK arrived. This also works when every batch is ACKed within a tick.
        boolean progress = lastCount > 0 && pendingAcks <= previousPending && udpSent > previousUdp;
        previousPending = pendingAcks;
        // Measure egress rather than bytes admitted to the encoder. Discard idle intervals.
        if (tick - previousTick != 1 || udpSent < previousUdp) {
            egressPerTick = 0;
            limitedTicks = 0;
        } else if (previousUdp > 0 && udpSent > previousUdp) {
            double sample = udpSent - previousUdp;
            egressPerTick = egressPerTick == 0 ? sample : 0.75 * egressPerTick + 0.25 * sample;
        }
        previousTick = tick;
        previousUdp = udpSent;
        long used = 0;
        boolean compactBatch = false;
        if (lastCount > 0 && tick - lastTick == 1 && wireBytes > lastBytes) {
            // Includes other traffic in the same tick. A busy tick should leave less room for terrain.
            used = wireBytes - lastBytes;
            double sample = (double) used / lastCount;
            compactBatch = lastCount > 1 && sample <= MIN_COST / 2;
            cost += 0.25 * (Math.max(MIN_COST, Math.min(MAX_COST, sample)) - cost);
        }
        lastCount = 0;
        feedbackBaseMicros = minRttMicros;
        if (rttMicros <= 0 || window <= 0) {
            limitedTicks = 0;
            return Integer.MAX_VALUE;
        }
        long base = minRttMicros > 0 ? Math.min(minRttMicros, rttMicros) : rttMicros;
        long delay = rttMicros - base;
        if (delay > queueMicros / 2 || queued >= cost) {
            limitedTicks = 10;
        } else if (limitedTicks > 0) {
            limitedTicks--;
        }
        int allowance = Integer.MAX_VALUE;
        if (budget != null) {
            boolean clearTransport = !interacting && queued == 0;
            // Compact revisits can drain well below the refill needed to grow the rate.
            // Probe for one tick only, preserving the usual estimate for the window and fresh terrain.
            boolean probe = compactBatch && clearTransport && progress && pendingAcks == 0
                    && TerrainPool.fastPath(rttMicros, tickNanos);
            double budgetCost = probe ? Math.max(MIN_COST, cost / 2) : cost;
            allowance = budget.limit(tick, used, rttMicros, base, budgetCost, tickNanos, clearTransport, progress,
                    pendingAcks, steadyFlight);
            // Share the learned path delay with the ACK timer only. Keep the original
            // in-flight cap even if a steady external queue looks like a route change.
            if (clearTransport && minRttMicros > 0) {
                feedbackBaseMicros = Math.max(minRttMicros, budget.learnedBaseMicros());
            }
        }
        // Two extra ticks cover client and server tick alignment without growing the queue with RTT.
        if (pendingAcks >= 2 + Math.ceil((double) base / TICK_MICROS)) {
            return 0;
        }
        double bytes = window * ((double) TICK_MICROS / rttMicros);
        if (interacting || queued > 0) {
            // On a clear path the sender may be application-limited by our own previous
            // grant. Allow a new probe rather than repeatedly shrinking that grant.
            double rate = egressPerTick > 0 ? Math.min(bytes, egressPerTick) : bytes;
            if (delay < queueMicros / 2 && queued == 0) {
                rate = Math.min(bytes, Math.max(rate, Math.min(12 << 10, bytes * 0.5)));
            }
            // Soft serialization budget, still subject to vanilla's ACKs and the shared bucket.
            double target = rate * queueMicros / TICK_MICROS;
            if (interacting && delay > queueMicros) target *= 0.75;
            double remaining = Math.max(cost, target) - queued;
            if (remaining <= 0) return 0;
            allowance = Math.min(allowance, (int) Math.ceil(remaining / cost));
        }
        return Math.min(allowance, Math.max(1, (int) Math.ceil(bytes / cost)));
    }
}
