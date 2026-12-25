package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.common.ActivityTracker;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.riders.RiderDtos;
import com.tomato.live.riders.RiderLocationService;
import com.tomato.live.tracking.TrackingHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Concurrency-safe dispatch engine.
 *
 * Guarantees ZERO double assignment and STRICT rider capacity via:
 *   1. Async outbox queue claimed with PostgreSQL FOR UPDATE SKIP LOCKED
 *   2. Consistent global lock order: orders -> riders -> dispatch_offers
 *   3. Database-clock timeout check (expires_at > NOW()) inside transaction
 *   4. Hard DB invariants:
 *        - UNIQUE index uq_one_pending_offer_per_order
 *        - UNIQUE index uq_one_accepted_offer_per_order
 *        - CHECK (active_load >= 0 AND reserved_load >= 0 AND active_load + reserved_load <= capacity)
 */
@Service
public class DispatchService {
    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RiderLocationService locationService;
    private final SurgeService surgeService;
    private final BatchingService batchingService;
    private final TrackingHub trackingHub;
    private final ActivityTracker activityTracker;
    private final AppProperties props;

    public record ClaimedJob(long id, UUID orderId, String jobType, UUID offerId) {}
    private record ScoredCandidate(UUID riderId, double distanceM, double score, UUID batchWith, int radiusM) {}

    public DispatchService(JdbcTemplate jdbc,
                           TransactionTemplate tx,
                           RiderLocationService locationService,
                           SurgeService surgeService,
                           BatchingService batchingService,
                           TrackingHub trackingHub,
                           ActivityTracker activityTracker,
                           AppProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.locationService = locationService;
        this.surgeService = surgeService;
        this.batchingService = batchingService;
        this.trackingHub = trackingHub;
        this.activityTracker = activityTracker;
        this.props = props;
    }

    public Optional<ClaimedJob> claimNextDueJob(String workerId) {
        var rows = jdbc.queryForList("""
                WITH claimed AS (
                    SELECT id FROM dispatch_jobs
                    WHERE status = 'PENDING' AND run_after <= NOW()
                    ORDER BY run_after ASC, id ASC
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE dispatch_jobs j
                SET status = 'PROCESSING',
                    locked_until = NOW() + INTERVAL '30 seconds',
                    worker_id = ?,
                    attempts = attempts + 1
                FROM claimed
                WHERE j.id = claimed.id
                RETURNING j.id, j.order_id, j.job_type, j.offer_id
                """, workerId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        var r = rows.get(0);
        return Optional.of(new ClaimedJob(
                ((Number) r.get("id")).longValue(),
                (UUID) r.get("order_id"),
                (String) r.get("job_type"),
                (UUID) r.get("offer_id")
        ));
    }

    public void processJob(ClaimedJob job) {
        try {
            if ("DISPATCH_ORDER".equals(job.jobType())) {
                dispatchOrder(job.orderId());
            } else if ("CHECK_OFFER_TIMEOUT".equals(job.jobType()) && job.offerId() != null) {
                expireOfferIfDue(job.offerId());
            }
            jdbc.update("UPDATE dispatch_jobs SET status = 'DONE' WHERE id = ?", job.id());
        } catch (Exception ex) {
            log.warn("Dispatch job {} ({}) failed: {}", job.id(), job.jobType(), ex.getMessage());
            jdbc.update("""
                    UPDATE dispatch_jobs
                    SET status = CASE WHEN attempts >= 8 THEN 'FAILED' ELSE 'PENDING' END,
                        run_after = NOW() + INTERVAL '3 seconds',
                        last_error = ?
                    WHERE id = ?
                    """, ex.getMessage(), job.id());
        }
    }

    /** Crash recovery + self-healing cleanup for obsolete jobs (orders already assigned/delivered/cancelled). */
    public int reclaimStuckJobs() {
        jdbc.update("""
                UPDATE dispatch_jobs j
                SET status = 'DONE'
                FROM orders o
                WHERE j.order_id = o.id
                  AND j.status = 'PENDING'
                  AND (o.status != 'READY'
                       OR (j.job_type = 'DISPATCH_ORDER' AND (o.rider_id IS NOT NULL OR o.dispatch_attempts >= 12)))
                """);
        return jdbc.update("""
                UPDATE dispatch_jobs
                SET status = 'PENDING', locked_until = NULL, worker_id = NULL
                WHERE status = 'PROCESSING' AND locked_until < NOW()
                """);
    }

    /** Safety sweep for any expired PENDING offer whose timeout job lagged or was missed. */
    public int sweepExpiredOffers() {
        var expiredIds = jdbc.queryForList("""
                SELECT id FROM dispatch_offers
                WHERE status = 'PENDING' AND expires_at <= NOW()
                ORDER BY expires_at ASC
                LIMIT 50
                """, UUID.class);
        int count = 0;
        for (UUID offerId : expiredIds) {
            if (expireOfferIfDue(offerId)) {
                count++;
            }
        }
        return count;
    }

    public void dispatchOrder(UUID orderId) {
        // 1. Snapshot order state (outside lock first to do Redis GEO lookup quickly)
        var orderRows = jdbc.queryForList("""
                SELECT id, status, rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, dispatch_attempts
                FROM orders WHERE id = ?
                """, orderId);
        if (orderRows.isEmpty()) return;
        var order = orderRows.get(0);
        if (!"READY".equals(order.get("status")) || order.get("rider_id") != null) {
            return; // Already assigned, picked up, delivered, or cancelled
        }

        // Check if a live unexpired pending offer already exists
        Integer activePending = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dispatch_offers
                WHERE order_id = ? AND status = 'PENDING' AND expires_at > NOW()
                """, Integer.class, orderId);
        if (activePending != null && activePending > 0) {
            return;
        }

        double pLat = ((Number) order.get("pickup_lat")).doubleValue();
        double pLng = ((Number) order.get("pickup_lng")).doubleValue();
        double dLat = ((Number) order.get("dropoff_lat")).doubleValue();
        double dLng = ((Number) order.get("dropoff_lng")).doubleValue();
        int attemptNo = ((Number) order.get("dispatch_attempts")).intValue() + 1;

        // Avoid immediately re-offering to riders who already rejected/timed out on this order
        Set<UUID> excluded = new HashSet<>(jdbc.queryForList("""
                SELECT rider_id FROM dispatch_offers
                WHERE order_id = ? AND status IN ('REJECTED', 'EXPIRED')
                  AND created_at >= NOW() - INTERVAL '3 minutes'
                """, UUID.class, orderId));

        SurgeService.SurgeSnapshot surge = surgeService.getSurgeSnapshot(pLat, pLng);
        int[] radii = buildRadiusSchedule(surge.recommendedInitialRadiusM(), props.dispatchMaxRadiusM());

        Optional<ScoredCandidate> best = findBestCandidate(pLat, pLng, dLat, dLng, surge.multiplier(), excluded, radii);

        // If every nearby rider was excluded by timeouts, wait briefly and allow retry with fresh list
        if (best.isEmpty() && !excluded.isEmpty()) {
            best = findBestCandidate(pLat, pLng, dLat, dLng, surge.multiplier(), Set.of(), radii);
        }

        if (best.isEmpty()) {
            // Stop infinite retry storms on abandoned/unfillable orders so fresh orders never starve!
            if (attemptNo >= 12) {
                log.info("Order {} reached max no-rider retry attempts ({}); pausing auto-dispatch.", orderId, attemptNo);
                return;
            }
            // Exponential-ish backoff capped at 30s; fresh orders stay ahead of retries
            int delaySec = Math.min(30, 3 * attemptNo);
            jdbc.update("""
                    INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                    VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW() + make_interval(secs => ?))
                    """, orderId, delaySec);
            return;
        }

        ScoredCandidate chosen = best.get();
        UUID offerId = UUID.randomUUID();
        int timeoutSec = props.offerTimeoutSeconds();

        Boolean created = tx.execute(status -> {
            // Lock order FIRST (global lock ordering: orders -> riders -> dispatch_offers)
            var lockedOrder = jdbc.queryForList(
                    "SELECT status, rider_id FROM orders WHERE id = ? FOR UPDATE", orderId);
            if (lockedOrder.isEmpty()
                    || !"READY".equals(lockedOrder.get(0).get("status"))
                    || lockedOrder.get(0).get("rider_id") != null) {
                return false;
            }

            // Lock candidate rider SECOND and verify live capacity + online freshness
            var lockedRider = jdbc.queryForList("""
                    SELECT capacity, active_load, reserved_load, is_online, last_seen_at
                    FROM riders WHERE id = ? FOR UPDATE
                    """, chosen.riderId());
            if (lockedRider.isEmpty()) return false;
            var r = lockedRider.get(0);
            int cap = ((Number) r.get("capacity")).intValue();
            int active = ((Number) r.get("active_load")).intValue();
            int reserved = ((Number) r.get("reserved_load")).intValue();
            boolean online = Boolean.TRUE.equals(r.get("is_online"));
            if (!online || active + reserved >= cap) {
                return false;
            }

            try {
                jdbc.update("""
                        INSERT INTO dispatch_offers
                            (id, order_id, rider_id, status, distance_m, score, attempt_no, radius_m, batch_with, expires_at)
                        VALUES (?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, NOW() + make_interval(secs => ?))
                        """,
                        offerId, orderId, chosen.riderId(), (int) Math.round(chosen.distanceM()),
                        chosen.score(), attemptNo, chosen.radiusM(), chosen.batchWith(), timeoutSec);
            } catch (DuplicateKeyException ex) {
                // uq_one_pending_offer_per_order blocked a concurrent offer cleanly!
                return false;
            }

            jdbc.update("""
                    UPDATE riders SET reserved_load = reserved_load + 1, version = version + 1
                    WHERE id = ?
                    """, chosen.riderId());
            jdbc.update("""
                    UPDATE orders SET dispatch_attempts = dispatch_attempts + 1, updated_at = NOW()
                    WHERE id = ?
                    """, orderId);
            jdbc.update("""
                    INSERT INTO dispatch_jobs (order_id, job_type, offer_id, status, run_after)
                    VALUES (?, 'CHECK_OFFER_TIMEOUT', ?, 'PENDING', NOW() + make_interval(secs => ?))
                    """, orderId, offerId, timeoutSec);
            jdbc.update("""
                    INSERT INTO order_events (order_id, event_type, actor_role, detail)
                    VALUES (?, 'OFFER_CREATED', 'SYSTEM', ?::jsonb)
                    """, orderId,
                    String.format("{\"offer_id\":\"%s\",\"rider_id\":\"%s\",\"distance_m\":%d,\"radius_m\":%d}",
                            offerId, chosen.riderId(), Math.round(chosen.distanceM()), chosen.radiusM()));
            return true;
        });

        if (Boolean.TRUE.equals(created)) {
            activityTracker.touch();
            Map<String, Object> evt = new LinkedHashMap<>();
            evt.put("order_id", orderId);
            evt.put("offer_id", offerId);
            evt.put("attempt_no", attemptNo);
            evt.put("radius_m", chosen.radiusM());
            evt.put("batched", chosen.batchWith() != null);
            evt.put("expires_in_seconds", timeoutSec);
            trackingHub.publish(orderId, "offer.created", evt);
        } else {
            // Candidate filled up during the race; retry immediately!
            jdbc.update("""
                    INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                    VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW() + INTERVAL '500 milliseconds')
                    """, orderId);
        }
    }

    public List<RiderDtos.OfferDto> getActiveOffersForRider(UUID riderId, CurrentUser caller) {
        if (!caller.isAdmin() && !caller.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view another rider's offers");
        }
        // Filter expires_at > NOW() at query time so expired offers NEVER appear as active
        return jdbc.query("""
                SELECT id, order_id, distance_m, radius_m, batch_with, expires_at, status
                FROM dispatch_offers
                WHERE rider_id = ? AND status = 'PENDING' AND expires_at > NOW()
                ORDER BY expires_at ASC
                """,
                (rs, rowNum) -> {
                    UUID batchWith = (UUID) rs.getObject("batch_with");
                    return new RiderDtos.OfferDto(
                            (UUID) rs.getObject("id"),
                            (UUID) rs.getObject("order_id"),
                            rs.getInt("distance_m"),
                            rs.getInt("radius_m"),
                            batchWith,
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getString("status")
                    );
                },
                riderId);
    }

    /**
     * Atomic accept. Commits EXPIRED state BEFORE throwing 409 OFFER_EXPIRED if past the 30s window.
     */
    public Map<String, Object> acceptOffer(UUID riderId, UUID offerId, CurrentUser caller) {
        if (!caller.isAdmin() && !caller.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot accept an offer for another rider");
        }

        // Read orderId first so we can lock in deterministic global order: orders -> riders -> dispatch_offers
        var metaRows = jdbc.queryForList(
                "SELECT order_id, rider_id FROM dispatch_offers WHERE id = ?", offerId);
        if (metaRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found");
        }
        UUID orderId = (UUID) metaRows.get(0).get("order_id");
        UUID offerRiderId = (UUID) metaRows.get(0).get("rider_id");
        if (!offerRiderId.equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer belongs to a different rider");
        }

        // Return outcome object instead of throwing inside tx so EXPIRED update commits cleanly!
        record Outcome(boolean ok, HttpStatus errStatus, String errCode, String errMsg, Map<String, Object> body) {}

        Outcome outcome = tx.execute(txStatus -> {
            // 1. Lock order
            var orderRows = jdbc.queryForList("""
                    SELECT id, status, rider_id, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, surge_multiplier
                    FROM orders WHERE id = ? FOR UPDATE
                    """, orderId);
            if (orderRows.isEmpty()) {
                return new Outcome(false, HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found", null);
            }
            var order = orderRows.get(0);

            // 2. Lock rider
            var riderRows = jdbc.queryForList("""
                    SELECT capacity, active_load, reserved_load, last_lat, last_lng, avg_speed_mps
                    FROM riders WHERE id = ? FOR UPDATE
                    """, riderId);
            if (riderRows.isEmpty()) {
                return new Outcome(false, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found", null);
            }
            var rider = riderRows.get(0);

            // 3. Lock offer
            var offerRows = jdbc.queryForList("""
                    SELECT id, status, batch_with, (expires_at > NOW()) AS is_fresh, expires_at
                    FROM dispatch_offers WHERE id = ? FOR UPDATE
                    """, offerId);
            if (offerRows.isEmpty()) {
                return new Outcome(false, HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found", null);
            }
            var offer = offerRows.get(0);
            String offerStatus = (String) offer.get("status");
            boolean isFresh = Boolean.TRUE.equals(offer.get("is_fresh"));

            if (!"PENDING".equals(offerStatus)) {
                return new Outcome(false, HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                        "Offer is already " + offerStatus, null);
            }

            // Late accept past 30s timeout -> commit EXPIRED + release reserved slot + re-dispatch!
            if (!isFresh) {
                jdbc.update("""
                        UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = NOW() WHERE id = ?
                        """, offerId);
                jdbc.update("""
                        UPDATE riders SET reserved_load = GREATEST(0, reserved_load - 1), version = version + 1
                        WHERE id = ?
                        """, riderId);
                if ("READY".equals(order.get("status")) && order.get("rider_id") == null) {
                    jdbc.update("""
                            INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                            VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW())
                            """, orderId);
                }
                return new Outcome(false, HttpStatus.CONFLICT, "OFFER_EXPIRED",
                        "Offer expired past the " + props.offerTimeoutSeconds() + "s accept window", null);
            }

            if (!"READY".equals(order.get("status")) || order.get("rider_id") != null) {
                jdbc.update("UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW() WHERE id = ?", offerId);
                jdbc.update("UPDATE riders SET reserved_load = GREATEST(0, reserved_load - 1), version = version + 1 WHERE id = ?", riderId);
                return new Outcome(false, HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                        "Order is no longer available for assignment", null);
            }

            int capacity = ((Number) rider.get("capacity")).intValue();
            int activeLoad = ((Number) rider.get("active_load")).intValue();
            if (activeLoad >= capacity) {
                return new Outcome(false, HttpStatus.CONFLICT, "RIDER_AT_CAPACITY",
                        "Rider is already at maximum capacity (" + capacity + ")", null);
            }

            // Batching metadata if paired with another order
            UUID batchWith = (UUID) offer.get("batch_with");
            UUID batchId = null;
            Integer routeSeq = 1;
            if (batchWith != null) {
                var bRows = jdbc.queryForList("SELECT batch_id FROM orders WHERE id = ?", batchWith);
                if (!bRows.isEmpty()) {
                    UUID existingBatch = bRows.get(0).get("batch_id") != null ? (UUID) bRows.get(0).get("batch_id") : batchWith;
                    batchId = existingBatch;
                    routeSeq = 2;
                    jdbc.update("UPDATE orders SET batch_id = ?, route_sequence = COALESCE(route_sequence, 1) WHERE id = ?",
                            existingBatch, batchWith);
                }
            }

            Double rLat = rider.get("last_lat") != null ? ((Number) rider.get("last_lat")).doubleValue() : null;
            Double rLng = rider.get("last_lng") != null ? ((Number) rider.get("last_lng")).doubleValue() : null;
            double speed = ((Number) rider.get("avg_speed_mps")).doubleValue();
            double pLat = ((Number) order.get("pickup_lat")).doubleValue();
            double pLng = ((Number) order.get("pickup_lng")).doubleValue();
            double dLat = ((Number) order.get("dropoff_lat")).doubleValue();
            double dLng = ((Number) order.get("dropoff_lng")).doubleValue();
            double surge = ((Number) order.get("surge_multiplier")).doubleValue();
            int etaSec = GeoUtils.estimateEtaSeconds("READY", rLat, rLng, pLat, pLng, dLat, dLng, speed, surge);
            int distM = GeoUtils.remainingDistanceMeters("READY", rLat, rLng, pLat, pLng, dLat, dLng);

            // Conditional UPDATE guards + partial unique index guarantee ZERO double assignment
            int updatedOrder = jdbc.update("""
                    UPDATE orders
                    SET rider_id = ?,
                        batch_id = ?,
                        route_sequence = ?,
                        assigned_at = NOW(),
                        eta_seconds = ?,
                        distance_m = ?,
                        version = version + 1,
                        updated_at = NOW()
                    WHERE id = ? AND rider_id IS NULL AND status = 'READY'
                    """, riderId, batchId, routeSeq, etaSec, distM, orderId);
            if (updatedOrder == 0) {
                return new Outcome(false, HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order already assigned", null);
            }

            jdbc.update("""
                    UPDATE dispatch_offers SET status = 'ACCEPTED', responded_at = NOW() WHERE id = ?
                    """, offerId);

            // Release any other stray pending offers (safety belt)
            var otherOffers = jdbc.queryForList("""
                    UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW()
                    WHERE order_id = ? AND id != ? AND status = 'PENDING'
                    RETURNING rider_id
                    """, orderId, offerId);
            for (var oo : otherOffers) {
                UUID otherRider = (UUID) oo.get("rider_id");
                jdbc.update("UPDATE riders SET reserved_load = GREATEST(0, reserved_load - 1) WHERE id = ?", otherRider);
            }

            jdbc.update("""
                    UPDATE riders
                    SET active_load = active_load + 1,
                        reserved_load = GREATEST(0, reserved_load - 1),
                        last_assigned_at = NOW(),
                        version = version + 1
                    WHERE id = ?
                    """, riderId);

            jdbc.update("""
                    INSERT INTO order_events (order_id, event_type, actor_id, actor_role, detail)
                    VALUES (?, 'RIDER_ASSIGNED', ?, 'RIDER', ?::jsonb)
                    """, orderId, riderId,
                    String.format("{\"offer_id\":\"%s\",\"eta_seconds\":%d,\"batched\":%b}",
                            offerId, etaSec, batchId != null));

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "ACCEPTED");
            body.put("offer_id", offerId);
            body.put("order_id", orderId);
            body.put("rider_id", riderId);
            body.put("batch_id", batchId);
            body.put("route_sequence", routeSeq);
            body.put("eta_seconds", etaSec);
            body.put("distance_remaining_m", distM);
            body.put("active_load", activeLoad + 1);
            body.put("capacity", capacity);
            return new Outcome(true, null, null, null, body);
        });

        activityTracker.touch();
        if (!outcome.ok()) {
            throw new ApiException(outcome.errStatus(), outcome.errCode(), outcome.errMsg());
        }

        trackingHub.publish(orderId, "rider.assigned", outcome.body());
        return outcome.body();
    }

    public Map<String, Object> rejectOffer(UUID riderId, UUID offerId, CurrentUser caller) {
        if (!caller.isAdmin() && !caller.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot reject another rider's offer");
        }
        var metaRows = jdbc.queryForList("SELECT order_id, rider_id FROM dispatch_offers WHERE id = ?", offerId);
        if (metaRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found");
        }
        UUID orderId = (UUID) metaRows.get(0).get("order_id");
        if (!riderId.equals(metaRows.get(0).get("rider_id"))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer belongs to a different rider");
        }

        tx.executeWithoutResult(s -> {
            var orderRows = jdbc.queryForList("SELECT status, rider_id FROM orders WHERE id = ? FOR UPDATE", orderId);
            jdbc.queryForList("SELECT id FROM riders WHERE id = ? FOR UPDATE", riderId);
            int changed = jdbc.update("""
                    UPDATE dispatch_offers SET status = 'REJECTED', responded_at = NOW()
                    WHERE id = ? AND status = 'PENDING'
                    """, offerId);
            if (changed > 0) {
                jdbc.update("""
                        UPDATE riders
                        SET reserved_load = GREATEST(0, reserved_load - 1),
                            recent_rejects = recent_rejects + 1,
                            version = version + 1
                        WHERE id = ?
                        """, riderId);
                if (!orderRows.isEmpty()
                        && "READY".equals(orderRows.get(0).get("status"))
                        && orderRows.get(0).get("rider_id") == null) {
                    jdbc.update("""
                            INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                            VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW())
                            """, orderId);
                }
            }
        });
        activityTracker.touch();
        return Map.of("status", "REJECTED", "offer_id", offerId, "order_id", orderId);
    }

    public boolean expireOfferIfDue(UUID offerId) {
        var metaRows = jdbc.queryForList("SELECT order_id, rider_id FROM dispatch_offers WHERE id = ?", offerId);
        if (metaRows.isEmpty()) return false;
        UUID orderId = (UUID) metaRows.get(0).get("order_id");
        UUID riderId = (UUID) metaRows.get(0).get("rider_id");

        Boolean expired = tx.execute(s -> {
            var orderRows = jdbc.queryForList("SELECT status, rider_id FROM orders WHERE id = ? FOR UPDATE", orderId);
            jdbc.queryForList("SELECT id FROM riders WHERE id = ? FOR UPDATE", riderId);
            int changed = jdbc.update("""
                    UPDATE dispatch_offers SET status = 'EXPIRED', responded_at = NOW()
                    WHERE id = ? AND status = 'PENDING' AND expires_at <= NOW()
                    """, offerId);
            if (changed == 0) return false;

            jdbc.update("""
                    UPDATE riders SET reserved_load = GREATEST(0, reserved_load - 1), version = version + 1
                    WHERE id = ?
                    """, riderId);
            if (!orderRows.isEmpty()
                    && "READY".equals(orderRows.get(0).get("status"))
                    && orderRows.get(0).get("rider_id") == null) {
                jdbc.update("""
                        INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                        VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW())
                        """, orderId);
            }
            jdbc.update("""
                    INSERT INTO order_events (order_id, event_type, actor_role, detail)
                    VALUES (?, 'OFFER_EXPIRED', 'SYSTEM', ?::jsonb)
                    """, orderId, "{\"offer_id\":\"" + offerId + "\",\"rider_id\":\"" + riderId + "\"}");
            return true;
        });

        if (Boolean.TRUE.equals(expired)) {
            activityTracker.touch();
            trackingHub.publish(orderId, "offer.expired", Map.of("order_id", orderId, "offer_id", offerId));
            return true;
        }
        return false;
    }

    private Optional<ScoredCandidate> findBestCandidate(double pLat, double pLng,
                                                        double dLat, double dLng,
                                                        double surgeMult,
                                                        Set<UUID> excluded,
                                                        int[] radii) {
        for (int radiusM : radii) {
            List<RiderLocationService.GeoCandidate> nearby = locationService.findNearbyInRedis(pLat, pLng, radiusM, 40);

            // Fallback to Postgres if Redis GEO is empty/unavailable (degraded-mode resilience!)
            if (nearby.isEmpty()) {
                double deg = radiusM / 111_000.0;
                var pgRows = jdbc.queryForList("""
                        SELECT id, last_lat, last_lng FROM riders
                        WHERE is_online = TRUE
                          AND last_seen_at >= NOW() - (? || ' seconds')::interval
                          AND active_load + reserved_load < capacity
                          AND last_lat BETWEEN ? AND ?
                          AND last_lng BETWEEN ? AND ?
                        LIMIT 40
                        """,
                        String.valueOf(props.riderOfflineSeconds()),
                        pLat - deg, pLat + deg, pLng - deg, pLng + deg);
                List<RiderLocationService.GeoCandidate> pgList = new ArrayList<>();
                for (var r : pgRows) {
                    double rLat = ((Number) r.get("last_lat")).doubleValue();
                    double rLng = ((Number) r.get("last_lng")).doubleValue();
                    double dist = GeoUtils.haversineMeters(pLat, pLng, rLat, rLng);
                    if (dist <= radiusM) {
                        pgList.add(new RiderLocationService.GeoCandidate((UUID) r.get("id"), dist));
                    }
                }
                pgList.sort(Comparator.comparingDouble(RiderLocationService.GeoCandidate::distanceM));
                nearby = pgList;
            }

            // Single batched DB lookup for all candidate riders (eliminates N+1 queries during dispatch bursts!)
            List<UUID> candidateIds = nearby.stream()
                    .map(RiderLocationService.GeoCandidate::riderId)
                    .filter(id -> !excluded.contains(id))
                    .toList();
            if (candidateIds.isEmpty()) continue;

            String placeholders = String.join(",", java.util.Collections.nCopies(candidateIds.size(), "?"));
            Object[] params = new Object[candidateIds.size() + 1];
            params[0] = String.valueOf(props.riderOfflineSeconds());
            for (int i = 0; i < candidateIds.size(); i++) {
                params[i + 1] = candidateIds.get(i);
            }
            var riderRows = jdbc.queryForList(
                    "SELECT id, capacity, active_load, reserved_load, is_online, recent_rejects, " +
                            "avg_speed_mps, last_assigned_at, " +
                            "(last_seen_at >= NOW() - (? || ' seconds')::interval) AS fresh " +
                            "FROM riders WHERE id IN (" + placeholders + ")",
                    params);
            Map<UUID, Map<String, Object>> riderMap = new LinkedHashMap<>();
            for (var rr : riderRows) {
                riderMap.put((UUID) rr.get("id"), rr);
            }

            List<ScoredCandidate> scored = new ArrayList<>();
            for (var c : nearby) {
                if (excluded.contains(c.riderId())) continue;
                var r = riderMap.get(c.riderId());
                if (r == null) continue;
                if (!Boolean.TRUE.equals(r.get("is_online")) || !Boolean.TRUE.equals(r.get("fresh"))) continue;
                int cap = ((Number) r.get("capacity")).intValue();
                int active = ((Number) r.get("active_load")).intValue();
                int reserved = ((Number) r.get("reserved_load")).intValue();
                if (active + reserved >= cap) continue;

                int rejects = ((Number) r.get("recent_rejects")).intValue();
                double speed = ((Number) r.get("avg_speed_mps")).doubleValue();
                long idleSec = 300;
                if (r.get("last_assigned_at") instanceof Timestamp ts) {
                    idleSec = Math.max(0, Instant.now().getEpochSecond() - ts.toInstant().getEpochSecond());
                }

                UUID batchWith = null;
                double batchAdjust = 0.0;
                if (active > 0 && cap >= 2) {
                    var match = batchingService.checkCompatible(c.riderId(), pLat, pLng, dLat, dLng, speed);
                    if (match.isPresent()) {
                        batchWith = match.get().existingOrderId();
                        batchAdjust = -120.0 + (match.get().detourMeters() / 10.0); // Favor tight route batch!
                    } else {
                        // Prefer free riders when existing route doesn't batch cleanly
                        batchAdjust = 180.0;
                    }
                }

                double score = surgeService.scoreCandidate(c.distanceM(), surgeMult, active, rejects, idleSec) + batchAdjust;
                scored.add(new ScoredCandidate(c.riderId(), c.distanceM(), score, batchWith, radiusM));
            }

            if (!scored.isEmpty()) {
                scored.sort(Comparator.comparingDouble(ScoredCandidate::score));
                return Optional.of(scored.get(0));
            }
        }
        return Optional.empty();
    }

    private int[] buildRadiusSchedule(int initialRadius, int maxRadius) {
        List<Integer> list = new ArrayList<>();
        int[] base = {initialRadius, 6000, 10000, maxRadius};
        for (int r : base) {
            if (r <= maxRadius && (list.isEmpty() || r > list.get(list.size() - 1))) {
                list.add(r);
            }
        }
        if (list.isEmpty()) list.add(maxRadius);
        return list.stream().mapToInt(Integer::intValue).toArray();
    }
}
