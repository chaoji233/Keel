package dev.keel.netty;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BurstWindowTest {
    @Test void coarseClocksNeedASuccessfulProbeBeforeDelayingTraffic() {
        BurstWindow w = new BurstWindow();
        assertFalse(w.calibrated());
        assertTrue(w.mayProbe(0));
        w.probeFinished(0, 15_000_000);
        assertFalse(w.calibrated());
        assertFalse(w.mayProbe(16_000_000));
        assertTrue(w.mayProbe(3_000_000_000L));
        for (int i = 0; i < 4; i++) {
            assertFalse(w.calibrated());
            long start = 3_000_000_000L + i * 2_000_000L;
            w.probeFinished(start, start + 2_000_000L);
        }
        assertTrue(w.calibrated());
        assertFalse(w.defer(3_010_000_000L, 1, true, false));
        assertTrue(w.defer(3_010_500_000L, 1, true, false));
        w.expire(3_025_500_000L);
        assertFalse(w.calibrated());
    }

    @Test void firstAndSpacedUpdatesGoStraightThrough() {
        BurstWindow w = new BurstWindow();
        for (long t = 0; t < 100_000_000; t += 2_500_000) assertFalse(w.defer(t, 1, true, false));
    }

    @Test void stableBurstsDrainAtTheLearnedEndAndForgetAfterIdle() {
        BurstWindow w = new BurstWindow();
        for (int i = 0; i < 3; i++) {
            long t = i * 50_000_000L;
            assertFalse(w.defer(t, 2, true, false));
            assertTrue(w.defer(t + 100, 1, true, false));
            assertTrue(w.defer(t + 200, 1, true, false)); // empty flush
            assertTrue(w.defer(t + 300, 2, true, false));
            w.expire(t + 1_500_000);
        }
        // Same four writes, different Netty flush boundaries.
        assertFalse(w.defer(150_000_000, 1, true, false));
        assertTrue(w.defer(150_000_100, 2, true, false));
        assertFalse(w.defer(150_000_200, 3, true, false));
        assertFalse(w.defer(500_000_000, 1, true, false));
        assertTrue(w.defer(500_000_100, 3, true, false));
    }

    @Test void recurringBurstsBalanceBatchesWithoutSplittingFasterTraffic() {
        BurstWindow w = new BurstWindow();
        for (int i = 0; i < 5; i++) {
            long t = i * 50_000_000L;
            long gap = i == 4 ? 100_000 : 330_000;
            int pending = 0;
            StringBuilder sizes = new StringBuilder();
            for (int j = 0; j < 10; j++) {
                if (!w.defer(t + j * gap, ++pending, true, false)) {
                    sizes.append(pending);
                    pending = 0;
                }
            }
            if (pending != 0) {
                w.expire(t + 4_000_000);
                sizes.append(pending);
            }
            if (i < 3) assertEquals("163", sizes.toString());
            else if (i == 3) assertEquals("154", sizes.toString());
            else assertEquals("19", sizes.toString());
        }
    }

    @Test void priorityDrainsThePrefixWithoutBreakingSubsequentGrouping() {
        BurstWindow w = new BurstWindow();
        assertFalse(w.defer(0, 1, true, false));
        assertTrue(w.defer(100, 1, true, false));
        assertFalse(w.defer(200, 2, true, true));
        assertTrue(w.defer(300, 1, true, false));
        assertFalse(w.defer(400, 2, false, false));
        assertFalse(w.defer(500, 1, true, false));
    }

    @Test void learnedPairsSkipTheWaitWithoutTriggeringCooldown() {
        BurstWindow w = new BurstWindow();
        for (int i = 0; i < 3; i++) {
            long t = i * 50_000_000L;
            assertFalse(w.defer(t, 1, true, false));
            assertTrue(w.defer(t + 100, 1, true, false));
            w.expire(t + 1_500_000);
        }
        assertFalse(w.defer(150_000_000, 1, true, false));
        assertFalse(w.defer(150_000_100, 1, true, false));
        assertTrue(w.defer(150_000_200, 1, true, false));
    }

    @Test void laterArrivalsCannotPushBackTheDeadline() {
        BurstWindow w = new BurstWindow();
        assertFalse(w.defer(0, 1, true, false));
        assertTrue(w.defer(100, 1, true, false));
        assertTrue(w.defer(100 + BurstWindow.WAIT_NANOS - 1, 2, true, false));
        assertFalse(w.defer(100 + BurstWindow.WAIT_NANOS, 3, true, false));
        assertTrue(w.defer(2_000_000, 1, true, false));
        assertFalse(w.defer(2_000_050, 16, true, false));
        assertFalse(w.defer(2_000_100, 1, true, false));
        assertTrue(w.defer(2_000_150, 1, true, false));
        assertFalse(w.defer(2_000_200, 2, false, false));
    }

    @Test void tcpUsesAShorterDeadlineFromTheFirstHeldFlush() {
        BurstWindow w = new BurstWindow();
        long wait = BurstWindow.TCP_WAIT_NANOS;
        assertTrue(wait < BurstWindow.WAIT_NANOS);
        assertFalse(w.defer(0, 1, true, false, wait));
        assertTrue(w.defer(100, 1, true, false, wait));
        assertTrue(w.defer(100 + wait - 1, 2, true, false, wait));
        assertFalse(w.defer(100 + wait, 3, true, false, wait));
    }

    @Test void lateTimersAndRepeatedMissesDisableWaitingTemporarily() {
        BurstWindow w = new BurstWindow();
        assertFalse(w.defer(0, 1, true, false));
        assertTrue(w.defer(100, 1, true, false));
        w.expire(5_000_000);
        assertFalse(w.defer(5_000_100, 1, true, false));
        assertFalse(w.defer(5_000_200, 1, true, false));
        long t = 3_000_000_000L;
        for (int i = 0; i < 4; i++) {
            // Vary the first flush so there is no predictable end to skip.
            assertFalse(w.defer(t, i + 1, true, false));
            assertTrue(w.defer(t + 100, 1, true, false));
            w.expire(t + 1_500_000);
            t += 5_000_000;
        }
        assertFalse(w.defer(t, 1, true, false));
        assertFalse(w.defer(t + 100, 1, true, false));
    }
}
