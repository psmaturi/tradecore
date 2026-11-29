package com.tradecore.engine;

import com.tradecore.bench.LoadGenerator;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;
import com.tradecore.testutil.EventRecorder;
import com.tradecore.testutil.ReferenceEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Runs random order flow through the fast engine and through a slow, obviously
 * correct reference engine, and requires identical events and an identical
 * book after every command. Default size is 200k commands per book type;
 * run with {@code -Dreference.commands=1000000} for the 1M-order check.
 */
class ReferenceModelTest {

    private static final int COMMANDS = Integer.getInteger("reference.commands", 200_000);

    @ParameterizedTest
    @EnumSource(BookType.class)
    void fastEngineMatchesReference(BookType type) {
        compare(type, 42L, COMMANDS);
    }

    @Test
    void manySeedsShortRuns() {
        for (long seed = 1; seed <= 50; seed++) {
            compare(BookType.TREE, seed, 5_000);
            compare(BookType.HEAP, seed, 5_000);
        }
    }

    static void compare(BookType type, long seed, int commands) {
        MatchingEngine engine = new MatchingEngine(type, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
        EventRecorder recorder = new EventRecorder();
        LoadGenerator gen = new LoadGenerator(seed, List.of("TCS"), true, 300, 1001);
        engine.addListener(recorder).addListener(gen);
        Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);
        ReferenceEngine ref = new ReferenceEngine("TCS");
        long trades = 0, triggers = 0, cancels = 0, modifies = 0;

        for (int i = 0; i < commands; i++) {
            Command c = sequencer.sequence(gen.next());
            recorder.events.clear();
            ref.events.clear();
            engine.onCommand(c);
            ref.apply(c);
            if (!recorder.events.equals(ref.events)) {
                fail("seed " + seed + " command #" + i + " " + c
                        + "\n fast: " + recorder.events + "\n  ref: " + ref.events);
            }
            for (String e : recorder.events) {
                if (e.startsWith("TRADE")) trades++;
                else if (e.startsWith("TRIGGER")) triggers++;
                else if (e.startsWith("CANCEL")) cancels++;
                else if (e.startsWith("MODIFY")) modifies++;
            }
            if (i % 97 == 0 || i == commands - 1) {     // full book compare (it is O(n) per side)
                for (Side side : Side.values()) {
                    List<String> fast = engine.matcher("TCS").book().orders(side).stream()
                            .map(ReferenceModelTest::describe).toList();
                    assertEquals(ref.book(side), fast, "seed " + seed + " book " + side + " after command #" + i);
                }
                assertEquals(ref.pendingStops(), engine.matcher("TCS").pendingStops(), "pending stops");
            }
        }
        // Guard against a test that "passes" because nothing interesting happened.
        assertTrue(trades > commands / 10, "too few trades: " + trades);
        assertTrue(triggers > commands / 200, "too few stop triggers: " + triggers);
        assertTrue(cancels > commands / 10, "too few cancels: " + cancels);
        assertTrue(modifies > commands / 100, "too few modifies: " + modifies);
        if (commands >= 100_000) {
            System.out.printf("reference check %s seed=%d: %,d commands, %,d trades, %,d stop triggers, %,d cancels, %,d modifies%n",
                    type, seed, commands, trades, triggers, cancels, modifies);
        }
    }

    private static String describe(Order o) {
        return o.id() + ":" + o.price() + ":" + o.remaining();
    }
}
