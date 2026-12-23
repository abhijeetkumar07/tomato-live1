package com.tomato.live.orders;

import com.tomato.live.auth.Role;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static com.tomato.live.auth.Role.*;
import static com.tomato.live.orders.OrderStatus.*;

/**
 * The only legal moves:
 * PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED, plus cancellation rules.
 * Pure and side-effect free so it can be unit tested on its own.
 */
public final class OrderStateMachine {

    public record Rule(OrderStatus from, OrderStatus to, Set<Role> roles) {}

    public static final List<Rule> RULES = List.of(
            new Rule(PLACED, ACCEPTED, EnumSet.of(RESTAURANT, ADMIN, SYSTEM)),
            new Rule(ACCEPTED, READY, EnumSet.of(RESTAURANT, ADMIN)),
            new Rule(READY, PICKED_UP, EnumSet.of(RIDER, ADMIN)),
            new Rule(PICKED_UP, DELIVERED, EnumSet.of(RIDER, ADMIN)),
            new Rule(PLACED, CANCELLED, EnumSet.of(CUSTOMER, RESTAURANT, ADMIN, SYSTEM)),
            new Rule(ACCEPTED, CANCELLED, EnumSet.of(RESTAURANT, ADMIN)),
            new Rule(READY, CANCELLED, EnumSet.of(RESTAURANT, ADMIN, SYSTEM)),
            new Rule(PICKED_UP, CANCELLED, EnumSet.of(ADMIN))
    );

    private OrderStateMachine() {}

    public static boolean isLegal(OrderStatus from, OrderStatus to) {
        return RULES.stream().anyMatch(r -> r.from() == from && r.to() == to);
    }

    public static boolean roleAllowed(OrderStatus from, OrderStatus to, Role role) {
        return RULES.stream().anyMatch(r -> r.from() == from && r.to() == to && r.roles().contains(role));
    }

    public static List<OrderStatus> nextStates(OrderStatus from) {
        return RULES.stream().filter(r -> r.from() == from).map(Rule::to).toList();
    }
}
