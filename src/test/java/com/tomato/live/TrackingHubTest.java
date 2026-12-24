package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.tracking.TrackingHub;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TrackingHubTest {

    @Test
    void registerAndUnregisterNeverDropConcurrentSubscriber() throws Exception {
        TrackingHub hub = new TrackingHub(new ObjectMapper());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (int i = 0; i < 200; i++) {
            UUID orderId = UUID.randomUUID();
            SseEmitter failing = new SseEmitter(60_000L) {
                @Override
                public void send(SseEventBuilder builder) throws IOException {
                    throw new IOException("client disconnected");
                }
            };
            SseEmitter fresh = new SseEmitter(60_000L);
            hub.register(orderId, failing);
            CountDownLatch go = new CountDownLatch(1);
            var f1 = pool.submit(() -> { go.await(); hub.send(orderId, failing, "ping", "x"); return null; });
            var f2 = pool.submit(() -> { go.await(); hub.register(orderId, fresh); return null; });
            go.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
            assertThat(hub.connections()).isEqualTo(i + 1);
        }
        pool.shutdown();
    }
}
