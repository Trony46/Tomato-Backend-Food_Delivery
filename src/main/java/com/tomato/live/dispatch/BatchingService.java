package com.tomato.live.dispatch;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * Bonus 1: Route batching for riders with capacity >= 2.
 * Pairs a new READY order with an existing active order on the same rider ONLY when:
 *   - Pickup-to-pickup distance <= 1,000m
 *   - Dropoff-to-dropoff distance <= 2,000m
 *   - Added detour distance <= 1,500m
 *   - Added ETA delay to existing order <= 300s (5 minutes)
 */
@Service
public class BatchingService {
    private static final double MAX_PICKUP_GAP_M = 1_000.0;
    private static final double MAX_DROPOFF_GAP_M = 2_000.0;
    private static final double MAX_DETOUR_M = 1_500.0;
    private static final double MAX_ETA_INCREASE_S = 300.0;

    private final JdbcTemplate jdbc;
    private final AppProperties props;

    public BatchingService(JdbcTemplate jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public record BatchMatch(UUID existingOrderId, UUID batchId, double detourMeters) {}

    public Optional<BatchMatch> checkCompatible(UUID riderId,
                                                double newPickupLat, double newPickupLng,
                                                double newDropLat, double newDropLng,
                                                double riderSpeedMps) {
        if (!props.batchingEnabled()) {
            return Optional.empty();
        }
        var existing = jdbc.queryForList("""
                SELECT id, batch_id, status, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng
                FROM orders
                WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')
                ORDER BY assigned_at ASC NULLS LAST
                LIMIT 1
                """, riderId);
        if (existing.isEmpty()) {
            return Optional.empty();
        }

        var row = existing.get(0);
        // Only batch cleanly before pickup of order 1, or if pickups are very close
        String existingStatus = (String) row.get("status");
        double ePickupLat = ((Number) row.get("pickup_lat")).doubleValue();
        double ePickupLng = ((Number) row.get("pickup_lng")).doubleValue();
        double eDropLat = ((Number) row.get("dropoff_lat")).doubleValue();
        double eDropLng = ((Number) row.get("dropoff_lng")).doubleValue();

        double pickupGap = GeoUtils.roadDistanceMeters(ePickupLat, ePickupLng, newPickupLat, newPickupLng);
        double dropGap = GeoUtils.roadDistanceMeters(eDropLat, eDropLng, newDropLat, newDropLng);
        if (pickupGap > MAX_PICKUP_GAP_M || dropGap > MAX_DROPOFF_GAP_M) {
            return Optional.empty();
        }
        if ("PICKED_UP".equals(existingStatus) && pickupGap > 400.0) {
            return Optional.empty();
        }

        // Compare solo leg (pickup1 -> drop1) vs batched detour (pickup1 -> pickup2 -> drop1 -> drop2)
        double soloLeg1 = GeoUtils.roadDistanceMeters(ePickupLat, ePickupLng, eDropLat, eDropLng);
        double batchedLeg1 = pickupGap + GeoUtils.roadDistanceMeters(newPickupLat, newPickupLng, eDropLat, eDropLng);
        double detourM = Math.max(0.0, batchedLeg1 - soloLeg1);
        double etaDeltaS = detourM / GeoUtils.clampSpeed(riderSpeedMps);

        if (detourM <= MAX_DETOUR_M && etaDeltaS <= MAX_ETA_INCREASE_S) {
            UUID existingId = (UUID) row.get("id");
            UUID existingBatchId = row.get("batch_id") != null ? (UUID) row.get("batch_id") : existingId;
            return Optional.of(new BatchMatch(existingId, existingBatchId, detourM));
        }
        return Optional.empty();
    }
}
