package com.tradecore.gateway;

import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TextProtocolTest {

    @Test
    void parsesLimitOrder() {
        NewOrder n = (NewOrder) TextProtocol.parse("NEW c1 tcs BUY LIMIT 3500.00 100 GTC");
        assertEquals("c1", n.clientOrderId());
        assertEquals("TCS", n.symbol());
        assertEquals(Side.BUY, n.side());
        assertEquals(OrderType.LIMIT, n.type());
        assertEquals(350_000, n.price());
        assertEquals(100, n.qty());
        assertEquals(TimeInForce.GTC, n.tif());
    }

    @Test
    void marketOrderDefaultsToIoc() {
        NewOrder n = (NewOrder) TextProtocol.parse("NEW m1 TCS SELL MARKET - 40");
        assertEquals(0, n.price());
        assertEquals(TimeInForce.IOC, n.tif());
    }

    @Test
    void parsesStopLimitWithTrigger() {
        NewOrder n = (NewOrder) TextProtocol.parse("new s1 TCS buy stop_limit 3560.00 50 GTC stop=3550.00");
        assertEquals(OrderType.STOP_LIMIT, n.type());
        assertEquals(356_000, n.price());
        assertEquals(355_000, n.triggerPrice());
    }

    @Test
    void parsesCancelAndModify() {
        assertEquals(1001, ((CancelOrder) TextProtocol.parse("CANCEL 1001")).orderId());
        ModifyOrder m = (ModifyOrder) TextProtocol.parse("MODIFY 1001 3499.95 60");
        assertEquals(349_995, m.newPrice());
        assertEquals(60, m.newQty());
    }

    @Test
    void badInputGivesProtocolException() {
        assertThrows(TextProtocol.ProtocolException.class, () -> TextProtocol.parse("NEW c1 TCS BUY"));
        assertThrows(TextProtocol.ProtocolException.class, () -> TextProtocol.parse("NEW c1 TCS HOLD LIMIT 1 1"));
        assertThrows(TextProtocol.ProtocolException.class, () -> TextProtocol.parse("NEW c1 TCS BUY LIMIT 1.001 1"));
        assertThrows(TextProtocol.ProtocolException.class, () -> TextProtocol.parse("CANCEL abc"));
        assertThrows(TextProtocol.ProtocolException.class, () -> TextProtocol.parse("FOO"));
    }

    @Test
    void pricesRoundTripWithoutFloatingPoint() {
        assertEquals(10_050, Prices.parse("100.50"));
        assertEquals(30, Prices.parse("0.1") + Prices.parse("0.2"));
        assertEquals("0.30", Prices.format(Prices.parse("0.1") + Prices.parse("0.2")));
        assertEquals("3500.05", Prices.format(350_005));
        assertEquals("-1.50", Prices.format(-150));
    }
}
