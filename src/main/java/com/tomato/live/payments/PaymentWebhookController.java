package com.tomato.live.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.AppProperties;
import com.tomato.live.common.Tx;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments")
public class PaymentWebhookController {
    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookController.class);

    private final AppProperties props;
    private final ObjectMapper mapper;
    private final JdbcClient db;
    private final Tx tx;
    private final OrderRepository orders;
    private final OrderService orderService;

    public PaymentWebhookController(AppProperties props, ObjectMapper mapper, JdbcClient db, Tx tx,
                                    OrderRepository orders, OrderService orderService) {
        this.props = props;
        this.mapper = mapper;
        this.db = db;
        this.tx = tx;
        this.orders = orders;
        this.orderService = orderService;
    }

    @PostMapping(value = "/webhook", consumes = "*/*")
    @SecurityRequirements
    @Operation(summary = "Payment provider webhook (HMAC signed).",
            description = "Header X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>. "
                    + "Forged signatures -> 401 INVALID_SIGNATURE, timestamps older than 300 s -> 401 STALE_SIGNATURE, "
                    + "a repeated event id -> 200 {\"duplicate\": true} with no side effects.")
    public ResponseEntity<Map<String, Object>> webhook(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) String rawBody) {

        // 1. Authenticate the raw bytes before trusting anything in them.
        WebhookVerifier.verify(signature, rawBody, props.payments().webhookSecret(),
                props.payments().toleranceSeconds(), System.currentTimeMillis() / 1000);

        // 2. Parse.
        JsonNode body;
        try {
            body = mapper.readTree(rawBody);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Webhook body is not valid JSON");
        }
        String eventId = text(body, "id");
        String type = text(body, "type");
        JsonNode data = body == null ? null : body.get("data");
        if (eventId == null || type == null) throw ApiException.badRequest("Webhook needs id and type");

        UUID orderId = null;
        BigDecimal amount = null;
        if (data != null && data.hasNonNull("order_id")) {
            try { orderId = UUID.fromString(data.get("order_id").asText()); }
            catch (IllegalArgumentException e) { throw ApiException.badRequest("data.order_id must be a UUID"); }
        }
        if (data != null && data.hasNonNull("amount")) {
            try { amount = new BigDecimal(data.get("amount").asText()); }
            catch (NumberFormatException e) { throw ApiException.badRequest("data.amount must be a number"); }
        }
        final UUID oid = orderId;
        final BigDecimal amt = amount;

        // 3. Process exactly once per event id.
        return tx.run(() -> {
            if (oid != null && "payment.succeeded".equals(type)) {
                // Lock the order first (same lock order as everything else), and fail before recording the event.
                orders.lock(oid).orElseThrow(() -> ApiException.notFound("Order"));
            }
            int fresh = db.sql("""
                    INSERT INTO payment_events(id, order_id, type, amount) VALUES (:id, :o, :t, :a)
                    ON CONFLICT (id) DO NOTHING""")
                    .param("id", eventId).param("o", oid).param("t", type).param("a", amt).update();
            if (fresh == 0) {
                return ok(Map.of("received", true, "duplicate", true, "event_id", eventId));
            }
            if (!"payment.succeeded".equals(type)) {
                if ("payment.failed".equals(type) && oid != null) {
                    db.sql("UPDATE orders SET payment_status = 'FAILED', updated_at = now() WHERE id = :o AND payment_status = 'PENDING'")
                            .param("o", oid).update();
                }
                setResult(eventId, "IGNORED");
                return ok(Map.of("received", true, "duplicate", false, "event_id", eventId, "result", "IGNORED"));
            }
            if (oid == null || amt == null) throw ApiException.badRequest("payment.succeeded needs data.order_id and data.amount");

            OrderRow o = orders.lock(oid).orElseThrow(() -> ApiException.notFound("Order"));
            if (o.total().compareTo(amt) != 0) {
                setResult(eventId, "AMOUNT_MISMATCH");
                log.warn("Payment {} amount {} does not match order {} total {}", eventId, amt, oid, o.total());
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(com.tomato.live.common.ErrorBody.of(
                        "AMOUNT_MISMATCH", "Paid amount " + amt + " does not match order total " + o.total(), java.util.List.of()));
            }
            int paid = db.sql("""
                    UPDATE orders SET payment_status = 'PAID', paid_at = now(), updated_at = now()
                    WHERE id = :o AND payment_status <> 'PAID'""").param("o", oid).update();
            String result = paid == 1 ? "PAID" : "ALREADY_PAID";
            if (paid == 1 && props.payments().autoAcceptOnPayment() && o.status() == OrderStatus.PLACED) {
                OrderRow fresh2 = orders.lock(oid).orElseThrow();
                orderService.apply(fresh2, OrderStatus.ACCEPTED, Role.SYSTEM.name(), null, "payment succeeded");
                result = "PAID_AND_ACCEPTED";
            }
            setResult(eventId, result);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("received", true);
            out.put("duplicate", false);
            out.put("event_id", eventId);
            out.put("result", result);
            out.put("order_id", oid);
            return ok(out);
        });
    }

    private void setResult(String eventId, String result) {
        db.sql("UPDATE payment_events SET result = :r WHERE id = :id").param("r", result).param("id", eventId).update();
    }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok(body);
    }

    private static String text(JsonNode n, String field) {
        return n != null && n.hasNonNull(field) ? n.get(field).asText() : null;
    }
}
