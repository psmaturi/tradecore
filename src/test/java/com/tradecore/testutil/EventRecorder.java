package com.tradecore.testutil;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

import java.util.ArrayList;
import java.util.List;

/** Records engine events as compact strings, so tests can compare whole event streams. */
public final class EventRecorder implements EngineListener {

    public final List<String> events = new ArrayList<>();
    public final List<Trade> trades = new ArrayList<>();
    public final List<RejectReason> rejects = new ArrayList<>();
    public final List<CancelReason> cancels = new ArrayList<>();

    public static String ack(long id) { return "ACK " + id; }
    public static String reject(String key, RejectReason r) { return "REJECT " + key + " " + r; }
    public static String trade(Trade t) {
        return "TRADE " + t.tradeId() + " b=" + t.buyOrderId() + " s=" + t.sellOrderId() + " " + t.price() + "x" + t.qty();
    }
    public static String cancel(long id, long qty, CancelReason r) { return "CANCEL " + id + " " + qty + " " + r; }
    public static String modify(long id, long price, long rem) { return "MODIFY " + id + " " + price + " " + rem; }
    public static String trigger(long id) { return "TRIGGER " + id; }

    public static String key(Command c) {
        return switch (c) {
            case NewOrder n -> n.clientOrderId();
            case CancelOrder x -> String.valueOf(x.orderId());
            case ModifyOrder x -> String.valueOf(x.orderId());
        };
    }

    @Override
    public void onAccepted(Order order) {
        events.add(ack(order.id()));
    }

    @Override
    public void onRejected(Command command, RejectReason reason) {
        rejects.add(reason);
        events.add(reject(key(command), reason));
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        trades.add(trade);
        events.add(trade(trade));
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        cancels.add(reason);
        events.add(cancel(order.id(), cancelledQty, reason));
    }

    @Override
    public void onModified(Order order, long oldPrice, long oldRemaining) {
        events.add(modify(order.id(), order.price(), order.remaining()));
    }

    @Override
    public void onStopTriggered(Order order) {
        events.add(trigger(order.id()));
    }

    public void clear() {
        events.clear();
        trades.clear();
        rejects.clear();
        cancels.clear();
    }
}
