package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Principal;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Geo;
import com.tomato.live.common.Tx;
import com.tomato.live.dispatch.JobQueue;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {
    private final JdbcClient db;
    private final OrderRepository repo;
    private final Tx tx;
    private final JobQueue jobs;
    private final ObjectMapper mapper;
    private final TrackingService tracking;
    private final RiderLocationStore locations;

    public OrderService(JdbcClient db, OrderRepository repo, Tx tx, JobQueue jobs, ObjectMapper mapper,
                        TrackingService tracking, RiderLocationStore locations) {
        this.db = db;
        this.repo = repo;
        this.tx = tx;
        this.jobs = jobs;
        this.mapper = mapper;
        this.tracking = tracking;
        this.locations = locations;
    }

    // ---------------------------------------------------------------- create

    public record Item(String name,
                       @JsonAlias({"qty", "count"}) Integer quantity,
                       @JsonAlias({"price", "unitPrice"}) BigDecimal unitPrice) {}

    public record Location(Double lat, Double lng) {}

    public record CreateOrderRequest(
            @JsonAlias({"restaurant", "restaurantId"}) UUID restaurantId,
            List<Item> items,
            @JsonAlias({"delivery", "dropoff", "delivery_address", "location", "deliveryLocation"}) Location deliveryLocation,
            @JsonAlias({"amount"}) BigDecimal total) {}

    public record Created(OrderView order, boolean replayed) {}

    public Created create(Principal p, String idempotencyKey, CreateOrderRequest req) {
        p.require(Role.CUSTOMER);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required");
        }
        String key = idempotencyKey.trim();
        if (key.length() > 255) throw ApiException.badRequest("Idempotency-Key must be at most 255 characters");
        if (req == null) throw ApiException.badRequest("Request body is required");

        Validated v = validate(req);
        String hash = sha256(canonical(req));

        return tx.run(() -> {
            int inserted = db.sql("""
                    INSERT INTO idempotency_keys(customer_id, key, request_hash)
                    VALUES (:c, :k, :h) ON CONFLICT (customer_id, key) DO NOTHING""")
                    .param("c", p.id()).param("k", key).param("h", hash).update();

            if (inserted == 0) {
                // Same key seen before (a concurrent first request blocks us on the index until it commits).
                var prior = db.sql("SELECT request_hash, order_id FROM idempotency_keys WHERE customer_id = :c AND key = :k")
                        .param("c", p.id()).param("k", key)
                        .query((rs, n) -> new Object[]{rs.getString(1), rs.getObject(2, UUID.class)})
                        .single();
                if (!hash.equals(prior[0])) {
                    throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                            "This Idempotency-Key was already used with a different request body");
                }
                UUID orderId = (UUID) prior[1];
                if (orderId == null) throw ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "Original request still in progress");
                return new Created(view(repo.find(orderId).orElseThrow()), true);
            }

            var rest = db.sql("SELECT lat, lng FROM restaurants WHERE id = :id").param("id", v.restaurantId)
                    .query((rs, n) -> new double[]{rs.getDouble(1), rs.getDouble(2)}).optional()
                    .orElseThrow(() -> ApiException.notFound("Restaurant"));
            double[] drop = v.delivery;
            if (drop == null) {
                drop = db.sql("SELECT lat, lng FROM customers WHERE id = :id AND lat IS NOT NULL").param("id", p.id())
                        .query((rs, n) -> new double[]{rs.getDouble(1), rs.getDouble(2)}).optional()
                        .orElse(null);
            }
            if (drop == null) drop = Geo.randomNear(rest[0], rest[1], 2000);

            UUID id = UUID.randomUUID();
            int ok = db.sql("""
                    INSERT INTO orders(id, customer_id, restaurant_id, status, payment_status, total, items, delivery_lat, delivery_lng)
                    SELECT :id, :c, :r, 'PLACED', 'PENDING', :t, CAST(:items AS jsonb), :dlat, :dlng
                    WHERE EXISTS (SELECT 1 FROM customers WHERE id = :c)""")
                    .param("id", id).param("c", p.id()).param("r", v.restaurantId).param("t", v.total)
                    .param("items", v.itemsJson).param("dlat", drop[0]).param("dlng", drop[1])
                    .update();
            if (ok == 0) throw ApiException.notFound("Customer");
            repo.history(id, null, OrderStatus.PLACED, Role.CUSTOMER.name(), p.id(), null);
            db.sql("UPDATE idempotency_keys SET order_id = :o, response_status = 201 WHERE customer_id = :c AND key = :k")
                    .param("o", id).param("c", p.id()).param("k", key).update();
            return new Created(view(repo.find(id).orElseThrow()), false);
        });
    }

    private record Validated(UUID restaurantId, BigDecimal total, String itemsJson, double[] delivery) {}

    private Validated validate(CreateOrderRequest req) {
        List<Map<String, String>> errors = new ArrayList<>();
        if (req.restaurantId() == null) errors.add(Map.of("field", "restaurant_id", "message", "is required"));
        BigDecimal total = BigDecimal.ZERO;
        List<Map<String, Object>> items = new ArrayList<>();
        if (req.items() != null && !req.items().isEmpty()) {
            if (req.items().size() > 100) errors.add(Map.of("field", "items", "message", "at most 100 items"));
            for (int i = 0; i < req.items().size(); i++) {
                Item it = req.items().get(i);
                if (it == null) { errors.add(Map.of("field", "items[" + i + "]", "message", "must not be null")); continue; }
                int qty = it.quantity() == null ? 1 : it.quantity();
                if (qty < 1 || qty > 100) errors.add(Map.of("field", "items[" + i + "].quantity", "message", "must be 1..100"));
                BigDecimal price = it.unitPrice() == null ? BigDecimal.ZERO : it.unitPrice();
                if (price.signum() < 0 || price.compareTo(BigDecimal.valueOf(1_000_000)) > 0) {
                    errors.add(Map.of("field", "items[" + i + "].unit_price", "message", "must be 0..1000000"));
                }
                total = total.add(price.multiply(BigDecimal.valueOf(qty)));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", it.name() == null || it.name().isBlank() ? "Item " + (i + 1) : it.name().trim());
                m.put("quantity", qty);
                m.put("unit_price", price.setScale(2, RoundingMode.HALF_UP));
                items.add(m);
            }
            if (req.total() != null && req.total().setScale(2, RoundingMode.HALF_UP)
                    .compareTo(total.setScale(2, RoundingMode.HALF_UP)) != 0 && total.signum() > 0) {
                errors.add(Map.of("field", "total", "message", "does not match the sum of items (" + total.setScale(2, RoundingMode.HALF_UP) + ")"));
            }
        } else if (req.total() != null) {
            total = req.total();
        } else {
            errors.add(Map.of("field", "items", "message", "at least one item is required"));
        }
        if (req.total() != null && req.total().signum() < 0) {
            errors.add(Map.of("field", "total", "message", "must be >= 0"));
        } else if (total.signum() == 0 && errors.isEmpty() && req.total() != null && req.total().signum() > 0) {
            total = req.total();
        }
        if (total.compareTo(new BigDecimal("9999999999.99")) > 0) {
            errors.add(Map.of("field", "total", "message", "exceeds maximum supported order total"));
        }

        double[] delivery = null;
        if (req.deliveryLocation() != null) {
            Double lat = req.deliveryLocation().lat(), lng = req.deliveryLocation().lng();
            if (lat == null || lng == null || !Geo.validLat(lat) || !Geo.validLng(lng)) {
                errors.add(Map.of("field", "delivery_location", "message", "lat must be -90..90 and lng -180..180"));
            } else {
                delivery = new double[]{lat, lng};
            }
        }
        if (!errors.isEmpty()) throw ApiException.badRequest("Request validation failed", errors);
        try {
            return new Validated(req.restaurantId(), total.setScale(2, RoundingMode.HALF_UP),
                    mapper.writeValueAsString(items), delivery);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- read

    public OrderView get(Principal p, UUID id) {
        OrderRow o = repo.find(id).orElseThrow(() -> ApiException.notFound("Order"));
        checkCanSee(p, o);
        return view(o);
    }

    public OrderRow getRow(Principal p, UUID id) {
        OrderRow o = repo.find(id).orElseThrow(() -> ApiException.notFound("Order"));
        checkCanSee(p, o);
        return o;
    }

    public List<OrderView> list(Principal p, int limit) {
        String col = switch (p.role()) {
            case CUSTOMER -> "customer_id";
            case RESTAURANT -> "restaurant_id";
            case RIDER -> "rider_id";
            default -> null;
        };
        return repo.listFor(col, p.id(), Math.max(1, Math.min(limit, 200))).stream().map(this::view).toList();
    }

    /** 404 rather than 403 for other people's orders, so order ids cannot be probed. */
    public void checkCanSee(Principal p, OrderRow o) {
        boolean ok = switch (p.role()) {
            case ADMIN, SYSTEM -> true;
            case CUSTOMER -> o.customerId().equals(p.id());
            case RESTAURANT -> o.restaurantId().equals(p.id());
            case RIDER -> p.id().equals(o.riderId()) || riderHasOffer(p.id(), o.id());
        };
        if (!ok) throw ApiException.notFound("Order");
    }

    private boolean riderHasOffer(UUID riderId, UUID orderId) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM offers WHERE order_id = :o AND rider_id = :r AND status = 'PENDING')")
                .param("o", orderId).param("r", riderId).query(Boolean.class).single();
    }

    public OrderView view(OrderRow o) {
        String dispatch = null;
        if (o.status() == OrderStatus.READY) {
            dispatch = o.riderId() != null ? "ASSIGNED" : (repo.hasPendingOffer(o.id()) ? "OFFERED" : "SEARCHING");
        } else if (o.status() == OrderStatus.PICKED_UP) {
            dispatch = "IN_TRANSIT";
        }
        EtaService.Eta eta = null;
        try { eta = tracking.etaFor(o); } catch (Exception ignored) { }
        Map<String, Instant> ts = new LinkedHashMap<>();
        ts.put("paid_at", o.paidAt());
        ts.put("accepted_at", o.acceptedAt());
        ts.put("ready_at", o.readyAt());
        ts.put("assigned_at", o.assignedAt());
        ts.put("picked_up_at", o.pickedUpAt());
        ts.put("delivered_at", o.deliveredAt());
        ts.put("cancelled_at", o.cancelledAt());
        JsonNode items;
        try { items = mapper.readTree(o.itemsJson()); } catch (Exception e) { items = mapper.createArrayNode(); }
        return new OrderView(o.id(), o.status().name(), o.total(), "INR", o.paymentStatus(),
                o.customerId(), o.restaurantId(), o.riderId(), dispatch, eta == null ? null : eta.seconds(),
                items, Map.of("lat", o.deliveryLat(), "lng", o.deliveryLng()),
                Map.of("lat", o.restaurantLat(), "lng", o.restaurantLng()),
                o.batched(), o.surge(), o.cancelReason(), ts, o.createdAt(), o.updatedAt());
    }

    // ---------------------------------------------------------------- transitions

    public OrderView transition(Principal p, UUID orderId, String rawStatus, String reason) {
        OrderStatus target = OrderStatus.parse(rawStatus);
        if (target == null) {
            throw ApiException.badRequest("status must be one of " + Arrays.toString(OrderStatus.values()),
                    List.of(Map.of("field", "status", "message", "unknown status")));
        }
        OrderRow after = tx.run(() -> {
            OrderRow o = repo.lock(orderId).orElseThrow(() -> ApiException.notFound("Order"));
            checkCanSee(p, o);

            // Restaurant confirming an order the payment webhook already auto-accepted: harmless no-op.
            if (target == OrderStatus.ACCEPTED && o.status() == OrderStatus.ACCEPTED
                    && (p.is(Role.RESTAURANT) || p.isAdmin()) && wasAutoAccepted(o.id())) {
                return o;
            }
            if (!OrderStateMachine.isLegal(o.status(), target)) {
                throw ApiException.conflict("ILLEGAL_TRANSITION",
                        "Cannot move order from " + o.status() + " to " + target,
                        Map.of("from", o.status().name(), "to", target.name(),
                                "allowed", OrderStateMachine.nextStates(o.status())));
            }
            if (!OrderStateMachine.roleAllowed(o.status(), target, p.role())) {
                throw ApiException.forbidden("Role " + p.role() + " cannot move an order from " + o.status() + " to " + target);
            }
            if ((target == OrderStatus.PICKED_UP || target == OrderStatus.DELIVERED)) {
                if (o.riderId() == null) throw ApiException.conflict("RIDER_NOT_ASSIGNED", "No rider is assigned to this order yet");
                if (p.is(Role.RIDER) && !p.id().equals(o.riderId())) throw ApiException.forbidden("Only the assigned rider can do this");
            }
            if (target == OrderStatus.ACCEPTED && !o.isPaid()) {
                throw ApiException.conflict("PAYMENT_PENDING", "The order can only be accepted after payment succeeds");
            }
            return apply(o, target, p.role().name(), p.id(), reason);
        });
        return view(after);
    }

    private boolean wasAutoAccepted(UUID orderId) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM order_status_history WHERE order_id = :o AND to_status = 'ACCEPTED' AND actor_role = 'SYSTEM')")
                .param("o", orderId).query(Boolean.class).single();
    }

    /**
     * Applies a transition that was already validated, inside the caller's transaction (order row locked).
     * Also used by the payment webhook for auto-accept.
     */
    public OrderRow apply(OrderRow o, OrderStatus target, String actorRole, UUID actorId, String reason) {
        String tsCol = switch (target) {
            case ACCEPTED -> "accepted_at";
            case READY -> "ready_at";
            case PICKED_UP -> "picked_up_at";
            case DELIVERED -> "delivered_at";
            case CANCELLED -> "cancelled_at";
            default -> null;
        };
        String sql = "UPDATE orders SET status = :to, updated_at = now(), version = version + 1"
                + (tsCol == null ? "" : ", " + tsCol + " = now()")
                + (target == OrderStatus.CANCELLED ? ", cancel_reason = :reason" : "")
                + " WHERE id = :id AND status = :from";
        var spec = db.sql(sql).param("to", target.name()).param("id", o.id()).param("from", o.status().name());
        if (target == OrderStatus.CANCELLED) spec = spec.param("reason", reason);
        if (spec.update() == 0) {
            throw ApiException.conflict("ILLEGAL_TRANSITION", "Order changed concurrently; retry",
                    Map.of("from", o.status().name(), "to", target.name()));
        }
        repo.history(o.id(), o.status(), target, actorRole, actorId, reason);

        switch (target) {
            case READY -> jobs.enqueueNow(JobQueue.DISPATCH_ORDER, Map.of("order_id", o.id().toString()));
            case DELIVERED -> releaseRider(o);
            case CANCELLED -> {
                // Expire any live offer and give its reserved slot back.
                List<UUID> offered = db.sql("""
                        UPDATE offers SET status = 'CANCELLED', responded_at = now()
                        WHERE order_id = :o AND status = 'PENDING' RETURNING rider_id""")
                        .param("o", o.id()).query(UUID.class).list();
                for (UUID r : offered) {
                    db.sql("UPDATE riders SET reserved_count = reserved_count - 1 WHERE id = :r AND reserved_count > 0")
                            .param("r", r).update();
                }
                for (UUID r : offered) com.tomato.live.dispatch.DispatchService.wakeWaitingOrders(db, jobs, locations, r, 1);
                if (o.riderId() != null) releaseRider(o);
            }
            default -> { }
        }
        OrderRow after = repo.find(o.id()).orElseThrow();
        Tx.afterCommit(() -> tracking.statusChanged(after));
        return after;
    }

    private void releaseRider(OrderRow o) {
        if (o.riderId() == null) return;
        db.sql("UPDATE riders SET active_count = active_count - 1 WHERE id = :r AND active_count > 0")
                .param("r", o.riderId()).update();
        com.tomato.live.dispatch.DispatchService.wakeWaitingOrders(db, jobs, locations, o.riderId(), 2);
        UUID rider = o.riderId();
        Tx.afterCommit(() -> locations.removeActiveOrder(rider, o.id()));
    }

    // ---------------------------------------------------------------- helpers

    private String canonical(CreateOrderRequest req) {
        try {
            return mapper.writeValueAsString(req);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
