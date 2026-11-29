package com.tradecore.engine.model;

/**
 * Static trading rules for one symbol.
 *
 * @param tickSize       smallest price step, in paise (5 = Rs 0.05)
 * @param maxOrderQty    largest quantity allowed on one order
 * @param priceBandBps   allowed distance from the last traded price, in basis points
 *                       (1000 = 10%); 0 disables the band
 */
public record SymbolConfig(String symbol, long tickSize, long maxOrderQty, long priceBandBps) {

    public static final long DEFAULT_TICK = 5;
    public static final long DEFAULT_MAX_QTY = 1_000_000;
    public static final long DEFAULT_BAND_BPS = 1000;

    public SymbolConfig {
        if (symbol == null || symbol.isBlank()) throw new IllegalArgumentException("symbol");
        if (tickSize <= 0) throw new IllegalArgumentException("tickSize must be positive");
        if (maxOrderQty <= 0) throw new IllegalArgumentException("maxOrderQty must be positive");
        if (priceBandBps < 0) throw new IllegalArgumentException("priceBandBps must be >= 0");
    }

    public static SymbolConfig of(String symbol) {
        return new SymbolConfig(symbol, DEFAULT_TICK, DEFAULT_MAX_QTY, DEFAULT_BAND_BPS);
    }
}
