package com.tomato.live.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.Principal;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Where is my order?" / "Why is it late?" answered from real order data via tool calls.
 *
 * Grounding: facts (status, ETA, delay reason) always come from the database, never from the model.
 * The model only phrases them. If its answer implies a different status, or the model is unavailable,
 * a deterministic template built from the same facts is returned instead.
 */
@Service
public class SupportService {
    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final Pattern UUID_RE = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final OrderService orders;
    private final OrderRepository repo;
    private final DelayClassifier classifier;
    private final TrackingService tracking;
    private final RiderLocationStore locations;
    private final LlmClient llm;
    private final ObjectMapper mapper;

    public SupportService(OrderService orders, OrderRepository repo, DelayClassifier classifier, TrackingService tracking,
                          RiderLocationStore locations, LlmClient llm, ObjectMapper mapper) {
        this.orders = orders;
        this.repo = repo;
        this.classifier = classifier;
        this.tracking = tracking;
        this.locations = locations;
        this.llm = llm;
        this.mapper = mapper;
    }

    public enum Intent { WHERE_IS_MY_ORDER, WHY_LATE, OTHER }

    public Map<String, Object> ask(Principal p, String question, UUID orderId) {
        p.require(Role.CUSTOMER, Role.ADMIN);
        if (question == null || question.isBlank()) throw ApiException.badRequest("question is required");
        if (question.length() > 1000) throw ApiException.badRequest("question must be at most 1000 characters");

        Intent intent = intent(question);
        List<Map<String, Object>> calls = new ArrayList<>();

        if (orderId == null) {
            Matcher m = UUID_RE.matcher(question);
            if (m.find()) orderId = UUID.fromString(m.group());
        }
        OrderRow order;
        if (orderId != null) {
            order = orders.getRow(p, orderId);
            calls.add(call("get_order", Map.of("order_id", orderId)));
        } else if (p.is(Role.CUSTOMER)) {
            order = repo.listFor("customer_id", p.id(), 1).stream().findFirst().orElse(null);
            calls.add(call("list_my_recent_orders", Map.of("limit", 1)));
        } else {
            order = null;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        if (order == null) {
            out.put("answer", "I could not find an order to look up. Please share your order id.");
            out.put("order_id", null);
            out.put("intent", intent);
            out.put("facts", null);
            out.put("tool_calls", calls);
            out.put("grounded", true);
            out.put("source", "template");
            return out;
        }

        Facts facts = facts(order);
        calls.add(call("get_tracking", Map.of("order_id", order.id())));
        calls.add(call("get_delay_analysis", Map.of("order_id", order.id())));
        String template = template(intent, facts);

        String answer = template;
        String source = "template";
        if (llm.available()) {
            try {
                LlmClient.Result r = llm.chat(systemPrompt(order.id()), question, tools(),
                        c -> runTool(p, c));
                r.calls().forEach(c -> calls.add(call(c.name() + " (llm)", mapper.convertValue(c.args(), Map.class))));
                if (r.text() != null && !r.text().isBlank() && SupportGuard.consistent(r.text(), facts.status)) {
                    answer = r.text().trim();
                    source = "llm";
                } else if (r.text() != null) {
                    log.info("LLM answer rejected by grounding guard for order {}: {}", order.id(), r.text());
                    source = "template_guarded";
                }
            } catch (Exception e) {
                log.warn("LLM unavailable, using template: {}", e.toString());
                source = "template_fallback";
            }
        }

        out.put("answer", answer);
        out.put("order_id", order.id());
        out.put("intent", intent);
        out.put("facts", facts.asMap());
        out.put("tool_calls", calls);
        out.put("grounded", true);
        out.put("source", source);
        return out;
    }

    // ------------------------------------------------------------------ facts and templates

    record Facts(UUID orderId, String status, String paymentStatus, Long etaSeconds, String phase, boolean riderAssigned,
                 DelayClassifier.Analysis delay) {
        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("order_id", orderId);
            m.put("status", status);
            m.put("payment_status", paymentStatus);
            m.put("eta_seconds", etaSeconds);
            m.put("phase", phase);
            m.put("rider_assigned", riderAssigned);
            m.put("late", delay.late());
            m.put("minutes_late", delay.minutesLate());
            m.put("delay_reason", delay.reason().name());
            m.put("delay_explanation", delay.explanation());
            return m;
        }
    }

    Facts facts(OrderRow o) {
        EtaService.Eta eta = tracking.etaFor(o);
        return new Facts(o.id(), o.status().name(), o.paymentStatus(), eta == null ? null : eta.seconds(),
                eta == null ? null : eta.phase(), o.riderId() != null, classifier.analyse(o));
    }

    static String template(Intent intent, Facts f) {
        String where = switch (OrderStatus.valueOf(f.status())) {
            case PLACED -> "PAID".equals(f.paymentStatus())
                    ? "Your order is PLACED and waiting for the restaurant to accept it."
                    : "Your order is PLACED; we are waiting for the payment to be confirmed.";
            case ACCEPTED -> "Your order is ACCEPTED and the restaurant is preparing it.";
            case READY -> f.riderAssigned()
                    ? "Your order is READY and a rider is heading to the restaurant to pick it up" + eta(f) + "."
                    : "Your order is READY and we are assigning the nearest available rider.";
            case PICKED_UP -> "Your order is PICKED_UP and the rider is on the way" + eta(f) + ".";
            case DELIVERED -> "Your order was DELIVERED.";
            case CANCELLED -> "Your order was CANCELLED.";
        };
        if (intent == Intent.WHY_LATE) {
            String why = f.delay().late() || f.delay().reason() != DelayClassifier.Reason.ON_TIME
                    ? " Reason: " + f.delay().explanation()
                    : " It is currently on track, not late.";
            return where + why;
        }
        return where;
    }

    private static String eta(Facts f) {
        if (f.etaSeconds() == null) return "";
        long min = Math.max(1, Math.round(f.etaSeconds() / 60.0));
        return ", arriving in about " + min + (min == 1 ? " minute" : " minutes");
    }

    static Intent intent(String q) {
        String s = q.toLowerCase(Locale.ROOT);
        if (s.matches(".*\\b(late|delay|delayed|why|taking (so )?long|still not|slow)\\b.*")) return Intent.WHY_LATE;
        if (s.matches(".*\\b(where|status|track|eta|when|arrive|reach|coming|rider)\\b.*")) return Intent.WHERE_IS_MY_ORDER;
        return Intent.OTHER;
    }

    // ------------------------------------------------------------------ tools for the model

    private String systemPrompt(UUID orderId) {
        return """
                You are Tomato's delivery support assistant. Answer the customer's question about their order.
                Rules:
                - Use ONLY facts returned by the tools. Call get_order first, and get_delay_analysis for "why late" questions.
                - Never state a status, time, ETA or rider detail that a tool did not return. Never guess.
                - Quote the status exactly as the tool returns it (PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED).
                - Reply in at most 2 short sentences, plain language, no markdown.
                The customer's order id is %s.
                """.formatted(orderId);
    }

    private List<LlmClient.Tool> tools() {
        Map<String, Object> orderParam = Map.of("type", "object",
                "properties", Map.of("order_id", Map.of("type", "string", "description", "Order UUID")),
                "required", List.of("order_id"));
        return List.of(
                new LlmClient.Tool("get_order", "Current status, payment status, total and timestamps of an order.", orderParam),
                new LlmClient.Tool("get_tracking", "Rider location, ETA in seconds and delivery phase for an order.", orderParam),
                new LlmClient.Tool("get_delay_analysis", "Whether the order is late, by how much, and the classified reason.", orderParam),
                new LlmClient.Tool("list_my_recent_orders", "The customer's most recent orders.",
                        Map.of("type", "object", "properties", Map.of("limit", Map.of("type", "integer")))));
    }

    /** Every tool re-checks access with the caller's own identity. */
    private Object runTool(Principal p, LlmClient.ToolCall c) {
        UUID id = null;
        if (c.args() != null && c.args().hasNonNull("order_id")) {
            try { id = UUID.fromString(c.args().get("order_id").asText()); }
            catch (IllegalArgumentException e) { return Map.of("error", "invalid order_id"); }
        }
        switch (c.name()) {
            case "get_order": {
                if (id == null) return Map.of("error", "order_id required");
                var v = orders.get(p, id);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("order_id", v.id());
                m.put("status", v.status());
                m.put("payment_status", v.paymentStatus());
                m.put("total", v.total());
                m.put("rider_assigned", v.riderId() != null);
                m.put("timestamps", v.timestamps());
                m.put("created_at", v.createdAt());
                return m;
            }
            case "get_tracking": {
                if (id == null) return Map.of("error", "order_id required");
                OrderRow o = orders.getRow(p, id);
                EtaService.Eta eta = tracking.etaFor(o);
                var loc = o.riderId() == null ? null : locations.get(o.riderId());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("status", o.status().name());
                m.put("rider_assigned", o.riderId() != null);
                m.put("eta_seconds", eta == null ? null : eta.seconds());
                m.put("phase", eta == null ? null : eta.phase());
                m.put("rider_last_seen", loc == null ? null : Instant.ofEpochMilli(loc.ts()).toString());
                return m;
            }
            case "get_delay_analysis": {
                if (id == null) return Map.of("error", "order_id required");
                return classifier.analyse(orders.getRow(p, id));
            }
            case "list_my_recent_orders":
                return orders.list(p, 5).stream().map(v -> Map.of("order_id", v.id(), "status", v.status(),
                        "created_at", v.createdAt())).toList();
            default:
                return Map.of("error", "unknown tool");
        }
    }

    private static Map<String, Object> call(String name, Map<?, ?> args) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("args", args);
        return m;
    }
}
