package com.tradecore.engine.command;

import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;

/**
 * @param orderId      engine-assigned id (0 until sequenced)
 * @param price        limit price in paise; 0 for MARKET and STOP
 * @param triggerPrice stop trigger in paise; 0 for non-stop orders
 */
public record NewOrder(long seq, long timestamp, long orderId, String clientOrderId, String symbol,
                       Side side, OrderType type, TimeInForce tif, long price, long triggerPrice, long qty)
        implements Command {

    /** An unsequenced request, as it arrives from a client. */
    public static NewOrder request(String clientOrderId, String symbol, Side side, OrderType type,
                                   TimeInForce tif, long price, long triggerPrice, long qty) {
        return new NewOrder(0, 0, 0, clientOrderId, symbol, side, type, tif, price, triggerPrice, qty);
    }

    public static NewOrder limit(String clientOrderId, String symbol, Side side, long price, long qty) {
        return request(clientOrderId, symbol, side, OrderType.LIMIT, TimeInForce.GTC, price, 0, qty);
    }

    public static NewOrder market(String clientOrderId, String symbol, Side side, long qty) {
        return request(clientOrderId, symbol, side, OrderType.MARKET, TimeInForce.IOC, 0, 0, qty);
    }

    public NewOrder stamp(long seq, long timestamp, long orderId) {
        return new NewOrder(seq, timestamp, orderId, clientOrderId, symbol, side, type, tif, price, triggerPrice, qty);
    }
}
