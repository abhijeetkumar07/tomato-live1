package com.tomato.live.tracking;

import com.tomato.live.auth.Principal;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderService;
import com.tomato.live.riders.RiderLocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@Tag(name = "Tracking")
public class TrackingController {
    private static final long STREAM_TIMEOUT_MS = 60 * 60 * 1000L;

    private final OrderService orders;
    private final TrackingHub hub;
    private final TrackingService tracking;
    private final RiderLocationStore locations;

    public TrackingController(OrderService orders, TrackingHub hub, TrackingService tracking, RiderLocationStore locations) {
        this.orders = orders;
        this.hub = hub;
        this.tracking = tracking;
        this.locations = locations;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Live tracking (Server-Sent Events).",
            description = "Auth: Bearer header, or ?token=<jwt> for browser EventSource. Events: snapshot (on connect), "
                    + "status, assigned, dispatch, location {lat, lng, ts}, eta {eta_seconds, distance_m, phase}. "
                    + "Heartbeat comment every 15 s. The stream closes after DELIVERED or CANCELLED.")
    public SseEmitter track(@PathVariable UUID id, HttpServletResponse response) {
        Principal p = Principal.current();
        OrderRow o = orders.getRow(p, id);
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        hub.register(id, emitter);
        hub.send(id, emitter, "snapshot", snapshot(o));
        if (o.status().terminal()) emitter.complete();
        return emitter;
    }

    private Map<String, Object> snapshot(OrderRow o) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("order_id", o.id());
        s.put("status", o.status().name());
        s.put("rider_id", o.riderId());
        s.put("finding_rider", o.riderId() == null && o.status().name().equals("READY"));
        RiderLocationStore.Loc loc = o.riderId() == null ? null : locations.get(o.riderId());
        s.put("rider_location", loc == null ? null
                : Map.of("lat", loc.lat(), "lng", loc.lng(), "ts", Instant.ofEpochMilli(loc.ts()).toString()));
        EtaService.Eta eta = tracking.etaFor(o);
        s.put("eta_seconds", eta == null ? null : eta.seconds());
        s.put("phase", eta == null ? null : eta.phase());
        s.put("restaurant_location", Map.of("lat", o.restaurantLat(), "lng", o.restaurantLng()));
        s.put("delivery_location", Map.of("lat", o.deliveryLat(), "lng", o.deliveryLng()));
        s.put("updated_at", o.updatedAt());
        return s;
    }
}
