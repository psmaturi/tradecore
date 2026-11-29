package com.tradecore.engine;

import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Gives every command a global sequence number and timestamp, and every new
 * order its id. From this point the order of events is fixed, which is what
 * makes the engine fair and replayable.
 * <p>
 * It also resolves the symbol of a cancel/modify from the order id, so the
 * command can be routed to the right shard. That index only holds live orders:
 * the sequencer listens to the engine and forgets an order once it is filled,
 * cancelled or rejected. (An earlier version never forgot; the map grew without
 * bound and every resize stalled the sequencer for tens of milliseconds.)
 */
public final class Sequencer implements EngineListener {

    private final LongSupplier clock;
    private final Map<Long, String> liveOrderSymbols = new ConcurrentHashMap<>();
    private long nextSeq;
    private long nextOrderId;

    public Sequencer() {
        this(1, 1001, System::currentTimeMillis);
    }

    public Sequencer(long firstSeq, long firstOrderId, LongSupplier clock) {
        this.nextSeq = firstSeq;
        this.nextOrderId = firstOrderId;
        this.clock = clock;
    }

    public synchronized Command sequence(Command command) {
        long seq = nextSeq++;
        long ts = clock.getAsLong();
        return switch (command) {
            case NewOrder c -> {
                long id = nextOrderId++;
                liveOrderSymbols.put(id, c.symbol());
                yield c.stamp(seq, ts, id);
            }
            case CancelOrder c -> c.stamp(seq, ts, c.symbol() != null ? c.symbol() : liveOrderSymbols.get(c.orderId()));
            case ModifyOrder c -> c.stamp(seq, ts, c.symbol() != null ? c.symbol() : liveOrderSymbols.get(c.orderId()));
        };
    }

    /** Recovery: moves the counters past an already-sequenced (journaled) command. */
    public synchronized void observe(Command command) {
        nextSeq = Math.max(nextSeq, command.seq() + 1);
        if (command instanceof NewOrder c) {
            nextOrderId = Math.max(nextOrderId, c.orderId() + 1);
            liveOrderSymbols.put(c.orderId(), c.symbol());
        }
    }

    public synchronized long lastSeq() {
        return nextSeq - 1;
    }

    /** Orders the sequencer can still route a cancel/modify for. */
    public int liveOrders() {
        return liveOrderSymbols.size();
    }

    // Engine events (from shard threads): forget orders that are done.

    @Override
    public void onRejected(Command command, RejectReason reason) {
        if (command instanceof NewOrder n) liveOrderSymbols.remove(n.orderId());
    }

    @Override
    public void onTrade(Trade trade, Order aggressor, Order resting) {
        if (aggressor.remaining() == 0) liveOrderSymbols.remove(aggressor.id());
        if (resting.remaining() == 0) liveOrderSymbols.remove(resting.id());
    }

    @Override
    public void onCancelled(Order order, long cancelledQty, CancelReason reason) {
        liveOrderSymbols.remove(order.id());
    }
}
