package com.tradecore.engine.model;

/**
 * One execution between an incoming (aggressor) order and a resting order.
 * The price is always the resting order's price.
 */
public record Trade(
        String symbol,
        long tradeId,
        long buyOrderId,
        long sellOrderId,
        long price,
        long qty,
        Side aggressorSide,
        long seq,
        long timestamp) {
}
