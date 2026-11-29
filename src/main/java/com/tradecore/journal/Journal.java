package com.tradecore.journal;

import com.tradecore.engine.InputLog;

import java.io.Closeable;
import java.nio.file.Path;

/** A write-ahead journal of sequenced commands. */
public interface Journal extends InputLog, Closeable {

    enum Kind {
        /** FileChannel.write() per command: one system call each. */
        WRITE,
        /** Memory-mapped file: a memory copy per command, no system call. */
        MMAP
    }

    static Journal open(Path file, Kind kind, JournalWriter.Durability durability) {
        return kind == Kind.MMAP ? new MappedJournalWriter(file, durability) : new JournalWriter(file, durability);
    }
}
