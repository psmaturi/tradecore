package com.tradecore.bots;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * Keeps a two-sided quote (several levels) around the last traded price and
 * refreshes it on a timer: cancel the old quotes, place new ones. Provides the
 * liquidity the random traders hit.
 */
public final class MarketMakerBot extends Bot {

    private final int levels;
    private final long refreshMillis;
    private final Map<String, String[]> quoteCids = new HashMap<>();

    public MarketMakerBot(String name, String host, int port, List<String> symbols, int levels, long refreshMillis)
            throws IOException {
        super(name, host, port, symbols);
        this.levels = levels;
        this.refreshMillis = refreshMillis;
    }

    @Override
    public void run() {
        try {
            while (running) {
                for (String symbol : symbols) {
                    requote(symbol);
                }
                client.flush();
                LockSupport.parkNanos(refreshMillis * 1_000_000);
            }
        } catch (IOException e) {
            if (running) System.err.println(name + ": " + e.getMessage());
        }
    }

    private void requote(String symbol) throws IOException {
        String[] old = quoteCids.get(symbol);
        if (old != null) {
            for (String cid : old) {
                Long id = cidToId.get(cid);
                if (id != null && live.contains(id)) {
                    client.send("CANCEL " + id);
                    sent.incrementAndGet();
                }
            }
        }
        long mid = lastPrice.get(symbol);
        String[] cids = new String[levels * 2];
        for (int i = 0; i < levels; i++) {
            long bid = tick(mid - (i + 1) * 10L);
            long ask = tick(mid + (i + 1) * 10L);
            cids[2 * i] = nextCid();
            cids[2 * i + 1] = nextCid();
            client.send("NEW " + cids[2 * i] + " " + symbol + " BUY LIMIT " + px(bid) + " " + (100 * (i + 1)));
            client.send("NEW " + cids[2 * i + 1] + " " + symbol + " SELL LIMIT " + px(ask) + " " + (100 * (i + 1)));
            sent.addAndGet(2);
        }
        quoteCids.put(symbol, cids);
    }
}
