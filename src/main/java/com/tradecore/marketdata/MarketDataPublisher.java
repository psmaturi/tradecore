package com.tradecore.marketdata;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.Trade;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Builds market data on the engine thread after each command and publishes it:
 * the latest snapshot per symbol is readable from any thread, ticker updates go
 * out only when the top of book changes, and every trade is forwarded.
 */
public final class MarketDataPublisher implements EngineListener {

    private final int depthLevels;
    private final Map<String, MarketSnapshot> latest = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<MarketSnapshot>> tickerSubscribers = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<Trade>> tradeSubscribers = new CopyOnWriteArrayList<>();

    public MarketDataPublisher() {
        this(5);
    }

    public MarketDataPublisher(int depthLevels) {
        this.depthLevels = depthLevels;
    }

    public void subscribeTicker(Consumer<MarketSnapshot> subscriber) {
        tickerSubscribers.add(subscriber);
    }

    public void subscribeTrades(Consumer<Trade> subscriber) {
        tradeSubscribers.add(subscriber);
    }

    /** Latest snapshot for a symbol, or null if it has had no commands yet. */
    public MarketSnapshot snapshot(String symbol) {
        return latest.get(symbol);
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        for (Consumer<Trade> s : tradeSubscribers) s.accept(trade);
    }

    @Override
    public void onCommandProcessed(Command command, MarketView market) {
        MarketSnapshot next = new MarketSnapshot(
                market.symbol(),
                command.seq(),
                market.book().depth(Side.BUY, depthLevels),
                market.book().depth(Side.SELL, depthLevels),
                market.lastTradePrice(),
                market.volume(),
                market.tradeCount());
        MarketSnapshot previous = latest.put(market.symbol(), next);
        boolean changed = next.topOfBookDiffers(previous)
                || previous == null || next.tradeCount() != previous.tradeCount();
        if (changed) {
            for (Consumer<MarketSnapshot> s : tickerSubscribers) s.accept(next);
        }
    }
}
