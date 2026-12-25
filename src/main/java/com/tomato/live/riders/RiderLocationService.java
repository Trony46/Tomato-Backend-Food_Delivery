package com.tomato.live.riders;

import com.tomato.live.common.ActivityTracker;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.tracking.TrackingHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-frequency rider location ingestion (pings every 5s).
 * HOT PATH: single pipelined Redis write (GEOADD + HSET + ZADD heartbeat + SET EX 60).
 * COLD PATH: throttled Postgres snapshot update (every 15s or >30m movement) so PG never bottlenecks!
 * OFFLINE DETECTION: 60s silence -> atomic Lua eviction from GEO + DB is_online=FALSE.
 */
@Service
public class RiderLocationService {
    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);
    public static final String GEO_KEY = "riders:geo";
    public static final String HEARTBEAT_KEY = "riders:heartbeat";
    public static final String META_PREFIX = "rider:meta:";
    public static final String ALIVE_PREFIX = "rider:alive:";

    private static final long PG_FLUSH_INTERVAL_MS = 15_000L;
    private static final double PG_FLUSH_MOVE_M = 30.0;

    private final StringRedisTemplate redis;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> evictScript;
    private final JdbcTemplate jdbc;
    private final TrackingHub trackingHub;
    private final ActivityTracker activityTracker;
    private final AppProperties props;

    // Lightweight per-rider throttle cache for Postgres cold-path writes
    private final ConcurrentHashMap<UUID, FlushState> lastFlushed = new ConcurrentHashMap<>();

    private record FlushState(double lat, double lng, long ms, double emaSpeed) {}

    public record RiderPosition(double lat, double lng, long lastSeenMs, double speedMps, boolean alive) {}
    public record GeoCandidate(UUID riderId, double distanceM) {}

    @SuppressWarnings("rawtypes")
    public RiderLocationService(StringRedisTemplate redis,
                                DefaultRedisScript<List> evictStaleRidersScript,
                                JdbcTemplate jdbc,
                                TrackingHub trackingHub,
                                ActivityTracker activityTracker,
                                AppProperties props) {
        this.redis = redis;
        this.evictScript = evictStaleRidersScript;
        this.jdbc = jdbc;
        this.trackingHub = trackingHub;
        this.activityTracker = activityTracker;
        this.props = props;
    }

    public Map<String, Object> recordPing(UUID riderId, double lat, double lng, Double speedMps, Double heading) {
        activityTracker.touch();
        long nowMs = System.currentTimeMillis();
        FlushState prev = lastFlushed.get(riderId);

        double estimatedSpeed = estimateSpeed(prev, lat, lng, nowMs, speedMps);

        // 1. HOT PATH: Redis pipeline (1 network round trip!)
        writeToRedisPipeline(riderId, lat, lng, nowMs, estimatedSpeed, heading);

        // 2. COLD PATH: Throttled Postgres snapshot write (prevents row-lock/WAL churn at 1,000+ writes/s)
        boolean shouldFlushDb = prev == null
                || (nowMs - prev.ms()) >= PG_FLUSH_INTERVAL_MS
                || GeoUtils.haversineMeters(prev.lat(), prev.lng(), lat, lng) >= PG_FLUSH_MOVE_M;
        if (shouldFlushDb) {
            jdbc.update("""
                    UPDATE riders
                    SET is_online = TRUE,
                        last_lat = ?,
                        last_lng = ?,
                        last_seen_at = NOW(),
                        avg_speed_mps = ?
                    WHERE id = ?
                    """, lat, lng, estimatedSpeed, riderId);
            lastFlushed.put(riderId, new FlushState(lat, lng, nowMs, estimatedSpeed));
        }

        // 3. Recompute ETA & stream live location for any active order assigned to this rider
        int updatedOrders = updateActiveOrderTracking(riderId, lat, lng, estimatedSpeed);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("rider_id", riderId);
        resp.put("lat", lat);
        resp.put("lng", lng);
        resp.put("online", true);
        resp.put("speed_mps", Math.round(estimatedSpeed * 100.0) / 100.0);
        resp.put("active_orders_updated", updatedOrders);
        resp.put("recorded_at", Instant.ofEpochMilli(nowMs));
        return resp;
    }

    public void seedRiderInRedis(UUID riderId, double lat, double lng, double speedMps) {
        activityTracker.touch();
        long nowMs = System.currentTimeMillis();
        writeToRedisPipeline(riderId, lat, lng, nowMs, GeoUtils.clampSpeed(speedMps), null);
        lastFlushed.put(riderId, new FlushState(lat, lng, nowMs, GeoUtils.clampSpeed(speedMps)));
    }

    public record SeededRider(UUID id, double lat, double lng, double speedMps) {}

    /**
     * Seeds many riders (e.g. 100 from eval hook) into Redis in ONE single pipelined round trip
     * instead of N sequential network calls.
     */
    public void seedRidersBatchInRedis(List<SeededRider> riders) {
        if (riders == null || riders.isEmpty()) return;
        activityTracker.touch();
        long nowMs = System.currentTimeMillis();
        long ttlSec = props.riderOfflineSeconds();
        byte[] geoKeyB = GEO_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] hbKeyB = HEARTBEAT_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] oneB = "1".getBytes(StandardCharsets.UTF_8);
        byte[] tsB = String.valueOf(nowMs).getBytes(StandardCharsets.UTF_8);

        try {
            redis.executePipelined((RedisCallback<Object>) conn -> {
                for (SeededRider sr : riders) {
                    String id = sr.id().toString();
                    byte[] idB = id.getBytes(StandardCharsets.UTF_8);
                    byte[] metaKeyB = (META_PREFIX + id).getBytes(StandardCharsets.UTF_8);
                    byte[] aliveKeyB = (ALIVE_PREFIX + id).getBytes(StandardCharsets.UTF_8);
                    double spd = GeoUtils.clampSpeed(sr.speedMps());

                    conn.geoCommands().geoAdd(geoKeyB, new Point(sr.lng(), sr.lat()), idB);
                    conn.zSetCommands().zAdd(hbKeyB, nowMs, idB);

                    Map<byte[], byte[]> fields = new LinkedHashMap<>();
                    fields.put("lat".getBytes(StandardCharsets.UTF_8), String.valueOf(sr.lat()).getBytes(StandardCharsets.UTF_8));
                    fields.put("lng".getBytes(StandardCharsets.UTF_8), String.valueOf(sr.lng()).getBytes(StandardCharsets.UTF_8));
                    fields.put("ts".getBytes(StandardCharsets.UTF_8), tsB);
                    fields.put("speed".getBytes(StandardCharsets.UTF_8), String.valueOf(spd).getBytes(StandardCharsets.UTF_8));
                    fields.put("online".getBytes(StandardCharsets.UTF_8), oneB);
                    conn.hashCommands().hMSet(metaKeyB, fields);
                    conn.keyCommands().pExpire(metaKeyB, ttlSec * 2000L);
                    conn.stringCommands().setEx(aliveKeyB, ttlSec, oneB);
                }
                return null;
            });
            for (SeededRider sr : riders) {
                lastFlushed.put(sr.id(), new FlushState(sr.lat(), sr.lng(), nowMs, GeoUtils.clampSpeed(sr.speedMps())));
            }
        } catch (Exception ex) {
            log.warn("Redis batch rider seed failed for {} riders: {}", riders.size(), ex.getMessage());
        }
    }

    public void setManualOnlineStatus(UUID riderId, boolean online) {
        if (online) {
            activityTracker.touch();
            jdbc.update("UPDATE riders SET is_online = TRUE, last_seen_at = NOW() WHERE id = ?", riderId);
            var rows = jdbc.queryForList("SELECT last_lat, last_lng, avg_speed_mps FROM riders WHERE id = ?", riderId);
            if (!rows.isEmpty() && rows.get(0).get("last_lat") != null) {
                double lat = ((Number) rows.get(0).get("last_lat")).doubleValue();
                double lng = ((Number) rows.get(0).get("last_lng")).doubleValue();
                double spd = ((Number) rows.get(0).get("avg_speed_mps")).doubleValue();
                writeToRedisPipeline(riderId, lat, lng, System.currentTimeMillis(), spd, null);
            }
        } else {
            jdbc.update("UPDATE riders SET is_online = FALSE WHERE id = ?", riderId);
            try {
                redis.opsForGeo().remove(GEO_KEY, riderId.toString());
                redis.opsForZSet().remove(HEARTBEAT_KEY, riderId.toString());
                redis.delete(ALIVE_PREFIX + riderId);
                redis.opsForHash().put(META_PREFIX + riderId, "online", "0");
            } catch (Exception ex) {
                log.warn("Redis offline removal failed for {}: {}", riderId, ex.getMessage());
            }
            lastFlushed.remove(riderId);
        }
    }

    public Optional<RiderPosition> getLivePosition(UUID riderId) {
        long offlineMs = props.riderOfflineSeconds() * 1000L;
        long nowMs = System.currentTimeMillis();
        try {
            Map<Object, Object> meta = redis.opsForHash().entries(META_PREFIX + riderId);
            if (meta != null && meta.containsKey("lat") && meta.containsKey("lng")) {
                double lat = Double.parseDouble(meta.get("lat").toString());
                double lng = Double.parseDouble(meta.get("lng").toString());
                long ts = meta.containsKey("ts") ? Long.parseLong(meta.get("ts").toString()) : 0L;
                double spd = meta.containsKey("speed")
                        ? Double.parseDouble(meta.get("speed").toString()) : GeoUtils.DEFAULT_SPEED_MPS;
                boolean onlineFlag = "1".equals(String.valueOf(meta.get("online")));
                boolean alive = onlineFlag && (nowMs - ts) <= offlineMs;
                return Optional.of(new RiderPosition(lat, lng, ts, spd, alive));
            }
        } catch (Exception ex) {
            log.debug("Redis read fallback for rider {}: {}", riderId, ex.getMessage());
        }

        // Fallback to Postgres snapshot if Redis has no key
        var rows = jdbc.queryForList("""
                SELECT last_lat, last_lng, avg_speed_mps, is_online,
                       EXTRACT(EPOCH FROM last_seen_at) * 1000 AS ts_ms
                FROM riders WHERE id = ?
                """, riderId);
        if (rows.isEmpty() || rows.get(0).get("last_lat") == null) {
            return Optional.empty();
        }
        var row = rows.get(0);
        double lat = ((Number) row.get("last_lat")).doubleValue();
        double lng = ((Number) row.get("last_lng")).doubleValue();
        double spd = ((Number) row.get("avg_speed_mps")).doubleValue();
        long ts = row.get("ts_ms") != null ? ((Number) row.get("ts_ms")).longValue() : 0L;
        boolean online = Boolean.TRUE.equals(row.get("is_online"));
        boolean alive = online && (nowMs - ts) <= offlineMs;
        return Optional.of(new RiderPosition(lat, lng, ts, spd, alive));
    }

    /**
     * Queries Redis GEO for nearest riders within radiusM (ordered ASC by distance).
     * Filters out silent riders (>60s) immediately at query time as well!
     */
    public List<GeoCandidate> findNearbyInRedis(double lat, double lng, int radiusM, int count) {
        try {
            Circle circle = new Circle(new Point(lng, lat),
                    new Distance(radiusM, RedisGeoCommands.DistanceUnit.METERS));
            var args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                    .includeDistance()
                    .sortAscending()
                    .limit(count);
            GeoResults<RedisGeoCommands.GeoLocation<String>> results =
                    redis.opsForGeo().radius(GEO_KEY, circle, args);
            if (results == null) return List.of();

            List<UUID> parsedIds = new ArrayList<>();
            List<Double> dists = new ArrayList<>();
            List<String> aliveKeys = new ArrayList<>();
            for (var r : results) {
                String member = r.getContent().getName();
                try {
                    parsedIds.add(UUID.fromString(member));
                    dists.add(r.getDistance().getValue());
                    aliveKeys.add(ALIVE_PREFIX + member);
                } catch (IllegalArgumentException ignored) {}
            }
            if (aliveKeys.isEmpty()) return List.of();

            // Single MGET round trip (instead of N round trips) to check 60s liveness TTL
            List<String> aliveVals = redis.opsForValue().multiGet(aliveKeys);
            List<GeoCandidate> list = new ArrayList<>();
            for (int i = 0; i < parsedIds.size(); i++) {
                if (aliveVals != null && i < aliveVals.size() && aliveVals.get(i) != null) {
                    list.add(new GeoCandidate(parsedIds.get(i), dists.get(i)));
                }
            }
            return list;
        } catch (Exception ex) {
            log.warn("Redis GEO lookup failed (falling back to Postgres): {}", ex.getMessage());
            return List.of();
        }
    }

    private void writeToRedisPipeline(UUID riderId, double lat, double lng, long nowMs, double speedMps, Double heading) {
        String id = riderId.toString();
        String metaKey = META_PREFIX + id;
        String aliveKey = ALIVE_PREFIX + id;
        long ttlSec = props.riderOfflineSeconds();

        try {
            redis.executePipelined((RedisCallback<Object>) conn -> {
                byte[] geoKeyB = GEO_KEY.getBytes(StandardCharsets.UTF_8);
                byte[] hbKeyB = HEARTBEAT_KEY.getBytes(StandardCharsets.UTF_8);
                byte[] metaKeyB = metaKey.getBytes(StandardCharsets.UTF_8);
                byte[] aliveKeyB = aliveKey.getBytes(StandardCharsets.UTF_8);
                byte[] idB = id.getBytes(StandardCharsets.UTF_8);

                conn.geoCommands().geoAdd(geoKeyB, new Point(lng, lat), idB);
                conn.zSetCommands().zAdd(hbKeyB, nowMs, idB);

                Map<byte[], byte[]> fields = new LinkedHashMap<>();
                fields.put("lat".getBytes(StandardCharsets.UTF_8), String.valueOf(lat).getBytes(StandardCharsets.UTF_8));
                fields.put("lng".getBytes(StandardCharsets.UTF_8), String.valueOf(lng).getBytes(StandardCharsets.UTF_8));
                fields.put("ts".getBytes(StandardCharsets.UTF_8), String.valueOf(nowMs).getBytes(StandardCharsets.UTF_8));
                fields.put("speed".getBytes(StandardCharsets.UTF_8), String.valueOf(speedMps).getBytes(StandardCharsets.UTF_8));
                fields.put("online".getBytes(StandardCharsets.UTF_8), "1".getBytes(StandardCharsets.UTF_8));
                if (heading != null) {
                    fields.put("heading".getBytes(StandardCharsets.UTF_8), String.valueOf(heading).getBytes(StandardCharsets.UTF_8));
                }
                conn.hashCommands().hMSet(metaKeyB, fields);
                conn.keyCommands().pExpire(metaKeyB, ttlSec * 2000L);
                conn.stringCommands().setEx(aliveKeyB, ttlSec, "1".getBytes(StandardCharsets.UTF_8));
                return null;
            });
        } catch (Exception ex) {
            log.warn("Redis location pipeline failed for rider {}: {}", riderId, ex.getMessage());
        }
    }

    private double estimateSpeed(FlushState prev, double lat, double lng, long nowMs, Double reportedSpeed) {
        double sample;
        if (reportedSpeed != null && reportedSpeed > 0.5) {
            sample = GeoUtils.clampSpeed(reportedSpeed);
        } else if (prev != null && (nowMs - prev.ms()) >= 1000L) {
            double movedM = GeoUtils.haversineMeters(prev.lat(), prev.lng(), lat, lng);
            double dtSec = (nowMs - prev.ms()) / 1000.0;
            sample = GeoUtils.clampSpeed(movedM / dtSec);
        } else {
            return prev != null ? prev.emaSpeed() : GeoUtils.DEFAULT_SPEED_MPS;
        }
        double prior = prev != null ? prev.emaSpeed() : sample;
        // Exponential moving average smooths noisy GPS spikes
        return GeoUtils.clampSpeed(0.35 * sample + 0.65 * prior);
    }

    private int updateActiveOrderTracking(UUID riderId, double lat, double lng, double speedMps) {
        var activeOrders = jdbc.queryForList("""
                SELECT id, status, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, surge_multiplier
                FROM orders
                WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')
                """, riderId);
        if (activeOrders.isEmpty()) {
            return 0;
        }
        for (var row : activeOrders) {
            UUID orderId = (UUID) row.get("id");
            String status = (String) row.get("status");
            double pLat = ((Number) row.get("pickup_lat")).doubleValue();
            double pLng = ((Number) row.get("pickup_lng")).doubleValue();
            double dLat = ((Number) row.get("dropoff_lat")).doubleValue();
            double dLng = ((Number) row.get("dropoff_lng")).doubleValue();
            double surge = ((Number) row.get("surge_multiplier")).doubleValue();

            int etaSec = GeoUtils.estimateEtaSeconds(status, lat, lng, pLat, pLng, dLat, dLng, speedMps, surge);
            int distM = GeoUtils.remainingDistanceMeters(status, lat, lng, pLat, pLng, dLat, dLng);

            jdbc.update("UPDATE orders SET eta_seconds = ?, distance_m = ?, updated_at = NOW() WHERE id = ?",
                    etaSec, distM, orderId);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("order_id", orderId);
            payload.put("rider_id", riderId);
            payload.put("status", status);
            payload.put("lat", lat);
            payload.put("lng", lng);
            payload.put("speed_mps", Math.round(speedMps * 100.0) / 100.0);
            payload.put("distance_remaining_m", distM);
            payload.put("eta_seconds", etaSec);
            payload.put("eta_minutes", Math.round((etaSec / 60.0) * 10.0) / 10.0);
            trackingHub.publish(orderId, "location.updated", payload);
        }
        return activeOrders.size();
    }

    /**
     * Marks riders silent for >= 60s offline using atomic Lua script (no race with fresh pings).
     * Gated by ActivityTracker so idle deployments burn ZERO Upstash/Neon quota.
     */
    @Scheduled(fixedDelay = 5_000L)
    public void evictSilentRiders() {
        if (!activityTracker.shouldRunReaper()) {
            return;
        }
        long cutoffMs = System.currentTimeMillis() - (props.riderOfflineSeconds() * 1000L);
        try {
            @SuppressWarnings("unchecked")
            List<String> evicted = (List<String>) redis.execute(
                    evictScript,
                    List.of(HEARTBEAT_KEY, GEO_KEY, META_PREFIX),
                    String.valueOf(cutoffMs),
                    "200"
            );
            if (evicted != null && !evicted.isEmpty()) {
                for (String riderStr : evicted) {
                    try {
                        UUID id = UUID.fromString(riderStr);
                        jdbc.update("UPDATE riders SET is_online = FALSE WHERE id = ?", id);
                        lastFlushed.remove(id);
                    } catch (IllegalArgumentException ignored) {}
                }
                log.info("Offline reaper evicted {} silent rider(s) (> {}s)", evicted.size(), props.riderOfflineSeconds());
            }
        } catch (Exception ex) {
            log.debug("Redis offline reaper skipped: {}", ex.getMessage());
        }

        // Also keep DB consistent even if Redis was flushed/restarted
        try {
            jdbc.update("""
                    UPDATE riders SET is_online = FALSE
                    WHERE is_online = TRUE
                      AND last_seen_at < NOW() - (? || ' seconds')::interval
                    """, String.valueOf(props.riderOfflineSeconds()));
        } catch (Exception ex) {
            log.debug("DB offline sync skipped: {}", ex.getMessage());
        }
    }
}
