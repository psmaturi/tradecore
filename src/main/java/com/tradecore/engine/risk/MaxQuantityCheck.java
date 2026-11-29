package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;

/** Pre-trade risk: no single order larger than the symbol's limit (fat-finger guard). */
public final class MaxQuantityCheck implements OrderCheck {

    @Override
    public RejectReason check(NewOrder order, MarketView market) {
        return order.qty() > market.config().maxOrderQty() ? RejectReason.MAX_QUANTITY_EXCEEDED : null;
    }
}
