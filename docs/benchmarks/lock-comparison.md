Machine: Intel64 Family 6 Model 170 Stepping 4, GenuineIntel, 18 logical cores, Windows 11 10.0, Java 24.0.2, heap 4096 MB, GC G1 Young Generation/G1 Concurrent GC/G1 Old Generation

2,000,000 commands, 4 symbols, best of 3 runs.

| Design | Threads | Commands/s | p50 | p99 | p99.9 | Matched out of sequence |
|---|---:|---:|---:|---:|---:|---:|
| GLOBAL_LOCK | 1 | 2,433,917 | 300 ns | 1,200 ns | 3,201 ns | 0 |
| GLOBAL_LOCK | 2 | 744,413 | 800 ns | 35.9 us | 112.1 us | 0 |
| GLOBAL_LOCK | 4 | 988,472 | 600 ns | 63.7 us | 234.6 us | 0 |
| GLOBAL_LOCK | 8 | 898,865 | 600 ns | 159.6 us | 1,219.6 us | 0 |
| SYMBOL_LOCKS | 1 | 2,055,010 | 300 ns | 1,400 ns | 4,603 ns | 0 |
| SYMBOL_LOCKS | 2 | 868,536 | 900 ns | 18.3 us | 81.0 us | 63,324 |
| SYMBOL_LOCKS | 4 | 772,699 | 1,600 ns | 48.6 us | 93.3 us | 206,016 |
| SYMBOL_LOCKS | 8 | 826,366 | 1,700 ns | 103.8 us | 163.2 us | 280,450 |
| SHARDED | 1 | 2,459,900 | 7,803 ns | 2,400.3 us | 3,788.8 us | 0 |
| SHARDED | 2 | 1,791,565 | 5,803 ns | 9,912.3 us | 10.5 ms | 0 |
| SHARDED | 4 | 1,305,412 | 90.6 us | 39.6 ms | 95.9 ms | 0 |
| SHARDED | 8 | 1,520,485 | 19.6 us | 17.3 ms | 18.5 ms | 0 |
