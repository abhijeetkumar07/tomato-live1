package com.tomato.live.orders;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** One order as stored, plus its restaurant's position. */
public record OrderRow(
        UUID id, UUID customerId, UUID restaurantId, UUID riderId,
        OrderStatus status, String paymentStatus, BigDecimal total, String itemsJson,
        double deliveryLat, double deliveryLng, double restaurantLat, double restaurantLng,
        boolean batched, boolean surge, String cancelReason,
        Instant paidAt, Instant acceptedAt, Instant readyAt, Instant assignedAt,
        Instant pickedUpAt, Instant deliveredAt, Instant cancelledAt,
        Instant createdAt, Instant updatedAt) {

    public static final String SELECT = """
            SELECT o.*, r.lat AS r_lat, r.lng AS r_lng
            FROM orders o JOIN restaurants r ON r.id = o.restaurant_id
            """;

    public static OrderRow map(ResultSet rs, int n) throws SQLException {
        return new OrderRow(
                rs.getObject("id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class),
                rs.getObject("rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")),
                rs.getString("payment_status"),
                rs.getBigDecimal("total"),
                rs.getString("items"),
                rs.getDouble("delivery_lat"), rs.getDouble("delivery_lng"),
                rs.getDouble("r_lat"), rs.getDouble("r_lng"),
                rs.getBoolean("batched"), rs.getBoolean("surge"),
                rs.getString("cancel_reason"),
                ts(rs, "paid_at"), ts(rs, "accepted_at"), ts(rs, "ready_at"), ts(rs, "assigned_at"),
                ts(rs, "picked_up_at"), ts(rs, "delivered_at"), ts(rs, "cancelled_at"),
                ts(rs, "created_at"), ts(rs, "updated_at"));
    }

    private static Instant ts(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    public boolean isPaid() {
        return "PAID".equals(paymentStatus);
    }
}
