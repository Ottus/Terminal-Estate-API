package com.bank.pos.shared;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Haversine great-circle distance calculator for CBN 70 m POS geo-fencing checks.
 * Note: trigonometry runs transiently on coordinates; monetary amounts strictly use BigDecimal.
 */
public final class GeoDistance {

    public static final BigDecimal CBN_GEOFENCE_LIMIT_METERS = new BigDecimal("70.00");
    public static final BigDecimal HYSTERESIS_CLEAR_METERS = new BigDecimal("55.00");
    public static final BigDecimal MAX_ACCEPTABLE_ACCURACY_METERS = new BigDecimal("50.00");
    public static final BigDecimal INSTANT_BREACH_METERS = new BigDecimal("250.00");
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;

    private GeoDistance() {
    }

    public static BigDecimal metersBetween(
            BigDecimal lat1, BigDecimal lon1, BigDecimal lat2, BigDecimal lon2) {
        double phi1 = Math.toRadians(lat1.doubleValue());
        double phi2 = Math.toRadians(lat2.doubleValue());
        double dPhi = Math.toRadians(lat2.doubleValue() - lat1.doubleValue());
        double dLambda = Math.toRadians(lon2.doubleValue() - lon1.doubleValue());

        double sinHalfPhi = Math.sin(dPhi / 2.0);
        double sinHalfLambda = Math.sin(dLambda / 2.0);
        double a = sinHalfPhi * sinHalfPhi
                + Math.cos(phi1) * Math.cos(phi2) * sinHalfLambda * sinHalfLambda;
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return BigDecimal.valueOf(EARTH_RADIUS_METERS * c).setScale(2, RoundingMode.HALF_EVEN);
    }
}
