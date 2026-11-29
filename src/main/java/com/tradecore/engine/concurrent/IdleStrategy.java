package com.tradecore.engine.concurrent;

import java.util.concurrent.locks.LockSupport;

/** What a thread does when its queue is empty. */
public interface IdleStrategy {

    /** @param idleCount how many times in a row there was no work */
    void idle(int idleCount);

    /** Lowest latency, burns a full core. */
    static IdleStrategy busySpin() {
        return n -> Thread.onSpinWait();
    }

    /** Spin, then yield, then park: low latency under load, cheap when quiet. */
    static IdleStrategy backoff() {
        return n -> {
            if (n < 100) {
                Thread.onSpinWait();
            } else if (n < 200) {
                Thread.yield();
            } else {
                LockSupport.parkNanos(50_000);
            }
        };
    }
}
