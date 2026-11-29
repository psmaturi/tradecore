package com.tradecore.engine.book;

public enum BookType {
    /** v0: two priority queues, cancel searches the heap: O(n). */
    HEAP_EAGER,
    /** v1: two priority queues, lazy-deletion cancel. */
    HEAP,
    /** v2: sorted price levels + FIFO linked lists + id index, O(1) cancel. */
    TREE;

    public OrderBook create(String symbol) {
        return switch (this) {
            case HEAP_EAGER -> new HeapOrderBook(symbol, true);
            case HEAP -> new HeapOrderBook(symbol, false);
            case TREE -> new TreeOrderBook(symbol);
        };
    }
}
