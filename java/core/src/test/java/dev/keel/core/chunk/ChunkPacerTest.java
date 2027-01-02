package dev.keel.core.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkPacerTest {
    private final ChunkPacer pacer = new ChunkPacer("cubic", new TerrainPool());

    @Test
    void interactionUsesObservedEgressAndChargesNativeBacklog() {
        int idle = pacer.limit(1, 0, 80_000, 80_000, 1 << 20, 0, false, 0, 1000);
        assertTrue(idle > 2);
        assertEquals(2, pacer.limit(2, 0, 80_000, 80_000, 1 << 20, 0, true, 0, 13000));
        assertEquals(1, pacer.limit(3, 0, 80_000, 80_000, 1 << 20, 0, true, 6000, 25000));
        assertEquals(0, pacer.limit(4, 0, 80_000, 80_000, 1 << 20, 0, true, 12000, 37000));
        assertTrue(pacer.bandwidthLimited());
        assertEquals(idle, pacer.limit(5, 0, 80_000, 80_000, 1 << 20, 0, false, 0, 49000));
        assertEquals(idle, pacer.limit(30, 0, 80_000, 80_000, 1 << 20, 0, false, 0, 49000));
        assertFalse(pacer.bandwidthLimited());
    }

    @Test
    void interactionCannotBypassAcksOrStarveAnOversizedChunk() {
        assertEquals(0, pacer.limit(1, 0, 120_000, 50_000, 1200, 3, true, 0, 100));
        assertTrue(pacer.bandwidthLimited());
        assertEquals(1, pacer.limit(2, 0, 120_000, 50_000, 1200, 0, true, 0, 200));
        for (int tick = 3; tick <= 12; tick++) {
            pacer.limit(tick, 0, 50_000, 50_000, 1200, 0, true, 0, 100L * tick);
        }
        assertFalse(pacer.bandwidthLimited());
    }

    @Test
    void queueDelayDoesNotBuyMoreUnacknowledgedBatches() {
        assertEquals(0, pacer.limit(1, 0, 80_000, 80_000, 24_576, 4));
        assertEquals(0, pacer.limit(2, 0, 400_000, 80_000, 24_576, 4));
        assertEquals(1, pacer.limit(3, 0, 400_000, 80_000, 24_576, 3));
        assertEquals(3, pacer.limit(4, 0, 80_000, 80_000, 24_576, 3));
    }

    @Test
    void expensiveBatchesReduceTheNextBudgetAndCheapBatchesRecover() {
        assertEquals(4, budget(1, 0));
        pacer.sent(1, 0, 2);
        int reduced = budget(2, 96 << 10);
        assertTrue(reduced < 4);
        for (int i = 2; i < 16; i++) {
            pacer.sent(i, 96 << 10, 1);
            budget(i + 1, 97 << 10);
        }
        assertTrue(budget(17, 0) > 4);
    }

    @Test
    void ignoresIdleGapsUnflushedBatchesAndUnavailablePathStats() {
        pacer.sent(1, 0, 1);
        assertEquals(4, budget(10, 1 << 20));
        pacer.sent(10, 42, 3);
        assertEquals(4, budget(11, 42));
        assertEquals(Integer.MAX_VALUE, pacer.limit(12, 0, 0, 0, 123, 6));
        assertEquals(Integer.MAX_VALUE, pacer.limit(13, 0, 100_000, 0, 0, 6));
    }

    @Test
    void leavesRoomForFastPathsAndMakesProgressOnSmallWindows() {
        assertTrue(pacer.limit(1, 0, 1_000, 1_000, 12_288, 1) >= 64);
        assertEquals(1, pacer.limit(2, 0, 600_000, 500_000, 2_400, 9));
    }

    @Test
    void onlyBbrNeedsAnIndependentProbeBudget() {
        for (String controller : new String[]{"cubic", "newreno"}) {
            assertEquals(100, new ChunkPacer(controller, new TerrainPool()).limit(1, 0, 50_000, 50_000, 614_400, 0));
        }
        ChunkPacer bbr = new ChunkPacer("BBR", new TerrainPool());
        assertEquals(10, bbr.limit(1, 0, 50_000, 50_000, 614_400, 0));
        assertEquals(1, bbr.limit(2, 0, 50_000, 50_000, 2_400, 0));
        assertEquals(0, bbr.limit(3, 0, 50_000, 50_000, 614_400, 3));
    }

    @Test
    void compactBatchOnlyDiscountsTheNextRefillOnADrainedFastPath() {
        ChunkPacer bbr = afterGap(4);
        // Four 36-byte chunks leave a smoothed cost of 2,432 bytes. Discount it once.
        assertEquals(11, bbr.limit(11, 144, 5_000, 100, 64 << 10, 0, false, 0, 144));
        assertEquals(5, bbr.limit(20, 144, 5_000, 100, 64 << 10, 0, false, 0, 144));
        // At 5 ms a 1,200-byte window allows 12,000 bytes per tick at the full cost.
        assertEquals(5, afterGap(4).limit(11, 144, 5_000, 100, 1200, 0, false, 0, 144));
    }

    @Test
    void smallOrUnconfirmedSamplesCannotTriggerACompactBatchProbe() {
        assertEquals(6, afterGap(1).limit(11, 36, 1_000, 100, 64 << 10, 0, false, 0, 36));
        assertEquals(6, afterGap(4).limit(11, 1028, 1_000, 100, 64 << 10, 0, false, 0, 1028));
        assertEquals(6, afterGap(4).limit(11, 144, 1_000, 100, 64 << 10, 1, false, 0, 144));
        assertEquals(6, afterGap(4).limit(11, 144, 1_000, 100, 64 << 10, 0, false, 0, 0));
        assertEquals(6, afterGap(4).limit(11, 144, 5_001, 100, 64 << 10, 0, false, 0, 144));
        assertEquals(6, afterGap(4).limit(11, 144, 1_000, 100, 64 << 10, 0, false, 0, 144, 35_000_000));
        assertTrue(afterGap(4).limit(11, 144, 1_000, 100, 64 << 10, 0, false, 1, 144) <= 6);
        assertTrue(afterGap(4).limit(11, 144, 1_000, 100, 64 << 10, 0, true, 0, 144) <= 6);
    }

    private static ChunkPacer afterGap(int count) {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        bbr.limit(1, 0, 1_000, 100, 64 << 10, 0);
        assertEquals(4, bbr.limit(10, 0, 1_000, 100, 64 << 10, 0));
        bbr.sent(10, 0, count);
        return bbr;
    }

    @Test
    void aLargeEncodedBatchDefersTerrainButCannotStarveIt() {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        assertEquals(4, bbr.limit(1, 0, 80_000, 80_000, 1 << 20, 0));
        bbr.sent(1, 0, 1);
        assertEquals(0, bbr.limit(2, 96 << 10, 180_000, 80_000, 1 << 20, 1));
        for (int tick = 3; tick < 40; tick++) {
            if (bbr.limit(tick, 96 << 10, 180_000, 80_000, 1 << 20, 0) > 0) {
                return;
            }
        }
        fail("One expensive chunk should fit after enough refills");
    }

    @Test
    void bbrRecoversAfterDelayIsAddedToAnEstablishedPath() {
        for (int cost : new int[]{2048, 2560, 3072}) {
            ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
            bbr.limit(1, 0, 1_000, 1_000, 64 << 10, 0);
            long bytes = 0;
            int sent = 0;
            // 145 chunks after an idle login, 85 ms RTT, 1 ms historical minimum.
            for (int tick = 50; tick < 90 && sent < 145; tick++) {
                int limit = bbr.limit(tick, bytes, 85_000, 1_000, 64 << 10, 2, false, 0, bytes);
                int count = Math.min(145 - sent, Math.min(12, limit));
                bbr.sent(tick, bytes, count);
                bytes += (long) cost * count;
                sent += count;
            }
            assertEquals(145, sent, "Delivered within 40 ticks at " + cost + " bytes per chunk");
        }
    }

    @Test
    void aConfirmedRouteChangeReleasesTheBatchPressureCap() {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        BatchFeedback feedback = new BatchFeedback();
        long bytes = 0;
        int sent = 0;
        // A 110 ms batch ACK arrives before the third following tick. The old
        // 0.1 ms path minimum would keep the four-chunk cap active throughout.
        for (int tick = 0; tick < 32 && sent < 145; tick++) {
            long now = tick * 50_000_000L;
            if (tick >= 3) feedback.acknowledged(now - 40_000_000, 12);
            int limit = bbr.limit(tick, bytes, 95_000, 100, 1 << 20, Math.min(tick, 2),
                    false, 0, bytes);
            int grant = feedback.limit(tick, limit, 145 - sent, 0, bbr.feedbackBaseMicros(), false);
            int count = Math.min(145 - sent, Math.min(12, grant));
            assertTrue(count > 0);
            bbr.sent(tick, bytes, count);
            feedback.sent(now);
            bytes += 2560L * count;
            sent += count;
        }
        assertEquals(145, sent);
        assertEquals(95_000, bbr.feedbackBaseMicros());
    }

    private static ChunkPacer afterRouteChange() {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        for (int tick = 1; tick <= 24; tick++) {
            long bytes = tick * 2048L;
            assertTrue(bbr.limit(tick, bytes, 85_000, 1_000, 1 << 20, 1, false, 0, bytes) > 0);
            if (tick <= 6) assertEquals(1_000, bbr.feedbackBaseMicros());
            bbr.sent(tick, bytes, 1);
        }
        assertEquals(85_000, bbr.feedbackBaseMicros());
        return bbr;
    }

    @Test
    void learnedBaseStillLeavesSlowClientsSubjectToBatchPressure() {
        ChunkPacer bbr = afterRouteChange();
        BatchFeedback feedback = new BatchFeedback();
        feedback.sent(0);
        feedback.sent(50_000_000);
        feedback.acknowledged(220_000_000, 12);
        for (int tick = 1; tick <= 6; tick++) {
            feedback.limit(tick, 12, 100, 0, bbr.feedbackBaseMicros(), false);
        }
        assertEquals(4, feedback.limit(7, 12, 100, 0, bbr.feedbackBaseMicros(), false));
    }

    @Test
    void learnedFeedbackBaseCannotHideBacklogInteractionsOrStalls() {
        ChunkPacer bbr = afterRouteChange();
        long bytes = 25 * 2048L;
        assertEquals(0, bbr.limit(25, bytes, 85_000, 1_000, 1 << 20, 3, false, 0, bytes));
        bbr.limit(26, bytes, 85_000, 1_000, 1 << 20, 1, true, 0, bytes);
        assertEquals(1_000, bbr.feedbackBaseMicros());
        bbr.limit(27, bytes, 85_000, 1_000, 1 << 20, 1, false, 1, bytes);
        assertEquals(1_000, bbr.feedbackBaseMicros());
        bbr.limit(28, bytes, 70_000, 1_000, 1 << 20, 1);
        assertEquals(70_000, bbr.feedbackBaseMicros());
        bbr.limit(29, bytes, 180_000, 1_000, 1 << 20, 1);
        assertEquals(70_000, bbr.feedbackBaseMicros());
        bbr.limit(30, bytes, 85_000, 1_000, 0, 1);
        assertEquals(1_000, bbr.feedbackBaseMicros());
        bbr.limit(31, bytes, 85_000, 1_000, 1 << 20, 1);
        assertEquals(1_000, bbr.feedbackBaseMicros());
    }

    @Test
    void periodicAckStallsDoNotEraseEvidenceOrExpandTheAckWindow() {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        long bytes = 0;
        int sent = 0;
        for (int tick = 0; tick < 60; tick++) {
            // Four ticks per round trip with room for only three pending batches.
            int pending = tick % 4 == 3 ? 3 : 2;
            int limit = bbr.limit(tick, bytes, 165_000, 1_000, 128 << 10, pending, false, 0, bytes);
            if (pending == 3) assertEquals(0, limit);
            int count = Math.min(12, limit);
            if (count > 0) bbr.sent(tick, bytes, count);
            bytes += count * 2048L;
            sent += count;
        }
        assertTrue(sent >= 145, "Only sent " + sent);
    }

    @Test
    void aSmallBbrWindowCapsEachGrantWithoutPinningTheBudgetAtItsMinimum() {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        long bytes = 0;
        for (int tick = 0; tick < 60; tick++) {
            long window = tick < 12 ? 64 << 10 : 8 << 10;
            int count = bbr.limit(tick, bytes, 87_000, 200, window, 2, false, 0, bytes);
            if (tick >= 12) assertTrue(count <= 2, "Window must still cap each grant");
            if (tick >= 40) assertEquals(2, count);
            bbr.sent(tick, bytes, count);
            bytes += count * 3072L;
        }
    }

    @Test
    void nativeBacklogInteractionsAndStalledEgressPreventRebasing() {
        assertTrue(steadyLimit(false, 1, true) <= 3, "native queue");
        assertTrue(steadyLimit(true, 0, true) <= 3, "interaction hold");
        assertTrue(steadyLimit(false, 0, false) <= 3, "stalled UDP");
        assertTrue(steadyLimit(false, 0, true) > 12, "clear path");
    }

    private static int steadyLimit(boolean interacting, long queued, boolean advancing) {
        ChunkPacer bbr = new ChunkPacer("bbr", new TerrainPool());
        long bytes = 0;
        int count = 0;
        for (int tick = 0; tick < 60; tick++) {
            count = bbr.limit(tick, bytes, 85_000, 1_000, 64 << 10, 1, interacting, queued, advancing ? bytes : 0);
            bbr.sent(tick, bytes, count);
            bytes += count * 1024L;
        }
        return count;
    }

    private int budget(int tick, long wireBytes) {
        return pacer.limit(tick, wireBytes, 100_000, 90_000, 49_152, 0);
    }
}
