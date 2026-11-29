package com.tradecore.engine;

import com.tradecore.engine.command.Command;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

/**
 * Output side of the engine (Observer pattern). The engine does not know who
 * listens: execution reports, market data, the trade store and loggers are all
 * listeners. Callbacks run on the engine thread and must not block.
 */
public interface EngineListener {

    default void onAccepted(Order order) {
    }

    default void onRejected(Command command, RejectReason reason) {
    }

    /** One trade. Both orders already have their remaining quantity updated. */
    default void onTrade(Trade trade, Order aggressor, Order resting) {
    }

    default void onCancelled(Order order, long cancelledQty, CancelReason reason) {
    }

    default void onModified(Order order, long oldPrice, long oldRemaining) {
    }

    default void onStopTriggered(Order order) {
    }

    /** Called once after every command, when the book is in a consistent state. */
    default void onCommandProcessed(Command command, MarketView market) {
    }
}
