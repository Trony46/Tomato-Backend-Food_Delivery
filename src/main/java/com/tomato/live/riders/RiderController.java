package com.tomato.live.riders;

import com.tomato.live.auth.SecurityUtils;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders & Offers")
public class RiderController {
    private final RiderLocationService locationService;
    private final DispatchService dispatchService;

    public RiderController(RiderLocationService locationService, DispatchService dispatchService) {
        this.locationService = locationService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest rider GPS ping (hot-path Redis pipeline + live ETA broadcast)")
    public Map<String, Object> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody RiderDtos.LocationRequest req
    ) {
        var user = SecurityUtils.requireUser();
        if (!user.isAdmin() && !user.id().equals(id)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update another rider's location");
        }
        return locationService.recordPing(id, req.lat(), req.lng(), req.speedMps(), req.heading());
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Toggle rider online/offline manually")
    public Map<String, Object> setStatus(
            @PathVariable UUID id,
            @Valid @RequestBody RiderDtos.RiderStatusRequest req
    ) {
        var user = SecurityUtils.requireUser();
        if (!user.isAdmin() && !user.id().equals(id)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update another rider's status");
        }
        locationService.setManualOnlineStatus(id, req.online());
        return Map.of("rider_id", id, "online", req.online());
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "Get active unexpired dispatch offers for a rider")
    public RiderDtos.OffersResponse getOffers(@PathVariable UUID id) {
        return new RiderDtos.OffersResponse(dispatchService.getActiveOffersForRider(id, SecurityUtils.requireUser()));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a pending dispatch offer within the 30-second window")
    public Map<String, Object> acceptOffer(@PathVariable UUID id, @PathVariable UUID offerId) {
        return dispatchService.acceptOffer(id, offerId, SecurityUtils.requireUser());
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Reject a pending offer and trigger immediate re-dispatch to next nearest rider")
    public Map<String, Object> rejectOffer(@PathVariable UUID id, @PathVariable UUID offerId) {
        return dispatchService.rejectOffer(id, offerId, SecurityUtils.requireUser());
    }
}
