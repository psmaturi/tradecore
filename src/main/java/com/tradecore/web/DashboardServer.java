package com.tradecore.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tradecore.bots.TradingClient;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.book.Level;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Trade;
import com.tradecore.marketdata.MarketDataPublisher;
import com.tradecore.marketdata.MarketSnapshot;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Web dashboard: serves the static page and streams market data to browsers
 * with Server-Sent Events (one-way push over plain HTTP, no extra libraries).
 * <p>
 * The engine produces far more events than a screen can show, so nothing is
 * forwarded one by one: a ticker thread samples the latest snapshots ten times
 * a second, batches recent trades, and builds 1-second candles from the trade
 * stream. Orders typed into the page go through the normal TCP gateway as a
 * regular client, so they get the same validation, ownership and reports.
 */
public final class DashboardServer implements Closeable {

    private static final int CANDLES_KEPT = 120;
    private static final int TRADES_PER_TICK = 40;

    private final HttpServer http;
    private final ShardedEngine engine;
    private final MarketDataPublisher marketData;
    private final List<String> symbols;
    private final Recorder latency;
    private final CopyOnWriteArrayList<OutputStream> streams = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Trade> recentTrades = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> reports = new ConcurrentLinkedQueue<>();
    private final AtomicLong tradeCount = new AtomicLong();
    private final Map<String, Deque<long[]>> candles = new HashMap<>();   // [second, o, h, l, c, volume]
    private final ScheduledExecutorService ticker;
    private final TradingClient webClient;
    private final long startedMillis = System.currentTimeMillis();

    private long lastProcessed;
    private long lastTrades;
    private long lastStatsAt = System.nanoTime();
    private String lastStats = "{}";

    /**
     * @param latency    recorder fed by the engine's latency listener (may be null)
     * @param gatewayPort the TCP gateway port; the page's orders are sent through it
     */
    public DashboardServer(int port, ShardedEngine engine, MarketDataPublisher marketData,
                           List<String> symbols, Recorder latency, int gatewayPort) throws IOException {
        this.engine = engine;
        this.marketData = marketData;
        this.symbols = List.copyOf(symbols);
        this.latency = latency;
        for (String s : symbols) candles.put(s, new ArrayDeque<>());
        marketData.subscribeTrades(t -> {
            recentTrades.add(t);
            tradeCount.incrementAndGet();
        });
        this.webClient = new TradingClient("localhost", gatewayPort, line -> {
            if (!line.startsWith("TICKER") && !line.startsWith("TRADE") && !line.startsWith("HELLO")) {
                reports.add(line);
            }
        });

        http = HttpServer.create(new InetSocketAddress(port), 0);
        http.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "dashboard-http");
            t.setDaemon(true);
            return t;
        }));
        http.createContext("/", this::serveStatic);
        http.createContext("/api/stream", this::openStream);
        http.createContext("/api/order", this::placeOrder);
        http.start();

        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dashboard-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(this::tick, 100, 100, TimeUnit.MILLISECONDS);
    }

    public int port() {
        return http.getAddress().getPort();
    }

    // ------------------------------------------------------------------ HTTP

    /** Files the page may load; anything else gets the 404 page. */
    private static final java.util.Set<String> PUBLIC_FILES = java.util.Set.of(
            "index.html", "app.js", "style.css", "favicon.svg", "og.png", "404.html");

    private void serveStatic(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String file = switch (path) {
            case "/", "/index.html" -> "index.html";
            case "/favicon.ico" -> "favicon.svg";              // browsers that ask for the legacy name
            default -> path.startsWith("/") ? path.substring(1) : path;
        };
        if (!PUBLIC_FILES.contains(file) || file.equals("404.html")) {
            serveFile(ex, "404.html", 404);
            return;
        }
        serveFile(ex, file, 200);
    }

    private void serveFile(HttpExchange ex, String file, int status) throws IOException {
        try (InputStream in = DashboardServer.class.getResourceAsStream("/web/" + file)) {
            if (in == null) {
                send(ex, 404, "text/plain", "Page not found");
                return;
            }
            String type = file.endsWith(".html") ? "text/html; charset=utf-8"
                    : file.endsWith(".css") ? "text/css; charset=utf-8"
                    : file.endsWith(".js") ? "text/javascript; charset=utf-8"
                    : file.endsWith(".svg") ? "image/svg+xml"
                    : file.endsWith(".png") ? "image/png" : "application/octet-stream";
            byte[] body = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", type);
            // The page changes with the jar; images and the icon can be cached for a day.
            ex.getResponseHeaders().set("Cache-Control",
                    file.endsWith(".png") || file.endsWith(".svg") ? "public, max-age=86400" : "no-cache");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if (ex.getRequestMethod().equals("HEAD")) {
                ex.sendResponseHeaders(status, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }
    }

    /** The built-in server matches contexts by prefix; the API paths must match exactly. */
    private boolean exact(HttpExchange ex, String path) throws IOException {
        if (ex.getRequestURI().getPath().equals(path)) {
            return true;
        }
        serveFile(ex, "404.html", 404);
        return false;
    }

    private void openStream(HttpExchange ex) throws IOException {
        if (!exact(ex, "/api/stream")) return;
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);                       // chunked, stays open
        OutputStream out = ex.getResponseBody();
        String hello = event("init", initJson());
        synchronized (out) {
            out.write(hello.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        streams.add(out);
    }

    /** POST body is one protocol line, e.g. "NEW w1 TCS BUY LIMIT 1000.00 10". */
    private void placeOrder(HttpExchange ex) throws IOException {
        if (!exact(ex, "/api/order")) return;
        if (!ex.getRequestMethod().equals("POST")) {
            send(ex, 405, "text/plain", "POST only");
            return;
        }
        String line = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
        String verb = line.split("\\s+", 2)[0].toUpperCase();
        if (line.isEmpty() || line.length() > 200 || line.contains("\n")
                || !(verb.equals("NEW") || verb.equals("CANCEL") || verb.equals("MODIFY"))) {
            send(ex, 400, "text/plain", "Send one NEW, CANCEL or MODIFY line.");
            return;
        }
        webClient.sendNow(line);
        send(ex, 202, "text/plain", "sent");
    }

    private static void send(HttpExchange ex, int status, String type, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    // ------------------------------------------------------------------ ticker

    private void tick() {
        try {
            List<Trade> batch = new ArrayList<>();
            Trade t;
            while ((t = recentTrades.poll()) != null) {
                batch.add(t);
                addToCandle(t);
            }
            StringBuilder payload = new StringBuilder();
            payload.append(event("book", booksJson()));
            if (!batch.isEmpty()) {
                List<Trade> tail = batch.subList(Math.max(0, batch.size() - TRADES_PER_TICK), batch.size());
                payload.append(event("trades", tradesJson(tail)));
                payload.append(event("candles", latestCandlesJson()));
            }
            String r;
            List<String> lines = new ArrayList<>();
            while ((r = reports.poll()) != null) lines.add(r);
            if (!lines.isEmpty()) payload.append(event("reports", stringArray(lines)));
            if (System.nanoTime() - lastStatsAt >= 1_000_000_000L) {
                lastStats = statsJson();
                payload.append(event("stats", lastStats));
            }
            broadcast(payload.toString());
        } catch (RuntimeException e) {
            System.err.println("dashboard tick: " + e);
        }
    }

    private void broadcast(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (OutputStream out : streams) {
            try {
                synchronized (out) {
                    out.write(bytes);
                    out.flush();
                }
            } catch (IOException e) {
                streams.remove(out);                          // browser tab closed
            }
        }
    }

    private void addToCandle(Trade t) {
        synchronized (candles) {
            addToCandleLocked(t);
        }
    }

    private void addToCandleLocked(Trade t) {
        Deque<long[]> list = candles.get(t.symbol());
        if (list == null) return;
        long second = System.currentTimeMillis() / 1000;
        long[] last = list.peekLast();
        if (last == null || last[0] != second) {
            list.addLast(new long[]{second, t.price(), t.price(), t.price(), t.price(), t.qty()});
            while (list.size() > CANDLES_KEPT) list.pollFirst();
        } else {
            last[2] = Math.max(last[2], t.price());
            last[3] = Math.min(last[3], t.price());
            last[4] = t.price();
            last[5] += t.qty();
        }
    }

    // ------------------------------------------------------------------ JSON (hand-built, no dependencies)

    private static String event(String name, String json) {
        return "event: " + name + "\ndata: " + json + "\n\n";
    }

    private String initJson() {
        StringBuilder sb = new StringBuilder("{\"symbols\":").append(stringArray(symbols)).append(",\"candles\":{");
        synchronized (candles) {
            boolean first = true;
            for (String s : symbols) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(s).append("\":").append(candleArray(new ArrayList<>(candles.get(s))));
            }
        }
        return sb.append("},\"books\":").append(booksJson()).append(",\"stats\":").append(lastStats).append('}').toString();
    }

    private String booksJson() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (String s : symbols) {
            MarketSnapshot snap = marketData.snapshot(s);
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(s).append("\":");
            if (snap == null) {
                sb.append("{\"bids\":[],\"asks\":[],\"ltp\":null,\"volume\":0,\"trades\":0}");
                continue;
            }
            sb.append("{\"bids\":").append(levels(snap.bids()))
                    .append(",\"asks\":").append(levels(snap.asks()))
                    .append(",\"ltp\":").append(snap.lastTradePrice() == Prices.NONE ? "null" : Long.toString(snap.lastTradePrice()))
                    .append(",\"volume\":").append(snap.volume())
                    .append(",\"trades\":").append(snap.tradeCount())
                    .append('}');
        }
        return sb.append('}').toString();
    }

    private static String levels(List<Level> levels) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < levels.size(); i++) {
            Level l = levels.get(i);
            if (i > 0) sb.append(',');
            sb.append('[').append(l.price()).append(',').append(l.qty()).append(',').append(l.orders()).append(']');
        }
        return sb.append(']').toString();
    }

    private static String tradesJson(List<Trade> trades) {
        StringBuilder sb = new StringBuilder("[");
        long now = System.currentTimeMillis();
        for (int i = 0; i < trades.size(); i++) {
            Trade t = trades.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"s\":\"").append(t.symbol()).append("\",\"id\":").append(t.tradeId())
                    .append(",\"p\":").append(t.price()).append(",\"q\":").append(t.qty())
                    .append(",\"side\":\"").append(t.aggressorSide() == com.tradecore.engine.model.Side.BUY ? "buy" : "sell")
                    .append("\",\"t\":").append(now).append('}');
        }
        return sb.append(']').toString();
    }

    private String latestCandlesJson() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        synchronized (candles) {
            for (String s : symbols) {
                long[] last = candles.get(s).peekLast();
                if (last == null) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(s).append("\":").append(candle(last));
            }
        }
        return sb.append('}').toString();
    }

    private static String candleArray(List<long[]> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(candle(list.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String candle(long[] c) {
        return "[" + c[0] + "," + c[1] + "," + c[2] + "," + c[3] + "," + c[4] + "," + c[5] + "]";
    }

    private String statsJson() {
        long now = System.nanoTime();
        double seconds = (now - lastStatsAt) / 1e9;
        long processed = engine.processedCount();
        long trades = tradeCount.get();
        double ordersPerSec = (processed - lastProcessed) / seconds;
        double tradesPerSec = (trades - lastTrades) / seconds;
        lastProcessed = processed;
        lastTrades = trades;
        lastStatsAt = now;
        long p50 = -1, p99 = -1, p999 = -1;
        if (latency != null) {
            Histogram h = latency.getIntervalHistogram();
            if (h.getTotalCount() > 0) {
                p50 = h.getValueAtPercentile(50);
                p99 = h.getValueAtPercentile(99);
                p999 = h.getValueAtPercentile(99.9);
            }
        }
        return String.format(java.util.Locale.ROOT,
                "{\"ordersPerSec\":%.0f,\"tradesPerSec\":%.0f,\"totalCommands\":%d,\"totalTrades\":%d,"
                        + "\"p50\":%d,\"p99\":%d,\"p999\":%d,\"shards\":%d,\"uptime\":%d}",
                ordersPerSec, tradesPerSec, processed, trades, p50, p99, p999, engine.shardCount(),
                (System.currentTimeMillis() - startedMillis) / 1000);
    }

    private static String stringArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    @Override
    public void close() throws IOException {
        ticker.shutdownNow();
        for (OutputStream out : streams) {
            try {
                out.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
        http.stop(0);
        webClient.close();
    }
}
