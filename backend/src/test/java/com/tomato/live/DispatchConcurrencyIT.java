package com.tomato.live;

import com.tomato.live.auth.Principal;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.dispatch.DispatchService;
import com.tomato.live.dispatch.JobWorker;
import com.tomato.live.orders.OrderService;
import com.tomato.live.riders.RiderLocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Race tests against real Postgres + Redis (see application-test.yml). The background job worker is off;
 * tests drive dispatch directly from many threads to force the races.
 */
@SpringBootTest
@ActiveProfiles("test")
class DispatchConcurrencyIT {
    static final double LAT = 12.9716, LNG = 77.5946;

    @Autowired JdbcClient db;
    @Autowired DispatchService dispatch;
    @Autowired OrderService orders;
    @Autowired RiderLocationStore locations;
    @Autowired StringRedisTemplate redis;
    @Autowired JobWorker worker;

    UUID restaurant, customer;

    @BeforeEach
    void setUp() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        db.sql("TRUNCATE jobs, offers, dispatch_attempts, order_status_history, idempotency_keys, payment_events, orders, riders, restaurants, customers CASCADE").update();
        restaurant = UUID.randomUUID();
        customer = UUID.randomUUID();
        db.sql("INSERT INTO restaurants(id, name, lat, lng) VALUES (:id, 'R', :lat, :lng)").param("id", restaurant).param("lat", LAT).param("lng", LNG).update();
        db.sql("INSERT INTO customers(id, name, lat, lng) VALUES (:id, 'C', :lat, :lng)").param("id", customer).param("lat", LAT + 0.01).param("lng", LNG).update();
    }

    UUID rider(int capacity, double dLat) {
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO riders(id, name, capacity, online) VALUES (:id, 'r', :c, TRUE)").param("id", id).param("c", capacity).update();
        locations.write(id, LAT + dLat, LNG, System.currentTimeMillis(), 0);
        return id;
    }

    UUID readyOrder() {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO orders(id, customer_id, restaurant_id, status, payment_status, total, items, delivery_lat, delivery_lng, ready_at)
                VALUES (:id, :c, :r, 'READY', 'PAID', :t, '[]'::jsonb, :lat, :lng, now())""")
                .param("id", id).param("c", customer).param("r", restaurant).param("t", new BigDecimal("100.00"))
                .param("lat", LAT + 0.01).param("lng", LNG).update();
        return id;
    }

    List<Map<String, Object>> pendingOffers(UUID orderId) {
        return db.sql("SELECT id, rider_id FROM offers WHERE order_id = :o AND status = 'PENDING'").param("o", orderId)
                .query((rs, n) -> Map.<String, Object>of("id", rs.getObject(1, UUID.class), "rider", rs.getObject(2, UUID.class))).list();
    }

    static void race(int threads, Runnable task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) fs.add(pool.submit(() -> { go.await(); task.run(); return null; }));
        go.countDown();
        for (Future<?> f : fs) {
            try { f.get(30, TimeUnit.SECONDS); } catch (ExecutionException e) { /* expected rejections */ }
        }
        pool.shutdown();
    }

    @RepeatedTest(3)
    void parallelDispatchCreatesExactlyOneLiveOffer() throws Exception {
        for (int i = 0; i < 10; i++) rider(2, 0.001 * (i + 1));
        UUID order = readyOrder();
        race(20, () -> dispatch.dispatch(order));
        assertThat(pendingOffers(order)).hasSize(1);
        assertThat(db.sql("SELECT sum(reserved_count) FROM riders").query(Long.class).single()).isEqualTo(1L);
    }

    @RepeatedTest(3)
    void fiftyParallelAcceptsProduceOneAssignment() throws Exception {
        UUID r = rider(2, 0.001);
        UUID order = readyOrder();
        dispatch.dispatch(order);
        UUID offer = (UUID) pendingOffers(order).get(0).get("id");
        Principal riderP = new Principal(r, Role.RIDER);
        AtomicInteger ok = new AtomicInteger();
        race(50, () -> { dispatch.accept(riderP, r, offer); ok.incrementAndGet(); });
        assertThat(ok.get()).isEqualTo(50); // repeats are idempotent
        assertThat(db.sql("SELECT rider_id FROM orders WHERE id = :o").param("o", order).query(UUID.class).single()).isEqualTo(r);
        assertThat(db.sql("SELECT active_count FROM riders WHERE id = :r").param("r", r).query(Integer.class).single()).isEqualTo(1);
        assertThat(db.sql("SELECT count(*) FROM offers WHERE order_id = :o AND status = 'ACCEPTED'").param("o", order).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void riderNeverExceedsCapacity() throws Exception {
        UUID only = rider(1, 0.001);
        List<UUID> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) list.add(readyOrder());
        race(12, () -> list.forEach(dispatch::dispatch));
        assertThat(db.sql("SELECT count(*) FROM offers WHERE status = 'PENDING'").query(Long.class).single()).isEqualTo(1L);
        UUID offer = db.sql("SELECT id FROM offers WHERE status = 'PENDING'").query(UUID.class).single();
        dispatch.accept(new Principal(only, Role.RIDER), only, offer);
        race(12, () -> list.forEach(dispatch::dispatch));
        assertThat(db.sql("SELECT count(*) FROM offers WHERE status = 'PENDING'").query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT active_count + reserved_count FROM riders WHERE id = :r").param("r", only).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void lateAcceptIsRejectedAndOrderMovesOn() {
        UUID near = rider(2, 0.001);
        UUID far = rider(2, 0.01);
        UUID order = readyOrder();
        dispatch.dispatch(order);
        var first = pendingOffers(order).get(0);
        assertThat(first.get("rider")).isEqualTo(near);
        // The 30 s window passes before the timeout job has run.
        db.sql("UPDATE offers SET expires_at = now() - interval '1 second' WHERE id = :id").param("id", first.get("id")).update();
        assertThatThrownBy(() -> dispatch.accept(new Principal(near, Role.RIDER), near, (UUID) first.get("id")))
                .isInstanceOf(ApiException.class).hasMessageContaining("30 second");
        assertThat(db.sql("SELECT status FROM offers WHERE id = :id").param("id", first.get("id")).query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(db.sql("SELECT reserved_count FROM riders WHERE id = :r").param("r", near).query(Integer.class).single()).isZero();
        worker.drain(); // runs the re-dispatch job the expiry enqueued
        var second = pendingOffers(order);
        assertThat(second).hasSize(1);
        assertThat(second.get(0).get("rider")).isEqualTo(far);
    }

    @RepeatedTest(3)
    void timeoutAndAcceptRaceHaveOneWinner() throws Exception {
        UUID r = rider(2, 0.001);
        UUID order = readyOrder();
        dispatch.dispatch(order);
        UUID offer = (UUID) pendingOffers(order).get(0).get("id");
        Principal p = new Principal(r, Role.RIDER);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<?> a = pool.submit(() -> { go.await(); try { dispatch.accept(p, r, offer); } catch (ApiException ignored) { } return null; });
        Future<?> b = pool.submit(() -> { go.await(); dispatch.expire(offer); return null; });
        go.countDown();
        a.get(); b.get();
        pool.shutdown();
        String status = db.sql("SELECT status FROM offers WHERE id = :id").param("id", offer).query(String.class).single();
        int active = db.sql("SELECT active_count FROM riders WHERE id = :r").param("r", r).query(Integer.class).single();
        int reserved = db.sql("SELECT reserved_count FROM riders WHERE id = :r").param("r", r).query(Integer.class).single();
        UUID assigned = db.sql("SELECT rider_id FROM orders WHERE id = :o").param("o", order).query(UUID.class).optional().orElse(null);
        assertThat(reserved).isZero();
        if (status.equals("ACCEPTED")) {
            assertThat(active).isEqualTo(1);
            assertThat(assigned).isEqualTo(r);
        } else {
            assertThat(status).isEqualTo("EXPIRED");
            assertThat(active).isZero();
            assertThat(assigned).isNull();
        }
    }

    @Test
    void manyOrdersManyRidersNoInvariantBreaks() throws Exception {
        List<UUID> riders = new ArrayList<>();
        for (int i = 0; i < 20; i++) riders.add(rider(2, 0.0005 * (i + 1)));
        List<UUID> list = new ArrayList<>();
        for (int i = 0; i < 60; i++) list.add(readyOrder());
        // 8 workers dispatching and 20 riders accepting whatever they see, all at once, for a few rounds.
        for (int round = 0; round < 6; round++) {
            race(8, () -> list.forEach(dispatch::dispatch));
            race(20, () -> {
                for (UUID r : riders) {
                    for (UUID offer : db.sql("SELECT id FROM offers WHERE rider_id = :r AND status = 'PENDING'").param("r", r).query(UUID.class).list()) {
                        try { dispatch.accept(new Principal(r, Role.RIDER), r, offer); } catch (ApiException ignored) { }
                    }
                }
            });
        }
        assertThat(db.sql("SELECT count(*) FROM (SELECT order_id FROM offers WHERE status = 'ACCEPTED' GROUP BY order_id HAVING count(*) > 1) x").query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT count(*) FROM riders WHERE active_count + reserved_count > capacity").query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT count(*) FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED' WHERE o.rider_id <> f.rider_id").query(Long.class).single()).isZero();
        // 20 riders x capacity 2 = 40 orders assigned, the rest still waiting
        assertThat(db.sql("SELECT count(*) FROM orders WHERE rider_id IS NOT NULL").query(Long.class).single()).isEqualTo(40L);
        assertThat(db.sql("SELECT count(*) FROM riders r WHERE r.active_count <> (SELECT count(*) FROM orders o WHERE o.rider_id = r.id)").query(Long.class).single()).isZero();
    }

    /** Regression: when the nearest 25 riders are all full, riders further out must still be reached. */
    @Test
    void ridersBeyondTheNearestFullOnesAreReached() {
        List<UUID> riders = new ArrayList<>();
        for (int i = 0; i < 40; i++) riders.add(rider(1, 0.0002 * (i + 1)));
        for (int i = 0; i < 40; i++) {
            UUID order = readyOrder();
            dispatch.dispatch(order);
            var offers = pendingOffers(order);
            assertThat(offers).as("order %d gets an offer", i).hasSize(1);
            UUID r = (UUID) offers.get(0).get("rider");
            dispatch.accept(new Principal(r, Role.RIDER), r, (UUID) offers.get(0).get("id"));
        }
        assertThat(db.sql("SELECT count(*) FROM riders WHERE active_count = 1").query(Long.class).single()).isEqualTo(40L);
    }

    @Test
    void orderWithNoRiderForTooLongIsCancelledWithReason() {
        UUID order = readyOrder();
        db.sql("UPDATE orders SET ready_at = now() - interval '11 minutes' WHERE id = :o").param("o", order).update();
        dispatch.dispatch(order);
        var row = db.sql("SELECT status, cancel_reason FROM orders WHERE id = :o").param("o", order)
                .query((rs, n) -> new String[]{rs.getString(1), rs.getString(2)}).single();
        assertThat(row[0]).isEqualTo("CANCELLED");
        assertThat(row[1]).isEqualTo("NO_RIDER_AVAILABLE");
    }

    @Test
    void offlineRidersAreNotOffered() {
        UUID stale = UUID.randomUUID();
        db.sql("INSERT INTO riders(id, name, capacity, online) VALUES (:id, 'r', 2, TRUE)").param("id", stale).update();
        locations.write(stale, LAT + 0.0005, LNG, System.currentTimeMillis() - 61_000, 0);
        UUID fresh = rider(2, 0.01);
        UUID order = readyOrder();
        dispatch.dispatch(order);
        assertThat(pendingOffers(order).get(0).get("rider")).isEqualTo(fresh);
    }
}
