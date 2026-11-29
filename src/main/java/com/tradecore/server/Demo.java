package com.tradecore.server;

import com.tradecore.bots.Bot;
import com.tradecore.bots.MarketMakerBot;
import com.tradecore.bots.RandomTraderBot;
import com.tradecore.journal.Journal;
import com.tradecore.journal.JournalWriter;
import com.tradecore.engine.book.BookType;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * One command for the demo: exchange server + web dashboard + trading bots.
 * <pre>
 *   java -jar target/tradecore.jar demo                 (or: ... com.tradecore.server.Demo)
 *        [--web=8080] [--port=9000] [--no-browser] [--rate=300] [--traders=4] [--journal=data/demo/journal.bin]
 * </pre>
 * Stop with Ctrl+C. Start it again and the book comes back from the journal.
 */
public final class Demo {

    private Demo() {
    }

    public static void main(String[] args) throws Exception {
        int web = 8080;
        int port = 9000;
        int rate = 300;
        int traders = 4;
        boolean openBrowser = true;
        Path journal = Path.of("data", "demo", "journal.bin");
        for (String a : args) {
            String v = a.substring(a.indexOf('=') + 1);
            if (a.equals("--no-browser")) openBrowser = false;
            else if (a.startsWith("--web=")) web = Integer.parseInt(v);
            else if (a.startsWith("--port=")) port = Integer.parseInt(v);
            else if (a.startsWith("--rate=")) rate = Integer.parseInt(v);
            else if (a.startsWith("--traders=")) traders = Integer.parseInt(v);
            else if (a.startsWith("--journal=")) journal = Path.of(v);
            else throw new IllegalArgumentException("unknown option " + a);
        }
        List<String> symbols = List.of("TCS", "INFY", "RELIANCE", "HDFC");
        EngineServer server = new EngineServer(new EngineServer.Config(port, journal,
                JournalWriter.Durability.FSYNC_BATCH, 2, symbols, BookType.TREE, Journal.Kind.MMAP));
        var dashboard = server.startDashboard(web);

        List<Bot> bots = new ArrayList<>();
        bots.add(new MarketMakerBot("mm", "localhost", server.port(), symbols, 4, 400));
        for (int i = 0; i < traders; i++) {
            bots.add(new RandomTraderBot("trader" + i, "localhost", server.port(), symbols, 2000 + i, rate));
        }
        for (Bot b : bots) {
            Thread t = new Thread(b, b.toString());
            t.setDaemon(true);
            t.start();
        }

        String url = "http://localhost:" + dashboard.port() + "/";
        System.out.printf(Locale.ROOT, "%nDemo running: 1 market maker + %d traders at %d orders/s each.%n", traders, rate);
        System.out.println("Open " + url + "   (Ctrl+C to stop)");
        try {
            if (openBrowser && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
            }
        } catch (Exception | Error ignored) {
            // headless (Docker/CI): just print the URL
        }

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            bots.forEach(Bot::stop);
            try {
                for (Bot b : bots) b.close();
                server.close();
            } catch (Exception e) {
                System.err.println("shutdown: " + e);
            }
            stopped.countDown();
        }));
        stopped.await();
    }
}
