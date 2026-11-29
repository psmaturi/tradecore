package com.tradecore.journal;

import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.OrderType;
import com.tradecore.engine.model.Side;
import com.tradecore.engine.model.TimeInForce;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Binary record format, one record per sequenced command:
 * <pre>
 *   int   bodyLength
 *   body: byte type | long seq | long timestamp | fields...
 *   int   CRC32(body)
 * </pre>
 * The CRC lets recovery detect a record torn by a crash in the middle of a write.
 */
final class JournalCodec {

    static final byte NEW = 1;
    static final byte CANCEL = 2;
    static final byte MODIFY = 3;

    static final int MAX_BODY = 4096;

    private static final Side[] SIDES = Side.values();
    private static final OrderType[] TYPES = OrderType.values();
    private static final TimeInForce[] TIFS = TimeInForce.values();

    private JournalCodec() {
    }

    /** Writes the body of {@code c} into {@code buf} (position advanced). */
    static void encodeBody(Command c, ByteBuffer buf) {
        switch (c) {
            case NewOrder n -> {
                buf.put(NEW).putLong(n.seq()).putLong(n.timestamp());
                buf.putLong(n.orderId());
                putString(buf, n.clientOrderId());
                putString(buf, n.symbol());
                buf.put((byte) n.side().ordinal()).put((byte) n.type().ordinal()).put((byte) n.tif().ordinal());
                buf.putLong(n.price()).putLong(n.triggerPrice()).putLong(n.qty());
            }
            case CancelOrder x -> {
                buf.put(CANCEL).putLong(x.seq()).putLong(x.timestamp());
                putString(buf, x.symbol());
                buf.putLong(x.orderId());
            }
            case ModifyOrder x -> {
                buf.put(MODIFY).putLong(x.seq()).putLong(x.timestamp());
                putString(buf, x.symbol());
                buf.putLong(x.orderId()).putLong(x.newPrice()).putLong(x.newQty());
            }
        }
    }

    static Command decodeBody(ByteBuffer buf) {
        byte type = buf.get();
        long seq = buf.getLong();
        long ts = buf.getLong();
        return switch (type) {
            case NEW -> {
                long orderId = buf.getLong();
                String cid = getString(buf);
                String symbol = getString(buf);
                Side side = SIDES[buf.get()];
                OrderType orderType = TYPES[buf.get()];
                TimeInForce tif = TIFS[buf.get()];
                yield new NewOrder(seq, ts, orderId, cid, symbol, side, orderType, tif,
                        buf.getLong(), buf.getLong(), buf.getLong());
            }
            case CANCEL -> {
                String symbol = getString(buf);
                yield new CancelOrder(seq, ts, symbol, buf.getLong());
            }
            case MODIFY -> {
                String symbol = getString(buf);
                yield new ModifyOrder(seq, ts, symbol, buf.getLong(), buf.getLong(), buf.getLong());
            }
            default -> throw new IllegalStateException("unknown record type " + type);
        };
    }

    private static void putString(ByteBuffer buf, String s) {
        if (s == null) {
            buf.putShort((short) -1);
            return;
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 255) {
            throw new IllegalArgumentException("string too long for journal: " + s.length());
        }
        buf.putShort((short) bytes.length).put(bytes);
    }

    private static String getString(ByteBuffer buf) {
        short len = buf.getShort();
        if (len < 0) {
            return null;
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
