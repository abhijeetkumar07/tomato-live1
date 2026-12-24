package com.tomato.live.admin;

import com.tomato.live.auth.Principal;
import com.tomato.live.auth.Role;
import com.tomato.live.dispatch.JobWorker;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.tracking.TrackingHub;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
@Tag(name = "Admin / ops")
public class AdminController {
    private final JdbcClient db;
    private final RiderLocationStore locations;
    private final JobWorker worker;
    private final TrackingHub hub;

    public AdminController(JdbcClient db, RiderLocationStore locations, JobWorker worker, TrackingHub hub) {
        this.db = db;
        this.locations = locations;
        this.worker = worker;
        this.hub = hub;
    }

    @GetMapping("/dispatch/stats")
    @Operation(summary = "Dispatch health and the safety invariants (all violation counts must be 0).")
    public Map<String, Object> stats() {
        Principal.current().require(Role.ADMIN);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orders_by_status", groupCount("SELECT status, count(*) FROM orders GROUP BY status"));
        out.put("offers_by_status", groupCount("SELECT status, count(*) FROM offers GROUP BY status"));
        out.put("jobs_by_status", groupCount("SELECT status, count(*) FROM jobs GROUP BY status"));
        out.put("riders_online", locations.onlineCount());
        out.put("sse_connections_this_instance", hub.connections());
        out.put("jobs_processed_this_instance", worker.processed.get());
        out.put("jobs_failed_this_instance", worker.failed.get());

        Map<String, Object> inv = new LinkedHashMap<>();
        inv.put("orders_with_multiple_accepted_offers", count("""
                SELECT count(*) FROM (SELECT order_id FROM offers WHERE status = 'ACCEPTED'
                                      GROUP BY order_id HAVING count(*) > 1) x"""));
        inv.put("orders_with_multiple_pending_offers", count("""
                SELECT count(*) FROM (SELECT order_id FROM offers WHERE status = 'PENDING'
                                      GROUP BY order_id HAVING count(*) > 1) x"""));
        inv.put("orders_whose_rider_differs_from_accepted_offer", count("""
                SELECT count(*) FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                WHERE o.rider_id IS DISTINCT FROM f.rider_id"""));
        inv.put("riders_over_capacity", count("SELECT count(*) FROM riders WHERE active_count + reserved_count > capacity"));
        inv.put("riders_with_more_open_orders_than_capacity", count("""
                SELECT count(*) FROM (SELECT o.rider_id FROM orders o JOIN riders r ON r.id = o.rider_id
                                      WHERE o.status IN ('READY', 'PICKED_UP')
                                      GROUP BY o.rider_id, r.capacity HAVING count(*) > r.capacity) x"""));
        inv.put("active_count_drift", count("""
                SELECT count(*) FROM riders r WHERE r.active_count <> (
                    SELECT count(*) FROM orders o WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP'))"""));
        out.put("invariants", inv);
        out.put("ok", inv.values().stream().allMatch(v -> ((Number) v).longValue() == 0));

        out.put("assignment_latency_ms", db.sql("""
                SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY ms) AS p95, count(*) AS n
                FROM (SELECT extract(epoch FROM (f.responded_at - o.ready_at)) * 1000 AS ms
                      FROM orders o JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                      WHERE o.ready_at IS NOT NULL) x""")
                .query((rs, n) -> Map.of("p50", rs.getDouble("p50"), "p95", rs.getDouble("p95"), "samples", rs.getLong("n")))
                .single());
        out.put("first_offer_latency_ms", db.sql("""
                SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY ms) AS p95
                FROM (SELECT extract(epoch FROM (min(f.created_at) - o.ready_at)) * 1000 AS ms
                      FROM orders o JOIN offers f ON f.order_id = o.id WHERE o.ready_at IS NOT NULL
                      GROUP BY o.id, o.ready_at) x""")
                .query((rs, n) -> Map.of("p50", rs.getDouble("p50"), "p95", rs.getDouble("p95")))
                .single());
        return out;
    }

    @GetMapping("/surge")
    @Operation(summary = "Recent surge readings from dispatch attempts (bonus).")
    public Map<String, Object> surge() {
        Principal.current().require(Role.ADMIN);
        return Map.of(
                "last_5_minutes", db.sql("""
                        SELECT count(*) AS attempts, coalesce(avg(surge_ratio), 0) AS avg_ratio,
                               coalesce(max(surge_ratio), 0) AS max_ratio,
                               count(*) FILTER (WHERE outcome = 'NO_RIDER') AS no_rider
                        FROM dispatch_attempts WHERE at > now() - interval '5 minutes'""")
                        .query((rs, n) -> Map.of("attempts", rs.getLong(1), "avg_ratio", rs.getDouble(2),
                                "max_ratio", rs.getDouble(3), "no_rider", rs.getLong(4))).single(),
                "surge_orders", count("SELECT count(*) FROM orders WHERE surge"),
                "batched_orders", count("SELECT count(*) FROM orders WHERE batched"));
    }

    private long count(String sql) {
        return db.sql(sql).query(Long.class).single();
    }

    private Map<String, Long> groupCount(String sql) {
        Map<String, Long> m = new LinkedHashMap<>();
        db.sql(sql).query((rs, n) -> m.put(rs.getString(1), rs.getLong(2))).list();
        return m;
    }
}
