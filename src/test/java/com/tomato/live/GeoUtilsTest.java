package com.tomato.live;

import com.tomato.live.common.GeoUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeoUtilsTest {

    @Test
    void computesSensibleBengaluruDistanceAndEta() {
        // MG Road to Indiranagar (~4.2km straight-line)
        double straight = GeoUtils.haversineMeters(12.9756, 77.6066, 12.9719, 77.6412);
        assertTrue(straight > 3500 && straight < 4500, "Unexpected distance: " + straight);

        double road = GeoUtils.roadDistanceMeters(12.9756, 77.6066, 12.9719, 77.6412);
        assertTrue(road > straight);

        int etaPickedUp = GeoUtils.estimateEtaSeconds(
                "PICKED_UP", 12.9756, 77.6066, 12.9756, 77.6066, 12.9719, 77.6412, 7.0, 1.0);
        assertTrue(etaPickedUp > 500 && etaPickedUp < 1200, "Unexpected ETA: " + etaPickedUp);

        int etaDelivered = GeoUtils.estimateEtaSeconds(
                "DELIVERED", 12.9719, 77.6412, 12.9756, 77.6066, 12.9719, 77.6412, 7.0, 1.0);
        assertEquals(0, etaDelivered);
    }

    @Test
    void clampsAbnormalSpeeds() {
        assertEquals(GeoUtils.DEFAULT_SPEED_MPS, GeoUtils.clampSpeed(0.0));
        assertEquals(GeoUtils.MIN_SPEED_MPS, GeoUtils.clampSpeed(1.0));
        assertEquals(GeoUtils.MAX_SPEED_MPS, GeoUtils.clampSpeed(100.0));
    }
}
