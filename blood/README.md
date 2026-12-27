# Lealone core in Blood (base branch rewrite)

Blood reimplementation of the Lealone core database modules, started from the
`base` branch (`66b0422f1`, the last pre-2026-12-20 baseline commit) and kept
deliberately close to Lealone's package/API shape.

Scope: core database plus initial Blood ports of `orm`, `http`, and `agent`
(JSON/ORM CRUD/query builders, HTTP request/response codecs + router/template/server engine,
CodeAgent configs + LLM JSON codecs + AgentExecutor protocol).

## Module mapping

| Java module | Blood package / namespace | Contents |
|---|---|---|
| `lealone-common` / `lealone-sci` (core types) | `common` / `lealone.common` | `Value` (`Null/Bool/Int/Real/Text/Bytes/Array`), `DbError`, `Config`, `DataBuffer`, `AsyncStatus`/`AsyncResult` |
| `lealone-aose` | `aose` / `lealone.aose` | `Chunk`/`ChunkManager`, `PageInfo`/`PageKind`, `BTreeMap`/`BTreeCursor`, `AOStorage` (named maps + chunk store) |
| `lealone-aote` | `aote` / `lealone.aote` | `IsolationLevel`, `TxStatus`, `TransactionalValue`/`TxVersion`, `TxOp`, `AOTransaction`, `AOTransactionMap`, `TransactionManager`, `RedoLog`, `LogSyncService`, `AOTransactionEngine` |
| `lealone-db` | `db` / `lealone.db` | `Column`/`RowType`/`Row`, `Table`, `Index` (primary/secondary keys), `Database`, `Session` |
| `lealone-sql` (H2/Lealone-style core) | `sql` / `lealone.sql` | Tokenizer, parser and executor: expressions/arithmetic/concat/CAST/scalar functions, comparisons/AND/OR/NOT/IS NULL/LIKE/IN/BETWEEN, DISTINCT, ORDER BY (column/alias/ordinal), LIMIT/OFFSET, aggregates + GROUP BY/HAVING + COUNT(DISTINCT) + GROUP_CONCAT/STRING_AGG/BOOL_AND/BOOL_OR/VAR_POP/VAR_SAMP/STDDEV_POP/STDDEV_SAMP/MEDIAN, INNER/LEFT/CROSS/comma JOINs with aliases/qualified refs, multi-row/column-list INSERT and INSERT ... SELECT, DEFAULT/NOT NULL/identity, table-level PRIMARY KEY, type parameters, CASE WHEN, UNION/UNION ALL/INTERSECT/EXCEPT, scalar/IN/EXISTS subqueries including correlated outer-row binding, derived tables, WITH / WITH RECURSIVE CTEs, FOREIGN KEY enforcement, MERGE upsert, SEQUENCE/NEXT VALUE FOR, `?` parameter binding (`execute_params`), INSERT ... ON CONFLICT / ON DUPLICATE KEY UPDATE, composite primary keys, window functions (ROW_NUMBER/RANK/DENSE_RANK + COUNT/SUM/MIN/MAX/AVG OVER with PG NULL ordering, aggregate expression args, MAX_MEMORY_ROWS guard, hidden-column plan dedup and resumable computation; unsupported frames/running aggregates/extra functions rejected), LOB/hex literals, LOB casts/functions (hex/unhex/to_blob/from_blob/rawtohex/hextoraw/stringtoutf8/utf8tostring/blob_concat/blob_substr/to_clob), INSERT value expressions, extended H2 scalar functions, AFTER triggers (NEW/OLD), PreparedStatement objects with transactional execute_batch, CREATE/REPLACE/DROP VIEW, enforced UNIQUE and CHECK constraints, CREATE/DROP TABLE/INDEX, ALTER TABLE ADD/DROP COLUMN / RENAME TO, SHOW TABLES / DESCRIBE, CREATE/DROP/EXECUTE SERVICE, SET TRANSACTION ISOLATION LEVEL (isolation matrix), row locks + SET LOCK_TIMEOUT, TRUNCATE TABLE, SET AUTOCOMMIT, SAVEPOINT / ROLLBACK TO / RELEASE, ALTER USER RENAME, session @variables, ROWNUM, EXPLAIN/EXPLAIN ANALYZE, JOIN USING, RIGHT/FULL/NATURAL JOIN, derived-table column aliases, tables without PRIMARY KEY (hidden rowid), VALUES derived tables, quoted identifiers/aliases, CREATE/DROP ALIAS scalar functions, FROM table functions (TABLE/TABLE_DISTINCT/getResultSet), CALL, named PREPARE/EXECUTE/DEALLOCATE plans, `_rowid_` pseudo-column, CREATE/DROP CONSTANT, CREATE/ALTER/DROP DATABASE metadata, transactional rollback for TABLE/ALIAS/VIEW/SEQUENCE/TRIGGER/INDEX/USER/ROLE/GRANT/SERVICE, information_schema metadata tables, SYSTEM_RANGE/GENERATE_SERIES, seq.NEXTVAL/CURRVAL, COMMENT ON metadata, CREATE/DROP DOMAIN/TYPE/DATATYPE user data types, UDT table columns with CHECK enforcement, EXPLAIN index/scan plans, CREATE/DROP AGGREGATE metadata, CHECKPOINT durability, transactional TRUNCATE, lock concurrency with real LOCK_TIMEOUT wait/timing and concurrent scheduler wake-on-commit, CREATE/DROP/START/STOP PLUGIN metadata, query statistics/PERFORMANCE_SCHEMA, ARRAY/LONG columns, client JdbcArray/CallableStatement helpers, real TCP Request.Batch prepared-statement batch frames with 500-row JDBC executeBatch, JdbcDriver/shared connection pool, client TraceSystem/lifecycle, real embedded JDBC connection owning Database+Session with CRUD/prepared batch/transactions, DiagnosticTimeout, JSR310 LocalDate/Time/DateTime, real secondary-index equality/range execution scans with full 60k/120k/200k index tests and TCP strings (full 10k/100k timed batch insert ratio and unicode/long-string roundtrip), FileUtils recursive delete, crash recovery scenarios + real child-process SIGKILL harness (txn, bulk, checkpoint, log-sync instant/periodic real background async WAL loop, LOB) with AOSE/WAL recovery layout inspection, scheduler config helpers (real libc available_processors default and test-config scheduler_count fixture validation), ORM codegen idempotence, concurrent tx/scheduler-yield regressions, all-model ORM properties, Lealone/Shell CLI options, FlatQuery dedupe/limit large-result tests, BTreeSet-backed index row-snapshot/dedupe ceiling (100000 keys) with 120k indexed scan verification, exact arbitrary-precision Value.Decimal/BigDecimal arithmetic and CAST/ROUND/div/scale semantics with Java Value.DECIMAL tag-6 native persistence and exact persistent reopen, CHAR(n) CAST space padding/truncation semantics, TestBase/UnitTestBase helpers, SourceCompiler in-process embedded-JVM compilation/classloading/reflection invocation (ToolProvider JavaCompiler through a custom in-memory ForwardingJavaFileManager source map with no .java files, buffered class output written to classDir, fresh URLClassLoader over classDir/SourceUrl classpath parsed by live JVM java.net.URL process-cached global refs/Jar indexing, packaged-class invocation by full name, public-member access without accessibility override while reporting non-public override failures, captured System.out, dynamically discovered/configurable libjvm without hardcoded JDK paths), SLT allowlist regex subset and timeout cancellation, statement lists, SHOW DATABASES/SCHEMAS, LIKE ESCAPE, three-valued predicate logic, parenthesized join chains, row-value ordering, DISTINCT/SELECTIVITY/FOR UPDATE, session/database SET options, join NULL semantics, EXPLAIN/ROWNUM/EXISTS coverage, SLT concurrent timeout, set-op type validation, ORM null filters, qualified column resolution, advanced SLT regex, JdbcBlob/JdbcClob and FILE_READ, DELETE TOP/LIMIT, extended SLT regex features (UTF-8 code-point matching/case folding, full JDK21-generated Unicode \p General_Category/script/block/binary/Java property tables and aliases, full multi-code-point Unicode case folding, and Script_Extensions tables with exhaustive code-point/boundary tests), SLT failure keys/baseline signatures/.test runner/report+CLI/hash+labels/allowlist/skipif+onlyif skipped_by/R %.3f rendering/curated SltTest gate with baseline rewrite, CREATE/ALTER/DROP SCHEMA metadata, concurrent scan guards (full 120k indexed ORDER BY scan with merge sort), concurrent checkpoint stress, explicit-transaction concurrent updates, ANALYZE/SELECTIVITY/SAMPLE_SIZE, fs FilePath/FileStorage/FilePathEncrypt, list/set/map collection types, ENUM types with dual ordinal/label Value semantics, deadlock wait-graph detection + real PoolTasks multithreaded scheduler contention tests, ORM collection/array properties, join_children, parents_with_children, save_cascade, delete_children, multi-table atomic cascades, many-to-many link/unlink/save-left/unlink-all, delete_all, agent streaming tool sessions + Chat/Responses multi-turn loopback streaming tool-provider sessions + LealoneAgent wrapper/CLI option/URL/prompt plan, HTTP cookie/session invalidation, WAR servlet mappings/error pages/context params/session timeout, filter mappings/listeners/load-on-startup/reload deployment lifecycle, servlet lazy init/destroy callbacks, filter-chain ordering, context attributes, hot redeploy versioning, ANY/ALL array comparisons, ROLE/membership/PUBLIC grants, CREATE/DROP USER + service/table/column/view GRANT/REVOKE (including ALL), SCRIPT TO/RUNSCRIPT FROM (encrypted too), BACKUP TO / INCREMENTAL diff + restore using Java-native AOSE db_0/db_N multi-page BTree NativeChunkFile layout with sequential chunk-id allocator/rotation, DEL tracking and direct native directory loading, BEGIN/COMMIT/ROLLBACK |
| `lealone-net` | `net` / `lealone.net` | `NetBuffer`, `TransferOutputStream`/`TransferInputStream`, `Request`/`Response` codecs, length-prefixed frames, linear `NetClient`/`NetServer`, `NetEventLoop` over `std.sys.Poll` |
| `lealone-server` (core spine) | `server` / `lealone.server` | `handle_request`, multi-scheduler mailboxes with affine sessions, async/timeout/backpressure APIs, round-robin/least-loaded selection, scheduled TCP connection/server loops |
| `lealone-client` (core spine) | `client` / `lealone.client` | `ConnectionInfo`, linear `ClientSession` (`open`/`execute`/`close`, pipelined `send_execute`/`recv_response`), async client scheduler mailbox, connection-pool slot selector |
| `lealone-orm` | `orm` / `lealone.orm` | `Property`/`ColumnKind`, `ModelTable` DDL generation, `OrmModel` fluid query builder/CRUD (insert/find/update/delete), `has_many`/`has_many_ordered`/`belongs_to`/`many_to_many` relations and `pair_join`, `where_in`, cascade/batch/update_cascade/delete_set_null/delete_where_eq transactions, `save`, `find_all`, JSON object/array helpers and model JSON encode/decode |
| `lealone-http` | `http` / `lealone.http` | HTTP/1.1 request parser and response encoder, URL decode, `HttpRouter` with method/path/`:param`/`*` matching, `RouteAction`, `render_template`, `HttpServerEngine` (`handle_request`/`handle_raw`), framed-net `serve_http_connection`/`serve_http_once`, `ServletContainer` cookie sessions and filters, compiled templates, static resources with ETag/cache/single/multi-range 206/416, chunked streaming responses, multipart binary/form parsing, WAR resource guard + multi-welcome web.xml descriptor + context deployment, gzip compression/precompressed static, CORS filter, configured container (`HttpContainerConfig`) and MultiContextContainer, raw loopback HTTP client/post |
| `lealone-agent` | `agent` / `lealone.agent` | `CodeAgentConfig` (DeepSeek/Doubao defaults), chat/responses request builders and response parsers, `AgentExecutor` prompt builders and response protocol (free text / SQL batch / tool calls) with SQL batch execution, loopback HTTP chat/responses provider calls and error handling, SSE streaming parsers/providers (chat + responses), tool-call parsing and builtin `ToolRegistry` and multi-step tool loops (chat/responses/streaming), stateful ChatSession/ResponsesSession including loopback turns |
| end-to-end checks | `demo` / `lealone.demo.tests` | Embedded SQL test + loopback `ClientSession` -> `server` -> `sql` -> `db` test |

## Faithful points kept

- **Async-capable shape:** `AOTransactionEngine` has per-scheduler
  `TransactionManager`s (`scheduler_count` from `Config`), `RedoLog` +
  `LogSyncService` (sync type, checkpoint, sync counter), `AsyncResult` shell.
  `server.scheduler_loop` runs N single-threaded scheduler mailboxes; each owns an
  affine `Session` and executes `ServerJob`s against `Shared<Mutex<Database>>`.
  `submit_sql_async` returns a reply `Channel` immediately; `query_stats` reports
  per-scheduler handled counts. Concurrent client tasks are covered by tests.
  Default scheduler count uses cgroup-aware `available_processors` (cgroup v2
  cpu.max/cpuset.cpus.effective and v1 cpu.cfs quota/cpuset.cpus) capped by
  libc online CPU count. Scheduler loops also run a periodic IndexRebuilder
  task (10ms idle/time tick advancing pending async index builds) with
  `index_rebuild_ticks` stats; non-scheduler `Database.create_index` builds
  indexes synchronously so SQL statements need no per-statement rebuild fallback.
- **MVCC transaction map:** version chains (`TxVersion`), read-your-own-writes
  overlay, commit timestamps, repeatable-read snapshots, read-committed latest
  committed view, rollback discards ops, duplicate validate-before-write
  atomicity for inserts + unique secondary indexes.
- **AOSE storage:** named maps persisted in Java AOSE db_N/t_N/i_N NativeChunkFile layout: SQL table rows use NativeRowLeafPage chunks, generic Value->Value maps use Java KeyValuePage/NodePage key/value Value serialization (incl. Java ENUM tag 25 ordinals), and Java-style typed Column.type_spec schema.meta metadata restores enum labels; ordered BTree map with cursor/range and real serialized leaf/node page+buff accounting with Java-style two-tier LRU release, dirty pinning, real wall-clock quick-release heuristics, directly embedded atomic MemoryManager/PageReference state with incremental accounting, CAS version/stale-state handling, SchedulerLock unbounded explicit FIFO owner wait-list registration/removal/wake-all/timeout/wait metrics, explicit shared global-manager pressure and concurrent GC stress (Java's implicit process-global MemoryManager singleton is represented by an explicitly shared BTreeGlobalMemoryManager, formally accepted as a Blood platform limitation by user decision because the user realm blocks mutable process-global storage), chunk allocator and page metadata shapes, native-only reopen that ignores legacy catalog/maps artifacts, Java-open/reopen parity fixtures, `AOStorage` map lifecycle.
- **DB layer:** table catalog, row type/columns, primary key map, unique
  secondary index map maintenance, transaction-backed CRUD, sessions with
  auto-commit/rollback, and a live catalog metadata registry keyed by object id
  covering tables/columns/indexes/users/roles/schemas/views/sequences/triggers
  and other schema objects.
- **SQL joins:** comma/cross inner joins push single-table WHERE conjuncts down,
  reorder by filtered cardinality and predicate connectivity, apply multi-table
  conjuncts as soon as their tables are joined, and use single-column secondary
  indexes for equality lookups while preserving outer-join WHERE semantics.
- **SQL compatibility:** SELECT ALL, aggregate ALL/DISTINCT constants and
  mixed numeric NULLIF comparisons, REINDEX, INSERT OR REPLACE / REPLACE INTO,
  and SQLite-style CREATE TRIGGER BEGIN...END DDL with duplicate/drop-table
  cleanup; strict script statement splitting keeps trigger bodies intact.
- **NET/CLIENT/SERVER:** binary transfer streams, request/response packets,
  linear socket handles (`NetClient`/`NetServer` require explicit `close`), a
  poll-based `NetEventLoop` vocabulary, server packet handler and blocking
  request loop; loopback client/server round trip is covered by tests.
- **Ownership/effects:** all filesystem/network/poll access goes through Blood
  `std.sys` services; tests use `provide { std.sys.Host }` and
  `Tasks = PoolTasks` only where real concurrency is needed.

## Current limits (first core milestone)

- Persistence: `Config.with_persistence(true).with_base_dir(dir)` enables Java-native AOSE map
  chunks (`aose/db_0/t_0_0/c_2_2.db` root metadata, `aose/db_1/t_1_0/c_2_2.db` map catalog,
  `aose/db_1/t_1_<slot>/c_2_2.db` table maps, `aose/db_1/i_1_<slot>/c_2_2.db` index maps),
  AOTE WAL (`wal.log`), and the DB table/index catalog (`db-catalog.dat`); legacy
  `aose/catalog.dat`/`maps.dat` files are ignored by native open. `AOTransactionEngine.open(cfg)` reloads
  snapshot + WAL; `Database.open_persistent(name, cfg)` reloads catalog + tables + indexes;
  commits append WAL (torn trailing WAL frames are discarded on recovery);
  `Database.checkpoint_persistent()` saves snapshot + catalog and clears WAL.
- SQL follows H2/Lealone syntax and aims for standalone single-node breadth; remaining gaps are deeper LOB APIs, further H2 function/aggregate coverage, and deeper ORM/HTTP/agent container/provider porting.
- Schedulers run as single-threaded mailbox loops over `Shared<Mutex<Database>>`;
  current scheduled TCP server accepts connections sequentially (one handler at a
  time, clients may queue) because linear `NetClient` values are not moved into
  task forks yet. `NetEventLoop` remains a poller wrapper, not wired into accept.
- No `orm`, `http`, `agent`, prepared statements, LOBs, foreign keys/CHECK constraints, or authorization.

## Build and test

```sh
export PATH="$HOME/.blood/bin:$PATH"
export BLOOD_CPU=generic
cd blood
blood test
```

### Cross-version database directory files

Cross-version storage work uses unmodified Java Lealone; no Java source changes are required.

- Blood reads/writes Java native AOSE chunk files at the container level via `aose/native_chunk.blood`:
  8KB duplicated ASCII header map with exact Fletcher32 checksum, big-endian page position/length and
  removed-page tables, and page-position chunk-id/offset/type packing. Roundtrip against unmodified
  Java-generated chunk fixtures is byte-identical (`dc8000923da1a2d9c11ec7951f629234` single leaf,
  `d2188d2f1ac85f352ab7ef64f457abdc` node+2 leaves) and Java `DataUtils` validates Blood output.
- Blood also decodes/encodes Java AOSE primary row leaf pages (`RowPage`) and `NodePage` format v2 via
  `aose/native_btree.blood`: page length/check value, varLong keys, RowType columns with Java Value
  tags (null/bool/int/long/float/double/text/bytes), child positions/leaf flags/replication ids.
  Blood-written pages are decoded by Java `RowType`/`DataUtils`. Secondary index `KeyPage` leaf pages
  and `NodePage` pages are covered via `decode_index_leaf_page`/`encode_index_leaf_page` and
  `decode_index_node_page`/`encode_index_node_page` (single or ValueArray composite columns + varLong
  row key; fixture MD5s `4df9fcd7e554ceda83109180b236e3a8`, `5530407b7b421b2c345cf95282ba9a25`).
  Column-storage leaf pages and per-column `ColumnPage` data pages are covered via
  `decode_column_storage_leaf_page` / `encode_column_storage_leaf_page` and `decode_column_page` /
  `encode_column_page` (fixture MD5 `e25b24b8c84ed0c90135f4481ce0c898`). Java `CompressLZF`-compatible
  LZF expand/compress is ported in `aose/lzf.blood`, with byte-identical LZF-compressed row and column
  fixtures (`ecdbb16917358ab7d253da576b1bcbaf`, `53a289e2233fa203f3ac9c7c041e75b1`). Java
  `PAGE_COMPRESSED_HIGH` Deflate pages are decoded with `std.compress.deflate.inflate_zlib` and rewritten
  as valid zlib Deflate pages (Java Inflater/RowType validates Blood output; compressed bytes differ from
  JDK zlib, fixture MD5 `54b5840acdf16a71c9772a9d0aafd9c7`). `aose/native_dir.blood` assembles native
  AOStorage map directories from semantic pages; unmodified Java `AOStorage` opens the Blood-built
  `t_8_8` directory and reads rows `1:1|a`, `2:2|b`. Full SQL database/system-map directory assembly
  remains pending. `aose/native_db.blood` assembles a minimal full SQL database directory (`db_0` +
  `db_<id>` SYS meta-table maps, default info-schema/ROOT/database/table metadata and table data map);
  unmodified Java Lealone opens the Blood-built directory, reads `1|a`/`2|b`, inserts `3|c`, reopens
  and reads all rows. Rich assembly additionally builds two tables, a secondary index map, view,
  sequence, user and table SELECT grant metadata; unmodified Java queries all rows/views/index/nextval
  and enforces `U1` SELECT allowed / INSERT denied. Sequence schema parity now includes
  MINVALUE/MAXVALUE/CYCLE/CACHE/BELONGS_TO_TABLE options, ALTER SEQUENCE MAXVALUE/RESTART WITH,
  column DEFAULT `(NEXT VALUE FOR seq)` and belongs-to-table DROP protection; stale/dropped sequence
  lookups return typed `NotFound` instead of crashing. View schema parity
  covers `CREATE OR REPLACE FORCE VIEW [IF NOT EXISTS] COMMENT IS (...) AS ...` with explicit view
  column aliases resolved as queryable columns. DML parity includes Java UpdateTest scenarios:
  `UPDATE SET ... LENGTH(...)`, primary-key update/self-update, secondary-index column update and
  bulk insert/count verification. Transaction statement coverage includes SET AUTOCOMMIT,
  savepoint rollback/commit and JdbcConnection commit_async/rollback_async success/closed paths.
  MERGE coverage includes implicit/explicit KEY and primary key, SELECT sources, DEFAULT and empty
  VALUES rows, parameter/EXPLAIN forms, column-list updates with hidden rowid, and null-key/column
  count error validation. Trigger coverage includes CREATE FORCE/IF NOT EXISTS, multi-event
  BEFORE/AFTER/INSTEAD OF timing, FOR EACH ROW, QUEUE/NOWAIT/CALL validation, metadata lookup and
  drop paths. Constraint coverage includes ALTER TABLE ADD/DROP named PRIMARY KEY HASH and
  UNIQUE KEY INDEX NOCHECK constraints with constraint metadata and duplicate enforcement,
  plus ALTER TABLE named CHECK and FOREIGN KEY constraints with existing-row validation,
  ON DELETE CASCADE/SET DEFAULT actions and metadata cleanup. Index coverage includes local
  temporary tables, CREATE [UNIQUE] HASH INDEX, CREATE PRIMARY KEY HASH, cooperative
  asynchronous CREATE INDEX rebuilding with partial-index plus primary-table tail
  scans, ALTER INDEX RENAME TO,
  composite unique indexes, index rebuild over existing rows, same-transaction index cleanup,
  covered-index scan consistency after updates/deletes, correlated/subquery IN-list NULL semantics
  on hidden-rowid tables, READ COMMITTED/REPEATABLE READ transaction visibility and
  rollback-after-query regeneration, quantified ALL/ANY/SOME subqueries, row-value subquery
  comparisons, qualified wildcard projection, CTE VALUES/TABLE forms, FROM-first SELECT,
  CREATE TABLE AS SELECT, WHERE/GROUP/HAVING alias resolution, GROUP BY alias shadowing and
  nested correlated subqueries, numeric/string function parity, aggregate DISTINCT/constant args,
  GROUP_CONCAT options, ORDER BY aggregate expressions and service IMPLEMENT BY/CODE PATH/
  PARAMETERS options, failed CREATE TABLE rollback isolation, transactional CREATE/ALTER DATABASE
  metadata rollback, prepared statement parameter preservation across DDL recompile, ORM
  array-property findArray encoding, POSITION IN / CONCAT NULL / REGEXP_REPLACE string matrix,
  plus prepared-statement is_query, JSON unicode/array roundtrip, user password/salt-hash/admin/
  rename forms, schema-owner guards, implicit root empty-password login, QueryResult column type
  metadata, database major/product version and catalog listing, role id metadata, plus index
  drop/lookup, SCRIPT options/TABLE filtering, dml backup snapshot coverage and AOTE
  async_commit/callback-once/storage-map removal/savepoint-after-close errors and lockable
  TransactionalValue committed checks, in-memory CRUD, ENGINE/PARAMETERS table DDL and INSERT
  multi-row/DIRECT SELECT/NULL_TO_DEFAULT forms, mixed role/right rejection and role membership
  grants, SHUTDOWN SERVER admin checks, runtime plugin registry and multi-map sync/async
  transactions, HISTOGRAM/SELECTIVITY DISTINCT, aggregate expression arguments and
  information_schema table inventory, six-collection-property ORM roundtrip and customer/order
  CRUD/cascade/join/transaction flows, Value/ValueMap JSON serialization with nested
  objects/arrays, control-character escaping, SQL data-exception error-code
  classification, DB_CLOSE_DELAY auto-close/session-count lifecycle and ConnectionInfo
  URL/property parsing, LOB missing-handler link/unlink/stream behavior and
  TransactionalDbObjects idempotent commit/rollback snapshots and key-only row secondary
  index cleanup, SHUTDOWN DATABASE/IMMEDIATELY session invalidation and database
  parameter validation, ROW_STORAGE/COLUMN_STORAGE AOSE table CRUD and AOSE LOB
  stream storage block/table lifecycle, failed before-checkpoint handler semantics and
  ServerSessionFactory URL/database resolution, AOStorage map/backup/drop lifecycle and
  AOStorageEngine builder/LOB factory, concurrent shared-map operations and
  repeatable-read UPDATE latest-committed visibility and dynamic USER service
  add/delete/find dispatch, four-isolation-level snapshot/delete visibility and
  TransactionMap sync/try-operation lock conflict behavior and auto/manual checkpoint
  dirty-memory reset and TransactionalValue commit/rollback/savepoint/lockable-value
  behavior, SCRIPT query rows, COLUMN_STORAGE full-row/checkpoint reads and
  ROW_STORAGE/COLUMN_STORAGE map cursor/key access, repeated-range compaction and
  page add/remove/putIfAbsent/reopen operations and online DDL schema/column
  sequence/before/drop-column flows, Statement/Prepared batch update counts and
  JdbcConnection isolation/timeout/schema/async commit behavior and concurrent
  transaction insert/commit, BTreeStorageTest chunk/clear/reopen coverage and ORM
  modelType/JsonFormat/JsonArray collection helpers and month-end-clamped DATEADD date/time
  functions, collection-type service generic signature/dispatch and hello/user/all-type
  ExecuteService dispatch, dependent-view DDL cascade/column guard/recompile behavior and
  encrypted script header/padding roundtrip, reentrant read-write lock semantics and
  concurrent delete/insert priority/native SIGKILL recovery coverage and JdbcStatement
  execute/async/batch/timeout/generated-key/error paths, alias/table DDL rollback
  recompile behavior, SystemFunction CASE/SET session-variable/SUM/sequence metadata paths
  exact Java UTF-16BE string wire codec coverage, ORM expression/like/array query builder paths
  ORM rowid CRUD/batch update/delete flows, dao-only/concurrent ORM deletes, ordered/left/right
  ORM joins, HTTP binary/forward servlet routes, SLT regression CASE/NULLIF/distinct-aggregate
  behavior, scaled index-build/large secondary-index scan checks, recursive folder-size
  formatting utilities, expression/view/check-constraint DDL roundtrip behavior, ORM
  multi-table transaction commit/rollback/interleaving flows, thread-local ORM
  transaction session stacks keyed by thread id with cross-thread transaction
  token sharing, generated ORM model table
  CRUD/JSON/relation coverage, full ALTER TABLE option/column/rename/default/type
  behavior with TableTest error codes, CAST/ROUND/TRUNC/overflow/division-by-zero
  value semantics, full temporal/UUID/decimal/boolean CAST matrix behavior,
  SQL script runner coverage over the seven Java script resources, full 4x4
  isolation dirty/non-repeatable/phantom/lost-update matrix checks including
  real concurrent OS-thread/WaitFlag-gate embedded session runs with
  cooperative lock-wait wakeup and timeout recovery, embedded
  JDBC PreparedStatement metadata/fetch-size/batch/async behavior, reusable
  test-base helper APIs for DB/SQL/AOSE/AOTE, BTreeMap ordering/append/save/GC
  operations with embedded atomic PageReference/MemoryManager state, regex predicate operators and ClientTestBase timeout-rule
  equivalence, real ZIP BACKUP.MANIFEST/CRC32 full and incremental backup/restore
  chains, and in-memory LOB/FILE_READ binary-text paths. SLT
  concurrent timeout cancels running SQL through scope CancelToken checks in the SLT record loop and SQL
  SYSTEM_RANGE/select loops (prompt TIMEOUT on long-running queries). Vendored real upstream
  sqllogictest fixtures (`slt/fixtures/sqllogictest`, provenance commit c93ac416) exercise the
  parser/runner against the real corpus (`select1`/`select2` 1000 queries each, `select3` 3320, `select4` 2832, `select5` 732 queries, `random/expr/slt_good_1` 10000 queries, `random/select/slt_good_124` 2541, `random/select/slt_good_0` 9163, `random/select/slt_good_1` 9118, `random/aggregates/slt_good_129` 719, `random/aggregates/slt_good_41` 9074, `random/aggregates/slt_good_0` 9118, `random/groupby/slt_good_13` 2878, `random/expr/slt_good_32` 10000, `random/expr/slt_good_43` 10000, `random/expr/slt_good_54` 10000, `index/random/1000/slt_good_1..4` 30+5+10+10, `index/commute/10/slt_good_0..34` 10000-10004 each, `index/commute/100/slt_good_0..12` 10000 each, `index/commute/1000/slt_good_0..3` 3720/9562/10000/10000, `index/orderby/10/slt_good_0..25` 10020 each, `index/orderby/100/slt_good_0..3` 10020 each, `index/orderby/1000/slt_good_0` 10020, `index/orderby_nosort/10/slt_good_0..39` 10020 each, `index/orderby_nosort/100/slt_good_0..6` 10020-10026 each, `index/orderby_nosort/1000/slt_good_0..1` 10020 each, `index/between/1/slt_good_0` 10000, `index/between/100/slt_good_0..4` 10000 each, `index/between/1000/slt_good_0` 2771, `index/in/10/slt_good_0..5` 10005 each, `index/in/100/slt_good_0..4` 10005 each, `index/in/1000/slt_good_0..1` 10005 each, `index/delete/1/slt_good_0` 3761, `index/delete/10/slt_good_0..5` 3765-4259 each, `index/delete/100/slt_good_0..3` 2615-3121 each, `index/delete/1000/slt_good_0..1` 371/431, `index/delete/10000/slt_good_0` 202, `index/between/10/slt_good_0..5` 10000 each, `random/select/slt_good_0..126` 0-9133 each, `random/groupby/slt_good_0/1/3/5/6/7/8/9/10` 8769-9040 each, `random/aggregates/slt_good_0/2/5/6/8/10/12/13/15/16/19/21/22/26/27/28/29/33/36/37/40/42/44/45/47/49/50/52/54/57/58/59/60/61/67/68/69/71/74/76/77/78/80/83/86/87/88/90/92/93/94/95/97/98/99/104/105/107/108/112/113/114/117/121/123/125/126/128/129` 719-9169 each, `random/aggregates/slt_good_1` 9129, `random/aggregates/slt_good_3/4/7/9/17/20/23/25/30/31/34/35/39/48/53/65/66/70/73/75/79/81/82/84/89/91/96/100/102/103/106/110/111/118/124/127` 9026-9149 each, `random/expr/slt_good_2..5` 10000 each, `random/expr/slt_good_7/9/10/11/13/16/18/19/21/22/25/26/29/31/33/34/35/36/37/38/39/40/41/44/45/46/47/51/52/56/57/58/59/60/62/63/65/67/68/70/73/74/76/77/78/81/82/83/85/86/87/88/89/90/92/93/94/95/97/98/104/105/107/108/110/112/113/119` 10000 each and `random/expr/slt_good_109` 10000 and all 12 upstream `evidence/` files including in1 105, in2 45, replace 6 and update 9 queries; 515 real files / 4557711 total queries) with pass on all active queries except 13 known Java-parity projection-before-HAVING division-by-zero exceptions in random/groupby/slt_good_5/8/9/10 (allowlisted by JPP rules in the two curated groupby gates), including rowsort/valuesort hash ordering, expected-error statements and trigger DDL.
- Blood also writes a custom Blood-side `lealone-portable.bin` snapshot (not a Java native format) and
  `lealone-portable.sql` inside the database directory for migration/export; Java can read the SQL form
  with `RUNSCRIPT FROM` or via `SCRIPT TO` normalization. `lealone-portable.sql` strips `CREATE USER`,
  converts `CREATE CACHED TABLE PUBLIC.T`, ignores ALTER PK constraints, parses multi-row INSERT values,
  indexes, sequences and FORCE VIEW with PUBLIC schema stripping.

Performance on the 515-file upstream SLT corpus (same machine, 8 parallel workers, bsqlite compat `libsqlite3.so.0` runner): Blood wall 16.71s / per-file sum 113.4s vs bsqlite wall 17.79s / per-file sum 138.2s; Blood passed 4,547,698/4,547,711 active queries (13 allowlisted Java-parity groupby exceptions) and was faster on 286/515 files. See `BENCHMARK.md` and `H2_LEALONE_SQL_GOAL.md` Iteration 340 for details.

Verified on Blood `0.0.23`: 714 tests passing; see `JAVA_PARITY_MATRIX.md` for Java test inventory status across `common`, `aose`, `aote`,
`db`, `sql`, `net`, `server`, `client`, `orm`, `http`, `agent`, and `demo`.
