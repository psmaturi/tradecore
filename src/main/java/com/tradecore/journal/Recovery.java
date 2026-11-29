package com.tradecore.journal;

import com.tradecore.engine.MatchingEngine;
import com.tradecore.engine.Sequencer;
import com.tradecore.engine.ShardedEngine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Crash recovery = replay the journal into an empty engine. The engine is
 * deterministic (same input sequence, same output and same book), so the
 * recorded input is all that is needed to rebuild the exact state.
 * <p>
 * Downstream consumers see replayed events again; they de-duplicate by
 * sequence number.
 */
public final class Recovery {

    private Recovery() {
    }

    /** Single-threaded engine. Moves {@code sequencer} past the last recovered command. */
    public static JournalReader.Result recover(Path journal, MatchingEngine engine, Sequencer sequencer)
            throws IOException {
        return JournalReader.read(journal, c -> {
            sequencer.observe(c);
            engine.onCommand(c);
        }, true);
    }

    /** Sharded engine: replays through the shards and waits until they are done. */
    public static JournalReader.Result recover(Path journal, ShardedEngine engine) throws IOException {
        JournalReader.Result result = JournalReader.read(journal, engine::replay, true);
        try {
            engine.awaitIdle(10, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
            throw new IOException("replay did not finish", e);
        }
        return result;
    }
}
