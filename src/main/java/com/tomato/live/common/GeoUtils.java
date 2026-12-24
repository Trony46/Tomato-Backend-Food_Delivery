package com.tomato.live.common;

/**
 * Geographic distance and ETA helpers.
 * Multiplies straight-line Haversine distance by a 1.3x urban road factor
 * so ETAs feel realistic for Indian city street grids instead of flying straight-line.
 */
public final class GeoUtils {
    private static final double EARTH_RADIUS_M = 6_371_000.0;
    public static final double ROAD_FACTOR = 1.3;
    public static final double DEFAULT_SPEED_MPS = 6.94; // ~25 km/h
    public static final double MIN_SPEED_MPS = 2.8;      // ~10 km/h
    public static final double MAX_SPEED_MPS = 15.0;     // ~54 km/h
    private static final int PICKUP_BUFFER_SECONDS = 90;

    private GeoUtils() {}

    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_M * c;
    }

    public static double roadDistanceMeters(double lat1, double lng1, double lat2, double lng2) {
        return haversineMeters(lat1, lng1, lat2, lng2) * ROAD_FACTOR;
    }

    public static double clampSpeed(double speedMps) {
        if (Double.isNaN(speedMps) || speedMps <= 0.5) {
            return DEFAULT_SPEED_MPS;
        }
        return Math.max(MIN_SPEED_MPS, Math.min(MAX_SPEED_MPS, speedMps));
    }

    public static int estimateEtaSeconds(String status,
                                         Double riderLat, Double riderLng,
                                         double pickupLat, double pickupLng,
                                         double dropoffLat, double dropoffLng,
                                         double speedMps,
                                         double surgeMultiplier) {
        double effSpeed = clampSpeed(speedMps);
        double trafficFactor = 1.0 + Math.max(0.0, (surgeMultiplier - 1.0) * 0.25);
        double distM;
        int extraBuffer = 0;

        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return 0;
        }

        if ("PICKED_UP".equals(status) && riderLat != null && riderLng != null) {
            distM = roadDistanceMeters(riderLat, riderLng, dropoffLat, dropoffLng);
        } else if (riderLat != null && riderLng != null) {
            // Rider is heading to restaurant, then from restaurant to customer
            distM = roadDistanceMeters(riderLat, riderLng, pickupLat, pickupLng)
                    + roadDistanceMeters(pickupLat, pickupLng, dropoffLat, dropoffLng);
            extraBuffer = PICKUP_BUFFER_SECONDS;
        } else {
            // Unassigned order: prep/dispatch buffer + delivery trip
            distM = roadDistanceMeters(pickupLat, pickupLng, dropoffLat, dropoffLng);
            extraBuffer = "READY".equals(status) ? 240 : 480;
        }

        int travelSec = (int) Math.round((distM / effSpeed) * trafficFactor);
        return Math.max(30, travelSec + extraBuffer);
    }

    public static int remainingDistanceMeters(String status,
                                              Double riderLat, Double riderLng,
                                              double pickupLat, double pickupLng,
                                              double dropoffLat, double dropoffLng) {
        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return 0;
        }
        if ("PICKED_UP".equals(status) && riderLat != null && riderLng != null) {
            return (int) Math.round(roadDistanceMeters(riderLat, riderLng, dropoffLat, dropoffLng));
        }
        if (riderLat != null && riderLng != null) {
            return (int) Math.round(roadDistanceMeters(riderLat, riderLng, pickupLat, pickupLng)
                    + roadDistanceMeters(pickupLat, pickupLng, dropoffLat, dropoffLng));
        }
        return (int) Math.round(roadDistanceMeters(pickupLat, pickupLng, dropoffLat, dropoffLng));
    }
}
