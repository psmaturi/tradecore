package com.tradecore.journal;

import com.tradecore.bench.LoadGenerator;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.model.SymbolConfig;

import java.nio.file.Path;
import java.util.List;

/**
 * Child process for the crash test: runs a sharded engine with a journal under
 * continuous load until it is killed. The order flow is a pure function of the
 * seed, so the test can regenerate exactly the commands the child sent.
 * <pre>
 *   java -cp target/classes com.tradecore.journal.CrashTestMain journal.bin 42 [MMAP|WRITE]
 * </pre>
 */
public final class CrashTestMain {

    public static final List<String> SYMBOLS = List.of("TCS", "INFY", "RELIANCE", "HDFC");

    private CrashTestMain() {
    }

    /** The order flow the child sends (no engine feedback, so it is deterministic). */
    public static LoadGenerator generator(long seed) {
        return new LoadGenerator(seed, SYMBOLS, true, Integer.MAX_VALUE, 1001);   // no feedback: no live cap
    }

    public static void main(String[] args) throws Exception {
        Path journal = Path.of(args[0]);
        long seed = Long.parseLong(args[1]);
        Journal.Kind kind = args.length > 2 ? Journal.Kind.valueOf(args[2]) : Journal.Kind.MMAP;
        LoadGenerator gen = generator(seed);
        try (Journal writer = Journal.open(journal, kind, JournalWriter.Durability.OS_CACHE);
             ShardedEngine engine = ShardedEngine.builder()
                     .symbols(SYMBOLS.stream().map(SymbolConfig::of).toList())
                     .shards(2)
                     .inputLog(writer)
                     .build()) {
            System.out.println("RUNNING");
            System.out.flush();
            long n = 0;
            while (true) {                                   // until killed
                engine.submit(gen.next());
                if (++n % 10_000 == 0) {
                    Thread.onSpinWait();
                }
            }
        }
    }
}
