package dev.keel.core.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkBatchDemandTest {
    private final ChunkBatchDemand demand = new ChunkBatchDemand();

    @Test void verifiedRestorationCanOverlapButCannotHideNetworkWaits() {
        assertEquals(10, demand.update(10, 10, 8_000_000, false, 6_000_000));
        assertEquals(10, demand.update(10, 10, 8_000_000, false, 6_000_000));
        // Even with 6 ms of restoration, charge at least half of the 8 ms interval.
        assertEquals(17.5f, demand.update(10, 10, 8_000_000, false, 6_000_000));
        assertEquals(10, demand.update(10, 10, 8_000_000, false, 1_000_000));
        assertEquals(10, demand.update(10, 10, 8_000_000, false, 6_000_000));
    }

    @Test void missingInconsistentOrStalledRestorationCannotEarnAnAllowance() {
        for (long restore : new long[] {0, -1, 9_000_001}) {
            for (int i = 0; i < 3; i++) {
                assertEquals(10, demand.update(10, 10, 9_000_000, false, restore));
            }
        }
        for (int i = 0; i < 3; i++) {
            assertEquals(10, demand.update(10, 16, 14_000_001, false, 12_000_000));
        }
    }

    @Test void aColdFirstBatchDoesNotDepressAnEntireView() {
        assertEquals(1.75f, demand.update(1.75f, 9, 90_000_000));
        assertEquals(4, demand.update(4, 4, 2_000_000));
        assertEquals(4, demand.update(4, 4, 2_000_000));
        assertEquals(8, demand.update(4, 4, 2_000_000));
    }

    @Test void recoveryUsesTheRecentCostAndImmediatelyRespectsASlowerSample() {
        assertEquals(1.75f, demand.update(1.75f, 9, 60_000_000));
        assertEquals(2, demand.update(2, 1, 1_000_000));
        assertEquals(2.5f, demand.update(2.5f, 2, 2_000_000));
        assertEquals(6, demand.update(3, 2, 2_000_000));
        assertEquals(4, demand.update(3, 4, 7_000_000));
        assertEquals(3, demand.update(3, 4, 16_000_000));
        assertEquals(3, demand.update(3, 4, 2_000_000));
        assertEquals(3, demand.update(3, 4, 2_000_000));
        float afterStall = demand.update(3, 4, 2_000_000);
        assertTrue(afterStall > 3 && afterStall < 6);
    }

    @Test void probesRespectBothCapsAndTheMostRecentReceiveCost() {
        for (int i = 0; i < 20; i++) demand.update(8, 8, 800_000);
        assertEquals(16, demand.update(8, 8, 800_000));
        assertEquals(20, demand.update(14, 8, 800_000));
        assertEquals(10, demand.update(8, 8, 5_600_000));
        assertEquals(24, demand.update(24, 8, 800_000));
    }

    @Test void exactRevisitsCanOutgrowColdHistoryWithoutExtrapolatingTinyBatches() {
        assertEquals(8, demand.update(8, 12, 1_200_000, true));
        assertEquals(8, demand.update(8, 12, 1_200_000, true));
        assertEquals(24, demand.update(8, 12, 1_200_000, true));
        assertEquals(24, demand.update(12, 24, 2_400_000, true));
        assertEquals(18, demand.update(6, 12, 1_200_000, true));
        assertEquals(16, demand.update(8, 2, 200_000, true));
        assertEquals(20, demand.update(8, 12, 4_200_000, true));
    }

    @Test void mixedExpensiveAndInvalidBatchesEndTheRevisitProbe() {
        for (int i = 0; i < 3; i++) demand.update(8, 12, 1_200_000, true);
        assertEquals(16, demand.update(8, 12, 1_200_000, false));
        assertEquals(16, demand.update(8, 12, 1_200_000, true));
        assertEquals(16, demand.update(8, 12, 1_200_000, true));
        assertEquals(24, demand.update(8, 12, 1_200_000, true));
        assertEquals(16, demand.update(8, 24, 7_200_000, true));
        assertEquals(16, demand.update(8, 12, 1_200_000, true));
        assertEquals(8, demand.update(8, 12, 12_000_000, true));
        assertEquals(8, demand.update(8, 12, 1_200_000, true));
        assertEquals(8, demand.update(8, 12, 0, true));
        assertEquals(8, demand.update(8, 12, 1_200_000, true));
        assertEquals(8, demand.update(8, 12, 1_200_000, true));
    }

    @Test void slowOrMalformedBatchesImmediatelyRestoreVanillaFeedback() {
        for (int i = 0; i < 6; i++) demand.update(8, 8, 800_000);
        assertEquals(6, demand.update(6, 8, 30_000_000));
        assertEquals(6, demand.update(6, 8, 800_000));
        assertEquals(6, demand.update(6, 8, 800_000));
        assertEquals(6, demand.update(6, 0, 800_000));
        assertEquals(6, demand.update(6, 8, 800_000));
        assertEquals(6, demand.update(6, 8, -1));
        assertEquals(0, demand.update(0, 8, 800_000));
        assertTrue(Float.isNaN(demand.update(Float.NaN, 8, 800_000)));
    }
}
