# Order book comparison

Commands per second (median of 5 runs, after 2 warm-up runs), 200,000 timed commands per run, single thread.

Machine: Intel64 Family 6 Model 170 Stepping 4, GenuineIntel, 18 logical cores, Windows 11 10.0, Java 24.0.2, heap 2048 MB, GC G1 Young Generation/G1 Concurrent GC/G1 Old Generation

| Scenario | Live orders | v0 heap, O(n) cancel | v1 heap, lazy cancel | v2 TreeMap + linked lists |
|---|---:|---:|---:|---:|
| full mix (incl. FOK) | 1,000 | 3,493,877 | 3,293,103 | 6,134,198 |
| full mix (incl. FOK) | 10,000 | 1,196,859 | 642,404 | 5,594,703 |
| full mix (incl. FOK) | 50,000 | 171,474 | 125,970 | 4,233,880 |
| no FOK (isolates cancel cost) | 1,000 | 3,917,252 | 3,948,854 | 4,920,618 |
| no FOK (isolates cancel cost) | 10,000 | 2,479,753 | 2,827,463 | 5,009,418 |
| no FOK (isolates cancel cost) | 50,000 | 1,215,732 | 1,847,990 | 4,344,058 |
| full mix + market data (top-5 depth per command) | 1,000 | 72,452 | 58,475 | 3,498,975 |
| full mix + market data (top-5 depth per command) | 10,000 | 3,585 | 2,976 | 2,893,087 |
