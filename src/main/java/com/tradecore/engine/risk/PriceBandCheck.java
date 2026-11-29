package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.RejectReason;

/**
 * Pre-trade risk, like an exchange circuit limit: a limit price or stop trigger
 * must be within the band (e.g. +/-10%) around the last traded price.
 * Skipped until the symbol has traded at least once.
 */
public final class PriceBandCheck implements OrderCheck {

    @Override
    public RejectReason check(NewOrder order, MarketView market) {
        long bandBps = market.config().priceBandBps();
        long ref = market.lastTradePrice();
        if (bandBps == 0 || ref == Prices.NONE) {
            return null;
        }
        if (order.type().hasLimitPrice() && outside(order.price(), ref, bandBps)) {
            return RejectReason.PRICE_OUTSIDE_BAND;
        }
        if (order.type().isStop() && outside(order.triggerPrice(), ref, bandBps)) {
            return RejectReason.PRICE_OUTSIDE_BAND;
        }
        return null;
    }

    static boolean outside(long price, long ref, long bandBps) {
        // |price - ref| / ref > bandBps / 10000, in integer maths
        return Math.abs(price - ref) * 10_000 > bandBps * ref;
    }
}
