package com.tomato.live.ops;

import com.tomato.live.auth.Role;
import com.tomato.live.auth.SecurityUtils;
import com.tomato.live.dispatch.SurgeService;
import com.tomato.live.support.DelayClassifier;
import com.tomato.live.tracking.TrackingHub;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@Tag(name = "Ops & Health")
public class OpsController {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final SurgeService surgeService;
    private final DelayClassifier delayClassifier;
    private final TrackingHub trackingHub;

    public OpsController(JdbcTemplate jdbc,
                         StringRedisTemplate redis,
                         SurgeService surgeService,
                         DelayClassifier delayClassifier,
                         TrackingHub trackingHub) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.surgeService = surgeService;
        this.delayClassifier = delayClassifier;
        this.trackingHub = trackingHub;
    }

    @GetMapping("/")
    @SecurityRequirements
    public Map<String, Object> root() {
        return Map.of(
                "service", "tomato-live",
                "status", "running",
                "docs", "/docs",
                "health", "/health"
        );
    }

    @GetMapping("/health")
    @SecurityRequirements
    @Operation(summary = "Lightweight liveness probe (does not wake Neon Postgres)")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "sse_connections", trackingHub.activeConnectionCount());
    }

    @GetMapping("/ready")
    @SecurityRequirements
    @Operation(summary = "Readiness probe checking PostgreSQL and Redis connectivity")
    public ResponseEntity<Map<String, Object>> ready() {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean pgOk = false;
        boolean redisOk = false;
        try {
            Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
            pgOk = Integer.valueOf(1).equals(one);
        } catch (Exception ex) {
            out.put("postgres_error", ex.getMessage());
        }
        try {
            String pong = redis.getConnectionFactory().getConnection().ping();
            redisOk = "PONG".equalsIgnoreCase(pong);
        } catch (Exception ex) {
            Throwable root = ex;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            out.put("redis_error", root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        out.put("postgres", pgOk ? "ok" : "down");
        out.put("redis", redisOk ? "ok" : "down");
        out.put("status", (pgOk && redisOk) ? "ready" : "degraded");
        return ResponseEntity.status(pgOk ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(out);
    }

    @GetMapping("/api/ops/surge")
    @SecurityRequirements
    @Operation(summary = "Inspect live surge multiplier near a lat/lng coordinate")
    public Map<String, Object> surge(@RequestParam(defaultValue = "12.9716") double lat,
                                     @RequestParam(defaultValue = "77.5946") double lng) {
        var s = surgeService.getSurgeSnapshot(lat, lng);
        return Map.of(
                "lat", lat,
                "lng", lng,
                "surge_multiplier", s.multiplier(),
                "demand_unassigned_orders", s.demand(),
                "supply_free_slots", s.supply(),
                "recommended_initial_radius_m", s.recommendedInitialRadiusM()
        );
    }

    @GetMapping("/api/ops/delays")
    @Operation(summary = "Classify delay reasons across recent orders (admin)")
    public Map<String, Object> delays() {
        SecurityUtils.requireRole(Role.ADMIN);
        return delayClassifier.summarizeRecentDelays();
    }

    @GetMapping("/api/ops/metrics")
    @Operation(summary = "Check live dispatch concurrency invariants and queue metrics (admin)")
    public Map<String, Object> metrics() {
        SecurityUtils.requireRole(Role.ADMIN);
        Integer doubleAssigned = jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT order_id FROM dispatch_offers WHERE status = 'ACCEPTED'
                    GROUP BY order_id HAVING COUNT(*) > 1
                ) t
                """, Integer.class);
        Integer overCapacity = jdbc.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE active_load > capacity OR active_load + reserved_load > capacity",
                Integer.class);
        Integer reservedMismatch = jdbc.queryForObject("""
                SELECT COUNT(*) FROM riders r
                WHERE r.reserved_load != (
                    SELECT COUNT(*) FROM dispatch_offers o WHERE o.rider_id = r.id AND o.status = 'PENDING'
                )
                """, Integer.class);
        Integer pendingJobs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dispatch_jobs WHERE status = 'PENDING'", Integer.class);
        Integer pendingOffers = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE status = 'PENDING' AND expires_at > NOW()", Integer.class);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("double_assignments", doubleAssigned);
        out.put("over_capacity_riders", overCapacity);
        out.put("reserved_load_mismatches", reservedMismatch);
        out.put("pending_dispatch_jobs", pendingJobs);
        out.put("active_pending_offers", pendingOffers);
        out.put("active_sse_connections", trackingHub.activeConnectionCount());
        return out;
    }
}
