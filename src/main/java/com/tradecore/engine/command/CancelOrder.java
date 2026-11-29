package com.tradecore.engine.command;

public record CancelOrder(long seq, long timestamp, String symbol, long orderId) implements Command {

    public static CancelOrder request(long orderId) {
        return new CancelOrder(0, 0, null, orderId);
    }

    public CancelOrder stamp(long seq, long timestamp, String symbol) {
        return new CancelOrder(seq, timestamp, symbol, orderId);
    }
}
