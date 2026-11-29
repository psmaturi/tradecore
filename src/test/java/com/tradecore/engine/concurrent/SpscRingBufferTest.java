package com.tradecore.engine.concurrent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpscRingBufferTest {

    @Test
    void fifoAndCapacity() {
        SpscRingBuffer<Integer> ring = new SpscRingBuffer<>(4);
        for (int i = 0; i < 4; i++) assertTrue(ring.offer(i));
        assertFalse(ring.offer(99), "full");
        assertEquals(0, ring.poll());
        assertTrue(ring.offer(4));
        for (int i = 1; i <= 4; i++) assertEquals(i, ring.poll());
        assertNull(ring.poll());
        assertTrue(ring.isEmpty());
    }

    @Test
    void capacityMustBePowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> new SpscRingBuffer<>(6));
    }

    @Test
    void twoThreadsPassTenMillionElementsInOrder() throws Exception {
        int n = 10_000_000;
        SpscRingBuffer<Long> ring = new SpscRingBuffer<>(1024);
        long[] errors = new long[1];
        Thread consumer = new Thread(() -> {
            long expected = 0;
            while (expected < n) {
                Long v = ring.poll();
                if (v == null) {
                    Thread.onSpinWait();
                    continue;
                }
                if (v != expected) errors[0]++;
                expected++;
            }
        });
        consumer.start();
        for (long i = 0; i < n; i++) {
            while (!ring.offer(i)) Thread.onSpinWait();
        }
        consumer.join(60_000);
        assertFalse(consumer.isAlive());
        assertEquals(0, errors[0]);
    }
}
