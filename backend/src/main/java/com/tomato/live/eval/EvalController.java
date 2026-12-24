package com.tomato.live.eval;

import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.AppProperties;
import com.tomato.live.common.Geo;
import com.tomato.live.riders.RiderLocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Test hook used by the graders. Enabled only when EVAL_HOOKS_ENABLED=true; otherwise it answers 404.
 */
@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval hooks")
public class EvalController {
    private static final int MAX_PER_KIND = 2000;

    private final AppProperties props;
    private final JdbcTemplate jdbc;
    private final JwtService jwt;
    private final RiderLocationStore locations;
    private final TransactionTemplate tx;

    public EvalController(AppProperties props, JdbcTemplate jdbc, JwtService jwt, RiderLocationStore locations,
                          TransactionTemplate tx) {
        this.props = props;
        this.jdbc = jdbc;
        this.jwt = jwt;
        this.locations = locations;
        this.tx = tx;
    }

    public record Near(Double lat, Double lng) {}

    public record ActorsRequest(Integer riders, Integer restaurants, Integer customers, Near near, Integer riderCapacity) {}

    @PostMapping("/actors")
    @SecurityRequirements
    @Operation(summary = "Create test riders, restaurants and customers near a point, with tokens.",
            description = "Body: {\"riders\": n, \"restaurants\": n, \"customers\": n, \"near\": {\"lat\", \"lng\"}, "
                    + "\"rider_capacity\": 2}. Riders start online at random points within 3 km.")
    public Map<String, Object> actors(@RequestBody(required = false) ActorsRequest req) {
        if (!props.eval().hooksEnabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No route for api/eval/actors");
        }
        if (req == null) req = new ActorsRequest(0, 0, 0, null, 2);
        int nRiders = clamp(req.riders()), nRest = clamp(req.restaurants()), nCust = clamp(req.customers());
        int capacity = req.riderCapacity() == null ? 2 : req.riderCapacity();
        if (capacity < 1 || capacity > 10) throw ApiException.badRequest("rider_capacity must be 1..10");
        double lat = req.near() != null && req.near().lat() != null ? req.near().lat() : 28.4595;
        double lng = req.near() != null && req.near().lng() != null ? req.near().lng() : 77.0266;
        if (!Geo.validLat(lat) || !Geo.validLng(lng)) throw ApiException.badRequest("near must be a valid lat/lng");

        List<Object[]> riderRows = new ArrayList<>(), restRows = new ArrayList<>(), custRows = new ArrayList<>();
        Map<UUID, double[]> riderPos = new LinkedHashMap<>();
        List<Map<String, Object>> riders = new ArrayList<>(), restaurants = new ArrayList<>(), customers = new ArrayList<>();

        for (int i = 0; i < nRiders; i++) {
            UUID id = UUID.randomUUID();
            double[] p = Geo.randomNear(lat, lng, 3000);
            riderPos.put(id, p);
            riderRows.add(new Object[]{id, "Rider " + shortId(id), capacity});
            riders.add(Map.of("id", id, "token", jwt.issue(id, Role.RIDER), "capacity", capacity,
                    "lat", p[0], "lng", p[1]));
        }
        for (int i = 0; i < nRest; i++) {
            UUID id = UUID.randomUUID();
            double[] p = Geo.randomNear(lat, lng, 2000);
            restRows.add(new Object[]{id, "Restaurant " + shortId(id), p[0], p[1]});
            restaurants.add(Map.of("id", id, "token", jwt.issue(id, Role.RESTAURANT), "lat", p[0], "lng", p[1]));
        }
        for (int i = 0; i < nCust; i++) {
            UUID id = UUID.randomUUID();
            double[] p = Geo.randomNear(lat, lng, 2500);
            custRows.add(new Object[]{id, "Customer " + shortId(id), p[0], p[1]});
            customers.add(Map.of("id", id, "token", jwt.issue(id, Role.CUSTOMER), "lat", p[0], "lng", p[1]));
        }

        tx.executeWithoutResult(s -> {
            if (!riderRows.isEmpty()) jdbc.batchUpdate(
                    "INSERT INTO riders(id, name, capacity, online, last_seen_at) VALUES (?, ?, ?, TRUE, now())", riderRows);
            if (!restRows.isEmpty()) jdbc.batchUpdate(
                    "INSERT INTO restaurants(id, name, lat, lng) VALUES (?, ?, ?, ?)", restRows);
            if (!custRows.isEmpty()) jdbc.batchUpdate(
                    "INSERT INTO customers(id, name, lat, lng) VALUES (?, ?, ?, ?)", custRows);
        });
        if (!riderPos.isEmpty()) locations.writeMany(riderPos, System.currentTimeMillis());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("riders", riders);
        out.put("restaurants", restaurants);
        out.put("customers", customers);
        return out;
    }

    private static int clamp(Integer n) {
        if (n == null) return 0;
        if (n < 0) throw ApiException.badRequest("counts must be >= 0");
        return Math.min(n, MAX_PER_KIND);
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 8);
    }
}
