package com.tradecore.engine.command;

/**
 * Every input to the engine is a command (Command pattern), so it can be
 * sequenced, journaled and replayed. {@code seq} and {@code timestamp} are
 * stamped by the {@link com.tradecore.engine.Sequencer}.
 */
public sealed interface Command permits NewOrder, CancelOrder, ModifyOrder {

    long seq();

    long timestamp();

    /** Symbol the command is routed to; may be null if it is not known. */
    String symbol();
}
