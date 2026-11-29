package com.tradecore.bench;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.concurrent.IdleStrategy;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;
import org.HdrHistogram.Histogram;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * "Isn't multi-threading faster?" Three ways to let many threads trade, same order flow:
 * <ol>
 *   <li><b>GLOBAL_LOCK</b>: every thread locks one engine. Correct, but the lock serializes everything.</li>
 *   <li><b>SYMBOL_LOCKS</b>: one lock per symbol. Takes a global sequence number, then the
 *       symbol's lock. Two threads can take seq 5 and 6 and then lock in the opposite order,
 *       so commands are matched out of sequence: unfair, and replay no longer reproduces the run.
 *       Out-of-order commands are counted.</li>
 *   <li><b>SHARDED</b>: this project's design: sequencer, lock-free ring, one thread per shard.</li>
 * </ol>
 * Latency = from the moment a thread wants to submit until its command has been matched.
 * <pre>
 *   java -Xms4g -Xmx4g -cp target/tradecore.jar com.tradecore.bench.LockComparison [out.md]
 * </pre>
 */
public final class LockComparison {

    private static final List<String> SYMBOLS = List.of("TCS", "INFY", "RELIANCE", "HDFC");
    private static final int TOTAL = 2_000_000;

    enum Mode { GLOBAL_LOCK, SYMBOL_LOCKS, SHARDED }

    record Result(double throughput, Histogram latency, long outOfOrder) {
    }

    private LockComparison() {
    }

    public static void main(String[] args) throws Exception {
        Command[] flow = recorded(TOTAL);
        StringBuilder md = new StringBuilder();
        md.append("Machine: ").append(MachineInfo.describe()).append("\n\n");
        md.append(String.format(Locale.ROOT, "%,d commands, 4 symbols, best of 3 runs.%n%n", TOTAL));
        md.append("| Design | Threads | Commands/s | p50 | p99 | p99.9 | Matched out of sequence |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|\n");
        for (Mode mode : Mode.values()) {
            for (int threads : new int[]{1, 2, 4, 8}) {
                Result best = null;
                for (int run = 0; run < 4; run++) {
                    Result r = run(mode, threads, flow);
                    if (run >= 1 && (best == null || r.throughput() > best.throughput())) best = r;
                }
                Histogram h = best.latency();
                String row = String.format(Locale.ROOT, "| %s | %d | %,.0f | %s | %s | %s | %,d |",
                        mode, threads, best.throughput(), ns(h.getValueAtPercentile(50)),
                        ns(h.getValueAtPercentile(99)), ns(h.getValueAtPercentile(99.9)), best.outOfOrder());
                System.out.println(row);
                md.append(row).append('\n');
            }
        }
        if (args.length > 0) {
            Files.writeString(Path.of(args[0]), md.toString());
            System.out.println("written to " + args[0]);
        }
    }

    /** Order flow recorded with engine feedback, so cancels hit live orders and the book stays bounded. */
    static Command[] recorded(int total) {
        MatchingEngine e = new MatchingEngine(BookType.TREE, configs(), Validator.fieldsOnly());
        LoadGenerator gen = new LoadGenerator(77, SYMBOLS, true, 20_000, 1001);
        e.addListener(gen);
        Sequencer s = new Sequencer(1, 1001, () -> 0L);
        Command[] out = new Command[total];
        for (int i = 0; i < total; i++) {
            out[i] = gen.next();
            e.onCommand(s.sequence(out[i]));
        }
        return out;
    }

    private static List<SymbolConfig> configs() {
        return SYMBOLS.stream().map(SymbolConfig::of).toList();
    }

    static Result run(Mode mode, int threads, Command[] flow) throws Exception {
        Map<Thread, Histogram> hist = new ConcurrentHashMap<>();
        AtomicLong outOfOrder = new AtomicLong();
        Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);
        long[] started = new long[flow.length + 1];              // SHARDED: start time by seq

        // --- set up the design under test
        MatchingEngine global = null;
        ReentrantLock globalLock = new ReentrantLock();
        Map<String, MatchingEngine> perSymbol = new HashMap<>();
        Map<String, ReentrantLock> symbolLocks = new HashMap<>();
        Map<String, long[]> lastSeq = new HashMap<>();
        ShardedEngine sharded = null;
        switch (mode) {
            case GLOBAL_LOCK -> {
                global = new MatchingEngine(BookType.TREE, configs(), Validator.fieldsOnly());
                global.addListener(sequencer);
            }
            case SYMBOL_LOCKS -> {
                for (SymbolConfig c : configs()) {
                    MatchingEngine e = new MatchingEngine(BookType.TREE, List.of(c), Validator.fieldsOnly());
                    e.addListener(sequencer);
                    perSymbol.put(c.symbol(), e);
                    symbolLocks.put(c.symbol(), new ReentrantLock());
                    lastSeq.put(c.symbol(), new long[1]);
                }
            }
            case SHARDED -> sharded = ShardedEngine.builder()
                    .symbols(configs()).shards(2).sequencer(sequencer)
                    .validator(Validator.fieldsOnly())
                    .idleStrategy(IdleStrategy.busySpin())
                    .latencyListener((c, enq, done) -> hist.computeIfAbsent(Thread.currentThread(), t -> histogram())
                            .recordValue(done - started[(int) c.seq()]))
                    .build();
        }

        // --- producers
        int per = flow.length / threads;
        List<Thread> workers = new ArrayList<>();
        final MatchingEngine g = global;
        final ShardedEngine sh = sharded;
        long t0 = System.nanoTime();
        for (int p = 0; p < threads; p++) {
            Command[] mine = Arrays.copyOfRange(flow, p * per, (p + 1) * per);
            Thread t = new Thread(() -> {
                Histogram h = mode == Mode.SHARDED ? null : hist.computeIfAbsent(Thread.currentThread(), x -> histogram());
                for (Command request : mine) {
                    long start = System.nanoTime();
                    switch (mode) {
                        case GLOBAL_LOCK -> {
                            globalLock.lock();
                            try {
                                g.onCommand(sequencer.sequence(request));
                            } finally {
                                globalLock.unlock();
                            }
                            h.recordValue(System.nanoTime() - start);
                        }
                        case SYMBOL_LOCKS -> {
                            Command c = sequencer.sequence(request);          // global order decided here...
                            String symbol = c.symbol() != null ? c.symbol() : SYMBOLS.get(0);
                            ReentrantLock lock = symbolLocks.get(symbol);
                            lock.lock();                                     // ...but locks can be won in another order
                            try {
                                long[] last = lastSeq.get(symbol);
                                if (c.seq() < last[0]) outOfOrder.incrementAndGet();
                                last[0] = Math.max(last[0], c.seq());
                                perSymbol.get(symbol).onCommand(c);
                            } finally {
                                lock.unlock();
                            }
                            h.recordValue(System.nanoTime() - start);
                        }
                        case SHARDED -> sh.submit(request, c -> started[(int) c.seq()] = start);
                    }
                }
            });
            workers.add(t);
        }
        workers.forEach(Thread::start);
        for (Thread t : workers) t.join();
        if (sharded != null) {
            sharded.awaitIdle(2, TimeUnit.MINUTES);
            sharded.close();
        }
        double throughput = (double) per * threads * 1e9 / (System.nanoTime() - t0);
        Histogram all = histogram();
        hist.values().forEach(all::add);
        return new Result(throughput, all, outOfOrder.get());
    }

    private static Histogram histogram() {
        return new Histogram(TimeUnit.SECONDS.toNanos(60), 3);
    }

    private static String ns(long nanos) {
        if (nanos < 10_000) return String.format(Locale.ROOT, "%,d ns", nanos);
        if (nanos < 10_000_000) return String.format(Locale.ROOT, "%,.1f us", nanos / 1e3);
        return String.format(Locale.ROOT, "%,.1f ms", nanos / 1e6);
    }
}
