package com.tradecore.bench;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;
import com.tradecore.marketdata.MarketDataPublisher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Heap (v0, v1) vs sorted-levels (v2) order book on the same recorded order flow.
 * <p>
 * For each book depth, one realistic command stream is generated once
 * (55% limit, 10% market, 25% cancel, 5% modify, 5% stop) and replayed into a
 * fresh engine per run. The first part of the stream builds the book and is not
 * timed. Reported number = median throughput of the measured runs.
 * <pre>
 *   java -Xms2g -Xmx2g -cp target/classes com.tradecore.bench.BookComparison [timedCommands]
 * </pre>
 */
public final class BookComparison {

    private static final int WARMUP_RUNS = 2;
    private static final int MEASURED_RUNS = 5;

    record Scenario(String name, int depth, boolean marketData, boolean fok) {
    }

    public static void main(String[] args) throws IOException {
        int timed = args.length > 0 ? Integer.parseInt(args[0]) : 200_000;
        List<Scenario> scenarios = List.of(
                new Scenario("full mix (incl. FOK)", 1_000, false, true),
                new Scenario("full mix (incl. FOK)", 10_000, false, true),
                new Scenario("full mix (incl. FOK)", 50_000, false, true),
                new Scenario("no FOK (isolates cancel cost)", 1_000, false, false),
                new Scenario("no FOK (isolates cancel cost)", 10_000, false, false),
                new Scenario("no FOK (isolates cancel cost)", 50_000, false, false),
                new Scenario("full mix + market data (top-5 depth per command)", 1_000, true, true),
                new Scenario("full mix + market data (top-5 depth per command)", 10_000, true, true));

        StringBuilder md = new StringBuilder();
        md.append("| Scenario | Live orders | v0 heap, O(n) cancel | v1 heap, lazy cancel | v2 TreeMap + linked lists |\n");
        md.append("|---|---:|---:|---:|---:|\n");

        for (Scenario s : scenarios) {
            Stream stream = record(s.depth(), timed, s.fok());
            System.out.printf(Locale.ROOT, "%s, ~%,d live orders, %,d timed commands%n", s.name(), s.depth(), timed);
            List<String> cells = new ArrayList<>();
            for (BookType type : new BookType[]{BookType.HEAP_EAGER, BookType.HEAP, BookType.TREE}) {
                double opsPerSec = measure(type, stream, s.marketData());
                System.out.printf(Locale.ROOT, "  %-10s %,12.0f commands/s%n", type, opsPerSec);
                cells.add(String.format(Locale.ROOT, "%,.0f", opsPerSec));
            }
            md.append("| ").append(s.name()).append(" | ").append(String.format(Locale.ROOT, "%,d", s.depth()))
                    .append(" | ").append(String.join(" | ", cells)).append(" |\n");
        }

        String header = "# Order book comparison\n\n"
                + "Commands per second (median of " + MEASURED_RUNS + " runs, after " + WARMUP_RUNS + " warm-up runs), "
                + String.format(Locale.ROOT, "%,d", timed) + " timed commands per run, single thread.\n\n"
                + "Machine: " + MachineInfo.describe() + "\n\n";
        Path out = Path.of("docs", "benchmarks", "book-comparison.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, header + md);
        System.out.println("\n" + md);
        System.out.println("written to " + out);
    }

    /** A sequenced command stream: [0, setup) builds the book, [setup, end) is timed. */
    record Stream(Command[] commands, int setup) {
    }

    /** Generates the stream once against a v2 engine so the generator sees which orders are live. */
    static Stream record(int depth, int timed, boolean fok) {
        MatchingEngine engine = new MatchingEngine(BookType.TREE, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
        LoadGenerator gen = new LoadGenerator(7, List.of("TCS"), true, depth, 1001).holdingDepth();
        if (!fok) gen.withoutFok();
        engine.addListener(gen);
        Sequencer seq = new Sequencer(1, 1001, () -> 0L);
        List<Command> all = new ArrayList<>();
        // Setup: passive limit orders until the book holds ~depth orders.
        while (gen.liveCount() < depth) {
            Command c = seq.sequence(gen.nextPassive());
            engine.onCommand(c);
            all.add(c);
        }
        int setup = all.size();
        for (int i = 0; i < timed; i++) {
            Command c = seq.sequence(gen.next());
            engine.onCommand(c);
            all.add(c);
        }
        System.out.printf(Locale.ROOT, "  (book: %,d live orders before the timed part, %,d after)%n",
                depth, engine.matcher("TCS").book().orderCount());
        return new Stream(all.toArray(Command[]::new), setup);
    }

    static double measure(BookType type, Stream stream, boolean marketData) {
        double[] results = new double[MEASURED_RUNS];
        for (int run = 0; run < WARMUP_RUNS + MEASURED_RUNS; run++) {
            MatchingEngine engine = new MatchingEngine(type, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
            if (marketData) {
                engine.addListener(new MarketDataPublisher(5));
            }
            Command[] cmds = stream.commands();
            for (int i = 0; i < stream.setup(); i++) {
                engine.onCommand(cmds[i]);
            }
            long start = System.nanoTime();
            for (int i = stream.setup(); i < cmds.length; i++) {
                engine.onCommand(cmds[i]);
            }
            long elapsed = System.nanoTime() - start;
            if (run >= WARMUP_RUNS) {
                results[run - WARMUP_RUNS] = (cmds.length - stream.setup()) * 1e9 / elapsed;
            }
        }
        Arrays.sort(results);
        return results[results.length / 2];
    }
}
