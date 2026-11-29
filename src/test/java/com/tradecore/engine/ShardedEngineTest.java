package com.tradecore.engine;

import com.tradecore.bench.LoadGenerator;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.model.Trade;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Many gateway threads submit at once. Checks: nothing lost or duplicated,
 * each shard sees commands in sequence order, and the multi-threaded result is
 * identical to replaying the sequenced input on one thread (determinism).
 */
class ShardedEngineTest {

    private static final List<String> SYMBOLS = List.of("TCS", "INFY", "RELIANCE", "HDFC", "WIPRO");

    /** Per-shard listener (single-threaded): checks sequence order. */
    private static final class OrderCheck implements EngineListener {
        long lastSeq;
        long commands;
        volatile String error;

        @Override
        public void onCommandProcessed(Command c, MarketView m) {
            if (c.seq() <= lastSeq && error == null) {
                error = "seq " + c.seq() + " after " + lastSeq;
            }
            lastSeq = c.seq();
            commands++;
        }
    }

    /** Shared listener: thread-safe counters. */
    private static final class Outcomes implements EngineListener {
        final Set<Long> answeredNewOrders = ConcurrentHashMap.newKeySet();
        final AtomicLong duplicates = new AtomicLong();
        final AtomicLong trades = new AtomicLong();
        final AtomicLong unroutable = new AtomicLong();

        @Override
        public void onAccepted(Order o) {
            if (!answeredNewOrders.add(o.id())) duplicates.incrementAndGet();
        }

        @Override
        public void onRejected(Command c, RejectReason r) {
            if (c instanceof NewOrder n && !answeredNewOrders.add(n.orderId())) duplicates.incrementAndGet();
            if (c.symbol() == null) unroutable.incrementAndGet();
        }

        @Override
        public void onTrade(Trade t, Order a, Order r) {
            trades.incrementAndGet();
        }
    }

    @Test
    void concurrentSubmittersShardedMatchesSingleThreadedReplay() throws Exception {
        int producers = 8;
        int perProducer = 25_000;
        List<SymbolConfig> configs = SYMBOLS.stream().map(SymbolConfig::of).toList();

        List<Command> log = Collections.synchronizedList(new ArrayList<>());
        List<OrderCheck> checks = new ArrayList<>();
        Outcomes outcomes = new Outcomes();
        Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);

        try (ShardedEngine engine = ShardedEngine.builder()
                .symbols(configs)
                .shards(3)
                .sequencer(sequencer)
                .inputLog(log::add)
                .queueCapacity(1 << 10)                 // small ring: exercises back-pressure
                .listener(outcomes)
                .shardListeners(i -> {
                    OrderCheck c = new OrderCheck();
                    synchronized (checks) { checks.add(c); }
                    return c;
                })
                .build()) {

            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            AtomicLong newOrders = new AtomicLong();
            for (int p = 0; p < producers; p++) {
                // No engine feedback here (generators are not thread-safe listeners), so no live-order cap.
                LoadGenerator gen = new LoadGenerator(100 + p, SYMBOLS, true, Integer.MAX_VALUE, 1001);
                Thread t = new Thread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    for (int i = 0; i < perProducer; i++) {
                        Command c = engine.submit(gen.next());
                        if (c instanceof NewOrder) newOrders.incrementAndGet();
                    }
                });
                t.start();
                threads.add(t);
            }
            start.countDown();
            for (Thread t : threads) t.join();
            engine.awaitIdle(30, TimeUnit.SECONDS);

            long total = (long) producers * perProducer;
            assertEquals(total, log.size(), "journal size");
            assertEquals(total, engine.processedCount(), "processed");
            // Cancels for orders that already finished carry no symbol and are rejected before any shard.
            assertEquals(total, checks.stream().mapToLong(c -> c.commands).sum() + outcomes.unroutable.get(),
                    "every command reached a shard or was rejected as unroutable");
            for (OrderCheck c : checks) {
                assertEquals(null, c.error, "out-of-order command on a shard");
            }
            assertEquals(newOrders.get(), outcomes.answeredNewOrders.size(), "every NEW answered exactly once");
            assertEquals(0, outcomes.duplicates.get());
            for (int i = 0; i < log.size(); i++) {
                assertEquals(i + 1, log.get(i).seq(), "journal must be in sequence order with no gaps");
            }
            assertTrue(outcomes.trades.get() > 10_000, "workload should trade: " + outcomes.trades.get());

            // Determinism: one thread replaying the journal reaches the same state.
            MatchingEngine replay = new MatchingEngine(BookType.TREE, configs);
            for (Command c : log) replay.onCommand(c);
            assertEquals(BookChecksum.of(replay), engine.checksum(), "sharded result != single-threaded replay");
        }
    }

    @Test
    void symbolsAreSpreadAcrossShards() {
        try (ShardedEngine engine = ShardedEngine.builder()
                .symbols(SYMBOLS.stream().map(SymbolConfig::of).toList())
                .shards(2)
                .build()) {
            assertEquals(2, engine.shardCount());
            assertEquals(0, engine.shardOf("TCS"));
            assertEquals(1, engine.shardOf("INFY"));
            assertEquals(0, engine.shardOf("RELIANCE"));
            assertEquals(-1, engine.shardOf("NOPE"));
        }
    }
}
