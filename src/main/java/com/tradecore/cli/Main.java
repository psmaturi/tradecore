package com.tradecore.cli;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.gateway.ReportFormatter;
import com.tradecore.gateway.ReportPrinter;
import com.tradecore.gateway.TextProtocol;
import com.tradecore.marketdata.MarketDataPublisher;
import com.tradecore.marketdata.MarketSnapshot;
import com.tradecore.store.TradeStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Command-line client: type orders (or pass a file of them) and watch the
 * execution reports and the book.
 * <pre>
 *   java -jar target/tradecore.jar [--book=tree|heap] [--symbols=TCS,INFY] [orders.txt]
 * </pre>
 */
public final class Main {

    static final List<String> DEFAULT_SYMBOLS = List.of("TCS", "INFY", "RELIANCE", "HDFC");

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && (args[0].equals("demo") || args[0].equals("server"))) {
            String[] rest = Arrays.copyOfRange(args, 1, args.length);
            if (args[0].equals("demo")) com.tradecore.server.Demo.main(rest);
            else com.tradecore.server.EngineServer.main(rest);
            return;
        }
        BookType bookType = BookType.TREE;
        List<String> symbols = DEFAULT_SYMBOLS;
        Path file = null;
        for (String arg : args) {
            if (arg.startsWith("--book=")) {
                bookType = BookType.valueOf(arg.substring(7).toUpperCase(Locale.ROOT));
            } else if (arg.startsWith("--symbols=")) {
                symbols = Arrays.asList(arg.substring(10).toUpperCase(Locale.ROOT).split(","));
            } else if (arg.equals("--help") || arg.equals("-h")) {
                System.out.println(help());
                return;
            } else {
                file = Path.of(arg);
            }
        }

        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        Session session = new Session(bookType, symbols, out::println);
        boolean interactive = file == null && System.console() != null;
        if (interactive) {
            out.println("TradeCore matching engine (" + bookType + " book) symbols=" + symbols + "  type HELP");
        }

        try (BufferedReader in = file != null
                ? Files.newBufferedReader(file)
                : new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while (true) {
                if (interactive) {
                    out.print("> ");
                    out.flush();
                }
                if ((line = in.readLine()) == null) break;
                if (!interactive && !line.isBlank() && !line.trim().startsWith("#")) {
                    out.println("> " + line.trim());
                }
                if (!session.handle(line)) break;
            }
        }
    }

    static String help() {
        return """
                Commands:
                  NEW <clientId> <SYMBOL> BUY|SELL LIMIT|MARKET|STOP|STOP_LIMIT <price|-> <qty> [GTC|IOC|FOK] [stop=<price>]
                  CANCEL <orderId>
                  MODIFY <orderId> <newPrice> <newQty>
                  BOOK [SYMBOL]        depth (top 5 levels)
                  TRADES [SYMBOL]      trade log
                  HELP | QUIT
                Example:
                  NEW c1 TCS BUY LIMIT 3500.00 100 GTC""";
    }

    /** One CLI session: engine + listeners. Separate from main() so tests can drive it. */
    public static final class Session {
        private final MatchingEngine engine;
        private final Sequencer sequencer = new Sequencer();
        private final MarketDataPublisher marketData = new MarketDataPublisher();
        private final TradeStore tradeStore = new TradeStore();
        private final java.util.function.Consumer<String> out;

        public Session(BookType bookType, List<String> symbols, java.util.function.Consumer<String> out) {
            this.out = out;
            this.engine = new MatchingEngine(bookType, symbols.stream().map(SymbolConfig::of).toList());
            engine.addListener(sequencer)
                    .addListener(new ReportPrinter(out))
                    .addListener(marketData)
                    .addListener(tradeStore);
        }

        /** @return false when the session should end */
        public boolean handle(String rawLine) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) return true;
            String verb = line.split("\\s+")[0].toUpperCase(Locale.ROOT);
            switch (verb) {
                case "QUIT", "EXIT" -> {
                    return false;
                }
                case "HELP" -> out.accept(help());
                case "BOOK" -> book(line);
                case "TRADES" -> trades(line);
                default -> {
                    try {
                        engine.onCommand(sequencer.sequence(TextProtocol.parse(line)));
                    } catch (TextProtocol.ProtocolException e) {
                        out.accept("ERROR " + e.getMessage());
                    }
                }
            }
            return true;
        }

        private void book(String line) {
            String[] t = line.split("\\s+");
            List<String> which = t.length > 1 ? List.of(t[1].toUpperCase(Locale.ROOT)) : List.copyOf(engine.symbols());
            for (String symbol : which) {
                if (engine.matcher(symbol) == null) {
                    out.accept("ERROR unknown symbol " + symbol);
                    continue;
                }
                MarketSnapshot snap = marketData.snapshot(symbol);
                if (snap != null || t.length > 1) {
                    out.accept(snap == null ? "BOOK " + symbol + "\n  (empty)" : snap.depthTable().stripTrailing());
                }
            }
        }

        private void trades(String line) {
            String[] t = line.split("\\s+");
            var list = t.length > 1 ? tradeStore.trades(t[1].toUpperCase(Locale.ROOT)) : tradeStore.trades();
            if (list.isEmpty()) out.accept("(no trades)");
            list.forEach(tr -> out.accept(ReportFormatter.trade(tr)));
        }

        public MatchingEngine engine() { return engine; }
        public TradeStore tradeStore() { return tradeStore; }
        public MarketDataPublisher marketData() { return marketData; }
    }
}
