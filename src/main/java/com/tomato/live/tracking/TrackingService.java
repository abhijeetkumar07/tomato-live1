package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Producer side of live tracking. Every event goes through Redis pub/sub channel
 * track:order:{id}, so any app instance holding the customer's SSE connection receives it.
 *
 * order:{id}:geo caches what the ping path needs (restaurant, drop-off, phase) so a rider ping
 * never touches Postgres.
 */
@Service
public class TrackingService {
    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    public static final String CHANNEL_PREFIX = "track:order:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final EtaService eta;
    private final RiderLocationStore locations;

    public TrackingService(StringRedisTemplate redis, ObjectMapper mapper, EtaService eta, RiderLocationStore locations) {
        this.redis = redis;
        this.mapper = mapper;
        this.eta = eta;
        this.locations = locations;
    }

    static String geoKey(UUID orderId) { return "order:" + orderId + ":geo"; }

    public void publish(UUID orderId, String event, Map<String, Object> data) {
        try {
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("event", event);
            msg.put("data", data);
            redis.convertAndSend(CHANNEL_PREFIX + orderId, mapper.writeValueAsString(msg));
        } catch (Exception e) {
            log.warn("publish failed for order {}: {}", orderId, e.toString());
        }
    }

    /** Status change committed. */
    public void statusChanged(OrderRow o) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("order_id", o.id());
        d.put("status", o.status().name());
        d.put("rider_id", o.riderId());
        d.put("at", Instant.now().toString());
        publish(o.id(), "status", d);
        if (o.status() == OrderStatus.PICKED_UP) {
            redis.opsForHash().put(geoKey(o.id()), "phase", EtaService.TO_CUSTOMER);
            pushEta(o.id(), o.riderId());
        }
        if (o.status().terminal()) {
            redis.delete(geoKey(o.id()));
        }
    }

    /** A rider accepted the offer. */
    public void riderAssigned(OrderRow o, UUID riderId) {
        Map<String, String> geo = new LinkedHashMap<>();
        geo.put("rlat", Double.toString(o.restaurantLat()));
        geo.put("rlng", Double.toString(o.restaurantLng()));
        geo.put("dlat", Double.toString(o.deliveryLat()));
        geo.put("dlng", Double.toString(o.deliveryLng()));
        geo.put("phase", EtaService.TO_RESTAURANT);
        geo.put("rider", riderId.toString());
        redis.opsForHash().putAll(geoKey(o.id()), geo);
        redis.expire(geoKey(o.id()), 6, TimeUnit.HOURS);

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("order_id", o.id());
        d.put("status", o.status().name());
        d.put("rider_id", riderId);
        d.put("at", Instant.now().toString());
        publish(o.id(), "assigned", d);
        pushLocation(o.id(), riderId, locations.get(riderId));
    }

    /** Called on every rider ping for the orders that rider carries. */
    public void riderMoved(UUID riderId, RiderLocationStore.Loc loc, Collection<String> orderIds) {
        for (String id : orderIds) {
            pushLocation(UUID.fromString(id), riderId, loc);
        }
    }

    private void pushEta(UUID orderId, UUID riderId) {
        if (riderId == null) return;
        pushLocation(orderId, riderId, locations.get(riderId));
    }

    private void pushLocation(UUID orderId, UUID riderId, RiderLocationStore.Loc loc) {
        if (loc == null) return;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("order_id", orderId);
        d.put("rider_id", riderId);
        d.put("lat", loc.lat());
        d.put("lng", loc.lng());
        d.put("ts", Instant.ofEpochMilli(loc.ts()).toString());
        publish(orderId, "location", d);

        EtaService.Eta e = etaFromCache(orderId, loc);
        if (e != null) {
            Map<String, Object> ed = new LinkedHashMap<>();
            ed.put("order_id", orderId);
            ed.put("eta_seconds", e.seconds());
            ed.put("distance_m", e.distanceMeters());
            ed.put("phase", e.phase());
            ed.put("speed_mps", e.speedMps());
            ed.put("computed_at", Instant.now().toString());
            publish(orderId, "eta", ed);
        }
    }

    private EtaService.Eta etaFromCache(UUID orderId, RiderLocationStore.Loc loc) {
        Map<Object, Object> g = redis.opsForHash().entries(geoKey(orderId));
        if (g == null || g.get("phase") == null) return null;
        return eta.compute((String) g.get("phase"), loc.lat(), loc.lng(), loc.speedMps(),
                d(g, "rlat"), d(g, "rlng"), d(g, "dlat"), d(g, "dlng"));
    }

    /** ETA for GET /api/orders/{id} and the SSE snapshot. */
    public EtaService.Eta etaFor(OrderRow o) {
        if (o.riderId() == null) return null;
        String phase = switch (o.status()) {
            case READY -> EtaService.TO_RESTAURANT;
            case PICKED_UP -> EtaService.TO_CUSTOMER;
            default -> null;
        };
        if (phase == null) return null;
        RiderLocationStore.Loc loc = locations.get(o.riderId());
        if (loc == null) return null;
        return eta.compute(phase, loc.lat(), loc.lng(), loc.speedMps(),
                o.restaurantLat(), o.restaurantLng(), o.deliveryLat(), o.deliveryLng());
    }

    private static double d(Map<Object, Object> m, String k) {
        return Double.parseDouble((String) m.get(k));
    }
}
