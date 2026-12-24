package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Consumer side of live tracking: one Redis pattern subscription per app instance (track:order:*),
 * fanned out to the SSE connections this instance holds.
 */
@Component
public class TrackingHub implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(TrackingHub.class);

    private final ObjectMapper mapper;
    private final Map<UUID, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicLong> sequence = new ConcurrentHashMap<>();

    public TrackingHub(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Configuration
    static class ListenerConfig {
        @Bean
        RedisMessageListenerContainer trackingListener(RedisConnectionFactory cf, TrackingHub hub) {
            RedisMessageListenerContainer c = new RedisMessageListenerContainer();
            c.setConnectionFactory(cf);
            c.addMessageListener(hub, new PatternTopic(TrackingService.CHANNEL_PREFIX + "*"));
            return c;
        }
    }

    public void register(UUID orderId, SseEmitter emitter) {
        subscribers.compute(orderId, (k, set) -> {
            Set<SseEmitter> s = set != null ? set : new CopyOnWriteArraySet<>();
            s.add(emitter);
            return s;
        });
        Runnable remove = () -> unregister(orderId, emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
    }

    private void unregister(UUID orderId, SseEmitter emitter) {
        subscribers.computeIfPresent(orderId, (k, set) -> {
            set.remove(emitter);
            if (set.isEmpty()) {
                sequence.remove(orderId);
                return null;
            }
            return set;
        });
    }

    public int connections() {
        return subscribers.values().stream().mapToInt(Set::size).sum();
    }

    public boolean send(UUID orderId, SseEmitter emitter, String event, Object data) {
        long id = sequence.computeIfAbsent(orderId, k -> new AtomicLong()).incrementAndGet();
        try {
            emitter.send(SseEmitter.event().id(Long.toString(id)).name(event).data(data, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException e) {
            unregister(orderId, emitter);
            return false;
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
            UUID orderId = UUID.fromString(channel.substring(TrackingService.CHANNEL_PREFIX.length()));
            Set<SseEmitter> set = subscribers.get(orderId);
            if (set == null || set.isEmpty()) return;
            JsonNode msg = mapper.readTree(message.getBody());
            String event = msg.get("event").asText();
            JsonNode data = msg.get("data");
            boolean terminal = "status".equals(event) && data != null
                    && ("DELIVERED".equals(data.path("status").asText()) || "CANCELLED".equals(data.path("status").asText()));
            for (SseEmitter e : set) {
                if (send(orderId, e, event, data) && terminal) {
                    try { e.complete(); } catch (Exception ignored) { }
                }
            }
        } catch (Exception e) {
            log.debug("tracking message dropped: {}", e.toString());
        }
    }

    /** Keeps proxies (Railway, browsers) from closing idle streams. */
    @Scheduled(fixedRate = 15000)
    public void heartbeat() {
        subscribers.forEach((orderId, set) -> {
            for (SseEmitter e : set) {
                try {
                    e.send(SseEmitter.event().comment("ping"));
                } catch (Exception ex) {
                    unregister(orderId, e);
                }
            }
        });
    }
}
