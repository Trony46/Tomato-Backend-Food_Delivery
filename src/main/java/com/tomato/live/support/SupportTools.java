package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Auth-scoped read tools exposed to the Gemini AI Support agent.
 * Ownership is strictly enforced HERE in Java code (never trusted to prompt instructions).
 */
@Component
public class SupportTools {
    private final OrderService orderService;
    private final DelayClassifier delayClassifier;
    private final JdbcTemplate jdbc;

    public SupportTools(OrderService orderService, DelayClassifier delayClassifier, JdbcTemplate jdbc) {
        this.orderService = orderService;
        this.delayClassifier = delayClassifier;
        this.jdbc = jdbc;
    }

    public Map<String, Object> executeTool(String name, String orderIdRaw, CurrentUser caller) {
        UUID orderId;
        try {
            orderId = UUID.fromString(orderIdRaw.trim());
        } catch (Exception ex) {
            return Map.of("error", "INVALID_ORDER_ID", "message", "order_id is not a valid UUID");
        }

        // Enforce strict RBAC ownership before exposing ANY data to the LLM
        OrderDtos.OrderResponse order;
        try {
            order = orderService.getOrderById(orderId, caller);
        } catch (Exception ex) {
            return Map.of("error", "ORDER_NOT_ACCESSIBLE", "message", "Order not found or you do not have permission to view it.");
        }

        return switch (name) {
            case "get_order_status" -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("order_id", order.id().toString());
                m.put("status", order.status());
                m.put("payment_status", order.paymentStatus());
                m.put("total", order.total());
                m.put("surge_multiplier", order.surgeMultiplier());
                m.put("dispatch_attempts", order.dispatchAttempts());
                m.put("created_at", String.valueOf(order.createdAt()));
                m.put("paid_at", String.valueOf(order.paidAt()));
                m.put("accepted_at", String.valueOf(order.acceptedAt()));
                m.put("ready_at", String.valueOf(order.readyAt()));
                m.put("assigned_at", String.valueOf(order.assignedAt()));
                m.put("picked_up_at", String.valueOf(order.pickedUpAt()));
                m.put("delivered_at", String.valueOf(order.deliveredAt()));
                yield m;
            }
            case "get_live_tracking" -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("order_id", order.id().toString());
                m.put("status", order.status());
                m.put("rider_id", order.riderId() != null ? order.riderId().toString() : null);
                m.put("eta_seconds", order.etaSeconds());
                m.put("eta_minutes", order.etaMinutes());
                m.put("distance_remaining_m", order.distanceRemainingM());
                m.put("rider_location", order.riderLocation());
                m.put("batched", order.batchId() != null);
                yield m;
            }
            case "get_dispatch_history" -> {
                List<Map<String, Object>> offers = jdbc.queryForList("""
                        SELECT id AS offer_id, status, distance_m, radius_m, attempt_no, created_at, expires_at, responded_at
                        FROM dispatch_offers
                        WHERE order_id = ?
                        ORDER BY created_at DESC
                        LIMIT 10
                        """, orderId);
                yield Map.of("order_id", orderId.toString(), "offers_count", offers.size(), "offers", offers);
            }
            case "classify_delay_reason" -> delayClassifier.classify(orderId);
            default -> Map.of("error", "UNKNOWN_TOOL", "message", "Unknown tool: " + name);
        };
    }
}
