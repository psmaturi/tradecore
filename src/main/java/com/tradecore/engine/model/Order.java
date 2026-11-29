package com.tradecore.engine.model;

import com.tradecore.engine.book.PriceLevel;
import com.tradecore.engine.command.NewOrder;

/**
 * A live order. Mutable on purpose: the engine is single-threaded per symbol,
 * so an order is only ever touched by the thread that owns its book.
 */
public final class Order {

    private final long id;
    private final String clientOrderId;
    private final String symbol;
    private final Side side;
    private final TimeInForce tif;
    private final long triggerPrice;
    private final long seq;
    private final long timestamp;

    private OrderType type;
    private long price;
    private long qty;
    private long remaining;
    private OrderStatus status = OrderStatus.NEW;

    /** Time priority inside the book: assigned on every insert, lower = earlier. */
    private long priority;

    // Intrusive doubly linked list links, owned by the PriceLevel the order rests in.
    // They let an order unlink itself in O(1) on cancel.
    public Order prev;
    public Order next;
    public PriceLevel level;

    public Order(long id, String clientOrderId, String symbol, Side side, OrderType type, TimeInForce tif,
                 long price, long triggerPrice, long qty, long seq, long timestamp) {
        this.id = id;
        this.clientOrderId = clientOrderId;
        this.symbol = symbol;
        this.side = side;
        this.type = type;
        this.tif = tif;
        this.price = price;
        this.triggerPrice = triggerPrice;
        this.qty = qty;
        this.remaining = qty;
        this.seq = seq;
        this.timestamp = timestamp;
    }

    public static Order from(NewOrder c) {
        return new Order(c.orderId(), c.clientOrderId(), c.symbol(), c.side(), c.type(), c.tif(),
                c.price(), c.triggerPrice(), c.qty(), c.seq(), c.timestamp());
    }

    /** Executes {@code fillQty} against this order. */
    public void fill(long fillQty) {
        if (fillQty <= 0 || fillQty > remaining) {
            throw new IllegalArgumentException("bad fill " + fillQty + " for remaining " + remaining);
        }
        remaining -= fillQty;
        status = remaining == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
    }

    /** Lowers the open quantity in place (keeps time priority). */
    public void reduceRemainingTo(long newRemaining) {
        if (newRemaining <= 0 || newRemaining > remaining) {
            throw new IllegalArgumentException("bad reduce to " + newRemaining);
        }
        qty -= remaining - newRemaining;
        remaining = newRemaining;
    }

    /** Re-prices / re-sizes the order. Only used while it is out of the book. */
    public void replace(long newPrice, long newRemaining) {
        qty = filledQty() + newRemaining;
        remaining = newRemaining;
        price = newPrice;
    }

    /** Turns a triggered stop into its active type (MARKET or LIMIT). */
    public void activate() {
        type = type.activated();
        status = filledQty() > 0 ? OrderStatus.PARTIALLY_FILLED : OrderStatus.NEW;
    }

    public void markPendingTrigger() {
        status = OrderStatus.PENDING_TRIGGER;
    }

    public void markCancelled() {
        status = OrderStatus.CANCELLED;
    }

    public long id() { return id; }
    public String clientOrderId() { return clientOrderId; }
    public String symbol() { return symbol; }
    public Side side() { return side; }
    public OrderType type() { return type; }
    public TimeInForce tif() { return tif; }
    public long price() { return price; }
    public long triggerPrice() { return triggerPrice; }
    public long qty() { return qty; }
    public long remaining() { return remaining; }
    public long filledQty() { return qty - remaining; }
    public long seq() { return seq; }
    public long timestamp() { return timestamp; }
    public OrderStatus status() { return status; }
    public long priority() { return priority; }
    public void setPriority(long priority) { this.priority = priority; }

    @Override
    public String toString() {
        return "Order{id=" + id + ", " + side + " " + type + " " + Prices.format(price)
                + " rem=" + remaining + "/" + qty + ", " + status + "}";
    }
}
