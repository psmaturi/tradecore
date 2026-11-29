# TradeCore design

## 1. What it is

A matching engine: it holds buy and sell orders in an order book and matches
them by **price-time priority**. The better price trades first; at the same
price, the earlier order trades first. A trade always happens at the price of
the order that was waiting in the book.

## 2. Architecture

```
 clients / bots ──TCP──► GatewayServer (NIO, 1 selector thread)
                            │  parse line, ownership check
                            ▼
                     ShardedEngine.submit()          ← one short lock
                       Sequencer: seq no., order id, timestamp
                       Journal.append()              ← write-ahead, BEFORE matching
                       route by symbol
                     ┌──────┴───────┐
              SPSC ring 0      SPSC ring 1           ← lock-free hand-off
                     ▼              ▼
             engine thread 0   engine thread 1       ← no locks inside
             TCS, RELIANCE     INFY, HDFC
                     │              │
                     └──── EngineListener ────► execution reports (to the owning session)
                                               market data (TICKER / depth / TRADE)
                                               trade store, sequencer clean-up
```

| Package | Role |
|---|---|
| `engine.model` | `Order`, `Trade`, `Side`, `OrderType`, `TimeInForce`, `Prices` (long paise) |
| `engine.command` | `NewOrder`, `CancelOrder`, `ModifyOrder`: sealed `Command` records (Command pattern) |
| `engine.book` | `OrderBook` interface; `TreeOrderBook` (v2), `HeapOrderBook` (v0/v1), `PriceLevel` |
| `engine.risk` | `Validator`: Chain of Responsibility (quantity, tick and price fields, max quantity, price band) |
| `engine` | `SymbolMatcher` (the matching algorithm), `MatchingEngine`, `Sequencer`, `ShardedEngine`, `StopBook` |
| `engine.concurrent` | `SpscRingBuffer`, `IdleStrategy` |
| `journal` | binary WAL (`JournalWriter`, `MappedJournalWriter`), `JournalReader`, `Recovery` |
| `gateway` | `GatewayServer` (TCP), `TextProtocol`, report formatting |
| `marketdata`, `store` | market data snapshots/ticker, trade log |
| `bots`, `bench`, `server`, `cli` | load bots, benchmarks, server main, interactive CLI |

## 3. Core data structures

```
TreeOrderBook (one per symbol)
 ├── bids   : TreeMap<Long price, PriceLevel>  high → low
 ├── asks   : TreeMap<Long price, PriceLevel>  low → high
 └── orders : HashMap<Long id, Order>          cancel / modify lookup

PriceLevel:  price, totalQty, count, FIFO doubly linked list  head ⇄ o1 ⇄ o2 ⇄ tail
Order:       id, side, price, qty, remaining, priority ... + prev / next / level links
```

| Operation | How | Cost |
|---|---|---|
| best bid / ask | `firstEntry()` | O(log P) |
| add order | find or create the level, append to its tail | O(log P) |
| match one resting order | head of the best level | O(1) per fill |
| cancel | hash lookup + unlink from the level's list | O(1), + O(log P) if the level empties |
| reduce quantity | in place, keeps queue position | O(1) |
| top-N depth, FOK check | walk the first levels | O(N) levels |

P = number of distinct price levels (tens to hundreds), not the number of orders.

**Why not a heap?** v1 used two priority queues. Matching is fine, but a heap
cannot remove an arbitrary element (cancel is O(n), or lazy deletion leaves
dead entries behind). Worse, it is not sorted, so depth and FOK checks scan
every order. The v0 → v1 → v2 numbers are in `benchmarks/results.md` §1. All
three books stay in the code behind one interface; every scenario test and the
reference-model test run against all of them.

**Prices are `long` paise**, never `double` (0.1 + 0.2 ≠ 0.3). They are
validated against the tick size (₹0.05). Time priority is a per-book insertion
counter, not a clock.

## 4. Matching rules

- **Limit:** trades while the opposite best price is acceptable; the rest rests in the book.
- **Market:** takes whatever is there; the rest is cancelled (`NO_LIQUIDITY`). Never rests.
- **IOC:** the rest is cancelled. **FOK:** first checks that the full quantity is
  available at acceptable prices; if not, it is cancelled *without touching the book*.
- **Stop / stop-limit:** waits in a separate `StopBook` sorted by trigger. A buy
  stop fires when the last price is ≥ its trigger; a sell stop when it is ≤.
  Fired stops go into a **queue**, not recursion, so a cascade (stop → trade →
  more stops) is processed iteratively in trigger-then-arrival order. A stop
  that is already past its trigger when it arrives fires immediately.
- **Modify:** same price and a lower quantity → reduced in place, keeps its
  queue position. A price change or a higher quantity → removed and re-entered
  as a new aggressor at the back of the queue (it can trade immediately). This
  is the rule real exchanges use. A pending stop cannot be modified (cancel it
  and send a new one).
- **Validation and risk** (rejects with a reason): quantity ≤ 0, price missing,
  extra or off-tick, invalid trigger, unknown symbol, unknown order, duplicate
  live client id, quantity above the per-symbol maximum, price outside ±10% of
  the last traded price (circuit-limit style).

## 5. Threading model

Matching for one symbol must happen in one exact order, so it runs on **one
thread with no locks**. Locks would serialize it anyway and add hand-off cost;
`benchmarks/results.md` §6 measures this. Scaling comes from **sharding by
symbol**: symbols never interact, so each engine thread owns its symbols
outright.

The only serialization point is `ShardedEngine.submit()`. Under one short lock
it sequences, journals and enqueues. Because enqueueing happens under that
lock, each shard ring has exactly one producer at a time, which is what makes a
single-producer/single-consumer ring safe. The ring publishes with a release
store of `tail` and reads with an acquire load. Each side caches the other's
counter, so the two cores rarely touch the same cache line.

Listeners run on the shard threads. Shared listeners (`MarketDataPublisher`,
`TradeStore`, `GatewayServer`, `Sequencer`) are thread-safe.

## 6. Durability and recovery

**The engine is deterministic: the same input sequence gives the same output and
the same book.** So the journal stores only the *input*, already sequenced,
written before the engine sees it. Recovery replays it into an empty engine.

- Record: `int length | type, seq, timestamp, fields | CRC32`. The CRC detects a
  record torn by a crash; replay stops at the first bad record and the file is
  truncated back to its valid end.
- Two writers: `FileChannel.write` per command, or **memory-mapped** (the
  default). Mapped pages belong to the OS, so they survive `kill -9` without a
  system call per command. The mmap writer puts the length last, so a record is
  only visible once complete.
- Durability modes: `OS_CACHE` (process-crash safe), `FSYNC_BATCH` (also
  loses at most ~2 ms on power loss), `FSYNC_EVERY` (nothing lost, ~500
  commands/s).
- Proven by `JournalTest.killDashNineThenRecover`: a child JVM runs the engine
  under load and is force-killed mid-write. The test checks that the journal is
  an exact prefix of the input and that the recovered state equals a clean
  engine fed that prefix. It runs for both journal kinds.
- Downstream consumers see replayed events again after a restart and
  de-duplicate by sequence number.
- Not built (Layer 3): snapshots, so restart time grows with the journal
  (81k commands replay in ~250 ms).

## 7. Testing

| Kind | Where | What |
|---|---|---|
| Scenarios | `MatchingScenariosTest` | 30 scenarios × 3 books: the guide's worked example, partial fills, FIFO, sweeps, market/IOC/FOK, cancel, modify priority rules, every reject, stops and cascades, depth |
| Reference model | `ReferenceModelTest` | slow, obviously-correct list-based engine; identical events and book on **1,000,000** random commands (`-Dreference.commands=1000000`; 369k trades, 36k stop triggers) |
| Properties (jqwik) | `InvariantPropertiesTest` | after every command: book never crossed, quantity conserved, no duplicates, price-time order, level totals = sum of orders; heap and tree books give identical events |
| Concurrency | `ShardedEngineTest`, `SpscRingBufferTest` | 8 threads × 25k commands: nothing lost or duplicated, per-shard sequence order, multi-threaded result = single-threaded replay; 10M elements through the ring in order |
| Recovery | `JournalTest` | codec round trip, torn tail, bit flip caught by CRC, sharded restart, **real kill -9** |
| End to end | `GatewayIntegrationTest` | real sockets: owner-only reports, ownership enforcement, market data, 6 clients × 3k orders, journal replay = live state |

## 8. Trade-offs and limits

- One sequencer lock: simple and fair, but it caps total throughput at one
  core's worth of sequencing plus journaling. Beyond that you would partition
  the sequencer by shard, giving up a single global order.
- Text protocol: easy to debug, not the fastest. A binary protocol (SBE/FIX) would be next.
- No cancel-on-disconnect, no self-trade prevention, no iceberg orders, no
  snapshots: these are Layer 3 in the guide.
- Allocation in the hot path (orders, trades, envelopes) is why GC shows up in
  the tails. Object pooling and primitive maps are the next optimizations.
