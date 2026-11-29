package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;

/** One link in the validation chain (Chain of Responsibility). */
@FunctionalInterface
public interface OrderCheck {

    /** @return a reject reason, or null if the order passes this check */
    RejectReason check(NewOrder order, MarketView market);
}
