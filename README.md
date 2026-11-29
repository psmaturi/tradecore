# TradeCore: a low-latency order matching engine

Every stock exchange has a **matching engine** at its core. Buyers and sellers
send orders like *"buy 100 TCS at ₹3,500"*. The engine keeps the waiting
orders in an **order book** and, whenever a buy price meets a sell price,
creates a **trade**: fairly, in the right order, in microseconds.

TradeCore is such an engine in Java. It uses price-time priority and supports
limit, market, IOC, FOK, stop and stop-limit orders, plus cancel and modify.
It is sharded across threads with a lock-free hand-off, journals every input
for deterministic crash recovery, and serves many clients over TCP.

**On one Windows PC:** 5.4M commands/s on one matching thread (p50 200 ns,
p99 900 ns), and 2.4M commands/s end to end with a memory-mapped write-ahead
journal. It has been checked against a reference engine on 1,000,000 random
orders and recovers exactly after `kill -9`.

## Live dashboard

```bash
mvn -B package -DskipTests
java -jar target/tradecore.jar demo        # engine + dashboard + trading bots, opens http://localhost:8080
```

![TradeCore dashboard: order book ladder, price candles, market depth, order ticket and trades](docs/images/dashboard.png)

- **Order book ladder:** sell orders above the dark line, buy orders below, with
  bars sized by shares. A row flashes when it trades, and clicking a price puts
  it in the order form.
- **Price chart:** one candle per second for the last two minutes, with a
  hover crosshair showing open, high, low, close and volume.
- **Market depth:** total shares available at each price or better, on both sides.
- **Place an order:** limit or market orders, with "until cancelled", "fill now,
  cancel rest" or "all now or nothing". They go through the same TCP gateway,
  validation and risk checks as any client. Your orders show live fills and a
  Cancel button.
- **Live engine stats:** orders/s, trades/s, matching latency p99, orders processed.

Buys are blue and sells are orange everywhere: the usual green/red is the pair
most colorblind people can't tell apart. The page is plain HTML, CSS and JS
with no build step. It is served by the engine itself and updated ten times a
second over Server-Sent Events. Restart the demo and the book comes back from
the journal.

## Worked example

The book for one stock:

```
      BIDS                        ASKS
 100.00  300  [B1:200, B2:100]    100.50  150  [S1:150]
  99.50  500  [B3:500]            101.00  400  [S2:100, S3:300]
```

A new order **BUY 400 @ 101.00** walks the ask side:

```
$ java -cp target/tradecore.jar com.tradecore.cli.Main examples/worked-example.txt
> NEW X1 TCS BUY LIMIT 101.00 400
ACK id=1007 cid=X1 TCS
PARTIAL_FILL id=1007 trade=1 price=100.50 qty=150 remaining=250
FILL id=1004 trade=1 price=100.50 qty=150 remaining=0
PARTIAL_FILL id=1007 trade=2 price=101.00 qty=100 remaining=150
FILL id=1005 trade=2 price=101.00 qty=100 remaining=0
FILL id=1007 trade=3 price=101.00 qty=150 remaining=0
PARTIAL_FILL id=1006 trade=3 price=101.00 qty=150 remaining=150
```

Trades happen at the **resting** order's price, and S2 fills before S3 because
it arrived first.

## Architecture

```
 clients ─TCP─► Gateway (NIO) ─► Sequencer + Journal ─┬─► ring ─► engine thread 0 (TCS, RELIANCE)
                                  (seq no., WAL first) └─► ring ─► engine thread 1 (INFY, HDFC)
                                                                      │
                          execution reports / market data / trade log ◄┘
```

- **Order book:** `TreeMap` of price levels, each a FIFO doubly linked list,
  plus a `HashMap` from order id to node. Cancel is O(1), and matching one
  order is O(1).
- **One thread per shard, no locks while matching.** Symbols are sharded across
  threads. The only lock is a short one in the sequencer.
- **Deterministic:** the same input sequence gives the same trades and the same
  book. So journaling the *input* is enough to rebuild the state after a crash.

Details and trade-offs: [docs/design.md](docs/design.md).

### Data structures and complexity

| Operation | How | Time |
|---|---|---|
| best bid / ask | `TreeMap.firstEntry()` | O(log P) |
| add order | append to the tail of its price level | O(log P) |
| match against one resting order | head of the best level | O(1) |
| cancel | hash lookup + unlink from the list | O(1) |
| reduce quantity (keeps priority) | in place | O(1) |
| top-5 depth | walk the first 5 levels | O(5) |

P is the number of price levels, not the number of orders.

## Order types and rules

| | |
|---|---|
| Limit | trades at its price or better; the rest waits in the book |
| Market | takes the best available prices; the rest is cancelled, never rests |
| IOC | fills what it can now, cancels the rest |
| FOK | all or nothing; checked **before** touching the book |
| Stop / stop-limit | becomes a market / limit order when the last price crosses its trigger; cascades are handled with a queue |
| Modify | lower quantity at the same price **keeps** queue position; a price change or more quantity goes to the **back** of the queue |
| Rejects | bad quantity, off-tick or missing price, bad trigger, unknown symbol or order, duplicate client id, quantity limit, price outside ±10% of the last trade |

Prices are `long` paise (₹100.50 → `10050`), never `double`.

## Performance

Full tables, the method, and how to reproduce them:
[docs/benchmarks/results.md](docs/benchmarks/results.md).
Machine: Intel CPU with 18 logical cores, Windows 11, Java 24.

| What | Result |
|---|---|
| Matching core, 1 thread, ~10k resting orders | **5,433,541 commands/s**, p50 200 ns, p99 900 ns, p99.9 4.1 µs |
| Full pipeline (sequencer → ring → 2 engine threads) | 3.1M commands/s max; at a paced 500k/s: p50 1.1 µs, p99 0.5 ms |
| With the memory-mapped journal (fsync every 2 ms) | 2,407,344 commands/s |

### Optimizations: before → after

| Change | Metric | Before | After |
|---|---|---:|---:|
| Heap book → TreeMap levels + linked lists + id index | commands/s, 50k orders | 125,970 | **4,233,880** |
| Sequencer index that never shrank → only live orders | p99 at 500k/s | 173 ms | **0.5 ms** |
| Journal `write()` per command → memory-mapped file | commands/s | 385,468 | **2,488,098** |
| `ArrayBlockingQueue` → lock-free SPSC ring | commands/s, 4 producers | 1,849,099 | 3,168,556 |
| G1 → ZGC | p99 at 1M/s / max throughput | 123 ms / 3.1M | 4.8 ms / 2.2M |

**Why not multi-threaded matching with locks?** Measured: one global lock drops
from 2.4M to ~0.9M commands/s as threads are added. Per-symbol locks matched up
to **280,450 commands out of sequence order**, which is unfair and not
replayable. The sharded design kept 1.3–1.8M commands/s with zero reordering.

## Correctness

119 tests:
- **Scenarios:** 30 scenarios, each run against all three book implementations.
- **Reference model:** a slow, obviously correct engine produces identical
  events and books on **1,000,000 random orders** (369k trades, 36k stop
  triggers).
- **Property-based (jqwik):** the book is never crossed, quantity is conserved,
  price-time order holds and level totals match, after every command.
- **Concurrency:** 8 threads submitting at once give exactly the same result as
  a single-threaded replay.
- **Crash recovery:** a child JVM under load is killed with `kill -9`
  (`destroyForcibly`), and the replayed journal must equal a clean run of the
  same input.
- **End to end:** real TCP clients.

## Run it

Requires Java 21+ and Maven.

```bash
mvn -B package                                                    # build + all tests

# Interactive CLI (or pass a file of commands)
java -jar target/tradecore.jar
java -jar target/tradecore.jar examples/worked-example.txt

# Exchange server (TCP, journal in data/), then bots against it
java -cp target/tradecore.jar com.tradecore.server.EngineServer --port=9000
java -cp target/tradecore.jar com.tradecore.bots.BotMain --port=9000 --traders=4 --makers=1 --seconds=30

# Crash demo: kill the server (kill -9 / Task Manager), start it again:
#   RECOVERED 81,426 commands from data/journal.bin in 230 ms ... checksum=4e24f99aa7421806

# Benchmarks
java -Xms2g -Xmx2g -cp target/tradecore.jar com.tradecore.bench.BookComparison
java -Xms4g -Xmx4g -cp target/tradecore.jar com.tradecore.bench.LatencyBenchmark all
java -cp target/tradecore.jar org.openjdk.jmh.Main EngineJmhBenchmark

# Docker
docker compose up --build        # engine + bots
```

### Protocol (text over TCP, one command per line)

```
NEW <clientId> <SYMBOL> BUY|SELL LIMIT|MARKET|STOP|STOP_LIMIT <price|-> <qty> [GTC|IOC|FOK] [stop=<price>]
CANCEL <orderId>
MODIFY <orderId> <newPrice> <newQty>
SUBSCRIBE <SYMBOL>   BOOK <SYMBOL>   PING
```

Replies: `ACK`, `REJECT reason=…`, `FILL` / `PARTIAL_FILL`, `CANCELLED`,
`MODIFIED`, `TRIGGERED`. Market data: `TICKER`, `TRADE`, `BOOK`. A client only
receives reports for its own orders and can only cancel or modify its own orders.

## Project layout

```
src/main/java/com/tradecore/
  engine/        matcher, sequencer, sharded engine, stop book, checksum
    model/ command/ book/ risk/ concurrent/
  journal/       write-ahead log, reader, recovery, kill -9 test child
  gateway/       NIO TCP server, text protocol
  web/           dashboard server (Server-Sent Events); page in src/main/resources/web/
  marketdata/ store/ bots/ server/ cli/ bench/
src/test/java/   scenario, reference-model, property, concurrency, recovery, gateway tests
docs/            design.md, benchmarks/
```

## Future work

- Snapshots, so recovery doesn't replay from the beginning
- Primary–backup replication from the same journal
- Object pooling and primitive collections to cut GC tail latency
- Binary protocol (SBE/FIX) and UDP multicast market data
- Iceberg orders, self-trade prevention, opening/closing auctions
- Login and per-user accounts for the dashboard (today all browser tabs share one session)
