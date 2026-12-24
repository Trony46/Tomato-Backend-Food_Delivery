package com.tomato.live;

import com.tomato.live.dispatch.SurgeService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class SurgeScoringTest {

    private final SurgeService surgeService = new SurgeService(null, null);

    @Test
    void favorsCloserRiderAtEqualLoad() {
        double near = surgeService.scoreCandidate(500, 1.0, 0, 0, 60);
        double far = surgeService.scoreCandidate(3000, 1.0, 0, 0, 60);
        assertTrue(near < far);
    }

    @Test
    void penalizesLoadedRiderMoreHeavilyDuringSurge() {
        double freeRider = surgeService.scoreCandidate(1000, 2.0, 0, 0, 60);
        double busyRider = surgeService.scoreCandidate(900, 2.0, 1, 0, 60);
        assertTrue(freeRider < busyRider);
    }
}
