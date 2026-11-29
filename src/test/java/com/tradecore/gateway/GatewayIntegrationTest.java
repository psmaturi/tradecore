package com.tradecore.gateway;

import com.tradecore.bots.TradingClient;
import com.tradecore.engine.BookChecksum;
import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.journal.JournalReader;
import com.tradecore.journal.JournalWriter;
import com.tradecore.server.EngineServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real sockets against a real server process-in-a-test. */
class GatewayIntegrationTest {

    private static final List<String> SYMBOLS = List.of("TCS", "INFY", "RELIANCE");

    @TempDir
    Path dir;

    private EngineServer server;
    private final List<TradingClient> clients = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = new EngineServer(new EngineServer.Config(0, dir.resolve("journal.bin"),
                JournalWriter.Durability.OS_CACHE, 2, SYMBOLS, BookType.TREE));
    }

    @AfterEach
    void stop() throws Exception {
        for (TradingClient c : clients) c.close();
        server.close();
    }

    private record Conn(TradingClient client, BlockingQueue<String> lines) {
        void send(String line) throws Exception {
            client.sendNow(line);
        }

        /** Next line starting with {@code prefix}, skipping market data and other noise. */
        String expect(String prefix) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                String line = lines.poll(50, TimeUnit.MILLISECONDS);
                if (line != null && line.startsWith(prefix)) return line;
            }
            throw new AssertionError("no line starting with '" + prefix + "'");
        }
    }

    private Conn connect() throws Exception {
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        TradingClient c = new TradingClient("localhost", server.port(), q::add);
        clients.add(c);
        Conn conn = new Conn(c, q);
        assertTrue(conn.expect("HELLO").contains("TCS"));
        return conn;
    }

    private static long id(String ackLine) {
        for (String tok : ackLine.split(" ")) {
            if (tok.startsWith("id=")) return Long.parseLong(tok.substring(3));
        }
        throw new AssertionError("no id in " + ackLine);
    }

    @Test
    void reportsGoOnlyToTheOwnerAndOwnershipIsEnforced() throws Exception {
        Conn a = connect();
        Conn b = connect();

        a.send("NEW a1 TCS SELL LIMIT 1000.00 10");
        long sellId = id(a.expect("ACK"));

        b.send("NEW b1 TCS BUY LIMIT 1000.00 4");
        long buyId = id(b.expect("ACK"));
        assertEquals("FILL id=" + buyId + " trade=1 price=1000.00 qty=4 remaining=0", b.expect("FILL"));
        assertEquals("PARTIAL_FILL id=" + sellId + " trade=1 price=1000.00 qty=4 remaining=6", a.expect("PARTIAL_FILL"));

        // B cannot cancel A's order.
        b.send("CANCEL " + sellId);
        assertEquals("REJECT id=" + sellId + " reason=UNKNOWN_ORDER", b.expect("REJECT"));

        // A can.
        a.send("CANCEL " + sellId);
        assertTrue(a.expect("CANCELLED").startsWith("CANCELLED id=" + sellId + " cancelledQty=6"));

        // A never saw anything about B's order.
        a.send("PING");
        a.expect("PONG");
        assertFalse(a.lines().stream().anyMatch(l -> l.contains("cid=b1") || l.contains("id=" + buyId + " ")));
    }

    @Test
    void marketDataAndErrors() throws Exception {
        Conn a = connect();
        a.send("SUBSCRIBE TCS");
        a.expect("SUBSCRIBED TCS");
        a.send("NEW a1 TCS BUY LIMIT 999.50 7");
        assertTrue(a.expect("TICKER TCS").contains("bid=999.50x7"));
        a.send("BOOK TCS");
        assertTrue(a.expect("BOOK TCS").contains("bids=999.50x7"));
        a.send("NEW a2 TCS BUY LIMIT 999.51 1");
        assertTrue(a.expect("REJECT").contains("PRICE_NOT_ON_TICK"));
        a.send("HELLO WORLD");
        a.expect("ERROR");
        a.send("SUBSCRIBE NOPE");
        a.expect("ERROR");
    }

    @Test
    void manyClientsAtOnceAndJournalReplaysToSameState() throws Exception {
        int clientsCount = 6;
        int perClient = 3_000;
        List<Conn> conns = new ArrayList<>();
        List<AtomicLong> answered = new ArrayList<>();
        for (int i = 0; i < clientsCount; i++) {
            AtomicLong count = new AtomicLong();
            BlockingQueue<String> q = new LinkedBlockingQueue<>();
            TradingClient c = new TradingClient("localhost", server.port(), line -> {
                if (line.startsWith("ACK") || line.startsWith("REJECT")) count.incrementAndGet();
                q.add(line);
            });
            clients.add(c);
            conns.add(new Conn(c, q));
            answered.add(count);
        }
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < clientsCount; i++) {
            Conn conn = conns.get(i);
            int n = i;
            Thread t = new Thread(() -> {
                SplittableRandom r = new SplittableRandom(n);
                try {
                    for (int k = 0; k < perClient; k++) {
                        String symbol = SYMBOLS.get(r.nextInt(SYMBOLS.size()));
                        String side = r.nextBoolean() ? "BUY" : "SELL";
                        long price = 100_000 + (r.nextInt(21) - 10) * 5L;
                        conn.client().send("NEW c" + n + "-" + k + " " + symbol + " " + side + " LIMIT "
                                + com.tradecore.engine.model.Prices.format(price) + " " + (1 + r.nextInt(50)));
                        if (k % 50 == 0) conn.client().flush();
                    }
                    conn.client().flush();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) t.join();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (answered.stream().mapToLong(AtomicLong::get).sum() < (long) clientsCount * perClient
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        for (AtomicLong a : answered) {
            assertEquals(perClient, a.get(), "every order answered exactly once");
        }
        server.engine().awaitIdle(10, TimeUnit.SECONDS);
        long live = server.engine().checksum();
        server.close();

        MatchingEngine replay = new MatchingEngine(BookType.TREE, SYMBOLS.stream().map(SymbolConfig::of).toList());
        JournalReader.Result result = JournalReader.read(dir.resolve("journal.bin"), replay::onCommand, false);
        assertEquals((long) clientsCount * perClient, result.records());
        assertEquals(live, BookChecksum.of(replay), "journal replay must rebuild the live state");
        server = new EngineServer(new EngineServer.Config(0, dir.resolve("journal.bin"),
                JournalWriter.Durability.OS_CACHE, 2, SYMBOLS, BookType.TREE));   // restart for @AfterEach
        assertEquals(live, server.engine().checksum(), "restarted server has the same state");
        assertNotNull(server.recovered());
    }
}
