package com.tradecore.engine;

import com.tradecore.engine.book.BookType;
import com.tradecore.engine.book.Level;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.OrderStatus;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;
import com.tradecore.engine.model.Trade;
import com.tradecore.testutil.Harness;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static com.tradecore.testutil.Harness.px;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every scenario runs against both book implementations. */
class MatchingScenariosTest {

    private static void assertTrade(Trade t, long buyId, long sellId, String price, long qty) {
        assertEquals(buyId, t.buyOrderId(), "buy order");
        assertEquals(sellId, t.sellOrderId(), "sell order");
        assertEquals(px(price), t.price(), "price");
        assertEquals(qty, t.qty(), "qty");
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void guideWorkedExample(BookType type) {
        Harness h = new Harness(type);
        long b1 = h.buy("B1", "100.00", 200);
        long b2 = h.buy("B2", "100.00", 100);
        long b3 = h.buy("B3", "99.50", 500);
        long s1 = h.sell("S1", "100.50", 150);
        long s2 = h.sell("S2", "101.00", 100);
        long s3 = h.sell("S3", "101.00", 300);

        long x = h.buy("X", "101.00", 400);

        List<Trade> trades = h.recorder.trades;
        assertEquals(3, trades.size());
        assertTrade(trades.get(0), x, s1, "100.50", 150);
        assertTrade(trades.get(1), x, s2, "101.00", 100);
        assertTrade(trades.get(2), x, s3, "101.00", 150);
        assertNull(h.resting(x), "fully filled order must not rest");
        assertEquals(List.of(new Level(px("101.00"), 150, 1)), h.depth(Side.SELL));
        assertEquals(List.of(b1, b2, b3), h.queue(Side.BUY));
        assertEquals(px("101.00"), h.matcher().lastTradePrice());
        assertEquals(400, h.matcher().volume());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void fullFillAtRestingPrice(BookType type) {
        Harness h = new Harness(type);
        long s = h.sell("s", "100.00", 50);
        long b = h.buy("b", "101.00", 50);
        assertEquals(1, h.recorder.trades.size());
        assertTrade(h.recorder.trades.get(0), b, s, "100.00", 50);
        assertEquals(0, h.matcher().book().orderCount());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void partialFillLeavesRemainderResting(BookType type) {
        Harness h = new Harness(type);
        long s = h.sell("s", "100.00", 30);
        long b = h.buy("b", "100.00", 100);
        assertTrade(h.recorder.trades.get(0), b, s, "100.00", 30);
        assertEquals(70, h.resting(b).remaining());
        assertEquals(OrderStatus.PARTIALLY_FILLED, h.resting(b).status());
        assertEquals(List.of(new Level(px("100.00"), 70, 1)), h.depth(Side.BUY));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void noTradeWhenPricesDoNotCross(BookType type) {
        Harness h = new Harness(type);
        h.sell("s", "100.50", 10);
        h.buy("b", "100.00", 10);
        assertTrue(h.recorder.trades.isEmpty());
        assertEquals(px("100.00"), h.matcher().book().bestPrice(Side.BUY));
        assertEquals(px("100.50"), h.matcher().book().bestPrice(Side.SELL));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void fifoAtSamePrice(BookType type) {
        Harness h = new Harness(type);
        long first = h.sell("a", "100.00", 10);
        long second = h.sell("b", "100.00", 10);
        long third = h.sell("c", "100.00", 10);
        long buyer = h.buy("x", "100.00", 15);
        assertTrade(h.recorder.trades.get(0), buyer, first, "100.00", 10);
        assertTrade(h.recorder.trades.get(1), buyer, second, "100.00", 5);
        assertEquals(List.of(second, third), h.queue(Side.SELL));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void sellAggressorSweepsBidsHighToLow(BookType type) {
        Harness h = new Harness(type);
        long low = h.buy("low", "99.00", 10);
        long high = h.buy("high", "101.00", 10);
        long mid = h.buy("mid", "100.00", 10);
        long s = h.sell("s", "99.50", 25);
        assertEquals(2, h.recorder.trades.size());
        assertTrade(h.recorder.trades.get(0), high, s, "101.00", 10);
        assertTrade(h.recorder.trades.get(1), mid, s, "100.00", 10);
        assertEquals(5, h.resting(s).remaining());
        assertEquals(List.of(low), h.queue(Side.BUY));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void marketOrderOnEmptyBookIsCancelled(BookType type) {
        Harness h = new Harness(type);
        long m = h.marketBuy("m", 10);
        assertTrue(h.recorder.trades.isEmpty());
        assertEquals(List.of(CancelReason.NO_LIQUIDITY), h.recorder.cancels);
        assertNull(h.resting(m));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void marketOrderTakesWhatIsThereAndCancelsTheRest(BookType type) {
        Harness h = new Harness(type);
        h.sell("a", "100.00", 10);
        h.sell("b", "105.00", 10);
        long m = h.marketBuy("m", 50);
        assertEquals(2, h.recorder.trades.size());
        assertEquals(px("105.00"), h.recorder.trades.get(1).price());
        assertTrue(h.recorder.events.contains("CANCEL " + m + " 30 NO_LIQUIDITY"));
        assertEquals(0, h.matcher().book().orderCount());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void iocLeftoverIsCancelled(BookType type) {
        Harness h = new Harness(type);
        h.sell("a", "100.00", 10);
        long ioc = h.order("i", Side.BUY, OrderType.LIMIT, TimeInForce.IOC, "100.00", null, 25);
        assertEquals(1, h.recorder.trades.size());
        assertTrue(h.recorder.events.contains("CANCEL " + ioc + " 15 IOC_REMAINDER"));
        assertNull(h.resting(ioc));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void fokRejectedWithoutTouchingTheBook(BookType type) {
        Harness h = new Harness(type);
        long a = h.sell("a", "100.00", 10);
        long b = h.sell("b", "100.50", 10);
        h.sell("c", "102.00", 100);                       // beyond the FOK limit
        long fok = h.order("f", Side.BUY, OrderType.LIMIT, TimeInForce.FOK, "101.00", null, 25);
        assertTrue(h.recorder.trades.isEmpty());
        assertTrue(h.recorder.events.contains("CANCEL " + fok + " 25 FOK_NOT_FILLABLE"));
        assertEquals(10, h.resting(a).remaining());
        assertEquals(10, h.resting(b).remaining());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void fokFilledWhenEnoughLiquidity(BookType type) {
        Harness h = new Harness(type);
        h.sell("a", "100.00", 10);
        h.sell("b", "100.50", 10);
        long fok = h.order("f", Side.BUY, OrderType.LIMIT, TimeInForce.FOK, "101.00", null, 20);
        assertEquals(2, h.recorder.trades.size());
        assertTrue(h.recorder.cancels.isEmpty());
        assertNull(h.resting(fok));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void cancelRemovesOrderAndLevel(BookType type) {
        Harness h = new Harness(type);
        long a = h.buy("a", "100.00", 10);
        long b = h.buy("b", "99.00", 10);
        h.cancel(a);
        assertTrue(h.recorder.events.contains("CANCEL " + a + " 10 REQUESTED"));
        assertEquals(List.of(b), h.queue(Side.BUY));
        assertEquals(px("99.00"), h.matcher().book().bestPrice(Side.BUY));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void cancelledOrderNeverTrades(BookType type) {
        Harness h = new Harness(type);
        long a = h.sell("a", "100.00", 10);
        long b = h.sell("b", "100.00", 10);
        h.cancel(a);
        long x = h.buy("x", "100.00", 10);
        assertTrade(h.recorder.trades.get(0), x, b, "100.00", 10);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void cancelUnknownOrderIsRejected(BookType type) {
        Harness h = new Harness(type);
        h.cancel(424242);
        assertEquals(List.of(RejectReason.UNKNOWN_ORDER), h.recorder.rejects);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void cancelFilledOrderIsRejected(BookType type) {
        Harness h = new Harness(type);
        long s = h.sell("s", "100.00", 10);
        h.buy("b", "100.00", 10);
        h.cancel(s);
        assertEquals(List.of(RejectReason.UNKNOWN_ORDER), h.recorder.rejects);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void modifyQuantityDownKeepsPriority(BookType type) {
        Harness h = new Harness(type);
        long a = h.sell("a", "100.00", 10);
        long b = h.sell("b", "100.00", 10);
        h.modify(a, "100.00", 4);
        assertEquals(List.of(a, b), h.queue(Side.SELL));
        assertEquals(List.of(new Level(px("100.00"), 14, 2)), h.depth(Side.SELL));
        long x = h.buy("x", "100.00", 4);
        assertTrade(h.recorder.trades.get(0), x, a, "100.00", 4);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void modifyQuantityUpLosesPriority(BookType type) {
        Harness h = new Harness(type);
        long a = h.sell("a", "100.00", 10);
        long b = h.sell("b", "100.00", 10);
        h.modify(a, "100.00", 20);
        assertEquals(List.of(b, a), h.queue(Side.SELL));
        assertEquals(List.of(new Level(px("100.00"), 30, 2)), h.depth(Side.SELL));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void modifyPriceLosesPriorityAndCanTrade(BookType type) {
        Harness h = new Harness(type);
        long bid = h.buy("bid", "99.00", 10);
        long ask = h.sell("ask", "101.00", 10);
        h.modify(ask, "99.00", 10);                       // now crosses the bid
        assertEquals(1, h.recorder.trades.size());
        assertTrade(h.recorder.trades.get(0), bid, ask, "99.00", 10);
        assertEquals(0, h.matcher().book().orderCount());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void modifyKeepsFilledQuantity(BookType type) {
        Harness h = new Harness(type);
        long s = h.sell("s", "100.00", 100);
        h.buy("b", "100.00", 40);
        h.modify(s, "100.50", 30);
        assertEquals(30, h.resting(s).remaining());
        assertEquals(70, h.resting(s).qty(), "40 filled + 30 open");
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void modifyUnknownOrderIsRejected(BookType type) {
        Harness h = new Harness(type);
        h.modify(999, "100.00", 5);
        assertEquals(List.of(RejectReason.UNKNOWN_ORDER), h.recorder.rejects);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void validationRejects(BookType type) {
        Harness h = new Harness(type);
        h.buy("q0", "100.00", 0);
        h.buy("tick", "100.03", 10);
        h.buy("neg", "-1.00", 10);
        h.order("mkt", Side.BUY, OrderType.MARKET, TimeInForce.IOC, "100.00", null, 10);
        h.order("stop", Side.BUY, OrderType.STOP, TimeInForce.GTC, null, null, 10);
        h.buy("big", "100.00", 2_000_000);
        h.buy("dup", "100.00", 10);
        h.buy("dup", "100.00", 10);
        assertEquals(List.of(
                RejectReason.INVALID_QUANTITY,
                RejectReason.PRICE_NOT_ON_TICK,
                RejectReason.INVALID_PRICE,
                RejectReason.INVALID_PRICE,
                RejectReason.INVALID_TRIGGER_PRICE,
                RejectReason.MAX_QUANTITY_EXCEEDED,
                RejectReason.DUPLICATE_CLIENT_ORDER_ID), h.recorder.rejects);
        assertEquals(1, h.matcher().book().orderCount());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void clientIdReusableAfterOrderIsDone(BookType type) {
        Harness h = new Harness(type);
        long a = h.buy("same", "100.00", 10);
        h.cancel(a);
        h.buy("same", "100.00", 10);
        assertTrue(h.recorder.rejects.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void unknownSymbolIsRejected(BookType type) {
        Harness h = new Harness(type);
        h.submit(com.tradecore.engine.command.NewOrder.limit("x", "NOPE", Side.BUY, px("1.00"), 1));
        assertEquals(List.of(RejectReason.UNKNOWN_SYMBOL), h.recorder.rejects);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void priceBandRejectsFarAwayPrices(BookType type) {
        Harness h = new Harness(type);
        h.sell("s", "100.00", 10);
        h.buy("b", "100.00", 10);                        // LTP = 100.00, band +/-10%
        h.buy("ok", "90.00", 1);
        h.buy("low", "89.95", 1);
        h.sell("high", "110.05", 1);
        assertEquals(List.of(RejectReason.PRICE_OUTSIDE_BAND, RejectReason.PRICE_OUTSIDE_BAND), h.recorder.rejects);
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void sellStopTriggersWhenPriceFalls(BookType type) {
        Harness h = new Harness(type);
        h.buy("b1", "100.00", 10);
        h.buy("b2", "99.00", 50);
        h.sell("s0", "100.00", 1);                       // LTP 100.00
        long stop = h.order("stop", Side.SELL, OrderType.STOP, TimeInForce.IOC, null, "99.50", 20);
        assertEquals(1, h.matcher().pendingStops());
        h.sell("s1", "99.00", 9);                         // sweeps 100.00 (9) -> LTP still 100.00
        assertEquals(1, h.matcher().pendingStops());
        h.sell("s2", "99.00", 5);                         // trades at 99.00 -> trigger
        assertEquals(0, h.matcher().pendingStops());
        assertTrue(h.recorder.events.contains("TRIGGER " + stop));
        Trade last = h.recorder.trades.get(h.recorder.trades.size() - 1);
        assertEquals(stop, last.sellOrderId());
        assertEquals(20, last.qty());
        assertEquals(px("99.00"), last.price());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void buyStopLimitRestsAfterTrigger(BookType type) {
        Harness h = new Harness(type);
        h.sell("a", "100.00", 5);
        long stop = h.order("stop", Side.BUY, OrderType.STOP_LIMIT, TimeInForce.GTC, "100.50", "100.00", 10);
        h.buy("b", "100.00", 5);                          // LTP 100.00 -> stop fires, no asks left
        assertTrue(h.recorder.events.contains("TRIGGER " + stop));
        assertEquals(OrderType.LIMIT, h.resting(stop).type());
        assertEquals(px("100.50"), h.matcher().book().bestPrice(Side.BUY));
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void stopCascade(BookType type) {
        Harness h = new Harness(type);
        h.buy("b100", "100.00", 10);
        h.buy("b99", "99.00", 10);
        h.buy("b98", "98.00", 10);
        h.sell("s", "100.00", 1);                          // LTP 100.00
        long st1 = h.order("st1", Side.SELL, OrderType.STOP, TimeInForce.IOC, null, "99.50", 9);
        long st2 = h.order("st2", Side.SELL, OrderType.STOP, TimeInForce.IOC, null, "99.00", 10);
        long st3 = h.order("st3", Side.SELL, OrderType.STOP, TimeInForce.IOC, null, "98.00", 10);
        h.sell("x", "99.00", 9 + 1);                       // 9 @100, 1 @99 -> LTP 99 fires st1, st2
        // st1 sells 9 @ 99.00; st2 sells 10 @ 98.00 -> LTP 98 fires st3, which finds nothing
        List<String> ev = h.recorder.events;
        assertTrue(ev.indexOf("TRIGGER " + st1) < ev.indexOf("TRIGGER " + st2));
        assertTrue(ev.indexOf("TRIGGER " + st2) < ev.indexOf("TRIGGER " + st3));
        assertTrue(ev.contains("CANCEL " + st3 + " 10 NO_LIQUIDITY"));
        assertEquals(0, h.matcher().pendingStops());
        assertEquals(0, h.matcher().book().orderCount());
        assertEquals(px("98.00"), h.matcher().lastTradePrice());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void stopAlreadyThroughTriggerFiresImmediately(BookType type) {
        Harness h = new Harness(type);
        h.sell("a", "100.00", 1);
        h.buy("b", "100.00", 1);                           // LTP 100.00
        h.sell("c", "100.50", 10);
        long stop = h.order("stop", Side.BUY, OrderType.STOP, TimeInForce.IOC, null, "99.50", 10);
        assertTrue(h.recorder.events.contains("TRIGGER " + stop));
        assertEquals(px("100.50"), h.recorder.trades.get(1).price());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void pendingStopCanBeCancelledButNotModified(BookType type) {
        Harness h = new Harness(type);
        long stop = h.order("stop", Side.SELL, OrderType.STOP, TimeInForce.IOC, null, "90.00", 10);
        h.modify(stop, "95.00", 10);
        h.cancel(stop);
        assertEquals(List.of(RejectReason.MODIFY_NOT_ALLOWED), h.recorder.rejects);
        assertTrue(h.recorder.events.contains("CANCEL " + stop + " 10 REQUESTED"));
        assertEquals(0, h.matcher().pendingStops());
    }

    @ParameterizedTest
    @EnumSource(BookType.class)
    void depthAggregatesLevels(BookType type) {
        Harness h = new Harness(type);
        for (int i = 0; i < 7; i++) {
            h.buy("b" + i, Prices.format(px("100.00") - i * 5L), 10 + i);
            h.buy("bb" + i, Prices.format(px("100.00") - i * 5L), 1);
        }
        List<Level> top5 = h.matcher().book().depth(Side.BUY, 5);
        assertEquals(5, top5.size());
        assertEquals(new Level(px("100.00"), 11, 2), top5.get(0));
        assertEquals(new Level(px("99.80"), 15, 2), top5.get(4));
    }
}
