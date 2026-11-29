package com.tradecore.engine.concurrent;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded lock-free single-producer / single-consumer queue (LMAX-style ring).
 * <p>
 * The producer writes the slot and then publishes it with a release store of
 * {@code tail}; the consumer reads {@code tail} with an acquire load before
 * reading the slot, so the element is always fully visible. Each side caches
 * the other's counter and only re-reads it when the ring looks full / empty,
 * which keeps cross-core cache traffic low.
 * <p>
 * Exactly one thread may call {@link #offer}, and exactly one may call
 * {@link #poll}. (Several producers are fine if they are serialized by a lock,
 * as the sequencer does.)
 */
public final class SpscRingBuffer<E> implements MessageQueue<E> {

    private final Object[] buffer;
    private final int mask;
    private final int capacity;

    // Separate objects so the two hot counters do not share a cache line.
    private final AtomicLong head = new AtomicLong();   // next slot to read (consumer)
    private final AtomicLong tail = new AtomicLong();   // next slot to write (producer)

    private long headCache;   // producer-local
    private long tailCache;   // consumer-local

    public SpscRingBuffer(int capacity) {
        if (Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacity);
        }
        this.buffer = new Object[capacity];
        this.mask = capacity - 1;
        this.capacity = capacity;
    }

    /** @return false if the ring is full */
    @Override
    public boolean offer(E element) {
        long t = tail.get();
        if (t - headCache >= capacity) {
            headCache = head.getAcquire();
            if (t - headCache >= capacity) {
                return false;
            }
        }
        buffer[(int) (t & mask)] = element;
        tail.setRelease(t + 1);
        return true;
    }

    /** @return the next element, or null if the ring is empty */
    @SuppressWarnings("unchecked")
    @Override
    public E poll() {
        long h = head.get();
        if (h >= tailCache) {
            tailCache = tail.getAcquire();
            if (h >= tailCache) {
                return null;
            }
        }
        int index = (int) (h & mask);
        E element = (E) buffer[index];
        buffer[index] = null;
        head.setRelease(h + 1);
        return element;
    }

    public int size() {
        return (int) (tail.getAcquire() - head.getAcquire());
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    public int capacity() {
        return capacity;
    }
}
