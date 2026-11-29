package com.tradecore.gateway;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

import java.util.function.Consumer;

/** Writes every execution report as a text line (used by the CLI and logs). */
public final class ReportPrinter implements EngineListener {

    private final Consumer<String> sink;

    public ReportPrinter(Consumer<String> sink) {
        this.sink = sink;
    }

    @Override
    public void onAccepted(Order order) {
        sink.accept(ReportFormatter.accepted(order));
    }

    @Override
    public void onRejected(Command command, RejectReason reason) {
        sink.accept(ReportFormatter.rejected(command, reason));
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        sink.accept(ReportFormatter.fill(aggressor, trade));
        sink.accept(ReportFormatter.fill(resting, trade));
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        sink.accept(ReportFormatter.cancelled(order, cancelledQty, reason));
    }

    @Override
    public void onModified(Order order, long oldPrice, long oldRemaining) {
        sink.accept(ReportFormatter.modified(order));
    }

    @Override
    public void onStopTriggered(Order order) {
        sink.accept(ReportFormatter.triggered(order));
    }
}
