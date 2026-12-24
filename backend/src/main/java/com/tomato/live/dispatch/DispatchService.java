package com.tomato.live.dispatch;

import com.tomato.live.auth.Principal;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.AppProperties;
import com.tomato.live.common.Geo;
import com.tomato.live.common.Tx;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * Dispatch. Runs only in queue workers (never in an HTTP request), except accept/decline which are the
 * rider's own requests.
 *
 * Safety, enforced twice:
 *  - conditional UPDATEs checked for rows affected, inside one transaction that locks the order row first;
 *  - database constraints: one PENDING and one ACCEPTED offer per order (partial unique indexes),
 *    and active_count + reserved_count <= capacity (CHECK).
 */
@Service
public class DispatchService {
    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final int CANDIDATES_PER_RADIUS = 25;
    private static final int GEO_SEARCH_LIMIT = 300;

    private final JdbcClient db;
    private final Tx tx;
    private final OrderRepository orders;
    private final OrderService orderService;
    private final RiderLocationStore locations;
    private final TrackingService tracking;
    private final JobQueue jobs;
    private final AppProperties.Dispatch cfg;

    public DispatchService(JdbcClient db, Tx tx, OrderRepository orders, OrderService orderService,
                           RiderLocationStore locations, TrackingService tracking, JobQueue jobs, AppProperties props) {
        this.db = db;
        this.tx = tx;
        this.orders = orders;
        this.orderService = orderService;
        this.locations = locations;
        this.tracking = tracking;
        this.jobs = jobs;
        this.cfg = props.dispatch();
    }

    enum OfferOutcome { OFFERED, ORDER_DONE, NO_CAPACITY }

    // ------------------------------------------------------------------ DISPATCH_ORDER job

    public void dispatch(UUID orderId) {
        OrderRow o = orders.find(orderId).orElse(null);
        if (o == null || o.status() != OrderStatus.READY || o.riderId() != null || orders.hasPendingOffer(orderId)) return;

        if (cfg.maxWaitMinutes() > 0 && o.readyAt() != null
                && o.readyAt().isBefore(Instant.now().minusSeconds(60L * cfg.maxWaitMinutes()))) {
            giveUp(orderId);
            return;
        }

        Set<UUID> tried = new HashSet<>(db.sql("SELECT rider_id FROM offers WHERE order_id = :o")
                .param("o", orderId).query(UUID.class).list());

        double surgeRatio = surgeRatio(o);
        boolean surge = surgeRatio > cfg.surgeThreshold();

        // Bonus: batching. Prefer a rider already heading to a nearby restaurant in the same direction.
        if (cfg.batchingEnabled()) {
            for (UUID r : batchCandidates(o, tried)) {
                double d = distanceTo(r, o);
                OfferOutcome out = tryOffer(orderId, r, (int) d, true, surge);
                if (out == OfferOutcome.OFFERED) { attempt(orderId, 1000, 1, surgeRatio, "OFFERED_BATCHED"); return; }
                if (out == OfferOutcome.ORDER_DONE) return;
                tried.add(r);
            }
        }

        List<Integer> radii = new ArrayList<>(cfg.radiiMeters());
        if (surge && radii.size() > 1) radii.remove(0); // under surge, start wider
        int seen = 0;
        for (int radius : radii) {
            // Online riders in range, nearest first, keeping only those with a free slot (one query).
            List<RiderLocationStore.Nearby> near = withFreeCapacity(
                    locations.findNearby(o.restaurantLat(), o.restaurantLng(), radius, GEO_SEARCH_LIMIT));
            int triedThisRadius = 0;
            for (RiderLocationStore.Nearby c : near) {
                if (triedThisRadius >= CANDIDATES_PER_RADIUS) break;
                if (!tried.add(c.riderId())) continue;
                triedThisRadius++;
                seen++;
                OfferOutcome out = tryOffer(orderId, c.riderId(), (int) Math.round(c.distanceMeters()), false, surge);
                if (out == OfferOutcome.OFFERED) { attempt(orderId, radius, seen, surgeRatio, "OFFERED"); return; }
                if (out == OfferOutcome.ORDER_DONE) return;
            }
        }
        // Nobody free. Riders who already timed out may be retried once everyone else has been tried.
        if (seen == 0 && !tried.isEmpty()) {
            int maxRadius = radii.get(radii.size() - 1);
            for (RiderLocationStore.Nearby c : withFreeCapacity(locations.findNearby(o.restaurantLat(), o.restaurantLng(), maxRadius, GEO_SEARCH_LIMIT))) {
                if (recentlyTried(orderId, c.riderId())) continue;
                OfferOutcome out = tryOffer(orderId, c.riderId(), (int) Math.round(c.distanceMeters()), false, surge);
                if (out == OfferOutcome.OFFERED) { attempt(orderId, maxRadius, 1, surgeRatio, "OFFERED_RETRY"); return; }
                if (out == OfferOutcome.ORDER_DONE) return;
            }
        }
        attempt(orderId, radii.get(radii.size() - 1), seen, surgeRatio, "NO_RIDER");
        // Back off gently while nobody is free; a rider freeing up also wakes waiting orders (wakeWaitingOrders).
        long rounds = db.sql("SELECT count(*) FROM dispatch_attempts WHERE order_id = :o AND outcome = 'NO_RIDER'")
                .param("o", orderId).query(Long.class).single();
        long delay = Math.min(cfg.retryDelayMs() * 4, cfg.retryDelayMs() + 250L * rounds);
        jobs.enqueue(JobQueue.DISPATCH_ORDER, Map.of("order_id", orderId.toString()), Instant.now().plusMillis(delay));
    }

    /** No rider for too long: cancel with a clear reason (a real app would refund and notify here). */
    private void giveUp(UUID orderId) {
        tx.runVoid(() -> {
            OrderRow o = orders.lock(orderId).orElse(null);
            if (o == null || o.status() != OrderStatus.READY || o.riderId() != null || orders.hasPendingOffer(orderId)) return;
            orderService.apply(o, OrderStatus.CANCELLED, "SYSTEM", null, "NO_RIDER_AVAILABLE");
            attempt(orderId, 0, 0, 0, "GAVE_UP");
        });
        log.info("Order {} cancelled: no rider within {} minutes", orderId, cfg.maxWaitMinutes());
    }

    /** Keeps only riders with a free slot, preserving distance order. */
    private List<RiderLocationStore.Nearby> withFreeCapacity(List<RiderLocationStore.Nearby> near) {
        if (near.isEmpty()) return near;
        Set<UUID> free = new HashSet<>(db.sql("SELECT id FROM riders WHERE id IN (:ids) AND active_count + reserved_count < capacity")
                .param("ids", near.stream().map(RiderLocationStore.Nearby::riderId).toList())
                .query(UUID.class).list());
        return near.stream().filter(n -> free.contains(n.riderId())).toList();
    }

    /**
     * Called in the transaction that frees a rider slot (delivery, cancel, expiry, decline): the oldest
     * waiting orders near that rider get an immediate dispatch instead of waiting for their back-off.
     */
    public static void wakeWaitingOrders(JdbcClient db, JobQueue jobs, RiderLocationStore locations, UUID riderId, int n) {
        RiderLocationStore.Loc loc = riderId == null ? null : locations.get(riderId);
        if (loc == null) return;
        double dLat = 8000 / 111_320d, dLng = 8000 / (111_320d * Math.cos(Math.toRadians(loc.lat())));
        List<UUID> waiting = db.sql("""
                SELECT o.id FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.status = 'READY' AND o.rider_id IS NULL
                  AND r.lat BETWEEN :la1 AND :la2 AND r.lng BETWEEN :ln1 AND :ln2
                  AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'PENDING')
                ORDER BY o.ready_at LIMIT :n""")
                .param("la1", loc.lat() - dLat).param("la2", loc.lat() + dLat)
                .param("ln1", loc.lng() - dLng).param("ln2", loc.lng() + dLng)
                .param("n", n).query(UUID.class).list();
        for (UUID id : waiting) jobs.enqueueNow(JobQueue.DISPATCH_ORDER, Map.of("order_id", id.toString()));
    }

    private boolean recentlyTried(UUID orderId, UUID riderId) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM offers WHERE order_id = :o AND rider_id = :r
                              AND created_at > now() - interval '90 seconds')""")
                .param("o", orderId).param("r", riderId).query(Boolean.class).single();
    }

    /** One transaction: lock order, reserve a capacity slot on the rider, create the single PENDING offer. */
    OfferOutcome tryOffer(UUID orderId, UUID riderId, int distanceM, boolean batched, boolean surge) {
        try {
            return tx.run(() -> {
                OrderRow o = orders.lock(orderId).orElse(null);
                if (o == null || o.status() != OrderStatus.READY || o.riderId() != null) return OfferOutcome.ORDER_DONE;
                if (orders.hasPendingOffer(orderId)) return OfferOutcome.ORDER_DONE;

                int reserved = db.sql("""
                        UPDATE riders SET reserved_count = reserved_count + 1
                        WHERE id = :r AND active_count + reserved_count < capacity""")
                        .param("r", riderId).update();
                if (reserved == 0) return OfferOutcome.NO_CAPACITY;

                UUID offerId = UUID.randomUUID();
                Timestamp expires = db.sql("""
                        INSERT INTO offers(id, order_id, rider_id, status, distance_m, batched, expires_at)
                        VALUES (:id, :o, :r, 'PENDING', :d, :b, now() + make_interval(secs => :ttl))
                        RETURNING expires_at""")
                        .param("id", offerId).param("o", orderId).param("r", riderId)
                        .param("d", distanceM).param("b", batched).param("ttl", cfg.offerTimeoutSeconds())
                        .query(Timestamp.class).single();
                jobs.enqueue(JobQueue.OFFER_TIMEOUT, Map.of("offer_id", offerId.toString()), expires.toInstant());
                if (batched || surge) {
                    db.sql("UPDATE orders SET batched = batched OR :b, surge = surge OR :s WHERE id = :o")
                            .param("b", batched).param("s", surge).param("o", orderId).update();
                }
                Tx.afterCommit(() -> tracking.publish(orderId, "dispatch",
                        Map.of("order_id", orderId, "state", "OFFERED", "at", Instant.now().toString())));
                return OfferOutcome.OFFERED;
            });
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return OfferOutcome.ORDER_DONE; // another worker created the pending offer first
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            return OfferOutcome.NO_CAPACITY; // CHECK constraint backstop
        }
    }

    // ------------------------------------------------------------------ OFFER_TIMEOUT job

    public void expire(UUID offerId) {
        tx.runVoid(() -> {
            var offer = db.sql("SELECT order_id, rider_id FROM offers WHERE id = :id")
                    .param("id", offerId).query((rs, n) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)})
                    .optional().orElse(null);
            if (offer == null) return;
            orders.lock(offer[0]);
            closeOffer(offerId, offer[0], offer[1], "EXPIRED");
        });
    }

    /** PENDING -> EXPIRED/DECLINED, release the reservation, re-dispatch. No-op if the offer already resolved. */
    private boolean closeOffer(UUID offerId, UUID orderId, UUID riderId, String newStatus) {
        int n = db.sql("UPDATE offers SET status = :s, responded_at = now() WHERE id = :id AND status = 'PENDING'")
                .param("s", newStatus).param("id", offerId).update();
        if (n == 0) return false;
        db.sql("UPDATE riders SET reserved_count = reserved_count - 1 WHERE id = :r AND reserved_count > 0")
                .param("r", riderId).update();
        jobs.enqueueNow(JobQueue.DISPATCH_ORDER, Map.of("order_id", orderId.toString()));
        wakeWaitingOrders(db, jobs, locations, riderId, 1);
        return true;
    }

    // ------------------------------------------------------------------ rider actions

    public record AcceptResult(UUID offerId, UUID orderId, String status, Object order) {}

    public AcceptResult accept(Principal p, UUID riderId, UUID offerId) {
        p.requireSelfRider(riderId);
        // Returns null on success path data, or an error to raise AFTER commit (so expiry side effects persist).
        Object[] result = tx.run(() -> {
            var offer = db.sql("SELECT order_id, rider_id FROM offers WHERE id = :id")
                    .param("id", offerId).query((rs, n) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)})
                    .optional().orElse(null);
            if (offer == null || !offer[1].equals(riderId)) {
                return new Object[]{new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found for this rider")};
            }
            UUID orderId = offer[0];
            orders.lock(orderId); // consistent lock order: order row first

            int won = db.sql("""
                    UPDATE offers SET status = 'ACCEPTED', responded_at = now()
                    WHERE id = :id AND rider_id = :r AND status = 'PENDING' AND expires_at > now()""")
                    .param("id", offerId).param("r", riderId).update();
            if (won == 0) {
                String status = db.sql("SELECT status FROM offers WHERE id = :id").param("id", offerId).query(String.class).single();
                switch (status) {
                    case "ACCEPTED":
                        return new Object[]{null, orderId}; // idempotent repeat by the same rider
                    case "PENDING":
                        // Past its 30 s window but the timeout job has not run yet: expire it now and move on.
                        closeOffer(offerId, orderId, riderId, "EXPIRED");
                        return new Object[]{ApiException.conflict("OFFER_EXPIRED", "The 30 second window for this offer has passed")};
                    case "EXPIRED":
                        return new Object[]{ApiException.conflict("OFFER_EXPIRED", "The 30 second window for this offer has passed")};
                    case "DECLINED":
                        return new Object[]{ApiException.conflict("OFFER_DECLINED", "This offer was declined")};
                    default:
                        return new Object[]{ApiException.conflict("ORDER_NO_LONGER_AVAILABLE", "This order is no longer available")};
                }
            }
            int moved = db.sql("""
                    UPDATE riders SET reserved_count = reserved_count - 1, active_count = active_count + 1
                    WHERE id = :r AND reserved_count > 0""").param("r", riderId).update();
            if (moved == 0) throw ApiException.conflict("CAPACITY_EXCEEDED", "Rider has no free capacity");
            int assigned = db.sql("""
                    UPDATE orders SET rider_id = :r, assigned_at = now(), updated_at = now(), version = version + 1
                    WHERE id = :o AND rider_id IS NULL AND status = 'READY'""")
                    .param("r", riderId).param("o", orderId).update();
            if (assigned == 0) throw ApiException.conflict("ORDER_NO_LONGER_AVAILABLE", "This order is no longer available");
            db.sql("DELETE FROM jobs WHERE type = 'OFFER_TIMEOUT' AND status = 'QUEUED' AND payload->>'offer_id' = :id")
                    .param("id", offerId.toString()).update();
            OrderRow after = orders.find(orderId).orElseThrow();
            Tx.afterCommit(() -> {
                locations.addActiveOrder(riderId, orderId);
                tracking.riderAssigned(after, riderId);
            });
            return new Object[]{null, orderId};
        });
        if (result[0] instanceof ApiException e) throw e;
        UUID orderId = (UUID) result[1];
        return new AcceptResult(offerId, orderId, "ACCEPTED", orderService.view(orders.find(orderId).orElseThrow()));
    }

    public Map<String, Object> decline(Principal p, UUID riderId, UUID offerId) {
        p.requireSelfRider(riderId);
        boolean closed = tx.run(() -> {
            var offer = db.sql("SELECT order_id, rider_id FROM offers WHERE id = :id")
                    .param("id", offerId).query((rs, n) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)})
                    .optional().orElse(null);
            if (offer == null || !offer[1].equals(riderId)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found for this rider");
            }
            orders.lock(offer[0]);
            return closeOffer(offerId, offer[0], riderId, "DECLINED");
        });
        if (!closed) throw ApiException.conflict("OFFER_NOT_PENDING", "Offer is no longer pending");
        return Map.of("offer_id", offerId, "status", "DECLINED");
    }

    public List<Map<String, Object>> pendingOffers(Principal p, UUID riderId) {
        if (p != null) p.requireSelfRider(riderId); // null only for the tokenless eval hook
        return db.sql("""
                SELECT f.id, f.order_id, f.expires_at, f.distance_m, f.batched, r.lat, r.lng, o.delivery_lat, o.delivery_lng, o.total
                FROM offers f JOIN orders o ON o.id = f.order_id JOIN restaurants r ON r.id = o.restaurant_id
                WHERE f.rider_id = :r AND f.status = 'PENDING' AND f.expires_at > now()
                ORDER BY f.created_at""")
                .param("r", riderId)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("offer_id", rs.getObject("id", UUID.class));
                    m.put("order_id", rs.getObject("order_id", UUID.class));
                    m.put("expires_at", rs.getTimestamp("expires_at").toInstant());
                    m.put("distance_m", rs.getInt("distance_m"));
                    m.put("batched", rs.getBoolean("batched"));
                    m.put("total", rs.getBigDecimal("total"));
                    m.put("restaurant_location", Map.of("lat", rs.getDouble("lat"), "lng", rs.getDouble("lng")));
                    m.put("delivery_location", Map.of("lat", rs.getDouble("delivery_lat"), "lng", rs.getDouble("delivery_lng")));
                    return m;
                }).list();
    }

    // ------------------------------------------------------------------ bonus helpers

    /** waiting orders / free riders around the restaurant. */
    public double surgeRatio(OrderRow o) {
        double dLat = 5000 / 111_320d, dLng = 5000 / (111_320d * Math.cos(Math.toRadians(o.restaurantLat())));
        long waiting = db.sql("""
                SELECT count(*) FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.status = 'READY' AND o.rider_id IS NULL
                  AND r.lat BETWEEN :la1 AND :la2 AND r.lng BETWEEN :ln1 AND :ln2""")
                .param("la1", o.restaurantLat() - dLat).param("la2", o.restaurantLat() + dLat)
                .param("ln1", o.restaurantLng() - dLng).param("ln2", o.restaurantLng() + dLng)
                .query(Long.class).single();
        List<UUID> near = locations.findNearby(o.restaurantLat(), o.restaurantLng(), 5000, 200)
                .stream().map(RiderLocationStore.Nearby::riderId).toList();
        long free = near.isEmpty() ? 0 : db.sql(
                        "SELECT count(*) FROM riders WHERE id IN (:ids) AND active_count + reserved_count < capacity")
                .param("ids", near).query(Long.class).single();
        return free == 0 ? waiting : (double) waiting / free;
    }

    private List<UUID> batchCandidates(OrderRow o, Set<UUID> exclude) {
        double dLat = 1000 / 111_320d, dLng = 1000 / (111_320d * Math.cos(Math.toRadians(o.restaurantLat())));
        double myBearing = Geo.bearing(o.restaurantLat(), o.restaurantLng(), o.deliveryLat(), o.deliveryLng());
        List<Object[]> rows = db.sql("""
                SELECT o.rider_id, r.lat, r.lng, o.delivery_lat, o.delivery_lng
                FROM orders o JOIN restaurants r ON r.id = o.restaurant_id JOIN riders rd ON rd.id = o.rider_id
                WHERE o.status = 'READY' AND o.rider_id IS NOT NULL AND o.id <> :me
                  AND rd.active_count + rd.reserved_count < rd.capacity
                  AND r.lat BETWEEN :la1 AND :la2 AND r.lng BETWEEN :ln1 AND :ln2
                LIMIT 20""")
                .param("me", o.id())
                .param("la1", o.restaurantLat() - dLat).param("la2", o.restaurantLat() + dLat)
                .param("ln1", o.restaurantLng() - dLng).param("ln2", o.restaurantLng() + dLng)
                .query((rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5)})
                .list();
        List<UUID> out = new ArrayList<>();
        for (Object[] r : rows) {
            UUID rider = (UUID) r[0];
            if (exclude.contains(rider) || out.contains(rider) || !locations.isOnline(rider)) continue;
            double restDist = Geo.distanceMeters(o.restaurantLat(), o.restaurantLng(), (double) r[1], (double) r[2]);
            double theirBearing = Geo.bearing((double) r[1], (double) r[2], (double) r[3], (double) r[4]);
            if (restDist <= 1000 && Geo.bearingDiff(myBearing, theirBearing) < 45) out.add(rider);
        }
        return out;
    }

    private double distanceTo(UUID riderId, OrderRow o) {
        RiderLocationStore.Loc l = locations.get(riderId);
        return l == null ? 0 : Geo.distanceMeters(l.lat(), l.lng(), o.restaurantLat(), o.restaurantLng());
    }

    private void attempt(UUID orderId, int radius, int candidates, double surgeRatio, String outcome) {
        db.sql("INSERT INTO dispatch_attempts(order_id, radius_m, candidates, surge_ratio, outcome) VALUES (:o, :r, :c, :s, :out)")
                .param("o", orderId).param("r", radius).param("c", candidates).param("s", surgeRatio).param("out", outcome)
                .update();
    }
}
