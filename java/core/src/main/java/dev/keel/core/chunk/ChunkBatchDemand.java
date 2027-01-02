package dev.keel.core.chunk;

/** Short-term receive cost for a client restoring cached chunks. One instance per play listener. */
public final class ChunkBatchDemand {
    private static final double TARGET_NANOS = 7_000_000;
    private static final float MAX_PROBE = 20;
    private static final float MAX_REVISIT = 24;
    private int startupRemaining = 64;
    private double nanosPerChunk;
    private int clearBatches;
    private int fastRevisits;
    private boolean warmedUp;

    /** Keep vanilla's response to pressure, but let sustained faster decoding retire cold samples. */
    public float update(float vanilla, int count, long elapsedNanos) {
        return update(vanilla, count, elapsedNanos, false);
    }

    public float update(float vanilla, int count, long elapsedNanos, boolean allSessionHits) {
        if (count <= 0 || elapsedNanos <= 0 || !Float.isFinite(vanilla) || vanilla <= 0) {
            clearBatches = 0;
            fastRevisits = 0;
            nanosPerChunk = 0;
            startupRemaining = 0;
            return vanilla;
        }
        boolean startup = count <= startupRemaining;
        startupRemaining = Math.max(0, startupRemaining - count);
        double sample = (double) elapsedNanos / count;
        double cost = TARGET_NANOS / vanilla;
        // Vanilla already accounts for cold starts and stalls. End the probe
        // immediately and require fresh evidence instead of averaging them twice.
        if (sample >= cost || vanilla >= MAX_PROBE) {
            clearBatches = 0;
            fastRevisits = 0;
            return vanilla;
        }
        // Only discount cold samples until the first successful probe. After a
        // later slowdown, keep vanilla's history when starting a new streak.
        if (clearBatches == 0) nanosPerChunk = warmedUp ? cost : sample;
        // Early one-chunk batches often include one-time work. Retire that cost
        // faster only within budget, preserving normal recovery after a stall.
        double weight = startup && elapsedNanos <= TARGET_NANOS && (!warmedUp || clearBatches == 3) ? 0.5 : 0.25;
        nanosPerChunk = Math.max(sample, (1 - weight) * nanosPerChunk + weight * sample);
        clearBatches = Math.min(3, clearBatches + 1);
        fastRevisits = allSessionHits && elapsedNanos <= TARGET_NANOS ? Math.min(3, fastRevisits + 1) : 0;
        if (clearBatches < 3) return vanilla;
        warmedUp = true;
        float recent = (float) (TARGET_NANOS / nanosPerChunk);
        float cap = Math.min(MAX_PROBE, vanilla * 2);
        if (fastRevisits == 3) {
            // Only a verified run of cheap session references can lift the normal cap.
            // Do not extrapolate a tiny final batch into a large request.
            float revisit = Math.min(MAX_REVISIT, Math.min(vanilla * 3, count * 2.0f));
            cap = Math.max(cap, revisit);
        }
        return Math.max(vanilla, Math.min(recent, cap));
    }
}
