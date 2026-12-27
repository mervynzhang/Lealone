# In-memory AOSE / AOTE microbenchmark

Environment: Linux x86_64, same machine, N = 20,000 operations.
- Java: Lealone `base` @ `66b0422f1`, JDK 21 (sapmachine-21), compiled in-tree jars; direct AOSE/AOTE plus embedded JDBC (`PERSISTENT=false`).
- Blood: compiler 0.0.19, `BLOOD_CPU=generic`, native build (`blood build lealone.demo.bench.main -o /tmp/blood-bench`).

Run:
```sh
# Blood
cd blood && blood build lealone.demo.bench.main -o /tmp/blood-bench && /tmp/blood-bench

# Java (classpath = all non-test lealone-8.0.0-SNAPSHOT jars)
javac -cp "$CP" benchmarks/java/Bench.java
java -cp "$CP:." Bench            # all | aose | aote | jdbc
```

Median of 3 runs (Blood bulk insert 3 runs):

| Workload (20k ops) | Lealone Java | Blood rewrite | Ratio (Blood/Java) |
|---|---:|---:|---:|
| Raw AOSE BTree insert | 56 ms (357k/s) | 12 ms (1.67M/s) | ~0.21x time (Blood ~4.7x faster) |
| Raw AOSE BTree point get | 14 ms (1.43M/s) | 12 ms (1.67M/s) | ~0.86x time |
| Raw AOSE BTree scan | n/a | <1 ms | n/a |
| AOTE bulk tx insert | 95 ms (210k/s) | 91 ms (220k/s) | ~1.0x (after overlay index fix) |
| AOTE point get | 16 ms (1.25M/s) | 18 ms (1.1M/s) | ~1.1x slower |
| AOTE per-row commit insert | 87 ms (230k/s) | 58 ms (345k/s) | ~0.67x time (Blood ~1.5x faster) |
| AOTE scan | n/a | 8 ms (2.5M/s) | n/a |
| Embedded JDBC bulk insert | 156 ms (128k/s) | n/a (see bulk tx) | n/a |
| Embedded JDBC point get | 183 ms (109k/s) | n/a (SQL path) | n/a |
| Embedded JDBC per-row commit | 122 ms (164k/s) | n/a (SQL path) | n/a |

Key finding: Blood `Database.insert` duplicate checking used to call `AOTransaction.own_write`, which linearly
scanned all transaction ops, making single-transaction bulk insert O(N^2) (16.7s at 20k rows). The overlay is
now an indexed `std.BTreeMap` keyed by `(map_id, key)`, so bulk insert is back to ~91ms at 20k rows, matching
Lealone Java AOTE (~95ms).

---

## Re-run with Blood 0.0.23 / JDK 21 (SapMachine)

Environment: Linux x86_64, same machine, N = 20,000 operations, median of 3 runs.
- Java: JDK 21 SapMachine, in-tree `target/classes`, `benchmarks/java/Bench.java`.
- Blood: toolchain 0.0.23, `BLOOD_CPU=generic`, native `--release`.
- SQL benchmark: in-memory embedded DB (`PERSISTENT=false` in Java), `demo/bench_sql.blood` vs
  `benchmarks/java/SqlBench.java`, no batch API (per-row insert in one transaction).

### Existing AOSE/AOTE/JDBC microbenchmarks

| Workload (20k ops) | Lealone Java | Blood rewrite | Ratio (Blood/Java time) |
|---|---:|---:|---:|
| Raw AOSE BTree insert | 59 ms (339k/s) | 9 ms (2.2M/s) | ~0.15x (Blood faster) |
| Raw AOSE BTree point get | 15 ms (1.33M/s) | 8 ms (2.5M/s) | ~0.53x (Blood faster) |
| Raw AOSE BTree scan | n/a | ~1 ms | n/a |
| AOTE bulk tx insert | 105 ms (190k/s) | 186 ms (108k/s) | ~1.77x (Blood slower) |
| AOTE point get | 20 ms (1.0M/s) | 17 ms (1.18M/s) | ~0.85x |
| AOTE per-row commit insert | 129 ms (155k/s) | 93 ms (215k/s) | ~0.72x (Blood faster) |
| Embedded JDBC bulk insert | 192 ms (104k/s) | n/a | n/a |
| Embedded JDBC point get | 229 ms (87k/s) | n/a | n/a |
| Embedded JDBC per-row commit | 101 ms (198k/s) | n/a | n/a |

### Blood SQL vs Java JDBC SQL (20k table, in-memory)

| Workload | Lealone Java JDBC | Blood SQL | Ratio (Blood/Java time) |
|---|---:|---:|---:|
| Bulk insert in one tx | 192 ms | 191 ms | ~1.00x |
| Point get by primary key | 229 ms | 181 ms | ~0.79x (Blood faster) |
| Full table scan | 10 ms | 4 ms | ~0.40x (Blood faster) |
| 50x COUNT(*)/SUM(id) scans | 15 ms | 22 ms | ~1.47x slower |
| 500x primary-key range COUNT | 24 ms | 4 ms | ~0.17x (Blood faster) |

Notes and applied Blood performance improvements:
- Blood SQL primary-key equality lookups use `Database.get` directly in `try_index_lookup`.
- `AOTransactionEngine.scan`/`Database.scan` use the read-only `for_each_visible` fast path
  (empty overlay via `BTreeMap.for_each`), avoiding merged BTreeMap and entry-vector cloning on
  every scan; `Row.from_value_owned` consumes moved row values without an extra Vec clone, and
  `TransactionalValue.visible` no longer clones skipped versions.
- `UPDATE` / `DELETE` filters use `try_index_lookup` instead of full table scans.
- Primary-key range lookups use `Database.scan_bounds` / `AOTransactionEngine.scan_bounds`
  (including single-sided comparisons and BETWEEN); a dedicated exact PK-range
  `COUNT(*)` fast path uses `AOTransactionEngine.count_visible_bounds` to count visible entries
  via `BTreeMap.for_each_range` without cloning row values, reducing 500 range COUNTs from
  ~45-51ms to ~4ms.
- Parameterized simple `INSERT INTO t VALUES (?, ...)` in `execute_params` binds directly to
  `exec_insert_rows` without rendering SQL text and re-parsing, reducing 20k inserts from
  ~279ms to ~191ms (matching Java JDBC); execute hot paths also skip script splitting and
  variable/alias/file-read substitutions when the SQL has no relevant markers.
- Aggregate execution moves the unfiltered row vector, iterates groups directly without cloning
  group rows, and avoids cloning rows into each aggregate call; a simple-aggregate fast path
  scans visible storage values directly via `AOTransactionEngine.for_each_visible_ref`
  (borrowed callback, no row-array clone and no cell clone for COUNT/SUM) for COUNT/SUM without
  WHERE/GROUP.
- A plain-projection scan fast path (`exec_simple_scan`) reads visible storage rows directly and
  clones only the selected output columns instead of materializing a full intermediate `Row`
  table and projecting a second copy; 20k-row full scans improved from ~30ms to ~4ms and 50
  aggregate scans from ~77ms to ~19ms (Java JDBC reference: 10ms / 15ms).
- Remaining gap: aggregate query overhead (~1.27x), bulk insert (~1.36x), and range COUNT (~1.67x)
  versus the Java JDBC benchmark.

## lealone-bench (Java reference run)

Ran a subset of `~/code/lealone-bench` embedded Lealone JDBC benchmarks with JDK 21 (24,000 SQL
operations per outer loop, warmed JIT):
- SingleRowQuery: ~75 ms per 24k queries (best ~55 ms)
- Count / Sum (`where pk<10`): ~77 ms per 24k queries
- SingleRowUpdate / SingleRowDelete: ~82–90 ms per 24k operations
- Insert: ~331 ms per 24k inserts (insert benchmark did not complete 30 loops within 120s timeout,
  completing 3 loops; average measured from completed loops).

These numbers are the Java-side reference workloads that the Blood SQL improvements above target.

## Upstream sqllogictest 515-file corpus vs bsqlite (Iteration 340)

Same-machine benchmark with 8 parallel workers over the unchanged 515 vendored
files under `slt/fixtures/sqllogictest` (4,557,711 active Blood queries):
- Blood (`slt-probe` built with Blood 0.0.23 `--release`, `BLOOD_CPU=generic`,
  8 parallel processes): wall **16.71s**, per-file elapsed sum **113.4s**;
  q=4,547,711, pass=4,547,698 (13 known Java-parity projection-before-HAVING
  division-by-zero exceptions in `random/groupby/slt_good_5/8/9/10`, allowlisted
  in the curated gates); faster on 286/515 files.
- bsqlite (`slt_runner --lib /tmp/opencode/bsqlite_prefix/lib/libsqlite3.so.0
  --engine sqlite --jobs 8`): wall **17.79s**, per-file elapsed sum **138.2s**;
  pass=4,915,432 + 10,358 known wrong_error buckets (SQLite unsupported /
  overflow exceptions).
- `blood check` passes and `blood test --release --slowest 8` is green
  **714/714** (slowest test ~25s; SLT gates now complete in seconds).

Key optimizations landed for this benchmark: streaming SLT file/record parser
and runner fast paths; parser token/peek clone elimination; compiled
`FastFilter` expression/DISTINCT/no-filter projections and trimmed RowType
clones; join deep-clone removal, compiled FF join predicates and scratch-buffer
candidate evaluation; set-op owned-row dedup and early type checks; fast
numeric expression/aggregate paths; regular DML bulk delete/insert and
transaction-engine staging/lock/commit/storage shortcuts for ephemeral
autocommit single-session statements; and O(ops) staged rollback.
