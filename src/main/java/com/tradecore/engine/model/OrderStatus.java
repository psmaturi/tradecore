package com.tradecore.engine.model;

public enum OrderStatus {
    NEW,
    PENDING_TRIGGER,
    PARTIALLY_FILLED,
    FILLED,
    CANCELLED;

    public boolean isTerminal() {
        return this == FILLED || this == CANCELLED;
    }
}
