package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Manages live SSE connections for GET /api/orders/:id/track.
 * Delivers instantly to local emitters AND fans out via Redis Pub/Sub so multiple
 * API instances share updates cleanly (originInstanceId prevents self-echo duplicates).
 */
@Component
public class TrackingHub implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);
    private static final String CHANNEL_PREFIX = "order:track:";

    private final String instanceId = UUID.randomUUID().toString();
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final StringRedisTemplate redis;
    private final RedisMessageListenerContainer listenerContainer;
    private final AppProperties props;
    private final ObjectMapper objectMapper;

    public TrackingHub(StringRedisTemplate redis,
                       RedisMessageListenerContainer listenerContainer,
                       AppProperties props,
                       ObjectMapper objectMapper) {
        this.redis = redis;
        this.listenerContainer = listenerContainer;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    void initPubSubAsync() {
        if (!props.pubsubEnabled()) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                listenerContainer.addMessageListener(this, new PatternTopic(CHANNEL_PREFIX + "*"));
                listenerContainer.start();
                log.info("TrackingHub subscribed to Redis Pub/Sub pattern {}*", CHANNEL_PREFIX);
            } catch (Exception ex) {
                log.warn("Redis Pub/Sub unavailable; continuing with local SSE fanout only: {}", ex.getMessage());
            }
        }, "redis-pubsub-init");
        t.setDaemon(true);
        t.start();
    }

    public SseEmitter register(UUID orderId, Map<String, Object> initialSnapshot) {
        SseEmitter emitter = new SseEmitter(0L); // No timeout; kept alive by 15s heartbeats
        emitters.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        // Send immediate snapshot so the client never waits for the next 5s ping
        TrackingEvent snapshot = new TrackingEvent(
                UUID.randomUUID().toString(),
                instanceId,
                orderId,
                "snapshot",
                initialSnapshot,
                Instant.now()
        );
        sendToEmitter(orderId, emitter, snapshot);
        return emitter;
    }

    public void publish(UUID orderId, String eventType, Map<String, Object> data) {
        TrackingEvent event = new TrackingEvent(
                UUID.randomUUID().toString(),
                instanceId,
                orderId,
                eventType,
                data,
                Instant.now()
        );
        deliverLocal(event);

        // Broadcast to other API instances only when Pub/Sub is enabled
        if (props.pubsubEnabled()) {
            try {
                String json = objectMapper.writeValueAsString(event);
                redis.convertAndSend(CHANNEL_PREFIX + orderId, json);
            } catch (Exception ex) {
                log.debug("Redis publish skipped for order {}: {}", orderId, ex.getMessage());
            }
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String json = new String(message.getBody(), StandardCharsets.UTF_8);
            TrackingEvent event = objectMapper.readValue(json, TrackingEvent.class);
            if (!instanceId.equals(event.originInstanceId())) {
                deliverLocal(event);
            }
        } catch (Exception ex) {
            log.debug("Failed to parse Pub/Sub tracking event: {}", ex.getMessage());
        }
    }

    private void deliverLocal(TrackingEvent event) {
        var list = emitters.get(event.orderId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            sendToEmitter(event.orderId(), emitter, event);
        }
    }

    private void sendToEmitter(UUID orderId, SseEmitter emitter, TrackingEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            emitter.send(SseEmitter.event()
                    .id(event.eventId())
                    .name(event.type())
                    .data(json));
        } catch (IOException | IllegalStateException ex) {
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        var list = emitters.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(orderId, list);
            }
        }
    }

    /**
     * Sends SSE comment keep-alive every 15s ONLY when at least one subscriber is connected.
     * Prevents proxies (Render/Nginx) from closing idle SSE streams without wasting idle CPU.
     */
    @Scheduled(fixedDelay = 15_000L)
    public void sendHeartbeats() {
        if (emitters.isEmpty()) {
            return;
        }
        emitters.forEach((orderId, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    public int activeConnectionCount() {
        return emitters.values().stream().mapToInt(CopyOnWriteArrayList::size).sum();
    }
}
