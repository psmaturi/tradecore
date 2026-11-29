package com.tradecore.engine;

import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.concurrent.IdleStrategy;
import com.tradecore.engine.concurrent.MessageQueue;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntFunction;

/**
 * Many producer threads, one matching thread per shard:
 * <pre>
 *   gateway threads --submit()--> [sequencer: seq no. + journal]  (one short lock)
 *                                     |--> ring buffer shard 0 --> engine thread 0 (TCS, HDFC ...)
 *                                     |--> ring buffer shard 1 --> engine thread 1 (INFY, RELIANCE ...)
 * </pre>
 * Symbols never interact, so each shard owns its symbols outright and matches
 * without locks. The sequencer stage is the only serialization point: it fixes
 * the global order, writes the journal, and hands the command to its shard.
 * Because it enqueues while holding the lock, every ring has exactly one
 * producer at a time, so a single-producer ring buffer is safe.
 */
public final class ShardedEngine implements AutoCloseable {

    /** Called on the engine thread after each command (used for latency measurement). */
    @FunctionalInterface
    public interface LatencyListener {
        void onProcessed(Command command, long enqueuedNanos, long processedNanos);
    }

    private record Envelope(Command command, long enqueuedNanos) {
    }

    private final class Shard implements Runnable {
        final int index;
        final MatchingEngine engine;
        final MessageQueue<Envelope> queue;
        final AtomicLong processed = new AtomicLong();
        long enqueued;                       // guarded by lock
        Thread thread;

        Shard(int index, MatchingEngine engine, MessageQueue<Envelope> queue) {
            this.index = index;
            this.engine = engine;
            this.queue = queue;
        }

        @Override
        public void run() {
            int idle = 0;
            while (true) {
                Envelope e = queue.poll();
                if (e == null) {
                    if (!running && queue.isEmpty()) {
                        return;
                    }
                    idleStrategy.idle(idle++);
                    continue;
                }
                idle = 0;
                try {
                    engine.onCommand(e.command());
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    System.err.println("engine shard " + index + " failed on " + e.command() + ": " + t);
                }
                if (latencyListener != null) {
                    latencyListener.onProcessed(e.command(), e.enqueuedNanos(), System.nanoTime());
                }
                processed.setRelease(processed.get() + 1);   // single writer
            }
        }
    }

    private final List<Shard> shards = new ArrayList<>();
    private final Map<String, Shard> bySymbol = new HashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Sequencer sequencer;
    private final InputLog inputLog;
    private final IdleStrategy idleStrategy;
    private final LatencyListener latencyListener;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private volatile boolean running = true;

    private ShardedEngine(Builder b) {
        this.sequencer = b.sequencer;
        this.inputLog = b.inputLog;
        this.idleStrategy = b.idleStrategy;
        this.latencyListener = b.latencyListener;

        List<List<SymbolConfig>> assignment = new ArrayList<>();
        for (int i = 0; i < b.shardCount; i++) assignment.add(new ArrayList<>());
        for (int i = 0; i < b.symbols.size(); i++) {
            assignment.get(i % b.shardCount).add(b.symbols.get(i));     // round-robin, deterministic
        }
        for (int i = 0; i < b.shardCount; i++) {
            MatchingEngine engine = new MatchingEngine(b.bookType, assignment.get(i), b.validator);
            engine.addListener(b.sequencer);              // so it can forget finished orders
            for (EngineListener l : b.listeners) engine.addListener(l);
            if (b.shardListeners != null) engine.addListener(b.shardListeners.apply(i));
            Shard shard = new Shard(i, engine, b.queueKind.<Envelope>create(b.queueCapacity));
            shards.add(shard);
            for (SymbolConfig c : assignment.get(i)) bySymbol.put(c.symbol(), shard);
        }
        for (Shard shard : shards) {
            shard.thread = new Thread(shard, "engine-shard-" + shard.index);
            shard.thread.setDaemon(true);
            shard.thread.start();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Sequences, journals and routes one command. Thread-safe; blocks only
     * while the target ring is full (back-pressure).
     *
     * @return the sequenced command (with its seq no. and, for NEW, its order id)
     */
    public Command submit(Command request) {
        return submit(request, null);
    }

    /**
     * Like {@link #submit(Command)}, and runs {@code onSequenced} after sequencing
     * but before the engine can see the command. The gateway uses this to record
     * who owns a new order id before any report for it can be produced.
     */
    public Command submit(Command request, java.util.function.Consumer<Command> onSequenced) {
        if (!running) {
            throw new IllegalStateException("engine is closed");
        }
        lock.lock();
        try {
            Command c = sequencer.sequence(request);
            if (inputLog != null) {
                inputLog.append(c);                   // write-ahead: log before processing
            }
            if (onSequenced != null) {
                onSequenced.accept(c);
            }
            Shard shard = c.symbol() == null ? shards.get(0) : bySymbol.getOrDefault(c.symbol(), shards.get(0));
            Envelope envelope = new Envelope(c, System.nanoTime());
            int spins = 0;
            while (!shard.queue.offer(envelope)) {
                if (++spins < 1_000) Thread.onSpinWait(); else Thread.yield();
            }
            shard.enqueued++;
            return c;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Recovery path: feeds an already-sequenced command (read back from the
     * journal) straight to its shard, without re-sequencing or re-journaling.
     * The sequencer's counters move past it so new commands continue the sequence.
     */
    public void replay(Command sequenced) {
        lock.lock();
        try {
            sequencer.observe(sequenced);
            Shard shard = sequenced.symbol() == null ? shards.get(0)
                    : bySymbol.getOrDefault(sequenced.symbol(), shards.get(0));
            Envelope envelope = new Envelope(sequenced, System.nanoTime());
            while (!shard.queue.offer(envelope)) {
                Thread.onSpinWait();
            }
            shard.enqueued++;
        } finally {
            lock.unlock();
        }
    }

    /** Waits until every submitted command has been processed. */
    public void awaitIdle(long timeout, TimeUnit unit) throws TimeoutException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        for (Shard shard : shards) {
            long target;
            lock.lock();
            try {
                target = shard.enqueued;
            } finally {
                lock.unlock();
            }
            while (shard.processed.getAcquire() < target) {
                if (System.nanoTime() > deadline) {
                    throw new TimeoutException("shard " + shard.index + " still busy");
                }
                LockSupport.parkNanos(20_000);
            }
        }
        Throwable t = failure.get();
        if (t != null) {
            throw new IllegalStateException("engine thread failed", t);
        }
    }

    /** The per-shard engines. Read their state only after {@link #awaitIdle}. */
    public List<MatchingEngine> engines() {
        return shards.stream().map(s -> s.engine).toList();
    }

    public SymbolMatcher matcher(String symbol) {
        Shard shard = bySymbol.get(symbol);
        return shard == null ? null : shard.engine.matcher(symbol);
    }

    public int shardOf(String symbol) {
        Shard shard = bySymbol.get(symbol);
        return shard == null ? -1 : shard.index;
    }

    public int shardCount() {
        return shards.size();
    }

    /** State fingerprint across all shards; call after {@link #awaitIdle}. */
    public long checksum() {
        List<SymbolMatcher> all = new ArrayList<>();
        for (Shard s : shards) all.addAll(s.engine.matchers());
        return BookChecksum.of(all);
    }

    public long processedCount() {
        long sum = 0;
        for (Shard s : shards) sum += s.processed.getAcquire();
        return sum;
    }

    /** Stops accepting commands, drains the queues and stops the engine threads. */
    @Override
    public void close() {
        running = false;
        for (Shard s : shards) {
            try {
                s.thread.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public static final class Builder {
        private final List<SymbolConfig> symbols = new ArrayList<>();
        private final List<EngineListener> listeners = new ArrayList<>();
        private IntFunction<EngineListener> shardListeners;
        private int shardCount = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        private BookType bookType = BookType.TREE;
        private Validator validator = Validator.standard();
        private Sequencer sequencer = new Sequencer();
        private InputLog inputLog;
        private IdleStrategy idleStrategy = IdleStrategy.backoff();
        private LatencyListener latencyListener;
        private int queueCapacity = 1 << 16;
        private MessageQueue.Kind queueKind = MessageQueue.Kind.RING;

        public Builder symbols(List<SymbolConfig> configs) { symbols.addAll(configs); return this; }
        public Builder symbol(SymbolConfig config) { symbols.add(config); return this; }
        public Builder shards(int count) { shardCount = count; return this; }
        public Builder bookType(BookType type) { bookType = type; return this; }
        public Builder validator(Validator v) { validator = v; return this; }
        public Builder sequencer(Sequencer s) { sequencer = s; return this; }
        public Builder inputLog(InputLog log) { inputLog = log; return this; }
        public Builder idleStrategy(IdleStrategy s) { idleStrategy = s; return this; }
        public Builder latencyListener(LatencyListener l) { latencyListener = l; return this; }
        public Builder queueCapacity(int capacity) { queueCapacity = capacity; return this; }
        public Builder queueKind(MessageQueue.Kind kind) { queueKind = kind; return this; }

        /** Shared by all shards, so it is called from several threads: must be thread-safe. */
        public Builder listener(EngineListener l) { listeners.add(l); return this; }

        /** One listener instance per shard (no thread-safety needed). */
        public Builder shardListeners(IntFunction<EngineListener> factory) { shardListeners = factory; return this; }

        public ShardedEngine build() {
            if (symbols.isEmpty()) throw new IllegalStateException("no symbols");
            if (shardCount < 1) throw new IllegalStateException("shards must be >= 1");
            shardCount = Math.min(shardCount, symbols.size());
            return new ShardedEngine(this);
        }
    }
}
