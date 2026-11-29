package com.tradecore.testutil;

import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;
import com.tradecore.engine.model.Trade;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * A slow but obviously correct matching engine for one symbol: plain lists,
 * linear scans, no clever data structures. The fast engine must produce the
 * same events and the same book for any input. Expects valid field values
 * (the generator only sends those); it does no price/qty validation itself.
 */
public final class ReferenceEngine {

    public static final class Ref {
        final long id;
        final Side side;
        OrderType type;
        final TimeInForce tif;
        long price;
        final long trigger;
        long remaining;
        long priority;

        Ref(NewOrder c) {
            id = c.orderId();
            side = c.side();
            type = c.type();
            tif = c.tif();
            price = c.price();
            trigger = c.triggerPrice();
            remaining = c.qty();
        }

        @Override
        public String toString() {
            return id + ":" + price + ":" + remaining;
        }
    }

    private final String symbol;
    private final List<Ref> bids = new ArrayList<>();
    private final List<Ref> asks = new ArrayList<>();
    private final List<Ref> stops = new ArrayList<>();
    private final ArrayDeque<Ref> fired = new ArrayDeque<>();
    public final List<String> events = new ArrayList<>();
    private long lastPrice;
    private long nextTradeId = 1;
    private long nextPriority;
    private long seq;
    private long ts;

    public ReferenceEngine(String symbol) {
        this.symbol = symbol;
    }

    public void apply(Command command) {
        seq = command.seq();
        ts = command.timestamp();
        switch (command) {
            case NewOrder c -> onNew(c);
            case CancelOrder c -> onCancel(c);
            case ModifyOrder c -> onModify(c);
        }
    }

    private void onNew(NewOrder c) {
        Ref o = new Ref(c);
        events.add(EventRecorder.ack(o.id));
        if (o.type.isStop() && !triggers(o)) {
            stops.add(o);
            return;
        }
        if (o.type.isStop()) {
            fire(o);
        }
        execute(o);
        drain();
    }

    private void onCancel(CancelOrder c) {
        Ref o = find(c.orderId());
        if (o != null) {
            (o.side == Side.BUY ? bids : asks).remove(o);
        } else {
            o = stops.stream().filter(s -> s.id == c.orderId()).findFirst().orElse(null);
            if (o == null) {
                events.add(EventRecorder.reject(EventRecorder.key(c), RejectReason.UNKNOWN_ORDER));
                return;
            }
            stops.remove(o);
        }
        events.add(EventRecorder.cancel(o.id, o.remaining, CancelReason.REQUESTED));
    }

    private void onModify(ModifyOrder c) {
        Ref o = find(c.orderId());
        if (o == null) {
            boolean isStop = stops.stream().anyMatch(s -> s.id == c.orderId());
            events.add(EventRecorder.reject(EventRecorder.key(c),
                    isStop ? RejectReason.MODIFY_NOT_ALLOWED : RejectReason.UNKNOWN_ORDER));
            return;
        }
        if (c.newPrice() == o.price && c.newQty() <= o.remaining) {
            o.remaining = c.newQty();
            events.add(EventRecorder.modify(o.id, o.price, o.remaining));
            return;
        }
        (o.side == Side.BUY ? bids : asks).remove(o);
        o.price = c.newPrice();
        o.remaining = c.newQty();
        events.add(EventRecorder.modify(o.id, o.price, o.remaining));
        execute(o);
        drain();
    }

    private Ref find(long id) {
        for (Ref r : bids) if (r.id == id) return r;
        for (Ref r : asks) if (r.id == id) return r;
        return null;
    }

    private boolean triggers(Ref stop) {
        if (lastPrice == 0) return false;
        return stop.side == Side.BUY ? lastPrice >= stop.trigger : lastPrice <= stop.trigger;
    }

    private void fire(Ref stop) {
        stop.type = stop.type.activated();
        events.add(EventRecorder.trigger(stop.id));
    }

    private boolean acceptable(Ref incoming, long restingPrice) {
        if (incoming.type == OrderType.MARKET) return true;
        return incoming.side == Side.BUY ? restingPrice <= incoming.price : restingPrice >= incoming.price;
    }

    /** Best resting order by linear scan: best price, then earliest priority. */
    private Ref best(List<Ref> side, boolean isAsk) {
        Ref best = null;
        for (Ref r : side) {
            if (best == null
                    || (isAsk ? r.price < best.price : r.price > best.price)
                    || (r.price == best.price && r.priority < best.priority)) {
                best = r;
            }
        }
        return best;
    }

    private void execute(Ref o) {
        boolean buy = o.side == Side.BUY;
        List<Ref> opposite = buy ? asks : bids;

        if (o.tif == TimeInForce.FOK) {
            long available = 0;
            for (Ref r : opposite) if (acceptable(o, r.price)) available += r.remaining;
            if (available < o.remaining) {
                events.add(EventRecorder.cancel(o.id, o.remaining, CancelReason.FOK_NOT_FILLABLE));
                return;
            }
        }

        boolean traded = false;
        while (o.remaining > 0) {
            Ref resting = best(opposite, buy);
            if (resting == null || !acceptable(o, resting.price)) break;
            long qty = Math.min(o.remaining, resting.remaining);
            o.remaining -= qty;
            resting.remaining -= qty;
            if (resting.remaining == 0) opposite.remove(resting);
            Trade t = new Trade(symbol, nextTradeId++, buy ? o.id : resting.id, buy ? resting.id : o.id,
                    resting.price, qty, o.side, seq, ts);
            events.add(EventRecorder.trade(t));
            lastPrice = resting.price;
            traded = true;
        }

        if (o.remaining > 0) {
            if (o.type == OrderType.MARKET) {
                events.add(EventRecorder.cancel(o.id, o.remaining, CancelReason.NO_LIQUIDITY));
            } else if (o.tif == TimeInForce.IOC) {
                events.add(EventRecorder.cancel(o.id, o.remaining, CancelReason.IOC_REMAINDER));
            } else if (o.tif == TimeInForce.FOK) {
                events.add(EventRecorder.cancel(o.id, o.remaining, CancelReason.FOK_NOT_FILLABLE));
            } else {
                o.priority = ++nextPriority;
                (buy ? bids : asks).add(o);
            }
        }

        if (traded) {
            List<Ref> buys = stops.stream().filter(s -> s.side == Side.BUY && triggers(s))
                    .sorted(Comparator.comparingLong((Ref s) -> s.trigger).thenComparingLong(s -> s.id)).toList();
            List<Ref> sells = stops.stream().filter(s -> s.side == Side.SELL && triggers(s))
                    .sorted(Comparator.comparingLong((Ref s) -> -s.trigger).thenComparingLong(s -> s.id)).toList();
            stops.removeAll(buys);
            stops.removeAll(sells);
            fired.addAll(buys);
            fired.addAll(sells);
        }
    }

    private void drain() {
        Ref stop;
        while ((stop = fired.poll()) != null) {
            fire(stop);
            execute(stop);
        }
    }

    /** Resting orders on a side, best first, as "id:price:remaining". */
    public List<String> book(Side side) {
        boolean isAsk = side == Side.SELL;
        List<Ref> copy = new ArrayList<>(isAsk ? asks : bids);
        copy.sort(Comparator.comparingLong((Ref r) -> isAsk ? r.price : -r.price).thenComparingLong(r -> r.priority));
        return copy.stream().map(Ref::toString).toList();
    }

    public int pendingStops() {
        return stops.size();
    }
}
