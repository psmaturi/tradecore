package com.tradecore.bots;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** Minimal blocking client for the gateway: send lines, get every received line on a reader thread. */
public final class TradingClient implements Closeable {

    private final Socket socket;
    private final BufferedWriter out;
    private final Thread reader;
    private volatile boolean closed;

    public TradingClient(String host, int port, Consumer<String> onLine) throws IOException {
        socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII), 1 << 16);
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        reader = new Thread(() -> {
            try {
                String line;
                while ((line = in.readLine()) != null) {
                    onLine.accept(line);
                }
            } catch (IOException e) {
                if (!closed) System.err.println("client read: " + e.getMessage());
            }
        }, "client-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** Buffers a line; call {@link #flush()} to send (or use {@link #sendNow}). */
    public synchronized void send(String line) throws IOException {
        out.write(line);
        out.write('\n');
    }

    public synchronized void flush() throws IOException {
        out.flush();
    }

    public synchronized void sendNow(String line) throws IOException {
        send(line);
        out.flush();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        socket.close();
    }
}
