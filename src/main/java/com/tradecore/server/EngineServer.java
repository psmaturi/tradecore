package com.tradecore.server;

import com.tradecore.engine.InputLog;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.gateway.GatewayServer;
import com.tradecore.journal.Journal;
import com.tradecore.journal.JournalReader;
import com.tradecore.journal.JournalWriter;
import com.tradecore.journal.Recovery;
import com.tradecore.marketdata.MarketDataPublisher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The full exchange process: recover from the journal, then accept TCP clients.
 * <pre>
 *   java -cp target/tradecore.jar com.tradecore.server.EngineServer
 *        [--port=9000] [--journal=data/journal.bin] [--durability=os_cache|fsync_batch|fsync_every]
 *        [--web=8080|off] [--journal-kind=mmap|write] [--shards=2] [--symbols=TCS,INFY,RELIANCE,HDFC] [--book=tree|heap]
 * </pre>
 */
public final class EngineServer implements AutoCloseable {

    public record Config(int port, Path journal, JournalWriter.Durability durability, int shards,
                         List<String> symbols, BookType bookType, Journal.Kind journalKind) {

        public Config(int port, Path journal, JournalWriter.Durability durability, int shards,
                      List<String> symbols, BookType bookType) {
            this(port, journal, durability, shards, symbols, bookType, Journal.Kind.MMAP);
        }

        public static Config defaults() {
            return new Config(9000, Path.of("data", "journal.bin"), JournalWriter.Durability.FSYNC_BATCH, 2,
                    List.of("TCS", "INFY", "RELIANCE", "HDFC"), BookType.TREE, Journal.Kind.MMAP);
        }

        public static Config parse(String[] args) {
            Config c = defaults();
            int port = c.port();
            Path journal = c.journal();
            JournalWriter.Durability durability = c.durability();
            int shards = c.shards();
            List<String> symbols = c.symbols();
            BookType book = c.bookType();
            Journal.Kind kind = c.journalKind();
            for (String a : args) {
                String v = a.contains("=") ? a.substring(a.indexOf('=') + 1) : "";
                if (a.startsWith("--port=")) port = Integer.parseInt(v);
                else if (a.startsWith("--journal=")) journal = Path.of(v);
                else if (a.startsWith("--durability=")) durability = JournalWriter.Durability.valueOf(v.toUpperCase(Locale.ROOT));
                else if (a.startsWith("--shards=")) shards = Integer.parseInt(v);
                else if (a.startsWith("--symbols=")) symbols = Arrays.asList(v.toUpperCase(Locale.ROOT).split(","));
                else if (a.startsWith("--book=")) book = BookType.valueOf(v.toUpperCase(Locale.ROOT));
                else if (a.startsWith("--journal-kind=")) kind = Journal.Kind.valueOf(v.toUpperCase(Locale.ROOT));
                else throw new IllegalArgumentException("unknown option " + a);
            }
            return new Config(port, journal, durability, shards, symbols, book, kind);
        }
    }

    private final ShardedEngine engine;
    private final Journal journal;
    private final GatewayServer gateway;
    private final JournalReader.Result recovered;
    private final MarketDataPublisher marketData;
    private final org.HdrHistogram.Recorder latency = new org.HdrHistogram.Recorder(3);
    private final List<String> symbols;
    private com.tradecore.web.DashboardServer dashboard;

    public EngineServer(Config config) throws IOException {
        symbols = config.symbols();
        marketData = new MarketDataPublisher(10);
        GatewayServer.Holder gatewayListener = GatewayServer.listenerFor();
        // The journal is opened after recovery (recovery may cut a torn tail first).
        AtomicReference<InputLog> log = new AtomicReference<>();

        engine = ShardedEngine.builder()
                .symbols(config.symbols().stream().map(SymbolConfig::of).toList())
                .shards(config.shards())
                .bookType(config.bookType())
                .listener(marketData)
                .listener(gatewayListener)
                .inputLog(c -> log.get().append(c))
                .latencyListener((c, enqueued, done) -> latency.recordValue(Math.max(0, done - enqueued)))
                .build();

        if (config.journal().getParent() != null) {
            Files.createDirectories(config.journal().getParent());
        }
        long start = System.nanoTime();
        recovered = Recovery.recover(config.journal(), engine);
        System.out.printf(Locale.ROOT, "RECOVERED %,d commands from %s in %d ms (torn tail: %s) checksum=%016x%n",
                recovered.records(), config.journal(), (System.nanoTime() - start) / 1_000_000,
                recovered.hadTornTail(), engine.checksum());

        journal = Journal.open(config.journal(), config.journalKind(), config.durability());
        log.set(journal);
        gateway = new GatewayServer(engine, marketData, config.port());
        gatewayListener.set(gateway);
        System.out.printf(Locale.ROOT, "LISTENING port=%d shards=%d symbols=%s book=%s journal=%s durability=%s%n",
                gateway.port(), engine.shardCount(), config.symbols(), config.bookType(), config.journalKind(), config.durability());
    }

    public int port() {
        return gateway.port();
    }

    /** Starts the web dashboard on {@code webPort} (0 = any free port). */
    public com.tradecore.web.DashboardServer startDashboard(int webPort) throws IOException {
        dashboard = new com.tradecore.web.DashboardServer(webPort, engine, marketData, symbols, latency, gateway.port());
        System.out.printf(Locale.ROOT, "DASHBOARD http://localhost:%d/%n", dashboard.port());
        return dashboard;
    }

    public ShardedEngine engine() {
        return engine;
    }

    public JournalReader.Result recovered() {
        return recovered;
    }

    @Override
    public void close() throws IOException {
        if (dashboard != null) dashboard.close();
        gateway.close();
        engine.close();
        journal.close();
    }

    public static void main(String[] args) throws Exception {
        int web = 8080;
        List<String> rest = new java.util.ArrayList<>();
        for (String a : args) {
            if (a.startsWith("--web=")) web = a.substring(6).equals("off") ? -1 : Integer.parseInt(a.substring(6));
            else rest.add(a);
        }
        EngineServer server = new EngineServer(Config.parse(rest.toArray(String[]::new)));
        if (web >= 0) server.startDashboard(web);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
                System.out.printf(Locale.ROOT, "STOPPED cleanly checksum=%016x%n", server.engine().checksum());
            } catch (IOException e) {
                System.err.println("shutdown: " + e);
            }
            stopped.countDown();
        }));
        stopped.await();
    }
}
