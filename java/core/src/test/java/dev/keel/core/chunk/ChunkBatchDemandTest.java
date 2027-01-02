package dev.keel.core.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkBatchDemandTest {
    private final ChunkBatchDemand demand = new ChunkBatchDemand();

    @Test void aColdFirstBatchDoesNotDepressAnEntireView() {
        assertEquals(1.75f, demand.update(1.75f, 9, 90_000_000));
        assertEquals(4, demand.update(4, 4, 2_000_000));
        assertEquals(4, demand.update(4, 4, 2_000_000));
        float recovered = demand.update(4, 4, 2_000_000);
        assertTrue(recovered > 4 && recovered <= 8);
    }

    @Test void probesRespectBothCapsAndTheMostRecentReceiveCost() {
        for (int i = 0; i < 20; i++) demand.update(8, 8, 800_000);
        assertEquals(16, demand.update(8, 8, 800_000));
        assertEquals(20, demand.update(14, 8, 800_000));
        assertEquals(10, demand.update(8, 8, 5_600_000));
        assertEquals(24, demand.update(24, 8, 800_000));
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
