package com.tradecore.engine.model;

public enum OrderType {
    LIMIT,
    MARKET,
    /** Stop-market: becomes a MARKET order when the last traded price crosses the trigger. */
    STOP,
    /** Stop-limit: becomes a LIMIT order when the last traded price crosses the trigger. */
    STOP_LIMIT;

    public boolean isStop() {
        return this == STOP || this == STOP_LIMIT;
    }

    /** Whether the order carries a limit price. */
    public boolean hasLimitPrice() {
        return this == LIMIT || this == STOP_LIMIT;
    }

    /** The type a stop order turns into once triggered. */
    public OrderType activated() {
        return switch (this) {
            case STOP -> MARKET;
            case STOP_LIMIT -> LIMIT;
            default -> this;
        };
    }
}
