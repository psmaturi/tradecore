package com.tradecore.store;

import com.tradecore.engine.EngineListener;
import com.tradecore.engine.model.Order;
import com.tradecore.engine.model.Prices;
import com.tradecore.engine.model.Trade;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Trade log: keeps trades in memory and optionally appends them to a CSV file
 * (tradeId, symbol, buy order, sell order, price, qty, seq, timestamp).
 * Thread-safe, so several engine shards can share one store.
 */
public final class TradeStore implements EngineListener, Closeable {

    public static final String CSV_HEADER = "symbol,tradeId,buyOrderId,sellOrderId,price,qty,aggressor,seq,timestamp";

    private final List<Trade> trades = new ArrayList<>();
    private final BufferedWriter csv;
    private final boolean keepInMemory;

    public TradeStore() {
        this.csv = null;
        this.keepInMemory = true;
    }

    public TradeStore(Path csvFile, boolean keepInMemory) {
        try {
            boolean fresh = !Files.exists(csvFile) || Files.size(csvFile) == 0;
            this.csv = Files.newBufferedWriter(csvFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (fresh) {
                csv.write(CSV_HEADER);
                csv.newLine();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.keepInMemory = keepInMemory;
    }

    @Override
    public synchronized void onTrade(Trade t, Order aggressor, Order resting) {
        if (keepInMemory) {
            trades.add(t);
        }
        if (csv != null) {
            try {
                csv.write(t.symbol() + "," + t.tradeId() + "," + t.buyOrderId() + "," + t.sellOrderId() + ","
                        + Prices.format(t.price()) + "," + t.qty() + "," + t.aggressorSide() + ","
                        + t.seq() + "," + t.timestamp());
                csv.newLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public synchronized List<Trade> trades() {
        return List.copyOf(trades);
    }

    public synchronized List<Trade> trades(String symbol) {
        return trades.stream().filter(t -> t.symbol().equals(symbol)).toList();
    }

    public synchronized void flush() throws IOException {
        if (csv != null) csv.flush();
    }

    @Override
    public synchronized void close() throws IOException {
        if (csv != null) csv.close();
    }
}
