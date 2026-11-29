package com.tradecore.engine.book;

import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * v2 order book.
 * <pre>
 *   bids   TreeMap(price -> PriceLevel)   high to low
 *   asks   TreeMap(price -> PriceLevel)   low to high
 *   orders HashMap(id -> Order)           O(1) lookup for cancel / modify
 * </pre>
 * Add O(log P), match one order O(1), cancel O(1) (+ O(log P) if its level empties),
 * where P is the number of distinct price levels.
 */
public final class TreeOrderBook implements OrderBook {

    private final String symbol;
    private final NavigableMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<Long, PriceLevel> asks = new TreeMap<>();
    private final Map<Long, Order> orders = new HashMap<>();
    private long nextPriority;

    public TreeOrderBook(String symbol) {
        this.symbol = symbol;
    }

    private NavigableMap<Long, PriceLevel> levels(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    @Override
    public String symbol() {
        return symbol;
    }

    @Override
    public Order best(Side side) {
        Map.Entry<Long, PriceLevel> e = levels(side).firstEntry();
        return e == null ? null : e.getValue().head();
    }

    @Override
    public long bestPrice(Side side) {
        Map.Entry<Long, PriceLevel> e = levels(side).firstEntry();
        return e == null ? Prices.NONE : e.getKey();
    }

    @Override
    public void add(Order order) {
        order.setPriority(++nextPriority);
        levels(order.side()).computeIfAbsent(order.price(), PriceLevel::new).append(order);
        orders.put(order.id(), order);
    }

    @Override
    public void remove(Order order) {
        PriceLevel level = order.level;
        if (level == null) {
            return;
        }
        level.remove(order);
        if (level.isEmpty()) {
            levels(order.side()).remove(level.price());
        }
        orders.remove(order.id());
    }

    @Override
    public void fill(Order order, long qty) {
        order.fill(qty);
        order.level.decrease(qty);
        if (order.remaining() == 0) {
            remove(order);
        }
    }

    @Override
    public void reduce(Order order, long newRemaining) {
        long delta = order.remaining() - newRemaining;
        order.reduceRemainingTo(newRemaining);
        order.level.decrease(delta);
    }

    @Override
    public Order get(long orderId) {
        return orders.get(orderId);
    }

    @Override
    public long availableQty(Side side, long limitPrice, long atLeast) {
        long sum = 0;
        for (PriceLevel level : levels(side).values()) {
            if (sum >= atLeast || !OrderBook.acceptable(side, level.price(), limitPrice)) {
                break;
            }
            sum += level.totalQty();
        }
        return sum;
    }

    @Override
    public List<Level> depth(Side side, int maxLevels) {
        List<Level> out = new ArrayList<>(maxLevels);
        for (PriceLevel level : levels(side).values()) {
            if (out.size() == maxLevels) {
                break;
            }
            out.add(new Level(level.price(), level.totalQty(), level.count()));
        }
        return out;
    }

    @Override
    public List<Order> orders(Side side) {
        List<Order> out = new ArrayList<>();
        for (PriceLevel level : levels(side).values()) {
            for (Order o = level.head(); o != null; o = o.next) {
                out.add(o);
            }
        }
        return Collections.unmodifiableList(out);
    }

    @Override
    public int orderCount() {
        return orders.size();
    }

    /** Exposed for invariant tests. */
    public List<PriceLevel> levelsOf(Side side) {
        return List.copyOf(levels(side).values());
    }
}
