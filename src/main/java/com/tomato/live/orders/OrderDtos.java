package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class OrderDtos {
    private OrderDtos() {}

    public record LatLng(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record OrderItem(
            @NotBlank String name,
            @NotNull @Min(1) @Max(50) Integer quantity,
            @JsonProperty("unit_price") @JsonAlias("unitPrice") @NotNull @DecimalMin("0.0") BigDecimal unitPrice
    ) {}

    public record CreateOrderRequest(
            @JsonProperty("restaurant_id") @NotNull UUID restaurantId,
            @Valid @NotEmpty List<OrderItem> items,
            @Valid LatLng dropoff,
            @JsonProperty("delivery_lat") @DecimalMin("-90.0") @DecimalMax("90.0") Double deliveryLat,
            @JsonProperty("delivery_lng") @DecimalMin("-180.0") @DecimalMax("180.0") Double deliveryLng,
            @JsonProperty("pickup_lat") @DecimalMin("-90.0") @DecimalMax("90.0") Double pickupLat,
            @JsonProperty("pickup_lng") @DecimalMin("-180.0") @DecimalMax("180.0") Double pickupLng
    ) {}

    public record UpdateStatusRequest(
            @NotBlank String status,
            String reason
    ) {}

    public record OrderResponse(
            UUID id,
            @JsonProperty("customer_id") UUID customerId,
            @JsonProperty("restaurant_id") UUID restaurantId,
            @JsonProperty("rider_id") UUID riderId,
            String status,
            @JsonProperty("payment_status") String paymentStatus,
            BigDecimal subtotal,
            @JsonProperty("delivery_fee") BigDecimal deliveryFee,
            @JsonProperty("surge_multiplier") BigDecimal surgeMultiplier,
            BigDecimal total,
            @JsonProperty("pickup_lat") double pickupLat,
            @JsonProperty("pickup_lng") double pickupLng,
            @JsonProperty("dropoff_lat") double dropoffLat,
            @JsonProperty("dropoff_lng") double dropoffLng,
            @JsonProperty("batch_id") UUID batchId,
            @JsonProperty("route_sequence") Integer routeSequence,
            @JsonProperty("dispatch_attempts") int dispatchAttempts,
            @JsonProperty("eta_seconds") Integer etaSeconds,
            @JsonProperty("eta_minutes") Double etaMinutes,
            @JsonProperty("distance_remaining_m") Integer distanceRemainingM,
            @JsonProperty("rider_location") Map<String, Object> riderLocation,
            List<Map<String, Object>> items,
            int version,
            @JsonProperty("paid_at") Instant paidAt,
            @JsonProperty("accepted_at") Instant acceptedAt,
            @JsonProperty("ready_at") Instant readyAt,
            @JsonProperty("assigned_at") Instant assignedAt,
            @JsonProperty("picked_up_at") Instant pickedUpAt,
            @JsonProperty("delivered_at") Instant deliveredAt,
            @JsonProperty("cancelled_at") Instant cancelledAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {}
}
