package com.tomato.live;

import com.tomato.live.support.SupportGuard;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The grounding guard rejects any model answer that implies a different order status. */
class SupportGuardTest {

    @Test
    void rejectsInventedStatus() {
        assertThat(SupportGuard.consistent("Good news, your order has been delivered!", "READY")).isFalse();
        assertThat(SupportGuard.consistent("Your rider is on the way.", "ACCEPTED")).isFalse();
        assertThat(SupportGuard.consistent("Sorry, the order was cancelled.", "PICKED_UP")).isFalse();
    }

    @Test
    void acceptsMatchingStatus() {
        assertThat(SupportGuard.consistent("Your order is PICKED_UP and on the way, about 6 minutes out.", "PICKED_UP")).isTrue();
        assertThat(SupportGuard.consistent("Your order is READY; we are finding a rider and it will be picked up soon.", "READY")).isTrue();
        assertThat(SupportGuard.consistent("It was delivered at 8:10 pm.", "DELIVERED")).isTrue();
    }
}
