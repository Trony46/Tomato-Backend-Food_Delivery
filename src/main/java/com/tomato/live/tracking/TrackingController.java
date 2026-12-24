package com.tomato.live.tracking;

import com.tomato.live.auth.SecurityUtils;
import com.tomato.live.orders.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Live Tracking")
public class TrackingController {
    private final OrderService orderService;
    private final TrackingHub trackingHub;

    public TrackingController(OrderService orderService, TrackingHub trackingHub) {
        this.orderService = orderService;
        this.trackingHub = trackingHub;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to real-time SSE tracking (status, rider location, ETA)")
    public SseEmitter trackOrder(@PathVariable UUID id, HttpServletResponse response) {
        Map<String, Object> snapshot = orderService.buildTrackingSnapshot(id, SecurityUtils.requireUser());
        // Critical proxy headers so Render/Nginx never buffers SSE frames
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Connection", "keep-alive");
        return trackingHub.register(id, snapshot);
    }
}
