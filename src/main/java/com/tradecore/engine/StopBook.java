package com.tradecore.engine;

import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Stop orders waiting for the last traded price (LTP) to reach their trigger.
 * A buy stop fires when LTP rises to or above its trigger; a sell stop when
 * LTP falls to or below it. Orders at the same trigger fire in arrival order.
 */
final class StopBook {

    /** Ascending: the lowest buy trigger fires first as the price rises. */
    private final NavigableMap<Long, LinkedHashMap<Long, Order>> buyStops = new TreeMap<>();
    /** Descending: the highest sell trigger fires first as the price falls. */
    private final NavigableMap<Long, LinkedHashMap<Long, Order>> sellStops = new TreeMap<>(Comparator.reverseOrder());
    private final Map<Long, Order> byId = new HashMap<>();

    private NavigableMap<Long, LinkedHashMap<Long, Order>> side(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    static boolean shouldTrigger(Order stop, long lastTradePrice) {
        if (lastTradePrice == Prices.NONE) {
            return false;
        }
        return stop.side() == Side.BUY
                ? lastTradePrice >= stop.triggerPrice()
                : lastTradePrice <= stop.triggerPrice();
    }

    void add(Order stop) {
        side(stop.side()).computeIfAbsent(stop.triggerPrice(), p -> new LinkedHashMap<>()).put(stop.id(), stop);
        byId.put(stop.id(), stop);
    }

    Order get(long orderId) {
        return byId.get(orderId);
    }

    /** Removes and returns a pending stop, or null. */
    Order remove(long orderId) {
        Order stop = byId.remove(orderId);
        if (stop != null) {
            NavigableMap<Long, LinkedHashMap<Long, Order>> map = side(stop.side());
            LinkedHashMap<Long, Order> atPrice = map.get(stop.triggerPrice());
            atPrice.remove(orderId);
            if (atPrice.isEmpty()) {
                map.remove(stop.triggerPrice());
            }
        }
        return stop;
    }

    /** Moves every stop triggered by {@code lastTradePrice} into {@code out}, in firing order. */
    void collectTriggered(long lastTradePrice, Collection<Order> out) {
        drain(buyStops, lastTradePrice, out);
        drain(sellStops, lastTradePrice, out);
    }

    private void drain(NavigableMap<Long, LinkedHashMap<Long, Order>> map, long ltp, Collection<Order> out) {
        while (!map.isEmpty()) {
            Map.Entry<Long, LinkedHashMap<Long, Order>> first = map.firstEntry();
            Order sample = first.getValue().values().iterator().next();
            if (!shouldTrigger(sample, ltp)) {
                return;
            }
            map.pollFirstEntry();
            for (Order stop : first.getValue().values()) {
                byId.remove(stop.id());
                out.add(stop);
            }
        }
    }

    int size() {
        return byId.size();
    }

    /** All pending stops, in firing order per side (buys first). */
    List<Order> all() {
        List<Order> out = new ArrayList<>(byId.size());
        buyStops.values().forEach(m -> out.addAll(m.values()));
        sellStops.values().forEach(m -> out.addAll(m.values()));
        return out;
    }
}
