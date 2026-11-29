package com.tradecore.engine.book;

import com.tradecore.engine.model.Order;

/** All orders resting at one price, in a FIFO doubly linked list. */
public final class PriceLevel {

    private final long price;
    private long totalQty;
    private int count;
    private Order head;
    private Order tail;

    public PriceLevel(long price) {
        this.price = price;
    }

    /** O(1): append at the tail (newest). */
    void append(Order o) {
        o.level = this;
        o.prev = tail;
        o.next = null;
        if (tail == null) {
            head = o;
        } else {
            tail.next = o;
        }
        tail = o;
        totalQty += o.remaining();
        count++;
    }

    /** O(1): unlink from anywhere in the list. */
    void remove(Order o) {
        if (o.prev != null) {
            o.prev.next = o.next;
        } else {
            head = o.next;
        }
        if (o.next != null) {
            o.next.prev = o.prev;
        } else {
            tail = o.prev;
        }
        totalQty -= o.remaining();
        count--;
        o.prev = null;
        o.next = null;
        o.level = null;
    }

    /** Called after an order's remaining quantity dropped by {@code delta}. */
    void decrease(long delta) {
        totalQty -= delta;
    }

    public long price() { return price; }
    public long totalQty() { return totalQty; }
    public int count() { return count; }
    public Order head() { return head; }
    public boolean isEmpty() { return head == null; }
}
