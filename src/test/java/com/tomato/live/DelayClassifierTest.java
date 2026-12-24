package com.tomato.live;

import com.tomato.live.common.AppProperties;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.support.DelayClassifier;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DelayClassifierTest {

    JdbcClient db;
    RiderLocationStore locations;
    TrackingService tracking;
    DelayClassifier classifier;

    @BeforeEach
    void setUp() {
        db = mock(JdbcClient.class, Answers.RETURNS_DEEP_STUBS);
        when(db.sql(anyString()).param(anyString(), any()).query(Long.class).single()).thenReturn(0L);
        locations = mock(RiderLocationStore.class);
        tracking = mock(TrackingService.class);
        var props = new AppProperties(null, null, null, null,
                new AppProperties.Dispatch(30, List.of(3000), 2000, 100, 64, 1.5, true, 10),
                null, null, new AppProperties.Support("", "", "", 45), null);
        classifier = new DelayClassifier(db, locations, tracking, props);
    }

    private OrderRow order(OrderStatus status, String paymentStatus, UUID riderId, Instant createdAt) {
        return new OrderRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), riderId,
                status, paymentStatus, new BigDecimal("200.00"), "[]",
                12.97, 77.59, 12.96, 77.58, false, false, null,
                createdAt, createdAt, createdAt, createdAt, null, null, null,
                createdAt, createdAt);
    }

    @Test
    void readyOrderWithAssignedOnlineRiderLateIsSlowInTransitNotNoRider() {
        UUID riderId = UUID.randomUUID();
        Instant created = Instant.now().minus(40, ChronoUnit.MINUTES);
        OrderRow o = order(OrderStatus.READY, "PAID", riderId, created);
        when(locations.isOnline(riderId)).thenReturn(true);
        when(tracking.etaFor(o)).thenReturn(new EtaService.Eta(900, 4000, EtaService.TO_RESTAURANT, 5.5));

        DelayClassifier.Analysis a = classifier.analyse(o);
        assertThat(a.late()).isTrue();
        assertThat(a.reason()).isEqualTo(DelayClassifier.Reason.SLOW_IN_TRANSIT);
    }

    @Test
    void assignedOfflineRiderReportsRiderOffline() {
        UUID riderId = UUID.randomUUID();
        OrderRow o = order(OrderStatus.PICKED_UP, "PAID", riderId, Instant.now().minus(20, ChronoUnit.MINUTES));
        when(locations.isOnline(riderId)).thenReturn(false);

        DelayClassifier.Analysis a = classifier.analyse(o);
        assertThat(a.reason()).isEqualTo(DelayClassifier.Reason.RIDER_OFFLINE);
    }

    @Test
    void unpaidOrderReportsPaymentPending() {
        OrderRow o = order(OrderStatus.PLACED, "PENDING", null, Instant.now().minus(10, ChronoUnit.MINUTES));
        DelayClassifier.Analysis a = classifier.analyse(o);
        assertThat(a.reason()).isEqualTo(DelayClassifier.Reason.PAYMENT_PENDING);
    }
}
