package com.tomato.live.dispatch;

import com.tomato.live.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Bonus 2: Surge-aware assignment and pricing.
 * Computes local demand (unassigned READY/ACCEPTED orders within ~5km) vs
 * supply (online riders with spare capacity within ~5km).
 */
@Service
public class SurgeService {
    private static final double ZONE_DEGREES = 0.045; // ~5km bounding box for fast SQL check

    private final JdbcTemplate jdbc;
    private final AppProperties props;

    public SurgeService(JdbcTemplate jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public record SurgeSnapshot(double multiplier, int demand, int supply, int recommendedInitialRadiusM) {
        public BigDecimal asBigDecimal() {
            return BigDecimal.valueOf(multiplier).setScale(2, RoundingMode.HALF_UP);
        }
    }

    public SurgeSnapshot getSurgeSnapshot(double lat, double lng) {
        if (!props.surgeEnabled()) {
            return new SurgeSnapshot(1.0, 0, 0, 3000);
        }

        Integer demand = jdbc.queryForObject("""
                SELECT COUNT(*) FROM orders
                WHERE status IN ('ACCEPTED', 'READY')
                  AND rider_id IS NULL
                  AND pickup_lat BETWEEN ? AND ?
                  AND pickup_lng BETWEEN ? AND ?
                """, Integer.class,
                lat - ZONE_DEGREES, lat + ZONE_DEGREES,
                lng - ZONE_DEGREES, lng + ZONE_DEGREES);

        Integer supply = jdbc.queryForObject("""
                SELECT COALESCE(SUM(capacity - active_load), 0) FROM riders
                WHERE is_online = TRUE
                  AND last_seen_at >= NOW() - (? || ' seconds')::interval
                  AND active_load < capacity
                  AND last_lat BETWEEN ? AND ?
                  AND last_lng BETWEEN ? AND ?
                """, Integer.class,
                String.valueOf(props.riderOfflineSeconds()),
                lat - ZONE_DEGREES, lat + ZONE_DEGREES,
                lng - ZONE_DEGREES, lng + ZONE_DEGREES);

        int d = demand != null ? demand : 0;
        int s = supply != null ? supply : 0;
        double ratio = (double) d / Math.max(1, s);
        double multiplier = 1.0;
        if (ratio > 1.0) {
            multiplier = Math.min(2.5, 1.0 + (ratio - 1.0) * 0.5);
        }
        multiplier = Math.round(multiplier * 100.0) / 100.0;

        // Under surge, start with a wider search radius immediately to reduce timeouts
        int initialRadius = multiplier >= 1.6 ? 8000 : (multiplier >= 1.25 ? 5000 : 3000);
        return new SurgeSnapshot(multiplier, d, s, initialRadius);
    }

    /**
     * Composite dispatch score (LOWER is better).
     * Balances travel distance, rider fairness (idle time), existing load under surge, and recent rejects.
     */
    public double scoreCandidate(double distanceMeters,
                                 double surgeMultiplier,
                                 int activeLoad,
                                 int recentRejects,
                                 long idleSeconds) {
        double etaPenalty = distanceMeters / 6.94;                // ~seconds to pickup
        double loadPenalty = activeLoad * (90.0 * surgeMultiplier); // avoid overloading during spikes
        double rejectPenalty = recentRejects * 60.0;
        double idleCredit = Math.min(idleSeconds, 600L) * 0.15;   // give waiting riders slight priority
        return etaPenalty + loadPenalty + rejectPenalty - idleCredit;
    }
}
