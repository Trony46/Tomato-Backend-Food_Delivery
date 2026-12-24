package com.tomato.live.tracking;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record TrackingEvent(
        String eventId,
        String originInstanceId,
        UUID orderId,
        String type,
        Map<String, Object> data,
        Instant timestamp
) {}
