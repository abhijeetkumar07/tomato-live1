package com.tomato.live.riders;

import com.tomato.live.common.ApiException;
import com.tomato.live.common.Geo;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Location ingestion. A ping costs one Redis read + one Redis pipeline; Postgres is touched only on the
 * offline -> online edge. Riders silent for 60 s drop out of the GEO set (and out of dispatch).
 */
@Service
public class LocationService {
    private static final Logger log = LoggerFactory.getLogger(LocationService.class);

    private final RiderLocationStore store;
    private final TrackingService tracking;
    private final JdbcClient db;

    public LocationService(RiderLocationStore store, TrackingService tracking, JdbcClient db) {
        this.store = store;
        this.tracking = tracking;
        this.db = db;
    }

    public RiderLocationStore.Loc record(UUID riderId, double lat, double lng, Double speedHint) {
        if (!Geo.validLat(lat) || !Geo.validLng(lng)) {
            throw ApiException.badRequest("lat must be -90..90 and lng -180..180");
        }
        long now = System.currentTimeMillis();
        RiderLocationStore.Loc prev = store.get(riderId);
        double speed = prev == null ? 0
                : EtaService.nextSpeed(prev.speedMps(), prev.lat(), prev.lng(), prev.ts(), lat, lng, now);
        if (speedHint != null && speedHint >= 0 && speedHint < 40) {
            speed = speed <= 0 ? speedHint : 0.5 * speed + 0.5 * speedHint;
        }
        store.write(riderId, lat, lng, now, speed);

        boolean wasOffline = prev == null || now - prev.ts() > store.offlineAfterMs();
        if (wasOffline) {
            int n = db.sql("UPDATE riders SET online = TRUE, last_seen_at = now() WHERE id = :id")
                    .param("id", riderId).update();
            if (n == 0) throw ApiException.notFound("Rider");
        }
        RiderLocationStore.Loc loc = new RiderLocationStore.Loc(lat, lng, now, speed);
        Set<String> carrying = store.activeOrders(riderId);
        if (!carrying.isEmpty()) tracking.riderMoved(riderId, loc, carrying);
        return loc;
    }

    /** Offline detection: every 5 s, riders whose last ping is older than 60 s leave the GEO set. */
    @Scheduled(fixedRate = 5000, initialDelay = 5000)
    public void sweepOffline() {
        try {
            Set<String> stale = store.stale(System.currentTimeMillis());
            if (stale.isEmpty()) return;
            store.removeFromGeo(stale);
            List<UUID> ids = stale.stream().map(UUID::fromString).toList();
            db.sql("UPDATE riders SET online = FALSE WHERE id IN (:ids)").param("ids", ids).update();
            log.info("Marked {} riders offline", ids.size());
        } catch (Exception e) {
            log.warn("offline sweep failed: {}", e.toString());
        }
    }
}
