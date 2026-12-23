package com.tomato.live.orders;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderRepository {
    private final JdbcClient db;

    public OrderRepository(JdbcClient db) {
        this.db = db;
    }

    public Optional<OrderRow> find(UUID id) {
        return db.sql(OrderRow.SELECT + " WHERE o.id = :id").param("id", id).query(OrderRow::map).optional();
    }

    /** Row lock on the order. Every multi-row transaction locks the order first (consistent lock order). */
    public Optional<OrderRow> lock(UUID id) {
        return db.sql(OrderRow.SELECT + " WHERE o.id = :id FOR UPDATE OF o").param("id", id).query(OrderRow::map).optional();
    }

    public List<OrderRow> listFor(String column, UUID actorId, int limit) {
        String where = column == null ? "" : " WHERE o." + column + " = :a";
        var spec = db.sql(OrderRow.SELECT + where + " ORDER BY o.created_at DESC LIMIT :lim").param("lim", limit);
        if (column != null) spec = spec.param("a", actorId);
        return spec.query(OrderRow::map).list();
    }

    public void history(UUID orderId, OrderStatus from, OrderStatus to, String role, UUID actorId, String reason) {
        db.sql("""
                INSERT INTO order_status_history(order_id, from_status, to_status, actor_role, actor_id, reason)
                VALUES (:o, :f, :t, :r, :a, :reason)""")
                .param("o", orderId).param("f", from == null ? null : from.name()).param("t", to.name())
                .param("r", role).param("a", actorId).param("reason", reason)
                .update();
    }

    public boolean hasPendingOffer(UUID orderId) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM offers WHERE order_id = :o AND status = 'PENDING')")
                .param("o", orderId).query(Boolean.class).single();
    }
}
