package com.tomato.live.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.tracking.TrackingHub;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Idempotent payment webhook processor.
 * Stores event_id as PRIMARY KEY so retried/replayed valid webhooks return 200 OK
 * without double-processing. Marks order payment_status='PAID', unlocking restaurant ACCEPTED.
 */
@Service
public class PaymentService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TrackingHub trackingHub;

    public PaymentService(JdbcTemplate jdbc, ObjectMapper objectMapper, TrackingHub trackingHub) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.trackingHub = trackingHub;
    }

    @Transactional
    public Map<String, Object> processWebhook(byte[] rawBody) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "Malformed webhook JSON body");
        }

        String eventId = textOrNull(root, "id");
        String eventType = textOrNull(root, "type");
        JsonNode data = root.path("data");
        String orderIdStr = textOrNull(data, "order_id");

        if (eventId == null || eventType == null || orderIdStr == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Webhook requires id, type, and data.order_id");
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(orderIdStr);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ORDER_ID", "Invalid UUID for data.order_id");
        }

        BigDecimal webhookAmount = null;
        if (data.has("amount") && !data.get("amount").isNull()) {
            try {
                webhookAmount = new BigDecimal(data.get("amount").asText());
            } catch (NumberFormatException ex) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AMOUNT", "data.amount must be numeric");
            }
        }

        // Fast idempotency check if exact event already processed
        Integer existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, eventId);
        if (existing != null && existing > 0) {
            return Map.of("status", "already_processed", "event_id", eventId, "order_id", orderId);
        }

        // Lock order row for consistent update
        var rows = jdbc.queryForList(
                "SELECT id, status, payment_status, total FROM orders WHERE id = ? FOR UPDATE", orderId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId);
        }
        var order = rows.get(0);
        BigDecimal orderTotal = (BigDecimal) order.get("total");

        if ("payment.succeeded".equals(eventType) && webhookAmount != null && orderTotal.compareTo(webhookAmount) != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AMOUNT_MISMATCH",
                    "Payment amount " + webhookAmount + " does not match order total " + orderTotal);
        }

        // Record event atomically (PK prevents race between two identical concurrent webhook calls)
        String rawJson = new String(rawBody, StandardCharsets.UTF_8);
        try {
            jdbc.update("""
                    INSERT INTO payment_events (event_id, order_id, event_type, amount, raw_payload)
                    VALUES (?, ?, ?, ?, ?::jsonb)
                    """, eventId, orderId, eventType, webhookAmount, rawJson);
        } catch (DuplicateKeyException ex) {
            return Map.of("status", "already_processed", "event_id", eventId, "order_id", orderId);
        }

        if ("payment.succeeded".equals(eventType)) {
            jdbc.update("""
                    UPDATE orders
                    SET payment_status = 'PAID',
                        paid_at = COALESCE(paid_at, NOW()),
                        version = version + 1,
                        updated_at = NOW()
                    WHERE id = ? AND payment_status != 'PAID'
                    """, orderId);

            jdbc.update("""
                    INSERT INTO order_events (order_id, event_type, actor_role, detail)
                    VALUES (?, 'PAYMENT_SUCCEEDED', 'SYSTEM', ?::jsonb)
                    """, orderId, "{\"event_id\":\"" + eventId + "\",\"amount\":" + orderTotal + "}");

            Map<String, Object> evt = new LinkedHashMap<>();
            evt.put("order_id", orderId);
            evt.put("payment_status", "PAID");
            evt.put("event_id", eventId);
            evt.put("amount", orderTotal);
            trackingHub.publish(orderId, "payment.succeeded", evt);
        } else if ("payment.failed".equals(eventType)) {
            jdbc.update("""
                    UPDATE orders
                    SET payment_status = 'FAILED',
                        version = version + 1,
                        updated_at = NOW()
                    WHERE id = ? AND payment_status = 'PENDING'
                    """, orderId);
        }

        return Map.of(
                "status", "processed",
                "event_id", eventId,
                "order_id", orderId,
                "event_type", eventType
        );
    }

    private String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return null;
        String val = node.get(field).asText();
        return val.isBlank() ? null : val;
    }
}
