package com.tomato.live.support;

import com.tomato.live.auth.Principal;
import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@Tag(name = "AI support")
public class SupportController {
    private final SupportService support;
    private final DelayClassifier classifier;
    private final OrderService orders;
    private final OrderRepository repo;

    public SupportController(SupportService support, DelayClassifier classifier, OrderService orders, OrderRepository repo) {
        this.support = support;
        this.classifier = classifier;
        this.orders = orders;
        this.repo = repo;
    }

    public record AskRequest(String question, UUID orderId) {}

    @PostMapping("/api/support/ask")
    @Operation(summary = "Ask support about an order (\"where is my order?\", \"why is it late?\").",
            description = "Body {\"question\", \"order_id\"?}. Answers only from real order data via tool calls; "
                    + "facts in the response come straight from the database. Without order_id, the customer's latest order is used.")
    public Map<String, Object> ask(@RequestBody(required = false) AskRequest req) {
        return support.ask(Principal.current(), req == null ? null : req.question(), req == null ? null : req.orderId());
    }

    @GetMapping("/api/support/orders/{id}/delay")
    @Operation(summary = "Delay classification for one order (owner or admin).")
    public DelayClassifier.Analysis delay(@PathVariable UUID id) {
        return classifier.analyse(orders.getRow(Principal.current(), id));
    }

    @GetMapping("/api/admin/delays")
    @Operation(summary = "Ops view: open and recent orders that are late or at risk, with classified reasons and counts.")
    public Map<String, Object> delays(@RequestParam(defaultValue = "200") int limit) {
        Principal.current().require(Role.ADMIN);
        List<OrderRow> recent = repo.listFor(null, null, Math.max(1, Math.min(limit, 1000)));
        List<DelayClassifier.Analysis> flagged = new ArrayList<>();
        Map<String, Integer> counts = new TreeMap<>();
        for (OrderRow o : recent) {
            var a = classifier.analyse(o);
            counts.merge(a.reason().name(), 1, Integer::sum);
            if (a.late() || (a.reason() != DelayClassifier.Reason.ON_TIME && a.reason() != DelayClassifier.Reason.CANCELLED)) {
                flagged.add(a);
            }
        }
        flagged.sort(Comparator.comparingLong(DelayClassifier.Analysis::minutesLate).reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orders_checked", recent.size());
        out.put("reason_counts", counts);
        out.put("flagged", flagged);
        return out;
    }
}
