package com.tradecore.bench;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * JMH: commands per second for each book implementation on the same recorded
 * order flow. Each invocation replays a 100k-command batch into an engine that
 * was pre-loaded (outside the measurement) to the given depth.
 * <pre>
 *   java -jar target/tradecore.jar is the CLI; run JMH with:
 *   java -cp target/tradecore.jar org.openjdk.jmh.Main EngineJmhBenchmark
 * </pre>
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 1, jvmArgs = {"-Xms2g", "-Xmx2g"})
public class EngineJmhBenchmark {

    static final int BATCH = 100_000;

    @Param({"TREE", "HEAP"})
    public BookType book;

    @Param({"1000", "10000"})
    public int depth;

    private BookComparison.Stream stream;
    private MatchingEngine engine;

    @Setup(Level.Trial)
    public void record() {
        stream = BookComparison.record(depth, BATCH, true);
    }

    /** A fresh, pre-loaded engine for every batch (the batch changes the book). */
    @Setup(Level.Invocation)
    public void load() {
        engine = new MatchingEngine(book, List.of(SymbolConfig.of("TCS")), Validator.fieldsOnly());
        Command[] cmds = stream.commands();
        for (int i = 0; i < stream.setup(); i++) engine.onCommand(cmds[i]);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @org.openjdk.jmh.annotations.OutputTimeUnit(TimeUnit.SECONDS)
    public MatchingEngine replayBatch() {
        Command[] cmds = stream.commands();
        for (int i = stream.setup(); i < cmds.length; i++) engine.onCommand(cmds[i]);
        return engine;
    }
}
