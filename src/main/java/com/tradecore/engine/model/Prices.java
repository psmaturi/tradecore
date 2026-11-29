package com.tradecore.engine.model;

import java.math.BigDecimal;

/**
 * Prices are stored as {@code long} paise (Rs 100.50 -> 10050), never as double:
 * 0.1 + 0.2 != 0.3 in floating point.
 */
public final class Prices {

    /** Marker for "no price" (empty side, no trade yet, market order). */
    public static final long NONE = 0;

    private Prices() {
    }

    /** Parses "3500.00" into 350000 paise. Rejects more than two decimals. */
    public static long parse(String text) {
        BigDecimal paise = new BigDecimal(text.trim()).movePointRight(2);
        try {
            return paise.longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("price has more than 2 decimals: " + text);
        }
    }

    /** Formats 350000 paise as "3500.00". */
    public static String format(long paise) {
        String sign = paise < 0 ? "-" : "";
        long abs = Math.abs(paise);
        long fraction = abs % 100;
        return sign + (abs / 100) + "." + (fraction < 10 ? "0" : "") + fraction;
    }
}
