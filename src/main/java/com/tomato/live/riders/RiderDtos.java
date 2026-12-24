package com.tomato.live.riders;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class RiderDtos {
    private RiderDtos() {}

    public record LocationRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @JsonProperty("speed_mps") @DecimalMin("0.0") @DecimalMax("60.0") Double speedMps,
            Double heading
    ) {}

    public record RiderStatusRequest(
            @NotNull Boolean online
    ) {}

    public record OfferDto(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId,
            @JsonProperty("distance_m") int distanceM,
            @JsonProperty("radius_m") int radiusM,
            @JsonProperty("batch_with") UUID batchWith,
            @JsonProperty("expires_at") Instant expiresAt,
            String status
    ) {}

    public record OffersResponse(List<OfferDto> offers) {}
}
