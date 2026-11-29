package com.tradecore.engine.model;

public enum TimeInForce {
    /** Good-till-cancelled: the unfilled part rests in the book. */
    GTC,
    /** Immediate-or-cancel: fill what is possible now, cancel the rest. */
    IOC,
    /** Fill-or-kill: fill everything now or nothing at all. */
    FOK
}
