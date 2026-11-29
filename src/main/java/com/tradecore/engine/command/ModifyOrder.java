package com.tradecore.engine.command;

/**
 * Changes the price and/or open quantity of a resting order.
 * Lowering the quantity at the same price keeps time priority; changing the
 * price or raising the quantity sends the order to the back of the queue.
 *
 * @param newQty new open (remaining) quantity
 */
public record ModifyOrder(long seq, long timestamp, String symbol, long orderId, long newPrice, long newQty)
        implements Command {

    public static ModifyOrder request(long orderId, long newPrice, long newQty) {
        return new ModifyOrder(0, 0, null, orderId, newPrice, newQty);
    }

    public ModifyOrder stamp(long seq, long timestamp, String symbol) {
        return new ModifyOrder(seq, timestamp, symbol, orderId, newPrice, newQty);
    }
}
