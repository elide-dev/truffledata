# HTTP head measurements, 2026-12-28

Apple M5 Max, macOS 26.6.2 arm64. Rust 1.101.0-beta.4 (0377038f9),
thin LTO, one codegen unit. GraalVM CE 25.7.0-dev+2.1, Native Image
`-O2`, no PGO. [Harness](../../http/).

The resumable batch parser led the tested request baselines on all 15
request inputs in both static runs. Two field pairs fit inline. Longer lists
use heap storage. The intact short response and the nine-byte DATA prefix
were inconclusive. This is insufficient evidence for replacing a production
transport or claiming an overall HTTP/2 win.

Each entry below is the median time in nanoseconds for a head or prefix.
The comparison uses the lowest median among the other variants for that
case in that run. Paired speedups are medians of the 24 within-round ratios.
A suffix gives the number of new bytes exposed on each call. A suffix
equal to the wire length means the head was available in one call.

| Case | Run 1 | Comparator | Ratio | Run 2 | Comparator | Ratio |
|---|---:|---:|---:|---:|---:|---:|
| cookie-32 | 617.54 | inc25 6093.06 | 9.86× | 620.93 | inc25 6092.12 | 9.85× |
| cookie-4145 | 91.66 | inc25 113.37 | 1.24× | 91.81 | inc25 115.16 | 1.25× |
| cookie-8 | 2388.82 | inc25 23764.81 | 10.00× | 2356.07 | inc25 23821.45 | 10.03× |
| get-32 | 28.88 | incremental 42.43 | 1.47× | 29.47 | incremental 42.75 | 1.45× |
| get-60 | 27.70 | httparse 36.08 | 1.31× | 27.52 | httparse 34.96 | 1.28× |
| get-8 | 59.62 | inc25 83.73 | 1.40× | 59.03 | inc25 82.83 | 1.41× |
| headers-1817 | 447.04 | inc25 717.81 | 1.61× | 442.23 | inc25 748.85 | 1.68× |
| headers-32 | 878.29 | inc25 1030.44 | 1.17× | 918.49 | inc25 1035.81 | 1.12× |
| headers-8 | 1652.76 | inc25 2082.49 | 1.25× | 1634.44 | inc25 2054.97 | 1.26× |
| large-1821 | 446.55 | httparse 1034.02 | 2.32× | 451.70 | httparse 1030.14 | 2.28× |
| large-32 | 886.76 | httparse 24904.21 | 27.96× | 893.11 | httparse 24602.21 | 27.52× |
| large-8 | 1759.03 | httparse 97886.72 | 56.08× | 1741.88 | httparse 96076.81 | 55.07× |
| post-212 | 80.53 | inc25 116.55 | 1.45× | 81.28 | inc25 120.82 | 1.49× |
| post-32 | 128.08 | inc25 145.43 | 1.14× | 130.74 | inc25 146.41 | 1.12× |
| post-8 | 223.33 | inc25 290.62 | 1.29× | 223.22 | inc25 288.12 | 1.29× |
| response-106 | 58.36 | httparse 59.05 | 1.00× | 56.72 | httparse 58.37 | 1.03× |
| response-32 | 72.20 | httparse 127.63 | 1.76× | 71.35 | httparse 125.92 | 1.76× |
| response-8 | 111.13 | httparse 321.01 | 2.84× | 112.12 | httparse 325.45 | 2.90× |
| data-9 | 4.00 | h2 4.06 | 1.01× | 4.09 | h2 4.12 | 1.01× |

`rust.csv` measures native producer loops. `static.csv` and
`static-repeat.csv` measure separate process launches with one statically
linked C call per replay, including all its fragments. The Rust path
checks the decoded values before timing. All CSV files are headerless
(case, round, variant, ns). The response comparison has just one
alternative, which reparses prefixes. The large ratios on fragmented
responses mainly show the cost of rescanning. Network I/O, input
accumulation, Java snapshots, guest calls, HPACK, protocol policy,
allocator instrumentation and end-to-end RPC timings are outside this
measurement. A separate exploratory dynamic FFM probe took roughly
4 microseconds even for a nine-byte prefix. It used a dynamically selected
method handle and a different prototype. Do not project static timings
onto that path.
