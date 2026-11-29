package com.tradecore.gateway;

import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.CancelReason;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.Trade;

/** Text form of execution reports, shared by the CLI and the TCP gateway. */
public final class ReportFormatter {

    private ReportFormatter() {
    }

    public static String accepted(Order o) {
        return "ACK id=" + o.id() + " cid=" + o.clientOrderId() + " " + o.symbol();
    }

    public static String rejected(Command c, RejectReason reason) {
        if (c instanceof NewOrder n) {
            return "REJECT cid=" + n.clientOrderId() + " reason=" + reason;
        }
        long id = switch (c) {
            case com.tradecore.engine.command.CancelOrder x -> x.orderId();
            case com.tradecore.engine.command.ModifyOrder x -> x.orderId();
            default -> 0;
        };
        return "REJECT id=" + id + " reason=" + reason;
    }

    /** FILL or PARTIAL_FILL for one side of a trade. */
    public static String fill(Order o, Trade t) {
        return (o.remaining() == 0 ? "FILL" : "PARTIAL_FILL")
                + " id=" + o.id() + " trade=" + t.tradeId()
                + " price=" + Prices.format(t.price()) + " qty=" + t.qty()
                + " remaining=" + o.remaining();
    }

    public static String cancelled(Order o, long cancelledQty, CancelReason reason) {
        return "CANCELLED id=" + o.id() + " cancelledQty=" + cancelledQty + " reason=" + reason;
    }

    public static String modified(Order o) {
        return "MODIFIED id=" + o.id() + " price=" + Prices.format(o.price()) + " remaining=" + o.remaining();
    }

    public static String triggered(Order o) {
        return "TRIGGERED id=" + o.id() + " now=" + o.type();
    }

    public static String trade(Trade t) {
        return "TRADE " + t.symbol() + " #" + t.tradeId() + " " + t.qty() + " @ " + Prices.format(t.price())
                + " buy=" + t.buyOrderId() + " sell=" + t.sellOrderId();
    }
}
