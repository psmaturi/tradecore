package com.tradecore.engine;

import com.tradecore.engine.book.OrderBook;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.model.TimeInForce;
import com.tradecore.engine.model.Trade;
import com.tradecore.engine.risk.Validator;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Matching for one symbol: price-time priority, trades at the resting order's price.
 * Single-threaded by design, so there are no locks and the result is fully
 * deterministic: the same command sequence always gives the same trades and book.
 */
public final class SymbolMatcher implements MarketView {

    private final SymbolConfig config;
    private final OrderBook book;
    private final StopBook stops = new StopBook();
    private final EngineListener out;
    private final Validator validator;

    /** clientOrderId -> orderId for live orders, to reject duplicates. */
    private final Map<String, Long> liveClientIds = new HashMap<>();
    /** Stops that fired and wait to run: a queue, not recursion, so cascades are safe. */
    private final ArrayDeque<Order> triggered = new ArrayDeque<>();

    private long lastTradePrice = Prices.NONE;
    private long volume;
    private long tradeCount;
    private long nextTradeId = 1;

    // The command being processed; trades carry its sequence number and timestamp.
    private long seq;
    private long timestamp;

    public SymbolMatcher(SymbolConfig config, OrderBook book, Validator validator, EngineListener out) {
        this.config = config;
        this.book = book;
        this.validator = validator;
        this.out = out;
    }

    // ------------------------------------------------------------------ commands

    public void onNew(NewOrder c) {
        begin(c);
        RejectReason reason = validator.validate(c, this);
        if (reason == null && c.clientOrderId() != null && liveClientIds.containsKey(c.clientOrderId())) {
            reason = RejectReason.DUPLICATE_CLIENT_ORDER_ID;
        }
        if (reason != null) {
            out.onRejected(c, reason);
        } else {
            Order order = Order.from(c);
            if (order.clientOrderId() != null) {
                liveClientIds.put(order.clientOrderId(), order.id());
            }
            out.onAccepted(order);
            if (order.type().isStop() && !StopBook.shouldTrigger(order, lastTradePrice)) {
                order.markPendingTrigger();
                stops.add(order);
            } else {
                if (order.type().isStop()) {          // already through its trigger: fire now
                    order.activate();
                    out.onStopTriggered(order);
                }
                execute(order);
                runTriggeredStops();
            }
        }
        out.onCommandProcessed(c, this);
    }

    public void onCancel(CancelOrder c) {
        begin(c);
        Order order = book.get(c.orderId());
        if (order != null) {
            book.remove(order);
            cancel(order, CancelReason.REQUESTED);
        } else if ((order = stops.remove(c.orderId())) != null) {
            cancel(order, CancelReason.REQUESTED);
        } else {
            out.onRejected(c, RejectReason.UNKNOWN_ORDER);
        }
        out.onCommandProcessed(c, this);
    }

    /**
     * Same price and a lower quantity: reduced in place, keeps its place in the queue.
     * Price change or higher quantity: leaves the book and re-enters as a new
     * aggressor at the back of the queue (it may trade immediately).
     */
    public void onModify(ModifyOrder c) {
        begin(c);
        Order order = book.get(c.orderId());
        RejectReason reason;
        if (order == null) {
            reason = stops.get(c.orderId()) != null ? RejectReason.MODIFY_NOT_ALLOWED : RejectReason.UNKNOWN_ORDER;
        } else {
            NewOrder probe = NewOrder.request(null, config.symbol(), order.side(), OrderType.LIMIT,
                    TimeInForce.GTC, c.newPrice(), 0, c.newQty());
            reason = validator.validate(probe, this);
        }
        if (reason != null) {
            out.onRejected(c, reason);
        } else {
            long oldPrice = order.price();
            long oldRemaining = order.remaining();
            if (c.newPrice() == oldPrice && c.newQty() <= oldRemaining) {
                if (c.newQty() < oldRemaining) {
                    book.reduce(order, c.newQty());
                }
                out.onModified(order, oldPrice, oldRemaining);
            } else {
                book.remove(order);
                order.replace(c.newPrice(), c.newQty());
                out.onModified(order, oldPrice, oldRemaining);
                execute(order);
                runTriggeredStops();
            }
        }
        out.onCommandProcessed(c, this);
    }

    // ------------------------------------------------------------------ matching

    private void begin(Command c) {
        seq = c.seq();
        timestamp = c.timestamp();
    }

    private void execute(Order order) {
        Side opposite = order.side().opposite();
        long limit = order.type() == OrderType.MARKET
                ? (order.side() == Side.BUY ? Long.MAX_VALUE : Long.MIN_VALUE)
                : order.price();

        // FOK: check first, never touch the book unless the whole quantity is there.
        if (order.tif() == TimeInForce.FOK
                && book.availableQty(opposite, limit, order.remaining()) < order.remaining()) {
            cancel(order, CancelReason.FOK_NOT_FILLABLE);
            return;
        }

        boolean traded = false;
        while (order.remaining() > 0) {
            Order resting = book.best(opposite);
            if (resting == null || !OrderBook.acceptable(opposite, resting.price(), limit)) {
                break;
            }
            long qty = Math.min(order.remaining(), resting.remaining());
            long price = resting.price();
            order.fill(qty);
            book.fill(resting, qty);

            Trade trade = order.side() == Side.BUY
                    ? new Trade(config.symbol(), nextTradeId++, order.id(), resting.id(), price, qty, Side.BUY, seq, timestamp)
                    : new Trade(config.symbol(), nextTradeId++, resting.id(), order.id(), price, qty, Side.SELL, seq, timestamp);
            lastTradePrice = price;
            volume += qty;
            tradeCount++;
            traded = true;
            out.onTrade(trade, order, resting);
            if (resting.remaining() == 0) {
                retire(resting);
            }
        }

        if (order.remaining() == 0) {
            retire(order);
        } else if (order.type() == OrderType.MARKET) {
            cancel(order, CancelReason.NO_LIQUIDITY);
        } else if (order.tif() == TimeInForce.IOC) {
            cancel(order, CancelReason.IOC_REMAINDER);
        } else if (order.tif() == TimeInForce.FOK) {
            cancel(order, CancelReason.FOK_NOT_FILLABLE);   // unreachable after the pre-check
        } else {
            book.add(order);
        }

        if (traded) {
            stops.collectTriggered(lastTradePrice, triggered);
        }
    }

    /** Runs fired stops one by one; each may fire more, which join the queue. */
    private void runTriggeredStops() {
        Order stop;
        while ((stop = triggered.poll()) != null) {
            stop.activate();
            out.onStopTriggered(stop);
            execute(stop);
        }
    }

    private void cancel(Order order, CancelReason reason) {
        long cancelledQty = order.remaining();
        order.markCancelled();
        retire(order);
        out.onCancelled(order, cancelledQty, reason);
    }

    /** The order reached a terminal state: its client id can be reused. */
    private void retire(Order order) {
        if (order.clientOrderId() != null) {
            liveClientIds.remove(order.clientOrderId(), order.id());
        }
    }

    // ------------------------------------------------------------------ MarketView

    @Override public String symbol() { return config.symbol(); }
    @Override public SymbolConfig config() { return config; }
    @Override public OrderBook book() { return book; }
    @Override public long lastTradePrice() { return lastTradePrice; }
    @Override public long volume() { return volume; }
    @Override public long tradeCount() { return tradeCount; }
    @Override public int pendingStops() { return stops.size(); }

    /** Pending stop orders, for snapshots and checksums. */
    public List<Order> stopOrders() {
        return stops.all();
    }
}
