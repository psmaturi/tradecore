package com.tradecore.gateway;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.ShardedEngine;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;
import com.tradecore.marketdata.MarketDataPublisher;
import com.tradecore.marketdata.MarketSnapshot;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Non-blocking TCP gateway (Java NIO, one selector thread) speaking the line
 * protocol of {@link TextProtocol}, plus:
 * <pre>
 *   SUBSCRIBE &lt;SYMBOL&gt;   stream TICKER and TRADE lines for a symbol
 *   BOOK &lt;SYMBOL&gt;        one-line top-5 depth
 *   PING                 PONG
 * </pre>
 * Execution reports go only to the session that owns the order, and a session
 * can only cancel or modify its own orders. Engine callbacks arrive on the
 * shard threads; they queue output on the session and wake the selector.
 */
public final class GatewayServer implements EngineListener, Closeable {

    private static final int MAX_LINE = 1024;

    private final class Session {
        final long id;
        final SocketChannel channel;
        final ByteBuffer in = ByteBuffer.allocate(8192);
        final StringBuilder line = new StringBuilder();
        final Queue<ByteBuffer> out = new ConcurrentLinkedQueue<>();
        final AtomicBoolean pendingWrite = new AtomicBoolean();
        final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
        volatile boolean open = true;

        Session(long id, SocketChannel channel) {
            this.id = id;
            this.channel = channel;
        }

        void send(String text) {
            if (!open) return;
            out.add(ByteBuffer.wrap((text + "\n").getBytes(StandardCharsets.UTF_8)));
            if (pendingWrite.compareAndSet(false, true)) {
                dirty.add(this);
                selector.wakeup();
            }
        }
    }

    private final ShardedEngine engine;
    private final MarketDataPublisher marketData;
    private final Selector selector;
    private final ServerSocketChannel server;
    private final Map<Long, Session> owners = new ConcurrentHashMap<>();       // orderId -> session
    private final Map<Long, Session> pendingBySeq = new ConcurrentHashMap<>(); // cancel/modify seq -> sender
    private final Set<Session> sessions = new CopyOnWriteArraySet<>();
    private final Queue<Session> dirty = new ConcurrentLinkedQueue<>();
    private final AtomicLong nextSessionId = new AtomicLong(1);
    private final Thread thread;
    private volatile boolean running = true;

    /**
     * @param engine     must have this server registered as a listener (see {@link #listenerFor})
     * @param marketData the publisher registered on the same engine
     */
    public GatewayServer(ShardedEngine engine, MarketDataPublisher marketData, int port) throws IOException {
        this.engine = engine;
        this.marketData = marketData;
        this.selector = Selector.open();
        this.server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(port));
        server.configureBlocking(false);
        server.register(selector, SelectionKey.OP_ACCEPT);
        marketData.subscribeTicker(this::onTicker);
        marketData.subscribeTrades(this::onMarketTrade);
        thread = new Thread(this::loop, "gateway-selector");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The gateway must exist before the engine (it is the engine's listener),
     * but needs the engine to submit to. This holder breaks the cycle.
     */
    public static final class Holder implements EngineListener {
        private volatile GatewayServer target;

        public void set(GatewayServer server) { target = server; }

        @Override public void onAccepted(Order o) { GatewayServer t = target; if (t != null) t.onAccepted(o); }
        @Override public void onRejected(Command c, RejectReason r) { GatewayServer t = target; if (t != null) t.onRejected(c, r); }
        @Override public void onTrade(Trade tr, Order a, Order r) { GatewayServer t = target; if (t != null) t.onTrade(tr, a, r); }
        @Override public void onCancelled(Order o, long q, CancelReason r) { GatewayServer t = target; if (t != null) t.onCancelled(o, q, r); }
        @Override public void onModified(Order o, long p, long q) { GatewayServer t = target; if (t != null) t.onModified(o, p, q); }
        @Override public void onStopTriggered(Order o) { GatewayServer t = target; if (t != null) t.onStopTriggered(o); }
        @Override public void onCommandProcessed(Command c, com.tradecore.engine.MarketView m) { GatewayServer t = target; if (t != null) t.onCommandProcessed(c, m); }
    }

    public static Holder listenerFor() {
        return new Holder();
    }

    public int port() {
        return server.socket().getLocalPort();
    }

    public int sessionCount() {
        return sessions.size();
    }

    // ------------------------------------------------------------------ selector loop

    private void loop() {
        while (running) {
            try {
                selector.select(100);
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) continue;
                    if (key.isAcceptable()) accept();
                    else {
                        Session s = (Session) key.attachment();
                        if (key.isReadable()) read(s, key);
                        if (key.isValid() && key.isWritable()) flush(s, key);
                    }
                }
                Session s;
                while ((s = dirty.poll()) != null) {
                    SelectionKey key = s.channel.keyFor(selector);
                    if (key != null && key.isValid()) flush(s, key);
                }
            } catch (IOException e) {
                if (running) System.err.println("gateway: " + e);
            }
        }
    }

    private void accept() throws IOException {
        SocketChannel ch = server.accept();
        if (ch == null) return;
        ch.configureBlocking(false);
        ch.socket().setTcpNoDelay(true);
        Session s = new Session(nextSessionId.getAndIncrement(), ch);
        ch.register(selector, SelectionKey.OP_READ, s);
        sessions.add(s);
        s.send("HELLO session=" + s.id + " symbols=" + String.join(",", symbols()));
    }

    private void read(Session s, SelectionKey key) {
        int n;
        try {
            n = s.channel.read(s.in);
        } catch (IOException e) {
            n = -1;
        }
        if (n < 0) {
            disconnect(s, key);
            return;
        }
        s.in.flip();
        while (s.in.hasRemaining()) {
            char ch = (char) (s.in.get() & 0xFF);       // protocol is ASCII
            if (ch == '\n') {
                String text = s.line.toString().trim();
                s.line.setLength(0);
                if (!text.isEmpty()) handle(s, text);
            } else if (ch != '\r') {
                if (s.line.length() >= MAX_LINE) {
                    s.send("ERROR line too long");
                    s.line.setLength(0);
                } else {
                    s.line.append(ch);
                }
            }
        }
        s.in.clear();
    }

    private void flush(Session s, SelectionKey key) {
        s.pendingWrite.set(false);
        try {
            ByteBuffer b;
            while ((b = s.out.peek()) != null) {
                s.channel.write(b);
                if (b.hasRemaining()) {
                    key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);   // socket full: wait
                    return;
                }
                s.out.poll();
            }
            key.interestOps(SelectionKey.OP_READ);
        } catch (IOException e) {
            disconnect(s, key);
        }
    }

    private void disconnect(Session s, SelectionKey key) {
        s.open = false;
        sessions.remove(s);
        key.cancel();
        try {
            s.channel.close();
        } catch (IOException ignored) {
            // already gone
        }
    }

    // ------------------------------------------------------------------ requests

    private void handle(Session s, String text) {
        String verb = text.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        switch (verb) {
            case "PING" -> s.send("PONG");
            case "SUBSCRIBE" -> {
                String symbol = arg(text);
                if (symbol == null || engine.matcher(symbol) == null) {
                    s.send("ERROR unknown symbol");
                } else {
                    s.subscriptions.add(symbol);
                    s.send("SUBSCRIBED " + symbol);
                    MarketSnapshot snap = marketData.snapshot(symbol);
                    if (snap != null) s.send(snap.ticker());
                }
            }
            case "BOOK" -> {
                String symbol = arg(text);
                if (symbol == null || engine.matcher(symbol) == null) {
                    s.send("ERROR unknown symbol");
                } else {
                    s.send(bookLine(symbol, marketData.snapshot(symbol)));
                }
            }
            default -> submit(s, text);
        }
    }

    private void submit(Session s, String text) {
        Command request;
        try {
            request = TextProtocol.parse(text);
        } catch (TextProtocol.ProtocolException e) {
            s.send("ERROR " + e.getMessage());
            return;
        }
        long target = switch (request) {
            case CancelOrder c -> c.orderId();
            case ModifyOrder m -> m.orderId();
            case NewOrder n -> 0;
        };
        if (target != 0 && owners.get(target) != s) {
            // Unknown, finished, or someone else's order: answered here, never reaches the engine.
            s.send("REJECT id=" + target + " reason=" + RejectReason.UNKNOWN_ORDER);
            return;
        }
        engine.submit(request, sequenced -> {
            if (sequenced instanceof NewOrder n) owners.put(n.orderId(), s);
            else pendingBySeq.put(sequenced.seq(), s);
        });
    }

    private static String arg(String text) {
        String[] t = text.trim().split("\\s+");
        return t.length > 1 ? t[1].toUpperCase(Locale.ROOT) : null;
    }

    private java.util.List<String> symbols() {
        return engine.engines().stream().flatMap(e -> e.symbols().stream()).sorted().toList();
    }

    static String bookLine(String symbol, MarketSnapshot snap) {
        if (snap == null) {
            return "BOOK " + symbol + " bids= asks= ltp=-";
        }
        String bids = snap.bids().stream().map(l -> Prices.format(l.price()) + "x" + l.qty()).collect(Collectors.joining(","));
        String asks = snap.asks().stream().map(l -> Prices.format(l.price()) + "x" + l.qty()).collect(Collectors.joining(","));
        return "BOOK " + symbol + " bids=" + bids + " asks=" + asks
                + " ltp=" + (snap.lastTradePrice() == Prices.NONE ? "-" : Prices.format(snap.lastTradePrice()))
                + " vol=" + snap.volume();
    }

    // ------------------------------------------------------------------ engine events (shard threads)

    private void toOwner(long orderId, String text) {
        Session s = owners.get(orderId);
        if (s != null) s.send(text);
    }

    @Override
    public void onAccepted(Order order) {
        toOwner(order.id(), ReportFormatter.accepted(order));
    }

    @Override
    public void onRejected(Command command, RejectReason reason) {
        long id = switch (command) {
            case NewOrder n -> n.orderId();
            case CancelOrder c -> c.orderId();
            case ModifyOrder m -> m.orderId();
        };
        if (command instanceof NewOrder) {
            toOwner(id, ReportFormatter.rejected(command, reason));
            owners.remove(id);
        } else {
            // The order may have filled while the cancel/modify was in flight: answer the sender.
            Session s = pendingBySeq.remove(command.seq());
            if (s != null) s.send(ReportFormatter.rejected(command, reason));
        }
    }

    @Override
    public void onCommandProcessed(Command command, com.tradecore.engine.MarketView market) {
        if (!(command instanceof NewOrder)) pendingBySeq.remove(command.seq());
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        toOwner(aggressor.id(), ReportFormatter.fill(aggressor, trade));
        toOwner(resting.id(), ReportFormatter.fill(resting, trade));
        if (resting.remaining() == 0) owners.remove(resting.id());
        if (aggressor.remaining() == 0) owners.remove(aggressor.id());
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        toOwner(order.id(), ReportFormatter.cancelled(order, cancelledQty, reason));
        owners.remove(order.id());
    }

    @Override
    public void onModified(Order order, long oldPrice, long oldRemaining) {
        toOwner(order.id(), ReportFormatter.modified(order));
    }

    @Override
    public void onStopTriggered(Order order) {
        toOwner(order.id(), ReportFormatter.triggered(order));
    }

    private void onTicker(MarketSnapshot snap) {
        for (Session s : sessions) {
            if (s.subscriptions.contains(snap.symbol())) s.send(snap.ticker());
        }
    }

    private void onMarketTrade(Trade t) {
        String text = ReportFormatter.trade(t);
        for (Session s : sessions) {
            if (s.subscriptions.contains(t.symbol())) s.send(text);
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        selector.wakeup();
        try {
            thread.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Session s : sessions) {
            try {
                s.channel.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
        server.close();
        selector.close();
    }
}
