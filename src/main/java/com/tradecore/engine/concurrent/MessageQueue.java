package com.tradecore.engine.concurrent;

import java.util.concurrent.ArrayBlockingQueue;

/** Hand-off queue between the sequencer and an engine thread. */
public interface MessageQueue<E> {

    /** @return false if full */
    boolean offer(E element);

    /** @return null if empty */
    E poll();

    boolean isEmpty();

    enum Kind {
        /** Lock-free single-producer/single-consumer ring (default). */
        RING,
        /** java.util.concurrent.ArrayBlockingQueue: one lock shared by both ends. */
        BLOCKING;

        public <E> MessageQueue<E> create(int capacity) {
            return this == RING ? new SpscRingBuffer<>(capacity) : new Blocking<>(capacity);
        }
    }

    /** Adapter so the lock-based JDK queue can be benchmarked against the ring. */
    final class Blocking<E> implements MessageQueue<E> {
        private final ArrayBlockingQueue<E> queue;

        public Blocking(int capacity) {
            queue = new ArrayBlockingQueue<>(capacity);
        }

        @Override public boolean offer(E element) { return queue.offer(element); }
        @Override public E poll() { return queue.poll(); }
        @Override public boolean isEmpty() { return queue.isEmpty(); }
    }
}
