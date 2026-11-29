package com.tradecore.journal;

import com.tradecore.engine.InputLog;
import com.tradecore.engine.command.Command;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Append-only write-ahead log of sequenced input commands.
 * <p>
 * Every {@link #append} hands the record to the OS with one {@code write()}
 * call, so it survives the process dying (kill -9). Surviving a power cut
 * needs {@code fsync}, which is the durability vs latency trade-off:
 * <ul>
 *   <li>{@link Durability#OS_CACHE}: no fsync. Safe against process crashes only.</li>
 *   <li>{@link Durability#FSYNC_BATCH}: fsync every few ms in the background;
 *       a power cut can lose at most that window.</li>
 *   <li>{@link Durability#FSYNC_EVERY}: fsync on every command. Safest, slowest.</li>
 * </ul>
 * Not thread-safe: the sequencer calls it while holding its lock.
 */
public final class JournalWriter implements Journal {

    public enum Durability { OS_CACHE, FSYNC_BATCH, FSYNC_EVERY }

    private final FileChannel channel;
    private final Durability durability;
    private final ByteBuffer buf = ByteBuffer.allocateDirect(JournalCodec.MAX_BODY + 8);
    private final CRC32 crc = new CRC32();
    private final byte[] crcScratch = new byte[JournalCodec.MAX_BODY];
    private final ScheduledExecutorService flusher;
    private long records;

    public JournalWriter(Path file, Durability durability) {
        this(file, durability, 2);
    }

    public JournalWriter(Path file, Durability durability, long batchMillis) {
        try {
            long validEnd = JournalReader.validEnd(file);
            this.channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            channel.position(validEnd);                     // append after the last valid record
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open journal " + file, e);
        }
        this.durability = durability;
        if (durability == Durability.FSYNC_BATCH) {
            flusher = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "journal-fsync");
                t.setDaemon(true);
                return t;
            });
            flusher.scheduleWithFixedDelay(this::forceQuietly, batchMillis, batchMillis, TimeUnit.MILLISECONDS);
        } else {
            flusher = null;
        }
    }

    @Override
    public void append(Command sequenced) {
        buf.clear();
        buf.position(4);                                     // room for the length
        JournalCodec.encodeBody(sequenced, buf);
        int bodyLength = buf.position() - 4;

        // CRC over the body bytes
        ByteBuffer body = buf.duplicate();
        body.position(4).limit(4 + bodyLength);
        body.get(crcScratch, 0, bodyLength);
        crc.reset();
        crc.update(crcScratch, 0, bodyLength);

        buf.putInt((int) crc.getValue());
        buf.putInt(0, bodyLength);
        buf.flip();
        try {
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            if (durability == Durability.FSYNC_EVERY) {
                channel.force(false);
            }
        } catch (IOException e) {
            // The command must not be processed if it could not be journaled.
            throw new UncheckedIOException("journal write failed", e);
        }
        records++;
    }

    public long records() {
        return records;
    }

    public void force() throws IOException {
        channel.force(false);
    }

    private void forceQuietly() {
        try {
            if (channel.isOpen()) channel.force(false);
        } catch (IOException ignored) {
            // the next append will surface a persistent failure
        }
    }

    @Override
    public void close() throws IOException {
        if (flusher != null) {
            flusher.shutdownNow();
        }
        if (channel.isOpen()) {
            channel.force(false);
            channel.close();
        }
    }
}
