package com.tomato.live.support;

import com.tomato.live.common.AppProperties;
import com.tomato.live.orders.OrderRow;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.riders.RiderLocationStore;
import com.tomato.live.tracking.EtaService;
import com.tomato.live.tracking.TrackingService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic delay reasons for ops, computed only from stored facts (status history, offers,
 * dispatch attempts, rider pings). The LLM never decides the reason; it only phrases it.
 */
@Component
public class DelayClassifier {
    public enum Reason {
        ON_TIME, PAYMENT_PENDING, RESTAURANT_SLOW_TO_ACCEPT, KITCHEN_PREP_DELAY, NO_RIDER_AVAILABLE,
        RIDER_OFFERS_TIMING_OUT, RIDER_OFFLINE, SLOW_IN_TRANSIT, DELIVERED_LATE, CANCELLED
    }

    public record Analysis(UUID orderId, boolean late, long minutesLate, Reason reason, String explanation,
                           Instant promisedBy, Map<String, Object> evidence) {}

    private final JdbcClient db;
    private final RiderLocationStore locations;
    private final TrackingService tracking;
    private final int promisedMinutes;

    public DelayClassifier(JdbcClient db, RiderLocationStore locations, TrackingService tracking, AppProperties props) {
        this.db = db;
        this.locations = locations;
        this.tracking = tracking;
        this.promisedMinutes = props.support().promisedMinutes();
    }

    public Analysis analyse(OrderRow o) {
        Instant now = Instant.now();
        Instant promised = o.createdAt().plus(Duration.ofMinutes(promisedMinutes));
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("status", o.status().name());
        ev.put("payment_status", o.paymentStatus());
        ev.put("minutes_since_order", Duration.between(o.createdAt(), now).toMinutes());

        long expired = db.sql("SELECT count(*) FROM offers WHERE order_id = :o AND status IN ('EXPIRED','DECLINED')")
                .param("o", o.id()).query(Long.class).single();
        long noRider = db.sql("SELECT count(*) FROM dispatch_attempts WHERE order_id = :o AND outcome = 'NO_RIDER'")
                .param("o", o.id()).query(Long.class).single();
        ev.put("offers_expired_or_declined", expired);
        ev.put("dispatch_rounds_without_rider", noRider);

        EtaService.Eta eta = tracking.etaFor(o);
        Instant expectedArrival = switch (o.status()) {
            case DELIVERED -> o.deliveredAt();
            case CANCELLED -> null;
            default -> eta != null ? now.plusSeconds(eta.seconds()) : now;
        };
        if (eta != null) ev.put("eta_seconds", eta.seconds());
        long minutesLate = expectedArrival == null ? 0 : Math.max(0, Duration.between(promised, expectedArrival).toMinutes());
        boolean late = minutesLate > 0;

        Reason reason;
        String why;
        if (o.status() == OrderStatus.CANCELLED) {
            reason = Reason.CANCELLED;
            why = "The order was cancelled" + (o.cancelReason() == null ? "." : ": " + o.cancelReason());
        } else if (o.status() == OrderStatus.DELIVERED) {
            reason = late ? Reason.DELIVERED_LATE : Reason.ON_TIME;
            why = late ? "Delivered " + minutesLate + " minutes after the promised time." : "Delivered on time.";
        } else if (!o.isPaid()) {
            reason = Reason.PAYMENT_PENDING;
            why = "Payment has not been confirmed yet, so the restaurant cannot accept the order.";
        } else if (o.status() == OrderStatus.PLACED && mins(o.paidAt(), now) > 5) {
            reason = Reason.RESTAURANT_SLOW_TO_ACCEPT;
            why = "Paid " + mins(o.paidAt(), now) + " minutes ago but the restaurant has not accepted yet.";
        } else if (o.status() == OrderStatus.ACCEPTED && mins(o.acceptedAt(), now) > 20) {
            reason = Reason.KITCHEN_PREP_DELAY;
            why = "The kitchen has been preparing for " + mins(o.acceptedAt(), now) + " minutes.";
        } else if (o.status() == OrderStatus.READY && o.riderId() == null && expired >= 2) {
            reason = Reason.RIDER_OFFERS_TIMING_OUT;
            why = expired + " riders did not accept in time; the order is being offered to the next nearest rider.";
        } else if (o.status() == OrderStatus.READY && o.riderId() == null && (noRider > 0 || mins(o.readyAt(), now) >= 2)) {
            reason = Reason.NO_RIDER_AVAILABLE;
            why = "The food is ready but no free rider is nearby yet; dispatch keeps searching a wider area.";
        } else if (o.riderId() != null && !locations.isOnline(o.riderId())) {
            reason = Reason.RIDER_OFFLINE;
            why = "The assigned rider has not sent a location for over a minute.";
        } else if (o.status() == OrderStatus.PICKED_UP && late) {
            reason = Reason.SLOW_IN_TRANSIT;
            why = "The rider is on the way but traffic or distance pushes arrival past the promised time.";
        } else if (late) {
            if (o.status() == OrderStatus.PLACED) reason = Reason.RESTAURANT_SLOW_TO_ACCEPT;
            else if (o.status() == OrderStatus.ACCEPTED) reason = Reason.KITCHEN_PREP_DELAY;
            else if (o.riderId() != null) reason = Reason.SLOW_IN_TRANSIT;
            else reason = Reason.NO_RIDER_AVAILABLE;
            why = "The order is running behind the promised time.";
        } else {
            reason = Reason.ON_TIME;
            why = "The order is on track.";
        }
        return new Analysis(o.id(), late, minutesLate, reason, why, promised, ev);
    }

    private static long mins(Instant from, Instant to) {
        return from == null ? 0 : Duration.between(from, to).toMinutes();
    }
}
