package dev.keel.core.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TerrainBudgetTest {
    private final TerrainBudget budget = new TerrainBudget(new TerrainPool());

    @Test
    void onlyAnUnqueuedShortLoginGetsTheLargerStart() {
        assertEquals(10, budget.limit(1, 0, 55_000, 50_000, 3072));
        assertEquals(4, budget.limit(5, 0, 55_000, 50_000, 3072));
        TerrainBudget queued = new TerrainBudget(new TerrainPool());
        assertEquals(4, queued.limit(0, 0, 85_000, 50_000, 3072));
    }

    @Test
    void steadyFlightKeepsOnlyTheDrainedRateAcrossNearbyStrips() {
        // The first batch after a long gap starts at 12 KiB. Two timely
        // acknowledgements grow the rate to 48 KiB before the next strip.
        TerrainBudget path = flyingBudget(true);
        assertEquals(32, path.limit(20, 0, 1_000, 100, 1024, 0, true, true, 0, true));
        // No intervening tick confirmed that this strip drained quickly.
        assertEquals(12, path.limit(28, 0, 1_000, 100, 1024, 0, true, true, 0, true));
    }

    @Test
    void aFlightGapRequiresRecentFastDeliveryAndAClearPathAtBothEnds() {
        assertEquals(12, flyingBudget(false).limit(20, 0, 1_000, 100, 1024, 0, true, true, 0, true));
        assertEquals(12, flyingBudget(true).limit(21, 0, 1_000, 100, 1024, 0, true, true, 0, true));
        assertEquals(12, flyingBudget(true).limit(20, 0, 1_000, 100, 1024, 0, true, true, 0, false));
        assertEquals(12, flyingBudget(true).limit(20, 0, 1_000, 100, 1024, 0, false, true, 0, true));
        assertEquals(12, flyingBudget(true).limit(20, 0, 1_000, 100, 1024, 0, true, false, 0, true));
        assertEquals(12, flyingBudget(true).limit(20, 0, 1_000, 100, 1024, 0, true, true, 1, true));
        assertEquals(12, flyingBudget(true).limit(20, 0, 6_000, 100, 1024, 0, true, true, 0, true));
        assertEquals(12, flyingBudget(true).limit(20, 0, 1_000, 100, 1024, 35_000_000, true, true, 0, true));
    }

    private static TerrainBudget flyingBudget(boolean progress) {
        TerrainBudget path = new TerrainBudget(new TerrainPool());
        path.limit(1, 0, 1_000, 100, 1024);
        assertEquals(12, path.limit(10, 0, 1_000, 100, 1024, 0, true, true, 0, true));
        assertEquals(24, path.limit(11, 12 << 10, 1_000, 100, 1024, 0, true, true, 0, true));
        assertEquals(48, path.limit(12, 24 << 10, 1_000, 100, 1024, 0, true, progress, 0, true));
        return path;
    }

    @Test
    void fastPathsRampUpOnlyWhenThePreviousBatchUsedTheBudget() {
        int count = budget.limit(1, 0, 51_000, 50_000, 6144);
        for (int tick = 2; tick <= 10; tick++) {
            count = budget.limit(tick, count * 6144L, 51_000, 50_000, 6144);
        }
        assertTrue(count >= 32);
        assertEquals(2, budget.limit(20, 0, 51_000, 50_000, 6144));
        for (int tick = 21; tick <= 100; tick++) {
            assertTrue(budget.limit(tick, 0, 51_000, 50_000, 6144) <= 3);
        }
    }

    @Test
    void aDrainedShortPathProbesFromDeliveredBytesWithoutBankingAnotherBurst() {
        assertEquals(12, budget.limit(1, 0, 22_000, 1_000, 1024));
        assertEquals(15, budget.limit(2, 12 << 10, 22_000, 1_000, 1024, 0, true, true, 0));
        // A partial batch plus one chunk of carry cannot earn another 25% probe.
        assertEquals(16, budget.limit(3, 11 << 10, 22_000, 1_000, 1024, 0, true, true, 0));
        assertEquals(12, budget.limit(8, 0, 22_000, 1_000, 1024, 0, true, true, 0));
    }

    @Test
    void theExtraProbeCannotExceedTheClearStartRate() {
        // Start at 12 KiB. Four probes based on whole delivered chunks reach 28 KiB.
        int count = budget.limit(1, 0, 22_000, 1_000, 1024);
        for (int tick = 2; tick <= 5; tick++) {
            count = budget.limit(tick, count * 1024L, 22_000, 1_000, 1024, 0, true, true, 0);
        }
        assertEquals(28, count);
        assertEquals(32, budget.limit(6, count * 1024L, 22_000, 1_000, 1024, 0, true, true, 0));
    }

    @Test
    void onlyAnAcknowledgedBatchOnAClearShortPathCanProbeFaster() {
        assertEquals(12, secondGrant(22_000, 1_000, 0, true, true, 1), "outstanding batch");
        assertEquals(12, secondGrant(22_000, 1_000, 0, true, false, 0), "stalled egress");
        assertEquals(12, secondGrant(22_000, 1_000, 0, false, true, 0), "interaction or backlog");
        assertEquals(12, secondGrant(22_000, 1_000, 35_000_000, true, true, 0), "busy server");
        assertEquals(12, secondGrant(24_000, 6_000, 0, true, true, 0), "higher baseline");
        assertEquals(12, secondGrant(25_000, 1_000, 0, true, true, 0), "half a tick");
        assertEquals(10, secondGrant(60_000, 1_000, 0, true, true, 0), "queue backoff");
    }

    private static int secondGrant(long rtt, long base, long tickNanos, boolean clear, boolean progress, int pending) {
        TerrainBudget path = new TerrainBudget(new TerrainPool());
        path.limit(1, 0, rtt, base, 1024);
        return path.limit(2, 12 << 10, rtt, base, 1024, tickNanos, clear, progress, pending);
    }

    @Test
    void backsOffOncePerRoundTripAndRecoversWhenTheQueueDrains() {
        int count = budget.limit(1, 0, 80_000, 80_000, 1024);
        assertEquals(12, count);
        for (int tick = 2; tick <= 5; tick++) {
            count = budget.limit(tick, count * 1024L, 160_000, 80_000, 1024);
            assertEquals(9, count);
        }
        assertTrue(budget.limit(6, count * 1024L, 80_000, 80_000, 1024) > count);
    }

    @Test
    void fractionalCreditPaysForWholeChunksWithoutRoundingUpEveryTick() {
        int total = 0;
        int count = 0;
        for (int tick = 1; tick <= 100; tick++) {
            count = budget.limit(tick, count * 5120L, 115_000, 80_000, 5120);
            total += count;
        }
        assertEquals(240, total);
    }

    @Test
    void recurringRttSwingsDoNotStarveAnOtherwiseClearPath() {
        // The smoothed RTT never reaches the minimum observed by QUIC.
        int count = 0;
        int delivered = 0;
        for (int tick = 0; tick < 160; tick++) {
            long rtt = 175_000 + 3_000 * Math.abs(tick % 32 - 16);
            count = Math.min(2, budget.limit(tick, count * 2880L, rtt, 145_000, 2880));
            delivered += count;
        }
        assertTrue(delivered >= 300, "Expected close to two chunks per tick, got " + delivered);
    }

    @Test
    void aFallingRttAllowsOnlyGentleProbesAndGapsForgetIt() {
        int count = budget.limit(1, 0, 270_000, 150_000, 1024);
        assertEquals(12, count);
        // A 60 ms excess after a fall is neither a new queue nor a clear path.
        assertEquals(12, budget.limit(2, count * 1024L, 210_000, 150_000, 1024));
        assertEquals(12, budget.limit(10, 0, 210_000, 150_000, 1024));
        assertEquals(10, budget.limit(11, 12 * 1024L, 210_000, 150_000, 1024));
    }

    @Test
    void persistentQueueWinsOverEarlierJitterAndSmallOscillations() {
        int count = budget.limit(1, 0, 300_000, 150_000, 1024);
        for (int tick = 2; tick <= 160; tick++) {
            long rtt = 210_000 + (tick % 2) * 4_000;
            count = budget.limit(tick, count * 1024L, rtt, 150_000, 1024, 0, true, true, 0);
        }
        assertTrue(count <= 3);
    }

    @Test
    void aLargeRttDropCannotHideADeepQueue() {
        int count = budget.limit(1, 0, 700_000, 180_000, 1024);
        assertEquals(9, budget.limit(2, count * 1024L, 320_000, 180_000, 1024));
    }

    @Test
    void aMovingQueueCannotBecomeTheNewBaseline() {
        int count = 0;
        for (int tick = 1; tick <= 80; tick++) {
            long rtt = 85_000 + 4_000 * (tick % 5);
            count = budget.limit(tick, count * 1024L, rtt, 1_000, 1024, 0, true, true, 0);
        }
        assertTrue(count <= 3);
    }

    @Test
    void aRebasedPathStillBacksOffAndFollowsLowerRttSamples() {
        assertTrue(afterStep(85_000, 175_000) <= 3, "Do not ratchet up to a second plateau");
        assertTrue(afterStep(1_000, 85_000) <= 3, "Lower RTT must restore sensitivity to pressure");
    }

    private static int rebase(TerrainBudget path) {
        int count = 0;
        for (int tick = 1; tick <= 24; tick++) {
            count = path.limit(tick, count * 1024L, 85_000, 1_000, 1024, 0, true, true, 0);
        }
        assertTrue(count > 12);
        return count;
    }

    private static int afterStep(long sample, long nextRtt) {
        TerrainBudget path = new TerrainBudget(new TerrainPool());
        int count = rebase(path);
        count = path.limit(25, count * 1024L, sample, 1_000, 1024, 0, true, true, 0);
        for (int tick = 26; tick <= 120; tick++) {
            count = path.limit(tick, count * 1024L, nextRtt, 1_000, 1024, 0, true, true, 0);
        }
        return count;
    }

    @Test
    void anIdleGapRequiresFreshEvidence() {
        rebase(budget);
        assertEquals(12, budget.limit(30, 0, 85_000, 1_000, 1024, 0, true, false, 0));
        assertEquals(9, budget.limit(31, 12 << 10, 85_000, 1_000, 1024, 0, true, true, 0));
    }

    @Test
    void sharedBudgetUsesTheNewBaselineOnlyForPlayersWithProgress() {
        TerrainPool pool = new TerrainPool();
        TerrainBudget clear = new TerrainBudget(pool);
        TerrainBudget queued = new TerrainBudget(pool);
        int a = 0;
        int b = 0;
        for (int tick = 1; tick <= 60; tick++) {
            a = clear.limit(tick, a * 1024L, 85_000, 1_000, 1024, 0, true, true, 0);
            b = queued.limit(tick, b * 1024L, 85_000, 1_000, 1024, 0, false, true, 0);
        }
        assertTrue(a > 6);
        assertTrue(b <= 3);
    }
}
