package com.tradecore.engine.book;

import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;

/**
 * v1 order book: a max-heap of bids and a min-heap of asks ordered by (price, time).
 * <p>
 * Matching is fine, but a heap cannot remove an arbitrary element cheaply, so
 * cancel uses lazy deletion: the heap entry is marked dead and skipped when it
 * reaches the top. Depth and FOK availability have to scan the whole heap.
 * This is the baseline that {@link TreeOrderBook} is measured against.
 */
public final class HeapOrderBook implements OrderBook {

    /** Heap node. A modified order gets a new entry; the old one stays dead. */
    private static final class Entry {
        final Order order;
        final long price;
        final long priority;
        boolean dead;

        Entry(Order order) {
            this.order = order;
            this.price = order.price();
            this.priority = order.priority();
        }
    }

    private static final Comparator<Entry> BIDS = Comparator
            .comparingLong((Entry e) -> -e.price).thenComparingLong(e -> e.priority);
    private static final Comparator<Entry> ASKS = Comparator
            .comparingLong((Entry e) -> e.price).thenComparingLong(e -> e.priority);

    private final String symbol;
    private final PriorityQueue<Entry> bids = new PriorityQueue<>(BIDS);
    private final PriorityQueue<Entry> asks = new PriorityQueue<>(ASKS);
    private final Map<Long, Entry> live = new HashMap<>();
    private long nextPriority;
    private int deadBids;
    private int deadAsks;
    private final boolean eagerRemove;

    /** v1: lazy-deletion cancel. */
    public HeapOrderBook(String symbol) {
        this(symbol, false);
    }

    /**
     * @param eagerRemove true for the v0 behaviour: cancel calls
     *                    {@code PriorityQueue.remove(Object)}, a linear O(n) search
     */
    public HeapOrderBook(String symbol, boolean eagerRemove) {
        this.symbol = symbol;
        this.eagerRemove = eagerRemove;
    }

    private PriorityQueue<Entry> heap(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    private void adjustDead(Side side, int delta) {
        if (side == Side.BUY) deadBids += delta; else deadAsks += delta;
    }

    @Override
    public String symbol() {
        return symbol;
    }

    private Entry top(Side side) {
        PriorityQueue<Entry> heap = heap(side);
        while (!heap.isEmpty() && heap.peek().dead) {
            heap.poll();
            adjustDead(side, -1);
        }
        return heap.peek();
    }

    @Override
    public Order best(Side side) {
        Entry e = top(side);
        return e == null ? null : e.order;
    }

    @Override
    public long bestPrice(Side side) {
        Entry e = top(side);
        return e == null ? Prices.NONE : e.price;
    }

    @Override
    public void add(Order order) {
        order.setPriority(++nextPriority);
        Entry e = new Entry(order);
        heap(order.side()).add(e);
        live.put(order.id(), e);
    }

    @Override
    public void remove(Order order) {
        Entry e = live.remove(order.id());
        if (e == null) {
            return;
        }
        PriorityQueue<Entry> heap = heap(order.side());
        if (heap.peek() == e) {
            heap.poll();                       // cheap case: it is at the top
            return;
        }
        if (eagerRemove) {
            heap.remove(e);                    // v0: O(n) search + O(log n) fix-up
            return;
        }
        e.dead = true;                         // lazy deletion
        adjustDead(order.side(), 1);
        compactIfNeeded(order.side());
    }

    /** Rebuilds a heap when dead entries outnumber live ones, so memory stays bounded. */
    private void compactIfNeeded(Side side) {
        PriorityQueue<Entry> heap = heap(side);
        int dead = side == Side.BUY ? deadBids : deadAsks;
        if (dead > 1024 && dead > heap.size() / 2) {
            List<Entry> keep = new ArrayList<>(heap.size() - dead);
            for (Entry e : heap) {
                if (!e.dead) keep.add(e);
            }
            heap.clear();
            heap.addAll(keep);
            adjustDead(side, -dead);
        }
    }

    @Override
    public void fill(Order order, long qty) {
        order.fill(qty);
        if (order.remaining() == 0) {
            remove(order);
        }
    }

    @Override
    public void reduce(Order order, long newRemaining) {
        order.reduceRemainingTo(newRemaining);
    }

    @Override
    public Order get(long orderId) {
        Entry e = live.get(orderId);
        return e == null ? null : e.order;
    }

    @Override
    public long availableQty(Side side, long limitPrice, long atLeast) {
        long sum = 0;                          // O(n): a heap is not sorted
        for (Entry e : heap(side)) {
            if (!e.dead && OrderBook.acceptable(side, e.price, limitPrice)) {
                sum += e.order.remaining();
            }
        }
        return sum;
    }

    @Override
    public List<Level> depth(Side side, int maxLevels) {
        Comparator<Long> order = side == Side.BUY ? Comparator.reverseOrder() : Comparator.naturalOrder();
        TreeMap<Long, long[]> agg = new TreeMap<>(order);
        for (Entry e : heap(side)) {
            if (!e.dead) {
                long[] a = agg.computeIfAbsent(e.price, p -> new long[2]);
                a[0] += e.order.remaining();
                a[1]++;
            }
        }
        List<Level> out = new ArrayList<>(maxLevels);
        for (Map.Entry<Long, long[]> row : agg.entrySet()) {
            if (out.size() == maxLevels) break;
            out.add(new Level(row.getKey(), row.getValue()[0], (int) row.getValue()[1]));
        }
        return out;
    }

    @Override
    public List<Order> orders(Side side) {
        List<Entry> entries = new ArrayList<>();
        for (Entry e : heap(side)) {
            if (!e.dead) entries.add(e);
        }
        entries.sort(side == Side.BUY ? BIDS : ASKS);
        List<Order> out = new ArrayList<>(entries.size());
        for (Entry e : entries) out.add(e.order);
        return out;
    }

    @Override
    public int orderCount() {
        return live.size();
    }
}
