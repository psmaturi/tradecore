package com.tradecore.engine;

import com.tradecore.bench.LoadGenerator;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.book.OrderBook;
import com.tradecore.engine.book.PriceLevel;
import com.tradecore.engine.book.TreeOrderBook;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.model.Trade;
import com.tradecore.engine.risk.Validator;
import com.tradecore.testutil.EventRecorder;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property-based tests: for random order flows (jqwik picks the seeds),
 * invariants must hold after every single command.
 */
class InvariantPropertiesTest {

    /** Tracks quantity in and out through engine events. */
    private static final class Conservation implements EngineListener {
        long in;          // accepted quantity + modify increases
        long traded;      // per side, so each trade counts twice
        long cancelled;

        @Override public void onAccepted(Order o) { in += o.qty(); }
        @Override public void onTrade(Trade t, Order a, Order r) { traded += 2 * t.qty(); }
        @Override public void onCancelled(Order o, long qty, CancelReason r) { cancelled += qty; }
        @Override public void onModified(Order o, long oldPrice, long oldRemaining) { in += o.remaining() - oldRemaining; }
    }

    @Property(tries = 60)
    void invariantsHoldAfterEveryCommand(@ForAll long seed, @ForAll BookType type,
                                         @ForAll @IntRange(min = 50, max = 3000) int maxLive) {
        MatchingEngine engine = new MatchingEngine(type, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
        LoadGenerator gen = new LoadGenerator(seed, List.of("TCS"), true, maxLive, 1001);
        Conservation q = new Conservation();
        engine.addListener(gen).addListener(q);
        Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);
        SymbolMatcher m = engine.matcher("TCS");

        for (int i = 0; i < 3_000; i++) {
            Command c = sequencer.sequence(gen.next());
            engine.onCommand(c);
            OrderBook book = m.book();

            // 1. The book is never crossed.
            long bid = book.bestPrice(Side.BUY);
            long ask = book.bestPrice(Side.SELL);
            if (bid != Prices.NONE && ask != Prices.NONE) {
                assertTrue(bid < ask, "crossed book after " + c + ": " + bid + " >= " + ask);
            }

            // 2. Quantity is conserved: in = traded (both sides) + resting + cancelled + pending stops.
            long resting = 0;
            Set<Long> seen = new HashSet<>();
            for (Side side : Side.values()) {
                long prevPrice = side == Side.BUY ? Long.MAX_VALUE : Long.MIN_VALUE;
                long prevPriority = 0;
                for (Order o : book.orders(side)) {
                    resting += o.remaining();
                    // 3. No order appears twice, and every resting order has open quantity.
                    assertTrue(seen.add(o.id()), "order twice: " + o);
                    assertTrue(o.remaining() > 0, "empty order resting: " + o);
                    assertEquals(side, o.side());
                    // 4. Price-time order is respected.
                    boolean better = side == Side.BUY ? o.price() < prevPrice : o.price() > prevPrice;
                    assertTrue(better || (o.price() == prevPrice && o.priority() > prevPriority), "priority order broken at " + o);
                    prevPrice = o.price();
                    prevPriority = o.priority();
                }
            }
            long pending = m.stopOrders().stream().mapToLong(Order::remaining).sum();
            assertEquals(q.in, q.traded + resting + q.cancelled + pending, "quantity not conserved after " + c);
            assertEquals(book.orderCount(), seen.size(), "index size != resting orders");

            // 5. Each level's total equals the sum of its orders (v2 book).
            if (book instanceof TreeOrderBook tree) {
                for (Side side : Side.values()) {
                    for (PriceLevel level : tree.levelsOf(side)) {
                        long sum = 0;
                        int count = 0;
                        for (Order o = level.head(); o != null; o = o.next) {
                            sum += o.remaining();
                            count++;
                            assertEquals(level, o.level);
                        }
                        assertEquals(sum, level.totalQty(), "level total out of sync at " + level.price());
                        assertEquals(count, level.count());
                        assertTrue(count > 0, "empty level left in the map");
                    }
                }
            }
        }
    }

    @Property(tries = 30)
    void heapAndTreeBooksProduceIdenticalEvents(@ForAll long seed) {
        EventRecorder heap = run(BookType.HEAP, seed);
        EventRecorder tree = run(BookType.TREE, seed);
        assertEquals(heap.events, tree.events);
    }

    private static EventRecorder run(BookType type, long seed) {
        MatchingEngine engine = new MatchingEngine(type, List.of(SymbolConfig.of("TCS"), SymbolConfig.of("INFY")),
                Validator.standard());
        EventRecorder rec = new EventRecorder();
        LoadGenerator gen = new LoadGenerator(seed, List.of("TCS", "INFY"), true, 1_000, 1001);
        engine.addListener(rec).addListener(gen);
        Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);
        for (int i = 0; i < 5_000; i++) {
            engine.onCommand(sequencer.sequence(gen.next()));
        }
        return rec;
    }
}
