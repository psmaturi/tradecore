package com.tradecore.journal;

import com.tradecore.engine.command.Command;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/** Reads a journal back, stopping at the first incomplete or corrupt record. */
public final class JournalReader {

    /**
     * @param records     valid records read
     * @param validBytes  length of the valid prefix of the file
     * @param fileBytes   file length before any repair
     * @param lastSeq     sequence number of the last valid record (0 if none)
     */
    public record Result(long records, long validBytes, long fileBytes, long lastSeq) {
        public boolean hadTornTail() {
            return validBytes < fileBytes;
        }
    }

    private JournalReader() {
    }

    /** Offset just after the last valid record (writers append from here, never after a torn or zero tail). */
    public static long validEnd(Path file) throws IOException {
        return read(file, c -> { }, false).validBytes();
    }

    /**
     * Feeds every valid record to {@code consumer}, in order. If {@code repair}
     * is true, a torn tail (left by a crash mid-write) is cut off so new
     * records can be appended after the valid prefix.
     */
    public static Result read(Path file, Consumer<Command> consumer, boolean repair) throws IOException {
        if (!Files.exists(file)) {
            return new Result(0, 0, 0, 0);
        }
        long fileBytes = Files.size(file);
        long valid = 0;
        long records = 0;
        long lastSeq = 0;
        byte[] body = new byte[JournalCodec.MAX_BODY];
        CRC32 crc = new CRC32();

        try (InputStream in = Files.newInputStream(file);
             DataInputStream data = new DataInputStream(new BufferedInputStream(in, 1 << 16))) {
            while (true) {
                int length;
                try {
                    length = data.readInt();
                } catch (EOFException e) {
                    break;                                         // clean end
                }
                if (length <= 0 || length > JournalCodec.MAX_BODY) {
                    break;                                         // garbage
                }
                int expectedCrc;
                try {
                    data.readFully(body, 0, length);
                    expectedCrc = data.readInt();
                } catch (EOFException e) {
                    break;                                         // torn record
                }
                crc.reset();
                crc.update(body, 0, length);
                if ((int) crc.getValue() != expectedCrc) {
                    break;                                         // corrupt record
                }
                Command c = JournalCodec.decodeBody(ByteBuffer.wrap(body, 0, length));
                consumer.accept(c);
                lastSeq = c.seq();
                records++;
                valid += 4L + length + 4L;
            }
        }

        if (repair && valid < fileBytes) {
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
                ch.truncate(valid);
                ch.force(true);
            } catch (IOException e) {
                // Windows: the file is still mapped in this process. Harmless, because
                // writers always resume at validEnd(), never at the file size.
            }
        }
        return new Result(records, valid, fileBytes, lastSeq);
    }
}
