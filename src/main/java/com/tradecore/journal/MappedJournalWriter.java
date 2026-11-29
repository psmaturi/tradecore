package com.tradecore.journal;

import com.tradecore.engine.InputLog;
import com.tradecore.engine.command.Command;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Memory-mapped journal: an append is a memory copy, with no system call.
 * <p>
 * Dirty pages of a mapped file belong to the operating system, so a record is
 * safe the moment it is written to the mapping, even if the process is killed
 * the next instant. Power-loss safety still needs {@code force()} (fsync),
 * with the same {@link JournalWriter.Durability} trade-off as {@link JournalWriter}.
 * <p>
 * The file grows in fixed-size regions, so after a crash it ends with zeros;
 * {@link JournalReader} stops at the first zero length and recovery truncates
 * the file back to its valid end. Same record format as {@link JournalWriter}.
 * Not thread-safe: called under the sequencer lock.
 */
public final class MappedJournalWriter implements Journal {

    private static final long REGION = 64L << 20;      // 64 MiB per mapping

    private final FileChannel channel;
    private final JournalWriter.Durability durability;
    private final CRC32 crc = new CRC32();
    private final byte[] scratch = new byte[JournalCodec.MAX_BODY + 8];
    private final java.nio.ByteBuffer encode = java.nio.ByteBuffer.wrap(scratch);
    private final ScheduledExecutorService flusher;

    private volatile MappedByteBuffer region;
    private long regionStart;
    private long position;                            // absolute file offset of the next record
    private long records;

    public MappedJournalWriter(Path file, JournalWriter.Durability durability) {
        try {
            position = JournalReader.validEnd(file);  // never trust the size: a mapped file ends in zeros
            channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            mapRegion(position);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open journal " + file, e);
        }
        this.durability = durability;
        if (durability == JournalWriter.Durability.FSYNC_BATCH) {
            flusher = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "journal-msync");
                t.setDaemon(true);
                return t;
            });
            flusher.scheduleWithFixedDelay(() -> {
                MappedByteBuffer r = region;
                if (r != null) r.force();
            }, 2, 2, TimeUnit.MILLISECONDS);
        } else {
            flusher = null;
        }
    }

    private void mapRegion(long start) throws IOException {
        if (region != null) {
            region.force();
        }
        regionStart = start;
        region = channel.map(FileChannel.MapMode.READ_WRITE, start, REGION);
    }

    @Override
    public void append(Command sequenced) {
        encode.clear();
        encode.position(4);
        JournalCodec.encodeBody(sequenced, encode);
        int bodyLength = encode.position() - 4;
        crc.reset();
        crc.update(scratch, 4, bodyLength);
        encode.putInt((int) crc.getValue());
        encode.putInt(0, bodyLength);
        int recordLength = encode.position();

        try {
            if (position + recordLength > regionStart + REGION) {
                mapRegion(position);
            }
            // Body and CRC first, length last: a record only becomes visible to
            // the reader once its length is in place.
            int offset = (int) (position - regionStart);
            region.put(offset + 4, scratch, 4, recordLength - 4);
            region.putInt(offset, bodyLength);
            if (durability == JournalWriter.Durability.FSYNC_EVERY) {
                region.force(offset, recordLength);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("journal map failed", e);
        }
        position += recordLength;
        records++;
    }

    public long records() {
        return records;
    }

    /** Flushes and trims the zero-filled tail so the file ends at the last record. */
    @Override
    public void close() throws IOException {
        if (flusher != null) {
            flusher.shutdownNow();
        }
        if (region != null) {
            region.force();
            region = null;                            // unmapped when collected
        }
        if (channel.isOpen()) {
            try {
                channel.truncate(position);
            } catch (IOException ignored) {
                // Windows refuses to truncate a file that is still mapped; recovery trims it instead.
            }
            channel.force(true);
            channel.close();
        }
    }
}
