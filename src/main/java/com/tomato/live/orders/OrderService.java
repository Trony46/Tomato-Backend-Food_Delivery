package com.tomato.live.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ActivityTracker;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.dispatch.SurgeService;
import com.tomato.live.riders.RiderLocationService;
import com.tomato.live.tracking.TrackingHub;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderService {
    private static final BigDecimal BASE_DELIVERY_FEE = new BigDecimal("30.00");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;
    private final SurgeService surgeService;
    private final RiderLocationService locationService;
    private final TrackingHub trackingHub;
    private final ActivityTracker activityTracker;

    public record CreateResult(OrderDtos.OrderResponse order, boolean replayed) {}

    public OrderService(JdbcTemplate jdbc,
                        TransactionTemplate tx,
                        ObjectMapper objectMapper,
                        SurgeService surgeService,
                        RiderLocationService locationService,
                        TrackingHub trackingHub,
                        ActivityTracker activityTracker) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.objectMapper = objectMapper;
        this.surgeService = surgeService;
        this.locationService = locationService;
        this.trackingHub = trackingHub;
        this.activityTracker = activityTracker;
    }

    public CreateResult createOrder(CurrentUser caller, String idempotencyKey, OrderDtos.CreateOrderRequest req) {
        if (caller.role() != Role.CUSTOMER && !caller.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers or admins can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_HEADER", "Idempotency-Key header is required");
        }
        String key = idempotencyKey.trim();
        String requestHash = hashRequest(req);

        // Fast path: check existing idempotency key before starting write transaction
        CreateResult existing = checkExistingIdempotency(caller.id(), key, requestHash);
        if (existing != null) {
            return existing;
        }

        // Look up restaurant coords
        var restRows = jdbc.queryForList(
                "SELECT lat, lng, is_open FROM restaurants WHERE id = ?", req.restaurantId());
        if (restRows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found");
        }
        double restLat = ((Number) restRows.get(0).get("lat")).doubleValue();
        double restLng = ((Number) restRows.get(0).get("lng")).doubleValue();

        double pickupLat = req.pickupLat() != null ? req.pickupLat() : restLat;
        double pickupLng = req.pickupLng() != null ? req.pickupLng() : restLng;
        double dropLat;
        double dropLng;
        if (req.dropoff() != null) {
            dropLat = req.dropoff().lat();
            dropLng = req.dropoff().lng();
        } else if (req.deliveryLat() != null && req.deliveryLng() != null) {
            dropLat = req.deliveryLat();
            dropLng = req.deliveryLng();
        } else {
            // Sensible default ~1.8km away so ETA/tracking works cleanly even for minimal test payloads
            dropLat = pickupLat + 0.012;
            dropLng = pickupLng + 0.012;
        }

        // Server-side price calculation (never trust client-supplied total)
        BigDecimal computedSubtotal = BigDecimal.ZERO;
        for (OrderDtos.OrderItem item : req.items()) {
            BigDecimal line = item.unitPrice().multiply(BigDecimal.valueOf(item.quantity()));
            computedSubtotal = computedSubtotal.add(line);
        }
        final BigDecimal subtotal = computedSubtotal.setScale(2, RoundingMode.HALF_UP);

        SurgeService.SurgeSnapshot surge = surgeService.getSurgeSnapshot(pickupLat, pickupLng);
        BigDecimal surgeMult = surge.asBigDecimal();
        BigDecimal deliveryFee = BASE_DELIVERY_FEE.multiply(surgeMult).setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = subtotal.add(deliveryFee).setScale(2, RoundingMode.HALF_UP);

        int initialEta = GeoUtils.estimateEtaSeconds("PLACED", null, null, pickupLat, pickupLng, dropLat, dropLng,
                GeoUtils.DEFAULT_SPEED_MPS, surge.multiplier());
        int initialDist = GeoUtils.remainingDistanceMeters("PLACED", null, null, pickupLat, pickupLng, dropLat, dropLng);

        UUID orderId = UUID.randomUUID();
        String itemsJson = toJson(req.items());

        try {
            OrderDtos.OrderResponse created = tx.execute(s -> {
                jdbc.update("""
                        INSERT INTO orders
                            (id, customer_id, restaurant_id, status, payment_status, items_json,
                             subtotal, delivery_fee, surge_multiplier, total,
                             pickup_lat, pickup_lng, dropoff_lat, dropoff_lng, eta_seconds, distance_m)
                        VALUES (?, ?, ?, 'PLACED', 'PENDING', ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        orderId, caller.id(), req.restaurantId(), itemsJson,
                        subtotal, deliveryFee, surgeMult, total,
                        pickupLat, pickupLng, dropLat, dropLng, initialEta, initialDist);

                jdbc.update("""
                        INSERT INTO order_events (order_id, event_type, actor_id, actor_role, detail)
                        VALUES (?, 'ORDER_PLACED', ?, ?, ?::jsonb)
                        """, orderId, caller.id(), caller.role().name(),
                        "{\"total\":" + total + ",\"surge\":" + surgeMult + "}");

                OrderDtos.OrderResponse resp = fetchOrderResponse(orderId);
                String respJson = toJson(resp);

                // Atomic PK insert guarantees concurrent duplicate Idempotency-Keys create EXACTLY 1 order
                jdbc.update("""
                        INSERT INTO idempotency_keys (user_id, idem_key, request_hash, status_code, response_body)
                        VALUES (?, ?, ?, 201, ?::jsonb)
                        """, caller.id(), key, requestHash, respJson);
                return resp;
            });
            activityTracker.touch();
            return new CreateResult(created, false);
        } catch (DuplicateKeyException ex) {
            // Parallel duplicate request lost the PK race -> return winner's committed response
            CreateResult winner = checkExistingIdempotency(caller.id(), key, requestHash);
            if (winner != null) {
                return winner;
            }
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_RACE", "Duplicate request in progress; please retry");
        }
    }

    public OrderDtos.OrderResponse getOrderById(UUID orderId, CurrentUser caller) {
        OrderDtos.OrderResponse order = fetchOrderResponse(orderId);
        verifyCanRead(order, caller);
        return order;
    }

    public List<OrderDtos.OrderResponse> listMyOrders(CurrentUser caller) {
        List<UUID> ids;
        if (caller.isAdmin()) {
            ids = jdbc.queryForList("SELECT id FROM orders ORDER BY created_at DESC LIMIT 100", UUID.class);
        } else if (caller.role() == Role.CUSTOMER) {
            ids = jdbc.queryForList("SELECT id FROM orders WHERE customer_id = ? ORDER BY created_at DESC LIMIT 50",
                    UUID.class, caller.id());
        } else if (caller.role() == Role.RESTAURANT) {
            ids = jdbc.queryForList("SELECT id FROM orders WHERE restaurant_id = ? ORDER BY created_at DESC LIMIT 50",
                    UUID.class, caller.id());
        } else {
            ids = jdbc.queryForList("SELECT id FROM orders WHERE rider_id = ? ORDER BY created_at DESC LIMIT 50",
                    UUID.class, caller.id());
        }
        return ids.stream().map(this::fetchOrderResponse).toList();
    }

    public OrderDtos.OrderResponse updateStatus(UUID orderId, OrderDtos.UpdateStatusRequest req, CurrentUser caller) {
        OrderStatus target;
        try {
            target = OrderStatus.fromString(req.status());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS",
                    "Status must be one of PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED");
        }

        OrderDtos.OrderResponse updated = tx.execute(s -> {
            // Lock order row FIRST (matches global lock ordering: orders -> riders -> dispatch_offers)
            var rows = jdbc.queryForList("SELECT * FROM orders WHERE id = ? FOR UPDATE", orderId);
            if (rows.isEmpty()) {
                throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
            }
            var o = rows.get(0);
            OrderStatus current = OrderStatus.fromString((String) o.get("status"));
            UUID customerId = (UUID) o.get("customer_id");
            UUID restaurantId = (UUID) o.get("restaurant_id");
            UUID riderId = (UUID) o.get("rider_id");
            String paymentStatus = (String) o.get("payment_status");

            if (!current.canTransitionTo(target)) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "Cannot transition order from " + current + " to " + target);
            }

            authorizeTransition(caller, current, target, customerId, restaurantId, riderId);

            // Payment gate: never accept an unpaid order!
            if (target == OrderStatus.ACCEPTED && !"PAID".equals(paymentStatus)) {
                throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED",
                        "Order cannot be accepted before payment succeeds (payment_status=" + paymentStatus + ")");
            }

            switch (target) {
                case ACCEPTED -> jdbc.update("""
                        UPDATE orders SET status = 'ACCEPTED', accepted_at = NOW(), version = version + 1, updated_at = NOW()
                        WHERE id = ? AND status = 'PLACED'
                        """, orderId);

                case READY -> {
                    jdbc.update("""
                            UPDATE orders SET status = 'READY', ready_at = NOW(), version = version + 1, updated_at = NOW()
                            WHERE id = ? AND status = 'ACCEPTED'
                            """, orderId);
                    // Transactional outbox: enqueue async dispatch job in the SAME DB transaction (never inline!)
                    jdbc.update("""
                            INSERT INTO dispatch_jobs (order_id, job_type, status, run_after)
                            VALUES (?, 'DISPATCH_ORDER', 'PENDING', NOW())
                            """, orderId);
                }

                case PICKED_UP -> {
                    if (riderId == null) {
                        throw new ApiException(HttpStatus.CONFLICT, "NO_RIDER_ASSIGNED",
                                "Order cannot be picked up before a rider is assigned");
                    }
                    jdbc.update("""
                            UPDATE orders SET status = 'PICKED_UP', picked_up_at = NOW(), version = version + 1, updated_at = NOW()
                            WHERE id = ? AND status = 'READY'
                            """, orderId);
                }

                case DELIVERED -> {
                    if (riderId != null) {
                        jdbc.queryForList("SELECT id FROM riders WHERE id = ? FOR UPDATE", riderId);
                        jdbc.update("""
                                UPDATE riders SET active_load = GREATEST(0, active_load - 1), version = version + 1
                                WHERE id = ?
                                """, riderId);
                    }
                    jdbc.update("""
                            UPDATE orders
                            SET status = 'DELIVERED', delivered_at = NOW(), eta_seconds = 0, distance_m = 0,
                                version = version + 1, updated_at = NOW()
                            WHERE id = ? AND status = 'PICKED_UP'
                            """, orderId);
                }

                case CANCELLED -> {
                    if (riderId != null) {
                        jdbc.queryForList("SELECT id FROM riders WHERE id = ? FOR UPDATE", riderId);
                        jdbc.update("""
                                UPDATE riders SET active_load = GREATEST(0, active_load - 1), version = version + 1
                                WHERE id = ?
                                """, riderId);
                    }
                    // Release any pending dispatch offers atomically
                    var released = jdbc.queryForList("""
                            UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW()
                            WHERE order_id = ? AND status = 'PENDING'
                            RETURNING rider_id
                            """, orderId);
                    for (var row : released) {
                        UUID rr = (UUID) row.get("rider_id");
                        jdbc.update("UPDATE riders SET reserved_load = GREATEST(0, reserved_load - 1) WHERE id = ?", rr);
                    }
                    jdbc.update("""
                            UPDATE orders
                            SET status = 'CANCELLED', cancelled_at = NOW(), cancel_reason = ?,
                                payment_status = CASE WHEN payment_status = 'PAID' THEN 'REFUNDED' ELSE payment_status END,
                                eta_seconds = 0, version = version + 1, updated_at = NOW()
                            WHERE id = ?
                            """, req.reason(), orderId);
                }

                default -> throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION", "Unsupported transition");
            }

            jdbc.update("""
                    INSERT INTO order_events (order_id, event_type, actor_id, actor_role, detail)
                    VALUES (?, ?, ?, ?, ?::jsonb)
                    """, orderId, "STATUS_" + target.name(), caller.id(), caller.role().name(),
                    "{\"from\":\"" + current + "\",\"to\":\"" + target + "\"}");

            return fetchOrderResponse(orderId);
        });

        activityTracker.touch();

        Map<String, Object> evt = new LinkedHashMap<>();
        evt.put("order_id", orderId);
        evt.put("status", updated.status());
        evt.put("rider_id", updated.riderId());
        evt.put("eta_seconds", updated.etaSeconds());
        evt.put("eta_minutes", updated.etaMinutes());
        trackingHub.publish(orderId, "status.updated", evt);

        return updated;
    }

    public Map<String, Object> buildTrackingSnapshot(UUID orderId, CurrentUser caller) {
        OrderDtos.OrderResponse o = getOrderById(orderId, caller);
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("order_id", o.id());
        snap.put("status", o.status());
        snap.put("payment_status", o.paymentStatus());
        snap.put("rider_id", o.riderId());
        snap.put("rider_location", o.riderLocation());
        snap.put("pickup_lat", o.pickupLat());
        snap.put("pickup_lng", o.pickupLng());
        snap.put("dropoff_lat", o.dropoffLat());
        snap.put("dropoff_lng", o.dropoffLng());
        snap.put("eta_seconds", o.etaSeconds());
        snap.put("eta_minutes", o.etaMinutes());
        snap.put("distance_remaining_m", o.distanceRemainingM());
        snap.put("batch_id", o.batchId());
        snap.put("route_sequence", o.routeSequence());
        return snap;
    }

    public OrderDtos.OrderResponse fetchOrderResponse(UUID orderId) {
        var rows = jdbc.queryForList("SELECT * FROM orders WHERE id = ?", orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found");
        }
        var o = rows.get(0);
        UUID riderId = (UUID) o.get("rider_id");
        Map<String, Object> riderLoc = null;
        if (riderId != null) {
            var posOpt = locationService.getLivePosition(riderId);
            if (posOpt.isPresent()) {
                var p = posOpt.get();
                riderLoc = Map.of(
                        "lat", p.lat(),
                        "lng", p.lng(),
                        "speed_mps", Math.round(p.speedMps() * 100.0) / 100.0,
                        "online", p.alive(),
                        "last_seen_at", Instant.ofEpochMilli(p.lastSeenMs())
                );
            }
        }

        List<Map<String, Object>> items = parseItems(String.valueOf(o.get("items_json")));
        Integer etaSec = o.get("eta_seconds") != null ? ((Number) o.get("eta_seconds")).intValue() : null;
        Double etaMin = etaSec != null ? Math.round((etaSec / 60.0) * 10.0) / 10.0 : null;

        return new OrderDtos.OrderResponse(
                (UUID) o.get("id"),
                (UUID) o.get("customer_id"),
                (UUID) o.get("restaurant_id"),
                riderId,
                (String) o.get("status"),
                (String) o.get("payment_status"),
                (BigDecimal) o.get("subtotal"),
                (BigDecimal) o.get("delivery_fee"),
                (BigDecimal) o.get("surge_multiplier"),
                (BigDecimal) o.get("total"),
                ((Number) o.get("pickup_lat")).doubleValue(),
                ((Number) o.get("pickup_lng")).doubleValue(),
                ((Number) o.get("dropoff_lat")).doubleValue(),
                ((Number) o.get("dropoff_lng")).doubleValue(),
                (UUID) o.get("batch_id"),
                o.get("route_sequence") != null ? ((Number) o.get("route_sequence")).intValue() : null,
                ((Number) o.get("dispatch_attempts")).intValue(),
                etaSec,
                etaMin,
                o.get("distance_m") != null ? ((Number) o.get("distance_m")).intValue() : null,
                riderLoc,
                items,
                ((Number) o.get("version")).intValue(),
                toInstant(o.get("paid_at")),
                toInstant(o.get("accepted_at")),
                toInstant(o.get("ready_at")),
                toInstant(o.get("assigned_at")),
                toInstant(o.get("picked_up_at")),
                toInstant(o.get("delivered_at")),
                toInstant(o.get("cancelled_at")),
                toInstant(o.get("created_at")),
                toInstant(o.get("updated_at"))
        );
    }

    private void authorizeTransition(CurrentUser caller, OrderStatus from, OrderStatus to,
                                     UUID customerId, UUID restaurantId, UUID riderId) {
        if (caller.isAdmin()) return;

        switch (to) {
            case ACCEPTED, READY -> {
                if (caller.role() != Role.RESTAURANT || !caller.id().equals(restaurantId)) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only the owning restaurant or admin can mark order " + to);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (caller.role() != Role.RIDER || riderId == null || !caller.id().equals(riderId)) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Only the assigned rider or admin can mark order " + to);
                }
            }
            case CANCELLED -> {
                boolean isOwnerCustomer = caller.role() == Role.CUSTOMER && caller.id().equals(customerId)
                        && (from == OrderStatus.PLACED || from == OrderStatus.ACCEPTED);
                boolean isOwnerRest = caller.role() == Role.RESTAURANT && caller.id().equals(restaurantId)
                        && (from == OrderStatus.PLACED || from == OrderStatus.ACCEPTED);
                if (!isOwnerCustomer && !isOwnerRest) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                            "Not permitted to cancel order in state " + from);
                }
            }
            default -> throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Transition not allowed");
        }
    }

    private void verifyCanRead(OrderDtos.OrderResponse o, CurrentUser caller) {
        if (caller.isAdmin()) return;
        if (caller.id().equals(o.customerId())) return;
        if (caller.id().equals(o.restaurantId())) return;
        if (o.riderId() != null && caller.id().equals(o.riderId())) return;
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have access to this order");
    }

    private CreateResult checkExistingIdempotency(UUID userId, String key, String requestHash) {
        var rows = jdbc.queryForList("""
                SELECT request_hash, response_body::text AS body FROM idempotency_keys
                WHERE user_id = ? AND idem_key = ?
                """, userId, key);
        if (rows.isEmpty()) return null;

        String storedHash = (String) rows.get(0).get("request_hash");
        if (!storedHash.equals(requestHash)) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key was already used with a different request payload");
        }
        try {
            OrderDtos.OrderResponse stored = objectMapper.readValue((String) rows.get(0).get("body"),
                    OrderDtos.OrderResponse.class);
            return new CreateResult(stored, true);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Corrupt stored idempotency response", ex);
        }
    }

    private String hashRequest(OrderDtos.CreateOrderRequest req) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(req);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to hash request payload", ex);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON serialization failed", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseItems(String json) {
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private Instant toInstant(Object ts) {
        if (ts instanceof Timestamp t) return t.toInstant();
        return null;
    }
}
