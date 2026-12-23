package com.tomato.live.orders;

import com.tomato.live.auth.Principal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders")
public class OrderController {
    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    @Operation(summary = "Place an order (customer). Idempotent per Idempotency-Key.",
            description = "Body: {\"restaurant_id\", \"items\": [{\"name\", \"quantity\", \"unit_price\"}], "
                    + "\"delivery_location\": {\"lat\", \"lng\"}}. Replaying the same key and body returns the same order "
                    + "(header Idempotent-Replayed: true); the same key with a different body returns 422.")
    public ResponseEntity<OrderView> create(
            @Parameter(in = ParameterIn.HEADER, required = true) @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) OrderService.CreateOrderRequest body) {
        var created = orders.create(Principal.current(), key, body);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/orders/" + created.order().id()))
                .header("Idempotent-Replayed", Boolean.toString(created.replayed()))
                .body(created.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an order (owner customer, its restaurant, its rider, or admin).")
    public OrderView get(@PathVariable UUID id) {
        return orders.get(Principal.current(), id);
    }

    @GetMapping
    @Operation(summary = "List my orders (customer, restaurant, rider) or all orders (admin), newest first.")
    public Map<String, List<OrderView>> list(@RequestParam(defaultValue = "50") int limit) {
        return Map.of("orders", orders.list(Principal.current(), limit));
    }

    public record StatusRequest(String status, String reason) {}

    @PostMapping("/{id}/status")
    @Operation(summary = "Move an order through the state machine.",
            description = "PLACED->ACCEPTED (restaurant, after payment), ACCEPTED->READY (restaurant, starts dispatch), "
                    + "READY->PICKED_UP and PICKED_UP->DELIVERED (assigned rider), cancellation: PLACED (customer, restaurant), "
                    + "ACCEPTED/READY (restaurant), PICKED_UP (admin). Illegal moves return 409 ILLEGAL_TRANSITION.")
    public OrderView status(@PathVariable UUID id, @RequestBody(required = false) StatusRequest body) {
        String status = body == null ? null : body.status();
        return orders.transition(Principal.current(), id, status, body == null ? null : body.reason());
    }
}
