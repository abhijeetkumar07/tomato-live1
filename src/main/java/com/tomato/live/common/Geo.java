package com.tomato.live.common;

import java.util.concurrent.ThreadLocalRandom;

public final class Geo {
    private static final double EARTH_RADIUS_M = 6_371_000d;

    private Geo() {}

    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Initial bearing in degrees 0..360. */
    public static double bearing(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static double bearingDiff(double a, double b) {
        double d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }

    /** Uniform random point within radiusMeters of the centre. Returns {lat, lng}. */
    public static double[] randomNear(double lat, double lng, double radiusMeters) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double dist = radiusMeters * Math.sqrt(r.nextDouble());
        double angle = r.nextDouble() * 2 * Math.PI;
        double dLat = (dist * Math.cos(angle)) / 111_320d;
        double dLng = (dist * Math.sin(angle)) / (111_320d * Math.cos(Math.toRadians(lat)));
        return new double[]{lat + dLat, lng + dLng};
    }

    public static boolean validLat(double lat) { return lat >= -90 && lat <= 90; }
    public static boolean validLng(double lng) { return lng >= -180 && lng <= 180; }
}
