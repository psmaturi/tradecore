package com.tradecore.engine.book;

/** One aggregated row of market depth. */
public record Level(long price, long qty, int orders) {
}
