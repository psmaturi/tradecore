package com.tradecore.testutil;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.SymbolMatcher;
import com.tradecore.engine.book.BookType;
import com.tradecore.engine.book.Level;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.model.TimeInForce;
import com.tradecore.engine.risk.Validator;

import java.util.List;

/** Small DSL around one engine for readable scenario tests. */
public final class Harness {

    public static final String SYM = "TCS";

    public final MatchingEngine engine;
    public final Sequencer sequencer = new Sequencer(1, 1001, () -> 0L);
    public final EventRecorder recorder = new EventRecorder();

    public Harness(BookType type) {
        this(type, List.of(SymbolConfig.of(SYM)), Validator.standard());
    }

    public Harness(BookType type, List<SymbolConfig> symbols, Validator validator) {
        engine = new MatchingEngine(type, symbols, validator);
        engine.addListener(recorder);
    }

    public static long px(String price) {
        return Prices.parse(price);
    }

    /** Sequences and runs a command; returns the sequenced command. */
    public Command send(Command request) {
        Command c = sequencer.sequence(request);
        engine.onCommand(c);
        return c;
    }

    /** Sends a NEW and returns the order id it was given. */
    public long submit(NewOrder request) {
        return ((NewOrder) send(request)).orderId();
    }

    public long buy(String cid, String price, long qty) {
        return submit(NewOrder.limit(cid, SYM, Side.BUY, px(price), qty));
    }

    public long sell(String cid, String price, long qty) {
        return submit(NewOrder.limit(cid, SYM, Side.SELL, px(price), qty));
    }

    public long order(String cid, Side side, OrderType type, TimeInForce tif, String price, String trigger, long qty) {
        return submit(NewOrder.request(cid, SYM, side, type, tif,
                price == null ? 0 : px(price), trigger == null ? 0 : px(trigger), qty));
    }

    public long marketBuy(String cid, long qty) {
        return submit(NewOrder.market(cid, SYM, Side.BUY, qty));
    }

    public long marketSell(String cid, long qty) {
        return submit(NewOrder.market(cid, SYM, Side.SELL, qty));
    }

    public void cancel(long orderId) {
        send(CancelOrder.request(orderId));
    }

    public void modify(long orderId, String price, long qty) {
        send(ModifyOrder.request(orderId, px(price), qty));
    }

    public SymbolMatcher matcher() {
        return engine.matcher(SYM);
    }

    public List<Level> depth(Side side) {
        return matcher().book().depth(side, 10);
    }

    /** Order ids resting on a side in priority order. */
    public List<Long> queue(Side side) {
        return matcher().book().orders(side).stream().map(Order::id).toList();
    }

    public Order resting(long id) {
        return matcher().book().get(id);
    }
}
