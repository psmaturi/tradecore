package com.tradecore.engine.risk;

import com.tradecore.engine.MarketView;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;

import java.util.List;

/** Runs checks in order and stops at the first failure. New rules plug in without touching others. */
public final class Validator {

    private final OrderCheck[] checks;

    public Validator(List<OrderCheck> checks) {
        this.checks = checks.toArray(OrderCheck[]::new);
    }

    /** Field validation followed by pre-trade risk. */
    public static Validator standard() {
        return new Validator(List.of(
                new QuantityCheck(),
                new PriceFieldsCheck(),
                new MaxQuantityCheck(),
                new PriceBandCheck()));
    }

    /** Field validation only (no risk limits). */
    public static Validator fieldsOnly() {
        return new Validator(List.of(new QuantityCheck(), new PriceFieldsCheck()));
    }

    public RejectReason validate(NewOrder order, MarketView market) {
        for (OrderCheck check : checks) {
            RejectReason reason = check.check(order, market);
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }
}
