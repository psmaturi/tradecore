package com.tradecore.engine;

import com.tradecore.engine.book.OrderBook;
import com.tradecore.engine.model.SymbolConfig;

/** Read-only view of one symbol's state. Only safe to read on the engine thread. */
public interface MarketView {

    String symbol();

    SymbolConfig config();

    OrderBook book();

    /** Last traded price in paise, or {@link com.tradecore.engine.model.Prices#NONE}. */
    long lastTradePrice();

    long volume();

    long tradeCount();

    /** Stop orders waiting for their trigger. */
    int pendingStops();
}
