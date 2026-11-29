package com.tradecore.engine.book;

import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Side;

import java.util.List;

/**
 * Resting orders for one symbol. The matching rules live in the engine; the
 * book only stores orders in price-time priority. Two implementations exist so
 * they can be benchmarked against each other: {@link HeapOrderBook} (v1) and
 * {@link TreeOrderBook} (v2).
 */
public interface OrderBook {

    String symbol();

    /** Oldest order at the best price on {@code side}, or null if that side is empty. */
    Order best(Side side);

    /** Best price on {@code side}, or {@link com.tradecore.engine.model.Prices#NONE}. */
    long bestPrice(Side side);

    /** Puts an order at the back of the queue at its price. */
    void add(Order order);

    /** Takes a resting order out of the book (cancel or modify). */
    void remove(Order order);

    /** Executes {@code qty} against a resting order; removes it when fully filled. */
    void fill(Order order, long qty);

    /** Lowers a resting order's open quantity in place, keeping its priority. */
    void reduce(Order order, long newRemaining);

    /** A resting order by id, or null. */
    Order get(long orderId);

    /**
     * Quantity on {@code side} that an incoming order with limit {@code limitPrice}
     * could trade with. May stop counting once {@code atLeast} is reached.
     * For a market order pass {@code Long.MAX_VALUE} (buy) or {@code Long.MIN_VALUE} (sell).
     */
    long availableQty(Side side, long limitPrice, long atLeast);

    /** Up to {@code levels} aggregated price levels, best first. */
    List<Level> depth(Side side, int levels);

    /** All resting orders on {@code side} in priority order, best first. */
    List<Order> orders(Side side);

    int orderCount();

    /** True if a resting order at {@code levelPrice} on {@code restingSide} is acceptable for {@code limitPrice}. */
    static boolean acceptable(Side restingSide, long levelPrice, long limitPrice) {
        return restingSide == Side.SELL ? levelPrice <= limitPrice : levelPrice >= limitPrice;
    }
}
