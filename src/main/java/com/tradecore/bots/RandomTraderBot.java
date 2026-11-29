package com.tradecore.bots;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.locks.LockSupport;

/**
 * Noise trader: limit orders around the last price (some aggressive), the odd
 * market order, and cancels of its own resting orders.
 */
public final class RandomTraderBot extends Bot {

    private final SplittableRandom random;
    private final int ordersPerSecond;

    public RandomTraderBot(String name, String host, int port, List<String> symbols, long seed, int ordersPerSecond)
            throws IOException {
        super(name, host, port, symbols);
        this.random = new SplittableRandom(seed);
        this.ordersPerSecond = ordersPerSecond;
    }

    @Override
    public void run() {
        long intervalNanos = 1_000_000_000L / Math.max(1, ordersPerSecond);
        long next = System.nanoTime();
        try {
            while (running) {
                String symbol = symbols.get(random.nextInt(symbols.size()));
                int r = random.nextInt(100);
                if (r < 25 && !live.isEmpty()) {
                    List<Long> ids = new ArrayList<>(live);
                    client.send("CANCEL " + ids.get(random.nextInt(ids.size())));
                } else if (r < 32) {
                    client.send("NEW " + nextCid() + " " + symbol + " " + side() + " MARKET - " + qty());
                } else {
                    String side = side();
                    long ref = lastPrice.get(symbol);
                    long offset = (random.nextInt(30) - 5) * 5L;     // mostly passive
                    long price = tick(side.equals("BUY") ? ref - offset : ref + offset);
                    client.send("NEW " + nextCid() + " " + symbol + " " + side + " LIMIT " + px(price) + " " + qty());
                }
                sent.incrementAndGet();
                client.flush();
                next += intervalNanos;
                long wait = next - System.nanoTime();
                if (wait > 0) LockSupport.parkNanos(wait);
            }
        } catch (IOException e) {
            if (running) System.err.println(name + ": " + e.getMessage());
        }
    }

    private String side() {
        return random.nextBoolean() ? "BUY" : "SELL";
    }

    private int qty() {
        return 1 + random.nextInt(100);
    }
}
