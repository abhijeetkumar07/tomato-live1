package com.tomato.live;

import com.tomato.live.auth.Role;
import com.tomato.live.orders.OrderStateMachine;
import com.tomato.live.orders.OrderStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static com.tomato.live.orders.OrderStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderStateMachineTest {

    @ParameterizedTest
    @CsvSource({
            "PLACED,ACCEPTED", "ACCEPTED,READY", "READY,PICKED_UP", "PICKED_UP,DELIVERED",
            "PLACED,CANCELLED", "ACCEPTED,CANCELLED", "READY,CANCELLED", "PICKED_UP,CANCELLED"})
    void legalMoves(OrderStatus from, OrderStatus to) {
        assertThat(OrderStateMachine.isLegal(from, to)).isTrue();
    }

    @Test
    void everythingElseIsIllegal() {
        int legal = 0;
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                if (OrderStateMachine.isLegal(from, to)) legal++;
            }
        }
        assertThat(legal).isEqualTo(8);
        assertThat(OrderStateMachine.isLegal(PLACED, DELIVERED)).isFalse();
        assertThat(OrderStateMachine.isLegal(DELIVERED, CANCELLED)).isFalse();
        assertThat(OrderStateMachine.isLegal(CANCELLED, PLACED)).isFalse();
        assertThat(OrderStateMachine.isLegal(READY, ACCEPTED)).isFalse();
        assertThat(OrderStateMachine.isLegal(READY, READY)).isFalse();
    }

    @Test
    void rolesAreEnforced() {
        assertThat(OrderStateMachine.roleAllowed(PLACED, ACCEPTED, Role.RESTAURANT)).isTrue();
        assertThat(OrderStateMachine.roleAllowed(PLACED, ACCEPTED, Role.CUSTOMER)).isFalse();
        assertThat(OrderStateMachine.roleAllowed(ACCEPTED, READY, Role.RIDER)).isFalse();
        assertThat(OrderStateMachine.roleAllowed(READY, PICKED_UP, Role.RIDER)).isTrue();
        assertThat(OrderStateMachine.roleAllowed(READY, PICKED_UP, Role.RESTAURANT)).isFalse();
        assertThat(OrderStateMachine.roleAllowed(PLACED, CANCELLED, Role.CUSTOMER)).isTrue();
        assertThat(OrderStateMachine.roleAllowed(ACCEPTED, CANCELLED, Role.CUSTOMER)).isFalse();
        assertThat(OrderStateMachine.roleAllowed(PICKED_UP, CANCELLED, Role.RESTAURANT)).isFalse();
        assertThat(OrderStateMachine.roleAllowed(PICKED_UP, CANCELLED, Role.ADMIN)).isTrue();
    }
}
