package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;

/**
 * Limit prices and stop triggers must be present, positive and on the tick grid;
 * market and stop-market orders must not carry a limit price.
 */
public final class PriceFieldsCheck implements OrderCheck {

    @Override
    public RejectReason check(NewOrder order, MarketView market) {
        long tick = market.config().tickSize();
        if (order.type().hasLimitPrice()) {
            if (order.price() <= 0) return RejectReason.INVALID_PRICE;
            if (order.price() % tick != 0) return RejectReason.PRICE_NOT_ON_TICK;
        } else if (order.price() != 0) {
            return RejectReason.INVALID_PRICE;
        }
        if (order.type().isStop()) {
            if (order.triggerPrice() <= 0 || order.triggerPrice() % tick != 0) {
                return RejectReason.INVALID_TRIGGER_PRICE;
            }
        } else if (order.triggerPrice() != 0) {
            return RejectReason.INVALID_TRIGGER_PRICE;
        }
        return null;
    }
}
