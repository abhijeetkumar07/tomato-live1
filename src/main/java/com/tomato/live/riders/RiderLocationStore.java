package com.tomato.live.riders;

import com.tomato.live.common.AppProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * All rider location state lives in Redis, never in Postgres on the hot path.
 *
 * riders:geo           GEO set of online riders (member = rider id)
 * riders:lastseen      ZSET rider id -> last ping epoch ms
 * rider:{id}:loc       HASH lat, lng, ts, speed (EWMA m/s)
 * rider:{id}:orders    SET of order ids the rider currently carries (for tracking fan-out)
 */
@Component
public class RiderLocationStore {
    public static final String GEO = "riders:geo";
    public static final String LAST_SEEN = "riders:lastseen";

    private final StringRedisTemplate redis;
    private final long offlineAfterMs;

    public RiderLocationStore(StringRedisTemplate redis, AppProperties props) {
        this.redis = redis;
        this.offlineAfterMs = props.location().offlineAfterSeconds() * 1000L;
    }

    public static String locKey(UUID riderId) { return "rider:" + riderId + ":loc"; }
    public static String ordersKey(UUID riderId) { return "rider:" + riderId + ":orders"; }

    public record Loc(double lat, double lng, long ts, double speedMps) {}
    public record Nearby(UUID riderId, double distanceMeters) {}

    public long offlineAfterMs() { return offlineAfterMs; }

    public Loc get(UUID riderId) {
        Map<Object, Object> h = redis.opsForHash().entries(locKey(riderId));
        if (h == null || h.isEmpty() || h.get("lat") == null) return null;
        return new Loc(Double.parseDouble((String) h.get("lat")), Double.parseDouble((String) h.get("lng")),
                Long.parseLong((String) h.get("ts")),
                h.get("speed") == null ? 0 : Double.parseDouble((String) h.get("speed")));
    }

    /** One round trip: GEOADD + ZADD + HSET. */
    public void write(UUID riderId, double lat, double lng, long ts, double speed) {
        String id = riderId.toString();
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public Object execute(RedisOperations ops) throws DataAccessException {
                ops.opsForGeo().add(GEO, new Point(lng, lat), id);
                ops.opsForZSet().add(LAST_SEEN, id, ts);
                Map<String, String> m = new HashMap<>();
                m.put("lat", Double.toString(lat));
                m.put("lng", Double.toString(lng));
                m.put("ts", Long.toString(ts));
                m.put("speed", Double.toString(speed));
                ops.opsForHash().putAll(locKey(riderId), m);
                return null;
            }
        });
    }

    /** Batch write used by the eval hook when seeding many riders at once. */
    public void writeMany(Map<UUID, double[]> positions, long ts) {
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public Object execute(RedisOperations ops) throws DataAccessException {
                positions.forEach((riderId, p) -> {
                    String id = riderId.toString();
                    ops.opsForGeo().add(GEO, new Point(p[1], p[0]), id);
                    ops.opsForZSet().add(LAST_SEEN, id, ts);
                    ops.opsForHash().putAll(locKey(riderId), Map.of(
                            "lat", Double.toString(p[0]), "lng", Double.toString(p[1]),
                            "ts", Long.toString(ts), "speed", "0"));
                });
                return null;
            }
        });
    }

    /** Nearest riders within the radius whose last ping is fresh, nearest first. */
    public List<Nearby> findNearby(double lat, double lng, double radiusMeters, int limit) {
        var args = RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                .includeDistance().sortAscending().limit(limit);
        var results = redis.opsForGeo().search(GEO, GeoReference.fromCoordinate(new Point(lng, lat)),
                new Distance(radiusMeters, RedisGeoCommands.DistanceUnit.METERS), args);
        if (results == null || results.getContent().isEmpty()) return List.of();
        List<String> ids = new ArrayList<>();
        List<Double> dists = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results.getContent()) {
            ids.add(r.getContent().getName());
            dists.add(r.getDistance().getValue());
        }
        List<Double> seen = redis.opsForZSet().score(LAST_SEEN, ids.toArray());
        long freshAfter = System.currentTimeMillis() - offlineAfterMs;
        List<Nearby> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            Double s = seen == null ? null : seen.get(i);
            if (s != null && s >= freshAfter) out.add(new Nearby(UUID.fromString(ids.get(i)), dists.get(i)));
        }
        return out;
    }

    public boolean isOnline(UUID riderId) {
        Double s = redis.opsForZSet().score(LAST_SEEN, riderId.toString());
        return s != null && s >= System.currentTimeMillis() - offlineAfterMs;
    }

    /** Riders whose last ping is older than the offline threshold. */
    public Set<String> stale(long nowMs) {
        Set<String> s = redis.opsForZSet().rangeByScore(LAST_SEEN, 0, nowMs - offlineAfterMs);
        return s == null ? Set.of() : s;
    }

    public void removeFromGeo(Collection<String> riderIds) {
        if (riderIds.isEmpty()) return;
        redis.opsForGeo().remove(GEO, riderIds.toArray(new String[0]));
        redis.opsForZSet().remove(LAST_SEEN, riderIds.toArray());
    }

    public Set<String> activeOrders(UUID riderId) {
        Set<String> s = redis.opsForSet().members(ordersKey(riderId));
        return s == null ? Set.of() : s;
    }

    public void addActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().add(ordersKey(riderId), orderId.toString());
    }

    public void removeActiveOrder(UUID riderId, UUID orderId) {
        redis.opsForSet().remove(ordersKey(riderId), orderId.toString());
    }

    public long onlineCount() {
        Long n = redis.opsForZSet().count(LAST_SEEN, System.currentTimeMillis() - offlineAfterMs, Double.MAX_VALUE);
        return n == null ? 0 : n;
    }
}
