package com.tomato.live.orders;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Order JSON returned by every endpoint (snake_case on the wire). */
public record OrderView(
        UUID id,
        String status,
        BigDecimal total,
        String currency,
        String paymentStatus,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        String dispatchStatus,
        Long etaSeconds,
        JsonNode items,
        Map<String, Double> deliveryLocation,
        Map<String, Double> restaurantLocation,
        boolean batched,
        boolean surge,
        String cancelReason,
        Map<String, Instant> timestamps,
        Instant createdAt,
        Instant updatedAt) {
}
