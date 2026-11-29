package com.tradecore.bench;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;
import com.tradecore.engine.model.Trade;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Deterministic random order flow (same seed = same commands) for tests,
 * benchmarks and bots. Default mix, close to real markets where cancels are common:
 * <pre>
 *   ~55% limit orders near the mid price (10% IOC, 5% FOK)
 *   ~10% market orders
 *   ~25% cancels of live orders
 *   ~ 5% modifies
 *   ~ 5% stop / stop-limit orders (optional)
 * </pre>
 * Register it as an {@link EngineListener} so it knows which orders are still
 * live; otherwise it cancels ids that may already be gone (which is still valid input).
 */
public final class LoadGenerator implements EngineListener {

    private final SplittableRandom random;
    private final String[] symbols;
    private final boolean stops;
    private final int maxLive;
    private final long tick;
    private final Map<String, Long> mid = new HashMap<>();

    // Live order ids: list + index map for O(1) random pick and removal.
    private final List<Long> live = new ArrayList<>();
    private final Map<Long, Integer> liveIndex = new HashMap<>();

    private long nextOrderId;
    private long clientSeq;
    private boolean fok = true;
    private boolean holdDepth;

    /** No fill-or-kill orders (FOK scans the book, which hides other costs in benchmarks). */
    public LoadGenerator withoutFok() {
        fok = false;
        return this;
    }

    /** Keep the book near {@code maxLive} orders: below 90% of it, cancels become passive orders. */
    public LoadGenerator holdingDepth() {
        holdDepth = true;
        return this;
    }

    public LoadGenerator(long seed, List<String> symbols, boolean stops, int maxLive, long firstOrderId) {
        this.random = new SplittableRandom(seed);
        this.symbols = symbols.toArray(String[]::new);
        this.stops = stops;
        this.maxLive = maxLive;
        this.tick = 5;
        this.nextOrderId = firstOrderId;
        for (String s : symbols) {
            mid.put(s, 100_000L);          // Rs 1000.00
        }
    }

    /** Single symbol, stops on, a bounded book. Order ids must start at 1001 (default Sequencer). */
    public static LoadGenerator standard(long seed) {
        return new LoadGenerator(seed, List.of("TCS"), true, 2_000, 1001);
    }

    /** Next unsequenced command. */
    public Command next() {
        int r = random.nextInt(100);
        if (live.size() >= maxLive && r < 65) {
            r = 70;                        // book is full: cancel instead
        }
        if (r < 55) return newLimit();
        if (r < 65) return newMarket();
        if (r < 90) return holdDepth && live.size() < maxLive * 0.9 ? nextPassive() : cancel();
        if (r < 95) return modify();
        return stops ? newStop() : newLimit();
    }

    /** A GTC limit order 1-50 ticks away from the mid price, so it rests and builds the book. */
    public Command nextPassive() {
        String symbol = symbol();
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long offset = (1 + random.nextInt(50)) * tick;
        long price = side == Side.BUY ? mid.get(symbol) - offset : mid.get(symbol) + offset;
        return issue(NewOrder.request(cid(), symbol, side, OrderType.LIMIT, TimeInForce.GTC, price, 0, qty()));
    }

    private String symbol() {
        return symbols.length == 1 ? symbols[0] : symbols[random.nextInt(symbols.length)];
    }

    private long midOf(String symbol) {
        long m = mid.get(symbol);
        if (random.nextInt(10) == 0) {                 // slow random walk
            m += random.nextBoolean() ? tick : -tick;
            m = Math.max(50_000, Math.min(150_000, m));
            mid.put(symbol, m);
        }
        return m;
    }

    private long qty() {
        return 1 + random.nextInt(100);
    }

    private NewOrder issue(NewOrder order) {
        track(nextOrderId++);
        return order;
    }

    private Command newLimit() {
        String symbol = symbol();
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        // Mostly passive, sometimes crossing by a few ticks.
        long offset = (random.nextInt(25) - 3) * tick;
        long price = side == Side.BUY ? midOf(symbol) - offset : midOf(symbol) + offset;
        int t = random.nextInt(100);
        TimeInForce tif = t < 10 ? TimeInForce.IOC : t < 15 ? (fok ? TimeInForce.FOK : TimeInForce.IOC) : TimeInForce.GTC;
        return issue(NewOrder.request(cid(), symbol, side, OrderType.LIMIT, tif, price, 0, qty()));
    }

    private Command newMarket() {
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        TimeInForce tif = fok && random.nextInt(10) == 0 ? TimeInForce.FOK : TimeInForce.IOC;
        return issue(NewOrder.request(cid(), symbol(), side, OrderType.MARKET, tif, 0, 0, qty()));
    }

    private Command newStop() {
        String symbol = symbol();
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long distance = (1 + random.nextInt(10)) * tick;
        long trigger = side == Side.BUY ? midOf(symbol) + distance : midOf(symbol) - distance;
        if (random.nextBoolean()) {
            return issue(NewOrder.request(cid(), symbol, side, OrderType.STOP, TimeInForce.IOC, 0, trigger, qty()));
        }
        long limit = side == Side.BUY ? trigger + 2 * tick : trigger - 2 * tick;
        return issue(NewOrder.request(cid(), symbol, side, OrderType.STOP_LIMIT, TimeInForce.GTC, limit, trigger, qty()));
    }

    private Command cancel() {
        if (live.isEmpty()) return newLimit();
        return CancelOrder.request(live.get(random.nextInt(live.size())));
    }

    private Command modify() {
        if (live.isEmpty()) return newLimit();
        long id = live.get(random.nextInt(live.size()));
        long price = midOf(symbol()) + (random.nextInt(21) - 10) * tick;
        return ModifyOrder.request(id, price, qty());
    }

    private String cid() {
        return "g" + (++clientSeq);
    }

    private void track(long id) {
        liveIndex.put(id, live.size());
        live.add(id);
    }

    private void untrack(long id) {
        Integer i = liveIndex.remove(id);
        if (i == null) return;
        long last = live.remove(live.size() - 1);
        if (i < live.size()) {
            live.set(i, last);
            liveIndex.put(last, i);
        }
    }

    public int liveCount() {
        return live.size();
    }

    // Learn which orders are gone so cancels mostly hit live orders.

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        if (aggressor.remaining() == 0) untrack(aggressor.id());
        if (resting.remaining() == 0) untrack(resting.id());
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        untrack(order.id());
    }

    @Override
    public void onRejected(Command command, com.tradecore.engine.model.RejectReason reason) {
        if (command instanceof NewOrder n) untrack(n.orderId());
    }
}
