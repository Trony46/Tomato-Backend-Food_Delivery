package com.tomato.live.support;

import com.tomato.live.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic evidence-based delay classifier for both customer answers and ops triage.
 * Canonical codes:
 *   NO_DELAY, PAYMENT_PENDING, RESTAURANT_PREP_DELAY, NO_RIDER_AVAILABLE,
 *   DISPATCH_OFFER_TIMEOUTS, RIDER_OFFLINE_OR_STALE, PICKUP_DELAY,
 *   TRANSIT_TRAFFIC_OR_DETOUR, BATCHED_ORDER_DETOUR, CANCELLED, COMPLETED
 */
@Service
public class DelayClassifier {
    private final JdbcTemplate jdbc;
    private final AppProperties props;

    public DelayClassifier(JdbcTemplate jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public Map<String, Object> classify(UUID orderId) {
        var rows = jdbc.queryForList("SELECT * FROM orders WHERE id = ?", orderId);
        if (rows.isEmpty()) {
            return Map.of("delay_reason", "ORDER_NOT_FOUND", "explanation", "Order not found");
        }
        var o = rows.get(0);
        String status = (String) o.get("status");
        String paymentStatus = (String) o.get("payment_status");
        UUID riderId = (UUID) o.get("rider_id");
        UUID batchId = (UUID) o.get("batch_id");
        Instant now = Instant.now();

        long ageSec = secondsSince(o.get("created_at"), now);
        long acceptedWaitSec = secondsSince(o.get("accepted_at"), now);
        long readyWaitSec = secondsSince(o.get("ready_at"), now);
        long assignedWaitSec = secondsSince(o.get("assigned_at"), now);
        long pickupWaitSec = secondsSince(o.get("picked_up_at"), now);

        Integer expiredOrRejected = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dispatch_offers
                WHERE order_id = ? AND status IN ('EXPIRED', 'REJECTED')
                """, Integer.class, orderId);
        int failedOffers = expiredOrRejected != null ? expiredOrRejected : 0;

        boolean riderStale = false;
        double riderSpeed = 6.94;
        if (riderId != null) {
            var rRows = jdbc.queryForList("""
                    SELECT is_online, last_seen_at, avg_speed_mps FROM riders WHERE id = ?
                    """, riderId);
            if (!rRows.isEmpty()) {
                var r = rRows.get(0);
                long silentSec = secondsSince(r.get("last_seen_at"), now);
                riderStale = !Boolean.TRUE.equals(r.get("is_online")) || silentSec > props.riderOfflineSeconds();
                riderSpeed = ((Number) r.get("avg_speed_mps")).doubleValue();
            }
        }

        String code;
        String detail;

        if ("DELIVERED".equals(status)) {
            code = "COMPLETED";
            detail = "Order has already been delivered.";
        } else if ("CANCELLED".equals(status)) {
            code = "CANCELLED";
            detail = "Order was cancelled.";
        } else if ("PLACED".equals(status) && !"PAID".equals(paymentStatus)) {
            code = "PAYMENT_PENDING";
            detail = "Waiting for payment confirmation before the restaurant can accept.";
        } else if ("ACCEPTED".equals(status) && acceptedWaitSec > 900) {
            code = "RESTAURANT_PREP_DELAY";
            detail = "Restaurant accepted " + (acceptedWaitSec / 60) + " min ago and food is not marked READY yet.";
        } else if ("READY".equals(status) && riderId == null && failedOffers >= 2) {
            code = "DISPATCH_OFFER_TIMEOUTS";
            detail = failedOffers + " rider offer(s) timed out or were rejected; system is trying the next nearest rider.";
        } else if ("READY".equals(status) && riderId == null && readyWaitSec > 60) {
            code = "NO_RIDER_AVAILABLE";
            detail = "Food has been READY for " + readyWaitSec + "s with no free rider currently available in radius.";
        } else if (riderId != null && riderStale) {
            code = "RIDER_OFFLINE_OR_STALE";
            detail = "Assigned rider has not sent a location ping for more than " + props.riderOfflineSeconds() + "s.";
        } else if ("READY".equals(status) && riderId != null && assignedWaitSec > 600) {
            code = "PICKUP_DELAY";
            detail = "Rider was assigned " + (assignedWaitSec / 60) + " min ago and pickup has not happened yet.";
        } else if ("PICKED_UP".equals(status) && batchId != null && pickupWaitSec > 600) {
            code = "BATCHED_ORDER_DETOUR";
            detail = "Order is batched on a 2-order route with a nearby drop, adding slight detour time.";
        } else if ("PICKED_UP".equals(status) && (riderSpeed < 3.5 || pickupWaitSec > 1200)) {
            code = "TRANSIT_TRAFFIC_OR_DETOUR";
            detail = "Rider is moving slowly (~" + Math.round(riderSpeed * 3.6) + " km/h), likely due to traffic.";
        } else {
            code = "NO_DELAY";
            detail = "Order is progressing normally (" + status + ", age " + ageSec + "s).";
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", orderId.toString());
        result.put("status", status);
        result.put("delay_reason", code);
        result.put("explanation", detail);
        result.put("failed_offers", failedOffers);
        result.put("rider_stale", riderStale);
        result.put("batched", batchId != null);
        result.put("order_age_seconds", ageSec);
        return result;
    }

    public Map<String, Object> summarizeRecentDelays() {
        var ids = jdbc.queryForList("""
                SELECT id FROM orders
                WHERE created_at >= NOW() - INTERVAL '24 hours'
                ORDER BY created_at DESC
                LIMIT 200
                """, UUID.class);
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Map<String, Object>> delayed = new java.util.ArrayList<>();
        for (UUID id : ids) {
            Map<String, Object> c = classify(id);
            String reason = String.valueOf(c.get("delay_reason"));
            counts.merge(reason, 1, Integer::sum);
            if (!"NO_DELAY".equals(reason) && !"COMPLETED".equals(reason) && !"CANCELLED".equals(reason)) {
                delayed.add(c);
            }
        }
        return Map.of("total_orders_checked", ids.size(), "counts_by_reason", counts, "delayed_orders", delayed);
    }

    private long secondsSince(Object ts, Instant now) {
        if (ts instanceof Timestamp t) {
            return Math.max(0, Duration.between(t.toInstant(), now).getSeconds());
        }
        return 0;
    }
}
