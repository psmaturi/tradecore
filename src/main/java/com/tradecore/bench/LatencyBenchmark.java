package com.tradecore.bench;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.concurrent.IdleStrategy;
import com.tradecore.engine.concurrent.MessageQueue;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;
import com.tradecore.journal.JournalWriter;
import org.HdrHistogram.Histogram;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Throughput and latency percentiles (HdrHistogram), never averages.
 * <pre>
 *   java -Xms2g -Xmx2g -cp target/tradecore.jar com.tradecore.bench.LatencyBenchmark [engine|sharded|journal|all]
 * </pre>
 * <ul>
 *   <li><b>engine</b>: the matching core alone on one thread. Every command is
 *       timed individually; throughput is measured separately without timers.</li>
 *   <li><b>sharded</b>: submit() to processed-on-engine-thread, through the
 *       sequencer and the shard queue, at fixed offered rates; ring vs ArrayBlockingQueue.</li>
 *   <li><b>journal</b>: sustained submit throughput for each durability mode.</li>
 * </ul>
 */
public final class LatencyBenchmark {

    private static final List<String> SYMBOLS = List.of("TCS", "INFY", "RELIANCE", "HDFC");
    private static final StringBuilder report = new StringBuilder();

    private LatencyBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        String what = args.length > 0 ? args[0] : "all";
        String machine = MachineInfo.describe();
        System.out.println("Machine: " + machine);
        System.out.printf(Locale.ROOT, "System.nanoTime() granularity here: ~%d ns%n%n", timerGranularity());
        report.append("Machine: ").append(machine).append("\n\n");
        report.append(String.format(Locale.ROOT, "System.nanoTime() granularity: ~%d ns%n%n", timerGranularity()));

        if (what.equals("engine") || what.equals("all")) engine();
        if (what.equals("sharded") || what.equals("all")) sharded();
        if (what.equals("journal") || what.equals("all")) journal();

        if (args.length > 1) {
            Path out = Path.of(args[1]);
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, report.toString());
            System.out.println("written to " + out);
        }
    }

    // ------------------------------------------------------------------ engine core

    static void engine() {
        int depth = 10_000;
        int timed = 2_000_000;
        BookComparison.Stream stream = BookComparison.record(depth, timed, true);
        Command[] cmds = stream.commands();

        // Throughput: no per-command timer.
        double best = 0;
        for (int run = 0; run < 5; run++) {
            MatchingEngine e = freshEngine(BookType.TREE);
            for (int i = 0; i < stream.setup(); i++) e.onCommand(cmds[i]);
            long t0 = System.nanoTime();
            for (int i = stream.setup(); i < cmds.length; i++) e.onCommand(cmds[i]);
            double rate = timed * 1e9 / (System.nanoTime() - t0);
            if (run >= 2) best = Math.max(best, rate);
        }

        // Latency: time every command.
        Histogram h = new Histogram(TimeUnit.SECONDS.toNanos(10), 3);
        for (int run = 0; run < 3; run++) {
            h.reset();                                        // keep only the last (warm) run
            MatchingEngine e = freshEngine(BookType.TREE);
            for (int i = 0; i < stream.setup(); i++) e.onCommand(cmds[i]);
            for (int i = stream.setup(); i < cmds.length; i++) {
                long t0 = System.nanoTime();
                e.onCommand(cmds[i]);
                h.recordValue(System.nanoTime() - t0);
            }
        }
        String title = String.format(Locale.ROOT,
                "Matching core, one thread, v2 book, ~%,d resting orders, full order mix, %,d commands", depth, timed);
        section(title);
        line(String.format(Locale.ROOT, "Throughput: **%,.0f commands/s** (best of 3 runs after 2 warm-up runs)%n", best));
        table(List.of(new Row("per-command latency", h)));
    }

    private static MatchingEngine freshEngine(BookType type) {
        return new MatchingEngine(type, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
    }

    // ------------------------------------------------------------------ sharded pipeline

    static void sharded() throws Exception {
        section("Pipeline: submit() -> sequencer -> shard queue -> engine thread (4 symbols, 2 shards, busy-spin)");

        // Max throughput, unpaced.
        List<String> tput = new ArrayList<>();
        for (MessageQueue.Kind kind : MessageQueue.Kind.values()) {
            for (int producers : new int[]{1, 4}) {
                double rate = maxThroughput(kind, producers, 2_000_000);
                tput.add(String.format(Locale.ROOT, "| %s | %d | %,.0f |", kind, producers, rate));
            }
        }
        line("| Queue | Producer threads | Max commands/s |\n|---|---:|---:|\n" + String.join("\n", tput) + "\n");

        // Latency at fixed offered rates (one producer).
        List<Row> rows = new ArrayList<>();
        for (MessageQueue.Kind kind : MessageQueue.Kind.values()) {
            for (int rate : new int[]{100_000, 500_000, 1_000_000}) {
                Histogram h = pacedLatency(kind, rate, 5);
                rows.add(new Row(String.format(Locale.ROOT, "%s @ %,d/s", kind, rate), h));
            }
        }
        line("Latency from each command's *intended* send time (so a stalled producer is not hidden:"
                + " no coordinated omission) to the end of matching on the engine thread:\n");
        table(rows);
    }

    private static ShardedEngine pipeline(MessageQueue.Kind kind, ShardedEngine.LatencyListener latency,
                                          com.tradecore.engine.InputLog journal) {
        ShardedEngine.Builder b = ShardedEngine.builder()
                .symbols(SYMBOLS.stream().map(SymbolConfig::of).toList())
                .shards(2)
                .queueKind(kind)
                .idleStrategy(IdleStrategy.busySpin())
                .validator(Validator.fieldsOnly())
                .sequencer(new Sequencer(1, 1001, () -> 0L));
        if (latency != null) b.latencyListener(latency);
        if (journal != null) b.inputLog(journal);
        return b.build();
    }

    /**
     * A realistic order flow, recorded once against a single-threaded engine so the
     * generator knows which orders are live (cancels hit real orders and the book
     * stays near 20k orders). The engine is deterministic, so replaying the same
     * requests through the pipeline with one producer reproduces that exact flow.
     */
    private static Command[] recorded(int total) {
        MatchingEngine e = new MatchingEngine(BookType.TREE, SYMBOLS.stream().map(SymbolConfig::of).toList(),
                Validator.fieldsOnly());
        LoadGenerator gen = new LoadGenerator(500, SYMBOLS, true, 20_000, 1001);
        e.addListener(gen);
        Sequencer s = new Sequencer(1, 1001, () -> 0L);
        Command[] out = new Command[total];
        for (int i = 0; i < total; i++) {
            out[i] = gen.next();
            e.onCommand(s.sequence(out[i]));
        }
        return out;
    }

    /** The recorded flow split into one contiguous chunk per producer. */
    private static Command[][] requests(int producers, int total) {
        Command[] all = recorded(total);
        Command[][] out = new Command[producers][];
        int per = total / producers;
        for (int p = 0; p < producers; p++) {
            out[p] = java.util.Arrays.copyOfRange(all, p * per, (p + 1) * per);
        }
        return out;
    }

    private static double maxThroughput(MessageQueue.Kind kind, int producers, int total) throws Exception {
        Command[][] reqs = requests(producers, total);
        double best = 0;
        for (int run = 0; run < 4; run++) {
            try (ShardedEngine engine = pipeline(kind, null, null)) {
                List<Thread> threads = new ArrayList<>();
                long t0 = System.nanoTime();
                for (int p = 0; p < producers; p++) {
                    Command[] mine = reqs[p];
                    Thread t = new Thread(() -> {
                        for (Command c : mine) engine.submit(c);
                    });
                    t.start();
                    threads.add(t);
                }
                for (Thread t : threads) t.join();
                engine.awaitIdle(2, TimeUnit.MINUTES);
                double rate = (double) producers * reqs[0].length * 1e9 / (System.nanoTime() - t0);
                if (run >= 1) best = Math.max(best, rate);
            }
        }
        System.out.printf(Locale.ROOT, "  %s, %d producer(s): %,.0f commands/s%n", kind, producers, best);
        return best;
    }

    private static Histogram pacedLatency(MessageQueue.Kind kind, int ratePerSec, int seconds) throws Exception {
        int total = ratePerSec * seconds;
        Command[] reqs = recorded(total);
        long[] intended = new long[total + 1];            // by sequence number (1-based)
        int warmup = total / 5;                           // first 20% not recorded
        java.util.Map<Thread, Histogram> perThread = new java.util.concurrent.ConcurrentHashMap<>();
        ShardedEngine.LatencyListener listener = (c, enqueued, done) -> {
            int seq = (int) c.seq();
            if (seq > warmup) {
                perThread.computeIfAbsent(Thread.currentThread(),
                        t -> new Histogram(TimeUnit.SECONDS.toNanos(10), 3)).recordValue(done - intended[seq]);
            }
        };
        try (ShardedEngine engine = pipeline(kind, listener, null)) {
            long interval = 1_000_000_000L / ratePerSec;
            long next = System.nanoTime() + 1_000_000;
            for (int i = 0; i < total; i++) {
                intended[i + 1] = next;                   // written before submit() publishes the command
                while (System.nanoTime() < next) {
                    Thread.onSpinWait();
                }
                engine.submit(reqs[i]);
                next += interval;
            }
            engine.awaitIdle(1, TimeUnit.MINUTES);
        }
        Histogram h = new Histogram(TimeUnit.SECONDS.toNanos(10), 3);
        perThread.values().forEach(h::add);
        System.out.printf(Locale.ROOT, "  %s @ %,d/s: p50=%,d ns p99=%,d ns p99.9=%,d ns max=%,d ns%n", kind, ratePerSec,
                h.getValueAtPercentile(50), h.getValueAtPercentile(99), h.getValueAtPercentile(99.9), h.getMaxValue());
        return h;
    }

    // ------------------------------------------------------------------ journal

    static void journal() throws Exception {
        section("Journal: kind and durability vs throughput (submit() with write-ahead log, 1 producer)");
        StringBuilder t = new StringBuilder(
                "| Journal | Durability | Commands | Commands/s | What a crash can lose |\n|---|---|---:|---:|---|\n");
        Command[] reqs = recorded(1_000_000);
        record Mode(com.tradecore.journal.Journal.Kind kind, JournalWriter.Durability durability, int n, String loses) {
        }
        List<Mode> modes = new ArrayList<>();
        modes.add(new Mode(null, null, 1_000_000, "everything (no journal)"));
        for (com.tradecore.journal.Journal.Kind kind : com.tradecore.journal.Journal.Kind.values()) {
            modes.add(new Mode(kind, JournalWriter.Durability.OS_CACHE, 1_000_000, "process crash: nothing; power loss: unsynced data"));
            modes.add(new Mode(kind, JournalWriter.Durability.FSYNC_BATCH, 1_000_000, "process crash: nothing; power loss: last ~2 ms"));
            modes.add(new Mode(kind, JournalWriter.Durability.FSYNC_EVERY, 3_000, "nothing"));
        }
        for (Mode m : modes) {
            double best = 0;
            for (int run = 0; run < 3; run++) {
                Path file = Files.createTempFile("tradecore-bench", ".bin");
                com.tradecore.journal.Journal j = m.kind() == null ? null
                        : com.tradecore.journal.Journal.open(file, m.kind(), m.durability());
                try (ShardedEngine engine = pipeline(MessageQueue.Kind.RING, null, j)) {
                    long t0 = System.nanoTime();
                    for (int i = 0; i < m.n(); i++) engine.submit(reqs[i]);
                    engine.awaitIdle(5, TimeUnit.MINUTES);
                    if (run >= 1) best = Math.max(best, m.n() * 1e9 / (System.nanoTime() - t0));
                } finally {
                    if (j != null) j.close();
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                        // Windows keeps a mapped file locked until it is unmapped by GC
                    }
                }
            }
            String kind = m.kind() == null ? "none" : m.kind().name();
            String dur = m.durability() == null ? "-" : m.durability().name();
            System.out.printf(Locale.ROOT, "  journal %s %s: %,.0f commands/s%n", kind, dur, best);
            t.append(String.format(Locale.ROOT, "| %s | %s | %,d | %,.0f | %s |%n", kind, dur, m.n(), best, m.loses()));
        }
        line(t.toString());
    }

    // ------------------------------------------------------------------ output helpers

    record Row(String name, Histogram h) {
    }

    private static void section(String title) {
        System.out.println("== " + title);
        report.append("### ").append(title).append("\n\n");
    }

    private static void line(String text) {
        System.out.println(text);
        report.append(text).append('\n');
    }

    private static void table(List<Row> rows) {
        StringBuilder t = new StringBuilder("| Measurement | p50 | p90 | p99 | p99.9 | p99.99 | max |\n|---|---:|---:|---:|---:|---:|---:|\n");
        for (Row r : rows) {
            Histogram h = r.h();
            t.append(String.format(Locale.ROOT, "| %s | %s | %s | %s | %s | %s | %s |%n", r.name(),
                    ns(h.getValueAtPercentile(50)), ns(h.getValueAtPercentile(90)), ns(h.getValueAtPercentile(99)),
                    ns(h.getValueAtPercentile(99.9)), ns(h.getValueAtPercentile(99.99)), ns(h.getMaxValue())));
        }
        line(t.toString());
    }

    private static String ns(long nanos) {
        if (nanos < 10_000) return String.format(Locale.ROOT, "%,d ns", nanos);
        if (nanos < 10_000_000) return String.format(Locale.ROOT, "%,.1f us", nanos / 1e3);
        return String.format(Locale.ROOT, "%,.1f ms", nanos / 1e6);
    }

    private static long timerGranularity() {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < 1_000; i++) {
            long a = System.nanoTime();
            long b;
            do {
                b = System.nanoTime();
            } while (b == a);
            min = Math.min(min, b - a);
        }
        LockSupport.parkNanos(1);
        return min;
    }
}
