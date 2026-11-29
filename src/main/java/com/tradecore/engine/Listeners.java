package com.tradecore.engine;

import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

import java.util.Arrays;

/** Fans every event out to a list of listeners (array for a cheap hot-path loop). */
public final class Listeners implements EngineListener {

    private EngineListener[] listeners = new EngineListener[0];

    public void add(EngineListener listener) {
        EngineListener[] next = Arrays.copyOf(listeners, listeners.length + 1);
        next[listeners.length] = listener;
        listeners = next;
    }

    @Override
    public void onAccepted(Order order) {
        for (EngineListener l : listeners) l.onAccepted(order);
    }

    @Override
    public void onRejected(Command command, RejectReason reason) {
        for (EngineListener l : listeners) l.onRejected(command, reason);
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        for (EngineListener l : listeners) l.onTrade(trade, aggressor, resting);
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        for (EngineListener l : listeners) l.onCancelled(order, cancelledQty, reason);
    }

    @Override
    public void onModified(Order order, long oldPrice, long oldRemaining) {
        for (EngineListener l : listeners) l.onModified(order, oldPrice, oldRemaining);
    }

    @Override
    public void onStopTriggered(Order order) {
        for (EngineListener l : listeners) l.onStopTriggered(order);
    }

    @Override
    public void onCommandProcessed(Command command, MarketView market) {
        for (EngineListener l : listeners) l.onCommandProcessed(command, market);
    }
}
