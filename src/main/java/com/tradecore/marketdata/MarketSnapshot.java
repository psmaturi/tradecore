package com.tradecore.marketdata;

import com.tradecore.engine.book.Level;
import com.tradecore.engine.model.Prices;

import java.util.List;

/**
 * Immutable market data for one symbol after a given command: top of book,
 * level-2 depth, last traded price and volume. Safe to share across threads.
 */
public record MarketSnapshot(
        String symbol,
        long seq,
        List<Level> bids,
        List<Level> asks,
        long lastTradePrice,
        long volume,
        long tradeCount) {

    public long bestBid() { return bids.isEmpty() ? Prices.NONE : bids.get(0).price(); }
    public long bestAsk() { return asks.isEmpty() ? Prices.NONE : asks.get(0).price(); }
    public long bestBidQty() { return bids.isEmpty() ? 0 : bids.get(0).qty(); }
    public long bestAskQty() { return asks.isEmpty() ? 0 : asks.get(0).qty(); }

    /** True if best bid/ask (price or size) differ from {@code other}. */
    public boolean topOfBookDiffers(MarketSnapshot other) {
        return other == null
                || bestBid() != other.bestBid() || bestAsk() != other.bestAsk()
                || bestBidQty() != other.bestBidQty() || bestAskQty() != other.bestAskQty();
    }

    /** One-line ticker: TICKER TCS bid=3500.00x100 ask=3500.50x40 ltp=3500.00 vol=40 */
    public String ticker() {
        return "TICKER " + symbol
                + " bid=" + px(bestBid()) + "x" + bestBidQty()
                + " ask=" + px(bestAsk()) + "x" + bestAskQty()
                + " ltp=" + px(lastTradePrice)
                + " vol=" + volume;
    }

    /** Depth table, bids and asks side by side. */
    public String depthTable() {
        StringBuilder sb = new StringBuilder();
        sb.append("BOOK ").append(symbol).append("  ltp=").append(px(lastTradePrice))
                .append(" vol=").append(volume).append('\n');
        sb.append(String.format("  %10s %8s %5s | %-10s %8s %5s%n", "BID", "QTY", "ORD", "ASK", "QTY", "ORD"));
        int rows = Math.max(bids.size(), asks.size());
        for (int i = 0; i < rows; i++) {
            String bid = i < bids.size()
                    ? String.format("%10s %8d %5d", Prices.format(bids.get(i).price()), bids.get(i).qty(), bids.get(i).orders())
                    : String.format("%10s %8s %5s", "", "", "");
            String ask = i < asks.size()
                    ? String.format("%-10s %8d %5d", Prices.format(asks.get(i).price()), asks.get(i).qty(), asks.get(i).orders())
                    : "";
            sb.append("  ").append(bid).append(" | ").append(ask).append('\n');
        }
        if (rows == 0) {
            sb.append("  (empty)\n");
        }
        return sb.toString();
    }

    private static String px(long price) {
        return price == Prices.NONE ? "-" : Prices.format(price);
    }
}
