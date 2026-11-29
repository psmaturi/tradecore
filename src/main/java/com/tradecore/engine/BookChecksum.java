package com.tradecore.engine;

import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Side;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * A 64-bit fingerprint of engine state: every resting and pending-stop order
 * (id, side, price, remaining, in priority order) plus last price and volume.
 * Two engines fed the same commands must give the same checksum; used by the
 * replay and crash-recovery tests.
 */
public final class BookChecksum {

    private BookChecksum() {
    }

    public static long of(MatchingEngine engine) {
        return of(engine.matchers());
    }

    public static long of(Collection<SymbolMatcher> matchers) {
        long h = 0xcbf29ce484222325L;
        List<SymbolMatcher> sorted = matchers.stream().sorted(Comparator.comparing(SymbolMatcher::symbol)).toList();
        for (SymbolMatcher m : sorted) {
            h = mix(h, m.symbol().hashCode());
            h = mix(h, m.lastTradePrice());
            h = mix(h, m.volume());
            for (Side side : Side.values()) {
                for (Order o : m.book().orders(side)) {
                    h = mixOrder(h, o);
                }
            }
            for (Order o : m.stopOrders()) {
                h = mixOrder(h, o);
            }
        }
        return h;
    }

    private static long mixOrder(long h, Order o) {
        h = mix(h, o.id());
        h = mix(h, o.side().ordinal());
        h = mix(h, o.price());
        h = mix(h, o.remaining());
        return mix(h, o.triggerPrice());
    }

    private static long mix(long h, long v) {
        h ^= v;
        h *= 0x100000001b3L;
        return h ^ (h >>> 29);
    }
}
