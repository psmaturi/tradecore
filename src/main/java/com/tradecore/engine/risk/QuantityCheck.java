package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;

/** Quantity must be positive. */
public final class QuantityCheck implements OrderCheck {

    @Override
    public RejectReason check(NewOrder order, MarketView market) {
        return order.qty() <= 0 ? RejectReason.INVALID_QUANTITY : null;
    }
}
