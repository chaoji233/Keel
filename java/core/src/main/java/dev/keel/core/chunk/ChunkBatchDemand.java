package dev.keel.core.chunk;

/** Short-term receive cost for a client restoring cached chunks. One instance per play listener. */
public final class ChunkBatchDemand {
    private static final double TARGET_NANOS = 7_000_000;
    private static final float MAX_PROBE = 20;
    private double nanosPerChunk;
    private int clearBatches;
    private boolean warmedUp;

    /** Keep vanilla's response to pressure, but let sustained faster decoding retire cold samples. */
    public float update(float vanilla, int count, long elapsedNanos) {
        if (count <= 0 || elapsedNanos <= 0 || !Float.isFinite(vanilla) || vanilla <= 0) {
            clearBatches = 0;
            nanosPerChunk = 0;
            return vanilla;
        }
        double sample = (double) elapsedNanos / count;
        double cost = TARGET_NANOS / vanilla;
        // Vanilla already accounts for cold starts and stalls. End the probe
        // immediately and require fresh evidence instead of averaging them twice.
        if (sample >= cost || vanilla >= MAX_PROBE) {
            clearBatches = 0;
            return vanilla;
        }
        // Only discount cold samples until the first successful probe. After a
        // later slowdown, keep vanilla's history when starting a new streak.
        if (clearBatches == 0) nanosPerChunk = warmedUp ? cost : sample;
        nanosPerChunk = Math.max(sample, 0.75 * nanosPerChunk + 0.25 * sample);
        clearBatches = Math.min(3, clearBatches + 1);
        if (clearBatches < 3) return vanilla;
        warmedUp = true;
        float recent = (float) (TARGET_NANOS / nanosPerChunk);
        return Math.max(vanilla, Math.min(recent, Math.min(MAX_PROBE, vanilla * 2)));
    }
}
