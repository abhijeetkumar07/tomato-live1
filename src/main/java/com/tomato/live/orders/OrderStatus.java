package com.tomato.live.orders;

public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    public boolean terminal() {
        return this == DELIVERED || this == CANCELLED;
    }

    public static OrderStatus parse(String s) {
        if (s == null) return null;
        try {
            return valueOf(s.trim().toUpperCase().replace(' ', '_').replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
