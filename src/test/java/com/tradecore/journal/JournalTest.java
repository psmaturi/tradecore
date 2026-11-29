package com.tradecore.journal;

import com.tradecore.bench.LoadGenerator;
import com.tradecore.engine.BookChecksum;
import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.model.TimeInForce;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JournalTest {

    @TempDir
    Path dir;

    private static List<SymbolConfig> configs(List<String> symbols) {
        return symbols.stream().map(SymbolConfig::of).toList();
    }

    @Test
    void roundTripsEveryCommandKind() throws Exception {
        Path file = dir.resolve("j.bin");
        List<Command> written = List.of(
                new NewOrder(1, 111, 1001, "c1", "TCS", Side.BUY, OrderType.LIMIT, TimeInForce.GTC, 350_000, 0, 100),
                new NewOrder(2, 112, 1002, null, "INFY", Side.SELL, OrderType.STOP_LIMIT, TimeInForce.IOC, 150_000, 151_000, 7),
                new CancelOrder(3, 113, "TCS", 1001),
                new CancelOrder(4, 114, null, 999),
                new ModifyOrder(5, 115, "INFY", 1002, 149_995, 3));
        try (JournalWriter w = new JournalWriter(file, JournalWriter.Durability.FSYNC_EVERY)) {
            written.forEach(w::append);
        }
        List<Command> read = new ArrayList<>();
        JournalReader.Result result = JournalReader.read(file, read::add, false);
        assertEquals(written, read);
        assertEquals(5, result.lastSeq());
        assertFalse(result.hadTornTail());
    }

    @Test
    void tornTailIsDetectedAndCutOff() throws Exception {
        Path file = dir.resolve("j.bin");
        Sequencer seq = new Sequencer(1, 1001, () -> 0L);
        LoadGenerator gen = LoadGenerator.standard(3);
        try (JournalWriter w = new JournalWriter(file, JournalWriter.Durability.OS_CACHE)) {
            for (int i = 0; i < 1_000; i++) w.append(seq.sequence(gen.next()));
        }
        long goodSize = Files.size(file);
        // A crash in the middle of a write leaves half a record behind.
        Files.write(file, new byte[]{0, 0, 0, 60, 1, 2, 3, 4, 5}, StandardOpenOption.APPEND);

        JournalReader.Result result = JournalReader.read(file, c -> { }, true);
        assertEquals(1_000, result.records());
        assertTrue(result.hadTornTail());
        assertEquals(goodSize, Files.size(file), "torn tail must be truncated");

        // Appending after repair continues cleanly.
        try (JournalWriter w = new JournalWriter(file, JournalWriter.Durability.OS_CACHE)) {
            w.append(seq.sequence(gen.next()));
        }
        assertEquals(1_001, JournalReader.read(file, c -> { }, false).records());
    }

    @Test
    void corruptedRecordStopsReplay() throws Exception {
        Path file = dir.resolve("j.bin");
        Sequencer seq = new Sequencer(1, 1001, () -> 0L);
        LoadGenerator gen = LoadGenerator.standard(4);
        try (JournalWriter w = new JournalWriter(file, JournalWriter.Durability.OS_CACHE)) {
            for (int i = 0; i < 100; i++) w.append(seq.sequence(gen.next()));
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 0x5A;                    // flip bits in the middle
        Files.write(file, bytes);
        JournalReader.Result result = JournalReader.read(file, c -> { }, false);
        assertTrue(result.records() < 100, "CRC must catch the corruption");
        assertTrue(result.hadTornTail());
    }

    @Test
    void shardedEngineRestartsToIdenticalState() throws Exception {
        Path file = dir.resolve("j.bin");
        List<String> symbols = List.of("TCS", "INFY", "RELIANCE");
        long before;
        long lastSeq;
        try (JournalWriter w = new JournalWriter(file, JournalWriter.Durability.FSYNC_BATCH);
             ShardedEngine engine = ShardedEngine.builder().symbols(configs(symbols)).shards(2).inputLog(w).build()) {
            LoadGenerator gen = new LoadGenerator(9, symbols, true, Integer.MAX_VALUE, 1001);
            Command last = null;
            for (int i = 0; i < 50_000; i++) last = engine.submit(gen.next());
            engine.awaitIdle(30, TimeUnit.SECONDS);
            before = engine.checksum();
            lastSeq = last.seq();
        }

        Sequencer sequencer = new Sequencer();
        try (ShardedEngine restarted = ShardedEngine.builder().symbols(configs(symbols)).shards(2)
                .sequencer(sequencer).build()) {
            JournalReader.Result result = Recovery.recover(file, restarted);
            assertEquals(50_000, result.records());
            assertEquals(before, restarted.checksum(), "recovered book differs");

            // New commands continue the sequence and the order ids.
            Command next = restarted.submit(NewOrder.limit("after", "TCS", Side.BUY, 100_000, 1));
            assertEquals(lastSeq + 1, next.seq());
        }
    }

    /**
     * The real thing: a separate JVM runs the engine under load and is killed
     * with no warning (TerminateProcess / SIGKILL). The journal must hold a clean
     * prefix of the input, and replaying it must give exactly the state of an
     * engine that processed that same prefix.
     */
    @ParameterizedTest
    @EnumSource(Journal.Kind.class)
    void killDashNineThenRecover(Journal.Kind kind) throws Exception {
        Path file = dir.resolve("crash.bin");
        long seed = 42;
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                CrashTestMain.class.getName(), file.toString(), String.valueOf(seed), kind.name())
                .redirectErrorStream(true)
                .start();
        try {
            BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream()));
            assertEquals("RUNNING", out.readLine());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while ((!Files.exists(file) || JournalReader.validEnd(file) < 3_000_000) && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
        } finally {
            child.destroyForcibly();                          // kill -9, mid-write
            assertTrue(child.waitFor(30, TimeUnit.SECONDS));
        }
        assertTrue(JournalReader.validEnd(file) >= 3_000_000, "child did not produce enough load");

        // Recover from the journal.
        MatchingEngine recovered = new MatchingEngine(BookType.TREE, configs(CrashTestMain.SYMBOLS));
        Sequencer sequencer = new Sequencer();
        List<Command> journaled = new ArrayList<>();
        JournalReader.Result result = JournalReader.read(file, c -> {
            journaled.add(c);
            sequencer.observe(c);
            recovered.onCommand(c);
        }, true);
        assertTrue(result.records() > 10_000, "records: " + result.records());

        // Regenerate the same input and process that prefix on a clean engine.
        LoadGenerator gen = CrashTestMain.generator(seed);
        Sequencer fresh = new Sequencer(1, 1001, () -> 0L);
        MatchingEngine expected = new MatchingEngine(BookType.TREE, configs(CrashTestMain.SYMBOLS));
        for (int i = 0; i < result.records(); i++) {
            Command c = fresh.sequence(gen.next());
            assertEquals(withoutTimestamp(c), withoutTimestamp(journaled.get(i)), "journal record " + i);
            expected.onCommand(c);
        }
        assertEquals(BookChecksum.of(expected), BookChecksum.of(recovered), "recovered state differs");
        System.out.printf("kill -9 test (%s journal): recovered %,d commands (%,d bytes, torn tail: %s)%n", kind,
                result.records(), result.validBytes(), result.hadTornTail());
    }

    @Test
    void mappedJournalSurvivesReopenAndZeroTail() throws Exception {
        Path file = dir.resolve("m.bin");
        Sequencer seq = new Sequencer(1, 1001, () -> 0L);
        LoadGenerator gen = LoadGenerator.standard(5);
        List<Command> written = new ArrayList<>();
        for (int round = 0; round < 3; round++) {                // reopen twice; the file may end in zeros
            try (Journal j = Journal.open(file, Journal.Kind.MMAP, JournalWriter.Durability.FSYNC_BATCH)) {
                for (int i = 0; i < 20_000; i++) {
                    Command c = seq.sequence(gen.next());
                    j.append(c);
                    written.add(c);
                }
            }
        }
        List<Command> read = new ArrayList<>();
        JournalReader.read(file, read::add, false);
        assertEquals(written, read);
    }

    private static Command withoutTimestamp(Command c) {
        return switch (c) {
            case NewOrder n -> new NewOrder(n.seq(), 0, n.orderId(), n.clientOrderId(), n.symbol(), n.side(),
                    n.type(), n.tif(), n.price(), n.triggerPrice(), n.qty());
            // Symbol of a cancel/modify depends on timing (null once the order is done); outcome is the same.
            case CancelOrder x -> new CancelOrder(x.seq(), 0, null, x.orderId());
            case ModifyOrder x -> new ModifyOrder(x.seq(), 0, null, x.orderId(), x.newPrice(), x.newQty());
        };
    }
}
