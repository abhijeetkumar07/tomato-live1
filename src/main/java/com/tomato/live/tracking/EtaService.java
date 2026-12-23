package com.tomato.live.tracking;

import com.tomato.live.common.AppProperties;
import com.tomato.live.common.Geo;
import org.springframework.stereotype.Service;

/**
 * ETA = road distance / rider speed (+ a pickup handover buffer before pickup).
 * Road distance = straight-line distance x road factor (1.3). Speed = EWMA of observed
 * speed from consecutive pings, clamped to a sane city range, defaulting to ~20 km/h.
 */
@Service
public class EtaService {
    public static final String TO_RESTAURANT = "TO_RESTAURANT";
    public static final String TO_CUSTOMER = "TO_CUSTOMER";

    private final AppProperties.Eta cfg;

    public EtaService(AppProperties props) {
        this.cfg = props.eta();
    }

    public record Eta(long seconds, long distanceMeters, String phase, double speedMps) {}

    public Eta compute(String phase, double riderLat, double riderLng, double speedMps,
                       double restLat, double restLng, double dropLat, double dropLng) {
        double straight;
        int buffer = 0;
        if (TO_RESTAURANT.equals(phase)) {
            straight = Geo.distanceMeters(riderLat, riderLng, restLat, restLng)
                    + Geo.distanceMeters(restLat, restLng, dropLat, dropLng);
            buffer = cfg.handoverSeconds();
        } else {
            straight = Geo.distanceMeters(riderLat, riderLng, dropLat, dropLng);
        }
        double road = straight * cfg.roadFactor();
        double speed = speedMps > 0.5 ? Math.max(3.0, Math.min(12.0, speedMps)) : cfg.defaultSpeedMps();
        long seconds = Math.round(road / speed) + buffer;
        return new Eta(seconds, Math.round(road), phase, Math.round(speed * 10) / 10.0);
    }

    /** Speed update from two consecutive pings (EWMA, alpha 0.3). */
    public static double nextSpeed(double prevSpeed, double prevLat, double prevLng, long prevTs,
                                   double lat, double lng, long ts) {
        long dtMs = ts - prevTs;
        if (dtMs < 1000 || dtMs > 120_000) return prevSpeed;
        double inst = Geo.distanceMeters(prevLat, prevLng, lat, lng) / (dtMs / 1000.0);
        if (inst > 40) return prevSpeed; // GPS jump, ignore
        return prevSpeed <= 0 ? inst : 0.3 * inst + 0.7 * prevSpeed;
    }
}
