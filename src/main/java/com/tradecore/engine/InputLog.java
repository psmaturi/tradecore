package com.tradecore.engine;

import com.tradecore.engine.command.Command;

/**
 * Receives every sequenced command, in sequence order, before the engine
 * processes it. The journal (write-ahead log) implements this.
 */
@FunctionalInterface
public interface InputLog {

    void append(Command sequenced);
}
