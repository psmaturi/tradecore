package com.tradecore.bots;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Base for bots: tracks its own live orders from the execution reports and
 * the last traded price per symbol from the ticker.
 */
public abstract class Bot implements Runnable {

    protected final String name;
    protected final TradingClient client;
    protected final List<String> symbols;
    protected final Map<String, Long> cidToId = new ConcurrentHashMap<>();
    protected final Set<Long> live = ConcurrentHashMap.newKeySet();
    protected final Map<String, Long> lastPrice = new ConcurrentHashMap<>();
    protected volatile boolean running = true;

    public final AtomicLong sent = new AtomicLong();
    public final AtomicLong acks = new AtomicLong();
    public final AtomicLong fills = new AtomicLong();
    public final AtomicLong rejects = new AtomicLong();

    private long clientSeq;

    protected Bot(String name, String host, int port, List<String> symbols) throws IOException {
        this.name = name;
        this.symbols = symbols;
        for (String s : symbols) lastPrice.put(s, 100_000L);
        this.client = new TradingClient(host, port, this::onLine);
        for (String s : symbols) client.send("SUBSCRIBE " + s);
        client.flush();
    }

    protected String nextCid() {
        return name + "-" + (++clientSeq);
    }

    protected void onLine(String line) {
        String[] t = line.split(" ");
        switch (t[0]) {
            case "ACK" -> {
                acks.incrementAndGet();
                long id = Long.parseLong(field(t, "id"));
                live.add(id);
                cidToId.put(field(t, "cid"), id);
            }
            case "FILL" -> {
                fills.incrementAndGet();
                live.remove(Long.parseLong(field(t, "id")));
            }
            case "PARTIAL_FILL" -> fills.incrementAndGet();
            case "CANCELLED" -> live.remove(Long.parseLong(field(t, "id")));
            case "REJECT" -> rejects.incrementAndGet();
            case "TICKER" -> {
                String ltp = field(t, "ltp");
                if (ltp != null && !ltp.equals("-")) {
                    lastPrice.put(t[1], com.tradecore.engine.model.Prices.parse(ltp));
                }
            }
            default -> {
                // TRADE, BOOK, HELLO, SUBSCRIBED...: not needed
            }
        }
    }

    protected static String field(String[] tokens, String key) {
        String prefix = key + "=";
        for (String tok : tokens) {
            if (tok.startsWith(prefix)) return tok.substring(prefix.length());
        }
        return null;
    }

    protected static String px(long paise) {
        return com.tradecore.engine.model.Prices.format(paise);
    }

    /** Round to the 5-paise tick. */
    protected static long tick(long paise) {
        return Math.round(paise / 5.0) * 5;
    }

    public void stop() {
        running = false;
    }

    public void close() throws IOException {
        client.close();
    }

    public String stats() {
        return String.format(Locale.ROOT, "%-10s sent=%,d acks=%,d fills=%,d rejects=%,d live=%,d",
                name, sent.get(), acks.get(), fills.get(), rejects.get(), live.size());
    }
}
