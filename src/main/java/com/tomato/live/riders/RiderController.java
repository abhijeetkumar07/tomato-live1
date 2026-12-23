package com.tomato.live.riders;

import com.tomato.live.auth.Principal;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.AppProperties;
import com.tomato.live.dispatch.DispatchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{riderId}")
@Tag(name = "Riders")
public class RiderController {
    private final LocationService locationService;
    private final RiderLocationStore store;
    private final DispatchService dispatch;
    private final AppProperties props;

    public RiderController(LocationService locationService, RiderLocationStore store, DispatchService dispatch,
                           AppProperties props) {
        this.locationService = locationService;
        this.store = store;
        this.dispatch = dispatch;
        this.props = props;
    }

    public record LocationPing(Double lat, Double lng, Double speedMps, Double heading) {}

    @PostMapping("/location")
    @Operation(summary = "Rider location ping (every ~5 s). Body {\"lat\", \"lng\"}. Riders silent for 60 s go offline.")
    public ResponseEntity<Map<String, Object>> location(@PathVariable UUID riderId, @RequestBody(required = false) LocationPing ping) {
        Principal.current().requireSelfRider(riderId);
        if (ping == null || ping.lat() == null || ping.lng() == null) {
            throw ApiException.badRequest("lat and lng are required",
                    List.of(Map.of("field", "lat", "message", "is required"), Map.of("field", "lng", "message", "is required")));
        }
        var loc = locationService.record(riderId, ping.lat(), ping.lng(), ping.speedMps());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", true);
        out.put("rider_id", riderId);
        out.put("lat", loc.lat());
        out.put("lng", loc.lng());
        out.put("ts", Instant.ofEpochMilli(loc.ts()));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    @GetMapping("/location")
    @Operation(summary = "Last known location of a rider (the rider or admin).")
    public Map<String, Object> lastLocation(@PathVariable UUID riderId) {
        Principal.current().requireSelfRider(riderId);
        var loc = store.get(riderId);
        if (loc == null) throw ApiException.notFound("Location");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rider_id", riderId);
        out.put("lat", loc.lat());
        out.put("lng", loc.lng());
        out.put("speed_mps", loc.speedMps());
        out.put("ts", Instant.ofEpochMilli(loc.ts()));
        out.put("online", store.isOnline(riderId));
        return out;
    }

    @GetMapping("/offers")
    @Operation(summary = "Pending, unexpired offers for this rider: {\"offers\": [{\"offer_id\", \"order_id\", ...}]}.")
    public Map<String, Object> offers(@PathVariable UUID riderId) {
        Principal p = Principal.currentOrNull();
        if (p == null && !props.eval().hooksEnabled()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid bearer token");
        }
        return Map.of("offers", dispatch.pendingOffers(p, riderId));
    }

    @PostMapping("/offers/{offerId}/accept")
    @Operation(summary = "Accept an offer within 30 s.",
            description = "Exactly one rider can win an order. Late accept -> 409 OFFER_EXPIRED (the order has already moved "
                    + "to the next rider). Repeating a successful accept returns 200 with the same result.")
    public DispatchService.AcceptResult accept(@PathVariable UUID riderId, @PathVariable UUID offerId) {
        return dispatch.accept(Principal.current(), riderId, offerId);
    }

    @PostMapping("/offers/{offerId}/decline")
    @Operation(summary = "Decline an offer; the order moves to the next rider immediately.")
    public Map<String, Object> decline(@PathVariable UUID riderId, @PathVariable UUID offerId) {
        return dispatch.decline(Principal.current(), riderId, offerId);
    }
}
