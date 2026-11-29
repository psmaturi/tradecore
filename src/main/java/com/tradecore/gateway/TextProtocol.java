package com.tradecore.gateway;

import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;

import java.util.Locale;

/**
 * Plain-text order protocol (easy to type and debug):
 * <pre>
 *   NEW &lt;clientId&gt; &lt;SYMBOL&gt; BUY|SELL LIMIT|MARKET|STOP|STOP_LIMIT &lt;price|-&gt; &lt;qty&gt; [GTC|IOC|FOK] [stop=&lt;price&gt;]
 *   CANCEL &lt;orderId&gt;
 *   MODIFY &lt;orderId&gt; &lt;newPrice&gt; &lt;newQty&gt;
 * </pre>
 * Examples:
 * <pre>
 *   NEW c1 TCS BUY LIMIT 3500.00 100 GTC
 *   NEW c2 TCS SELL MARKET - 40
 *   NEW c3 TCS SELL STOP - 50 stop=3450.00
 *   NEW c4 TCS BUY STOP_LIMIT 3560.00 50 GTC stop=3550.00
 * </pre>
 */
public final class TextProtocol {

    private TextProtocol() {
    }

    /** Thrown for a line that cannot be parsed; the message is safe to show to the client. */
    public static final class ProtocolException extends IllegalArgumentException {
        public ProtocolException(String message) {
            super(message);
        }
    }

    /** Parses one order-entry line into an unsequenced command. */
    public static Command parse(String line) {
        String[] t = line.trim().split("\\s+");
        String verb = t[0].toUpperCase(Locale.ROOT);
        try {
            return switch (verb) {
                case "NEW" -> parseNew(t);
                case "CANCEL" -> {
                    need(t, 2, "CANCEL <orderId>");
                    yield CancelOrder.request(Long.parseLong(t[1]));
                }
                case "MODIFY" -> {
                    need(t, 4, "MODIFY <orderId> <newPrice> <newQty>");
                    yield ModifyOrder.request(Long.parseLong(t[1]), Prices.parse(t[2]), Long.parseLong(t[3]));
                }
                default -> throw new ProtocolException("unknown command: " + t[0]);
            };
        } catch (NumberFormatException e) {
            throw new ProtocolException("bad number in: " + line.trim());
        } catch (ProtocolException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new ProtocolException(e.getMessage());
        }
    }

    private static NewOrder parseNew(String[] t) {
        need(t, 7, "NEW <clientId> <SYMBOL> BUY|SELL <TYPE> <price|-> <qty> [TIF] [stop=<price>]");
        String clientId = t[1];
        String symbol = t[2].toUpperCase(Locale.ROOT);
        Side side = parseEnum(Side.class, t[3], "side");
        OrderType type = parseEnum(OrderType.class, t[4], "order type");
        long price = t[5].equals("-") ? 0 : Prices.parse(t[5]);
        long qty = Long.parseLong(t[6]);
        TimeInForce tif = type == OrderType.MARKET ? TimeInForce.IOC : TimeInForce.GTC;
        long trigger = 0;
        for (int i = 7; i < t.length; i++) {
            String opt = t[i];
            if (opt.toLowerCase(Locale.ROOT).startsWith("stop=")) {
                trigger = Prices.parse(opt.substring(5));
            } else {
                tif = parseEnum(TimeInForce.class, opt, "time in force");
            }
        }
        return NewOrder.request(clientId, symbol, side, type, tif, price, trigger, qty);
    }

    private static void need(String[] t, int n, String usage) {
        if (t.length < n) {
            throw new ProtocolException("usage: " + usage);
        }
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String text, String what) {
        try {
            return Enum.valueOf(type, text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("bad " + what + ": " + text);
        }
    }
}
