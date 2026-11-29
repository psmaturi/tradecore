# Benchmark results

All numbers were measured on one Windows 11 machine, so
expect ±20% between runs:

> Intel64 Family 6 Model 170, 18 logical cores, Windows 11, Java 24.0.2,
> heap 2–4 GB, G1 unless stated. `System.nanoTime()` ticks every ~100 ns on this machine,
> so the smallest latency figures are only accurate to ±100 ns.

Latency is always reported as percentiles (HdrHistogram), never as an average.
How to rerun each table is at the bottom.

## 1. Order book: heap (v0, v1) vs sorted levels (v2)

The same recorded order flow is replayed into each book. Commands per second
(median of 5 runs):

| Scenario | Live orders | v0 heap, O(n) cancel | v1 heap, lazy cancel | v2 TreeMap + linked lists |
|---|---:|---:|---:|---:|
| no FOK (isolates cancel cost) | 1,000 | 3,917,252 | 3,948,854 | 4,920,618 |
| no FOK (isolates cancel cost) | 10,000 | 2,479,753 | 2,827,463 | 5,009,418 |
| no FOK (isolates cancel cost) | 50,000 | 1,215,732 | 1,847,990 | **4,344,058** |
| full mix (incl. FOK) | 1,000 | 3,493,877 | 3,293,103 | 6,134,198 |
| full mix (incl. FOK) | 10,000 | 1,196,859 | 642,404 | 5,594,703 |
| full mix (incl. FOK) | 50,000 | 171,474 | 125,970 | **4,233,880** |
| full mix + market data (top-5 depth per command) | 1,000 | 72,452 | 58,475 | 3,498,975 |
| full mix + market data (top-5 depth per command) | 10,000 | 3,585 | 2,976 | **2,893,087** |

What this shows:
- **Cancels:** lazy deletion beats the O(n) heap search (1.2M → 1.8M/s at 50k
  orders), but v2's O(1) unlink is 3.6× faster than v0.
- **The bigger cost is everything that is not "pop the best order"**. A heap is
  not sorted, so an FOK availability check or a top-5 depth snapshot must scan
  every order. Lazy deletion makes that worse, because dead entries are still
  scanned. v2 answers both by walking the first few price levels.
- **JMH** (`EngineJmhBenchmark`, 100k-command batches, 4 × 2 s iterations)
  shows the same ranking:

  | Book | Depth | ops/s (JMH) |
  |---|---:|---:|
  | TREE | 1,000 | 3,594,330 ± 1,918,275 |
  | TREE | 10,000 | 2,602,142 ± 4,950,072 |
  | HEAP | 1,000 | 1,682,726 ± 222,715 |
  | HEAP | 10,000 | 372,928 ± 50,399 |

  The TREE error bars are wide because every invocation pre-loads a fresh book
  (garbage collected inside the measurement); the custom harness above is the
  more stable number.

## 2. Matching core, one thread

v2 book, ~10,000 resting orders, full order mix, 2,000,000 commands:

- Throughput: **5,433,541 commands/s**

| Measurement | p50 | p90 | p99 | p99.9 | p99.99 | max |
|---|---:|---:|---:|---:|---:|---:|
| per-command latency | 200 ns | 400 ns | 900 ns | 4,103 ns | 38.6 us | 2.1 ms |

The max is a GC pause; see section 5.

## 3. Full pipeline: submit() → sequencer → shard queue → engine thread

4 symbols, 2 shards, busy-spinning engine threads, a recorded flow with ~20k
live orders.

**Maximum throughput (unpaced):**

| Queue | Producer threads | Commands/s |
|---|---:|---:|
| Lock-free SPSC ring | 1 | 3,125,007 |
| Lock-free SPSC ring | 4 | 3,168,556 |
| ArrayBlockingQueue | 1 | 2,316,394 |
| ArrayBlockingQueue | 4 | 1,849,099 |

**Latency at a fixed offered rate.** It is measured from each command's
*intended* send time, so a stalled producer is not hidden (no coordinated
omission). G1:

| Measurement | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|
| ring @ 100,000/s | 2.3 us | 619.5 us | 7.6 ms | 10.9 ms |
| ring @ 500,000/s | 1.1 us | 501.5 us | 4.5 ms | 8.4 ms |
| ring @ 1,000,000/s | 1.8 us | 123.3 ms | 138.5 ms | 140.8 ms |
| ArrayBlockingQueue @ 100,000/s | 1.9 us | 124.4 us | 464.1 us | 1.9 ms |
| ArrayBlockingQueue @ 500,000/s | 1.8 us | 279.0 us | 2.3 ms | 3.7 ms |
| ArrayBlockingQueue @ 1,000,000/s | 1.5 us | 822.3 us | 9.6 ms | 11.1 ms |

Same run with ZGC (`-XX:+UseZGC`):

| Measurement | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|
| ring @ 100,000/s | 2.3 us | 162.3 us | 4.8 ms | 8.1 ms |
| ring @ 500,000/s | 1.9 us | 169.2 us | 691.2 us | 2.0 ms |
| ring @ 1,000,000/s | 1.8 us | 4.8 ms | 10.0 ms | 13.9 ms |
| ArrayBlockingQueue @ 1,000,000/s | 24.8 ms | 63.2 ms | 68.8 ms | 69.1 ms |

With ZGC, maximum throughput falls to 2.2M/s (ring) and 1.5M/s (blocking
queue), so at 1M/s the blocking queue is close to saturation and its queue
grows.

Honest reading: the ring wins on throughput. On tail latency, the G1 runs are
dominated by GC pauses (the G1 log shows pauses up to 353 ms, mostly while the
benchmark itself holds millions of pre-recorded commands). The tail-latency
comparison between queues is therefore within the GC noise on this machine.

## 4. Journal: write-ahead log cost

`submit()` with the journal on, 1 producer, ring queue:

| Journal | Durability | Commands/s | What a crash can lose |
|---|---|---:|---|
| none | - | 3,484,387 | everything (no recovery) |
| FileChannel.write | OS cache | 385,468 | process crash: nothing; power loss: unsynced data |
| FileChannel.write | fsync every 2 ms | 269,625 | process crash: nothing; power loss: last ~2 ms |
| FileChannel.write | fsync every command | 816 | nothing |
| **memory-mapped** | OS cache | **2,488,098** | process crash: nothing; power loss: unsynced data |
| **memory-mapped** | fsync every 2 ms | **2,407,344** | process crash: nothing; power loss: last ~2 ms |
| memory-mapped | fsync every command | 483 | nothing |

The server default is memory-mapped with a 2 ms batched fsync. Both journal
kinds survive `kill -9`, which is tested with a real killed child JVM in
`JournalTest`.

## 5. Optimizations: before → after

Each was measured on its own, with everything else unchanged.

| # | Change | Metric | Before | After |
|---|---|---|---:|---:|
| 1 | Heap book → TreeMap levels + FIFO linked lists + id index | commands/s, 50k orders, full mix | 125,970 | **4,233,880** (33.6×) |
| 2 | Heap cancel: O(n) remove → lazy deletion | commands/s, 50k orders, no FOK | 1,215,732 | 1,847,990 (1.5×) |
| 3 | Sequencer order index: grow forever → forget finished orders | pipeline p99 @ 500k/s (ring, G1) | 173.3 ms | **0.50 ms** |
| 4 | Journal: `write()` per command → memory-mapped file | commands/s with journal (OS cache) | 385,468 | **2,488,098** (6.5×) |
| 5 | Shard queue: ArrayBlockingQueue → lock-free SPSC ring | max commands/s, 4 producers | 1,849,099 | 3,168,556 (1.7×) |
| 6 | GC: G1 → ZGC | pipeline p99 @ 1M/s (ring) | 123.3 ms | 4.8 ms |
| 6 | GC: G1 → ZGC (the cost) | max commands/s (ring, 1 producer) | 3,125,007 | 2,197,227 (−30%) |
| - | Prices as `long` paise, ids as `long` | built in from the start (no `double`/`BigDecimal` in the hot path) | | |

Rows 3 and 4 were real problems that the benchmarks exposed:
- **Row 3:** the sequencer kept an `orderId → symbol` map for routing cancels and
  never removed entries. It leaked memory, and every resize of a map with
  millions of entries stalled all producers for tens of milliseconds. The map
  now only holds live orders: the sequencer listens for fills, cancels and
  rejects.
- **Row 4:** one system call per journaled command capped the whole exchange
  at about 385k commands/s.

## 6. Locks vs single-threaded shards

Many threads trading the same 4 symbols (2,000,000 commands, best of 3 runs):

| Design | Threads | Commands/s | p50 | p99 | p99.9 | Matched out of sequence |
|---|---:|---:|---:|---:|---:|---:|
| One global lock | 1 | 2,433,917 | 300 ns | 1,200 ns | 3,201 ns | 0 |
| One global lock | 2 | 744,413 | 800 ns | 35.9 us | 112.1 us | 0 |
| One global lock | 4 | 988,472 | 600 ns | 63.7 us | 234.6 us | 0 |
| One global lock | 8 | 898,865 | 600 ns | 159.6 us | 1,219.6 us | 0 |
| One lock per symbol | 1 | 2,055,010 | 300 ns | 1,400 ns | 4,603 ns | 0 |
| One lock per symbol | 2 | 868,536 | 900 ns | 18.3 us | 81.0 us | **63,324** |
| One lock per symbol | 4 | 772,699 | 1,600 ns | 48.6 us | 93.3 us | **206,016** |
| One lock per symbol | 8 | 826,366 | 1,700 ns | 103.8 us | 163.2 us | **280,450** |
| Sharded (this design) | 1 | 2,459,900 | 7.8 us | 2.4 ms | 3.8 ms | 0 |
| Sharded (this design) | 2 | 1,791,565 | 5.8 us | 9.9 ms | 10.5 ms | 0 |
| Sharded (this design) | 4 | 1,305,412 | 90.6 us | 39.6 ms | 95.9 ms | 0 |
| Sharded (this design) | 8 | 1,520,485 | 19.6 us | 17.3 ms | 18.5 ms | 0 |

- **Adding threads to a lock makes it slower**, not faster: the lock hand-off
  costs more than the matching work it protects.
- **Finer-grained locks break correctness.** A thread takes sequence number N,
  but another thread with N+1 can win the symbol lock first. Hundreds of
  thousands of commands were matched out of order, which is unfair, and replay
  would not reproduce the run.
- **The sharded design keeps the highest throughput under contention and never
  reorders.** In this unpaced test its latency is queueing delay (producers
  send faster than the engine can match). At a paced 500k/s the same pipeline
  has a p50 of ~1–2 us (section 3).

## How to reproduce

```bash
mvn -B package
java -Xms2g -Xmx2g -cp target/tradecore.jar com.tradecore.bench.BookComparison          # section 1
java -cp target/tradecore.jar org.openjdk.jmh.Main EngineJmhBenchmark                    # section 1 (JMH)
java -Xms2g -Xmx2g -cp target/tradecore.jar com.tradecore.bench.LatencyBenchmark engine  # section 2
java -Xms4g -Xmx4g -cp target/tradecore.jar com.tradecore.bench.LatencyBenchmark sharded # section 3 (add -XX:+UseZGC)
java -Xms4g -Xmx4g -cp target/tradecore.jar com.tradecore.bench.LatencyBenchmark journal # section 4
java -Xms4g -Xmx4g -cp target/tradecore.jar com.tradecore.bench.LockComparison           # section 6
```
