package com.tradecore.engine;

import com.tradecore.engine.book.BookType;
import com.tradecore.engine.command.CancelOrder;
import com.tradecore.engine.command.Command;
import com.tradecore.engine.command.ModifyOrder;
import com.tradecore.engine.command.NewOrder;
import com.tradecore.engine.model.RejectReason;
import com.tradecore.engine.model.SymbolConfig;
import com.tradecore.engine.risk.Validator;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Single entry point: {@link #onCommand(Command)}. Owns one {@link SymbolMatcher}
 * per symbol. Not thread-safe on purpose; it is driven by exactly one thread
 * (see {@link ShardedEngine} for running several in parallel).
 */
public final class MatchingEngine {

    private final Map<String, SymbolMatcher> matchers = new LinkedHashMap<>();
    private final Listeners listeners = new Listeners();

    public MatchingEngine(BookType bookType, Collection<SymbolConfig> symbols) {
        this(bookType, symbols, Validator.standard());
    }

    public MatchingEngine(BookType bookType, Collection<SymbolConfig> symbols, Validator validator) {
        for (SymbolConfig config : symbols) {
            matchers.put(config.symbol(),
                    new SymbolMatcher(config, bookType.create(config.symbol()), validator, listeners));
        }
    }

    public MatchingEngine addListener(EngineListener listener) {
        listeners.add(listener);
        return this;
    }

    public void onCommand(Command command) {
        SymbolMatcher matcher = command.symbol() == null ? null : matchers.get(command.symbol());
        if (matcher == null) {
            listeners.onRejected(command,
                    command instanceof NewOrder ? RejectReason.UNKNOWN_SYMBOL : RejectReason.UNKNOWN_ORDER);
            return;
        }
        switch (command) {
            case NewOrder c -> matcher.onNew(c);
            case CancelOrder c -> matcher.onCancel(c);
            case ModifyOrder c -> matcher.onModify(c);
        }
    }

    public SymbolMatcher matcher(String symbol) {
        return matchers.get(symbol);
    }

    public Set<String> symbols() {
        return Collections.unmodifiableSet(matchers.keySet());
    }

    public Collection<SymbolMatcher> matchers() {
        return Collections.unmodifiableCollection(matchers.values());
    }
}
