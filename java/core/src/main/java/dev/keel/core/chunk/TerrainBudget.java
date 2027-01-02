package dev.keel.core.chunk;

/**
 * Per-player token bucket for BBR. Its probing window can grow even while
 * terrain queues ahead of play packets on the same ordered stream.
 */
final class TerrainBudget {
    // Bytes per game tick. Start with four typical spatially encoded chunks.
    private static final int INITIAL_RATE = 12 << 10;
    static final int CLEAR_START_RATE = 32 << 10;
    private static final int MIN_RATE = 2 << 10;
    static final int MAX_RATE = 512 << 10;
    private static final long GROW_BELOW_MICROS = 30_000;
    private static final long BACK_OFF_ABOVE_MICROS = 45_000;
    private static final long DECAY_MICROS_PER_TICK = 1_000;
    private static final long STABLE_RANGE_MICROS = 8_000;
    private static final int MIN_STABLE_SAMPLES = 6;
    // At two blocks per tick a steady flyer crosses a chunk boundary every eight ticks.
    private static final int FLIGHT_GAP_TICKS = 8;

    private final TerrainPool pool;
    private boolean initialized;
    private int lastTick;
    private double rate = INITIAL_RATE;
    private double credit;
    private int cooldown;
    private long peakRtt;
    private long jitterAllowance;
    private long stableLow;
    private long stableHigh;
    private int stableSamples;
    private long terrainBase;
    private boolean fastFlight;

    TerrainBudget(TerrainPool pool) {
        this.pool = pool;
    }

    long learnedBaseMicros() {
        return terrainBase;
    }

    int limit(int tick, long used, long rttMicros, long baseMicros, double cost) {
        return limit(tick, used, rttMicros, baseMicros, cost, 0, false, false, 0);
    }

    int limit(int tick, long used, long rttMicros, long baseMicros, double cost, long tickNanos,
              boolean clearTransport, boolean progress, int pendingAcks) {
        return limit(tick, used, rttMicros, baseMicros, cost, tickNanos, clearTransport, progress, pendingAcks, false);
    }

    int limit(int tick, long used, long rttMicros, long baseMicros, double cost, long tickNanos,
              boolean clearTransport, boolean progress, int pendingAcks, boolean steadyFlight) {
        long delay = rttMicros - baseMicros;
        boolean clearFlight = steadyFlight && clearTransport && progress && pendingAcks == 0
                && terrainBase == 0 && cooldown == 0 && TerrainPool.fastPath(rttMicros, tickNanos);
        if (!initialized) {
            // A short, unqueued login can carry a full vanilla batch. Never
            // grant this initial burst again after a stall or path change.
            if (baseMicros <= 60_000 && delay < 10_000) {
                rate = CLEAR_START_RATE;
            }
            peakRtt = rttMicros;
            initialized = true;
        } else if (tick - lastTick != 1) {
            // Keep a proven rate across adjacent strips of terrain, never idle credit.
            // Splitting one strip across extra ticks causes neighboring meshes to rebuild.
            int gap = tick - lastTick;
            rate = fastFlight && clearFlight && gap > 1 && gap <= FLIGHT_GAP_TICKS
                    ? Math.min(rate, CLEAR_START_RATE) : INITIAL_RATE;
            credit = 0;
            cooldown = 0;
            peakRtt = rttMicros;
            jitterAllowance = 0;
            stableSamples = 0;
            terrainBase = 0;
        } else {
            credit -= used;
            delay = terrainDelay(rttMicros, baseMicros, clearTransport, progress && used > 0);
            observeJitter(rttMicros, baseMicros);
            boolean drained = clearTransport && progress && pendingAcks == 0
                    && TerrainPool.fastPath(baseMicros, tickNanos) && rttMicros < ChunkPacer.TICK_MICROS / 2;
            adjust(used, rttMicros, delay, drained);
        }
        fastFlight = clearFlight && used > 0 && tick - lastTick == 1;
        lastTick = tick;
        // Carry at most one chunk of credit or debt. Even a chunk larger than
        // the refill can eventually fit, without a catch-up burst after a stall.
        double refill = pool.share(tick, used, delay, rate, rttMicros, tickNanos);
        credit = Math.max(-cost, Math.min(cost, credit)) + refill;
        return Math.max(0, (int) (credit / cost));
    }

    private long terrainDelay(long rtt, long base, boolean clearTransport, boolean progress) {
        // Never ratchet the estimate up as we probe. A lower RTT immediately
        // lowers it, and a scheduling gap starts a fresh observation.
        if (terrainBase != 0) {
            terrainBase = Math.min(terrainBase, rtt);
            return rtt - (clearTransport ? Math.max(base, terrainBase) : base);
        }
        // QUIC's lifetime minimum can predate a route change. Require a large step
        // that persists through backoff, with actual sends over at least three RTTs.
        long excess = rtt - base;
        if (!clearTransport || excess <= BACK_OFF_ABOVE_MICROS || excess < base) {
            stableSamples = 0;
            return excess;
        }
        stableLow = stableSamples == 0 ? rtt : Math.min(stableLow, rtt);
        stableHigh = stableSamples == 0 ? rtt : Math.max(stableHigh, rtt);
        if (stableHigh - stableLow > STABLE_RANGE_MICROS) {
            stableSamples = 0;
            return excess;
        }
        // A long path can hit the unchanged ACK cap periodically. Waiting ticks
        // check the range but cannot confirm a higher baseline on their own.
        if (!progress) return excess;
        stableSamples++;
        if (rate > INITIAL_RATE / 2 || stableSamples < MIN_STABLE_SAMPLES
                || stableSamples * ChunkPacer.TICK_MICROS < 3 * stableHigh) return excess;
        terrainBase = stableLow;
        return rtt - terrainBase;
    }

    private void observeJitter(long rttMicros, long baseMicros) {
        // The path minimum may be a jitter trough. Learn only from falls
        // below a recent peak, without adding repeated small fluctuations.
        long bound = Math.min(ChunkPacer.TICK_MICROS, baseMicros / 3);
        peakRtt = Math.max(rttMicros, Math.min(rttMicros + bound, peakRtt - DECAY_MICROS_PER_TICK));
        jitterAllowance = Math.min(bound, Math.max(peakRtt - rttMicros, jitterAllowance - DECAY_MICROS_PER_TICK));
    }

    private void adjust(long used, long rttMicros, long delayMicros, boolean drained) {
        long pressure = delayMicros - jitterAllowance;
        if (cooldown > 0) {
            cooldown--;
        } else if (pressure > BACK_OFF_ABOVE_MICROS) {
            rate = Math.max(MIN_RATE, rate * (pressure > 75_000 ? 0.75 : 0.90));
            // Give the smaller batch a round trip to affect the measurement.
            cooldown = (int) (rttMicros / ChunkPacer.TICK_MICROS);
        } else if (pressure < GROW_BELOW_MICROS && used >= rate * 0.7) {
            double gain = delayMicros < 10_000 ? 2.0 : delayMicros < 18_000 ? 1.1 : 1.035;
            if (terrainBase != 0) gain = Math.min(gain, 1.25);
            double next = rate * gain;
            // On a short path, serializing a batch can consume much of a tick.
            // Probe from bytes actually delivered when the entire batch drained.
            if (drained && terrainBase == 0) {
                double probe = Math.min(used, rate) * 1.25;
                next = Math.max(next, Math.min(CLEAR_START_RATE, probe));
            }
            rate = Math.min(MAX_RATE, next);
        }
    }
}
