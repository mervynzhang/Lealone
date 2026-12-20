# PostgreSQL 逻辑备份导入（pg_dump --format=plain）

Lealone 支持直接导入 PostgreSQL `pg_dump --format=plain` 生成的 SQL 脚本，
无需经过 PostgreSQL 协议插件，也不需要读取 PostgreSQL 数据目录。

## 用法

```sql
RESTORE FROM POSTGRESQL DUMP '/path/to/dump.sql';
```

需要管理员用户执行；脚本在**当前数据库**中执行（通常先连接目标租户库）。
默认按 `pg_dump`/`psql -f` 的习惯执行：每执行完一条顶层语句或一个 COPY 数据块，
若会话处于 autoCommit 状态则提交。也可以用显式事务控制边界：

```sql
BEGIN;
RESTORE FROM POSTGRESQL DUMP '/path/to/dump.sql';
COMMIT;   -- 或 ROLLBACK;
```

导入**非幂等**：目标已有同名表/索引/序列等对象时会报对象已存在（`CREATE SCHEMA`
会转为 `IF NOT EXISTS`，已有 schema 可复用）；默认 autoCommit 模式下失败时
前面已执行的语句不会自动回滚，可能留下部分导入结果。需要原子导入时请使用显式事务
（会整体回滚，但大 dump 会占用更长事务/锁资源）。

如果备份是自定义/归档格式（`pg_dump -Fc` / `-Ft`），先用 `pg_restore -f dump.sql`
转成 plain SQL 即可：

```bash
pg_restore -f dump.sql backup.dump
```

## 已支持的内容

- `pg_dump --format=plain` 的 psql 元命令（`\restrict` / `\unrestrict` 等）忽略；
- UTF-8 BOM 自动剥离；读取固定按 UTF-8 解码（非 UTF-8 数据库请先
  `pg_dump --encoding=UTF8`）；
- `SET ...`、`SELECT pg_catalog.set_config(...)` 等会话设置语句忽略；
- `CREATE SCHEMA`（转为 `IF NOT EXISTS`）、`CREATE TABLE`、`CREATE SEQUENCE`、
  `CREATE [UNIQUE] INDEX`（btree/hash）；
- `ALTER TABLE ... ADD CONSTRAINT`（PRIMARY KEY / UNIQUE / FOREIGN KEY / CHECK）；
  `DEFERRABLE`/`INITIALLY DEFERRED` 等约束时序选项会剥离（导入后按立即约束执行），
  `NOT VALID` 也会剥离（导入时按校验约束创建）；`COMMENT ON CONSTRAINT` 跳过并告警；
  列名/约束名为 `deferrable` 的标识符不会被误删；外键 `MATCH FULL/SIMPLE/PARTIAL`
  子句会剥离并告警（按普通外键语义导入，不保留 MATCH FULL 的严格语义）；
  约束/索引的 `INCLUDE (...)` 列剥离并告警；`ALTER TABLE ... REPLICA IDENTITY`/
  `CLUSTER ON`、`CREATE/ALTER COLLATION` 跳过并告警；`CHECK (...) NO INHERIT`
  的 `NO INHERIT` 剥离；PG15+ 列级 FK action
  （`ON DELETE SET NULL (col)`/`SET DEFAULT (col)`）会报受控不支持错误；
  列级 `COLLATE` 与索引列 `COLLATE`/opclass 会剥离并告警（索引唯一性保留），
  列名/约束名 `COLLATE`/`deferrable` 等标识符不受影响；
- CHECK/查询表达式中支持 `ILIKE`；pg_dump 输出的 `~~`/`~~*`/`!~~`/`!~~*`/`~`/`!~`
  运算符会重写为 `LIKE`/`ILIKE`/`REGEXP`/`NOT ...`；`~*`/`!~*` 由解析器原生支持
  （Java 正则语义）；一元位运算 `~`、`SIMILAR TO` 暂不支持；
- `ALTER SEQUENCE ... RESTART WITH`；
- `pg_catalog.setval(seq, value, is_called)` 按 PostgreSQL 语义恢复序列状态：
  支持 `is_called=false/true`、序列边界（MAXVALUE/MINVALUE）耗尽、CYCLE 回绕、
  正/负增量以及 bigint/as integer/as smallint 边界；setval 后的新状态在重启/关闭
  重新打开后保持正确（不会重复返回 setval 前的值）；
- `pg_dump` 生成的 identity 列 `ALTER TABLE ... ADD GENERATED [ALWAYS|BY DEFAULT]
  AS IDENTITY (...)` 转成序列 + `DEFAULT NEXT VALUE FOR`（`ALWAYS` 的显式值禁止语义
  不强校验）；
- `nextval('schema.seq'::regclass)`、`nextval('schema.seq')` /
  `pg_catalog.nextval(...)` 转成 `NEXT VALUE FOR schema.seq`
  （只改写真实 SQL 调用，不修改字符串/dollar-quoted 文本）；
- 保留字/引号序列名在 `nextval`/`setval`/identity 重写中保持正确引用；
- `COMMENT ON TABLE/COLUMN/SEQUENCE/INDEX/SCHEMA`（序列注释延后到 setval 之后执行，
  显式事务中也能正常提交/回滚；指向约束自动索引但同名的 `COMMENT ON INDEX`
  找不到索引时告警跳过）；
- 常见 PostgreSQL 类型：
  - `character varying`、`text`（仅在类型位置映射为可索引的 `VARCHAR`，列名/表名
    等标识符即使叫 `text` 也原样保留）、`integer/bigint/smallint`、
    `numeric`（不含 NaN/Infinity）、`double precision`、`boolean`、`date`、
    `time/timestamp [without|with time zone]`（`timestamp with time zone` 按 Lealone
    `TIMESTAMP` 本机时区转换；`time[(p)] with time zone` 映射为 `VARCHAR` 保留文本）、
    `bytea`、`uuid`、`json/jsonb`（映射为 `VARCHAR` 字符串）；
  - `bytea` 在 RESTORE 执行上下文中的语义与 PostgreSQL 一致：以 `\x...`/`\X...`
    开头按 hex 解析（hex 内空白忽略）；不带前缀（包括 COPY 和 SQL 字面量、
    `bytea_output=escape`）按 escape 格式解析（可打印字符为原字节，非 ASCII 按 UTF-8，
    `\ooo` 必须是 3 位八进制且 ≤377，`\\` 为反斜杠，非法转义报错）；
    RESTORE 之外的既有 SQL `CAST('0102' AS BINARY)` 等仍保持 Lealone 原来的裸 hex
    语义，不受导入兼容逻辑影响；
  - PostgreSQL 合法的命名 dollar-quote（`$tag$...$tag$`）在执行前转为普通 SQL
    字符串字面量；
- SQL 重写跳过逻辑区分 `E'...'` 转义字符串与标准字符串（`standard_conforming_strings=on`
  时标准字符串中的反斜杠不是转义符，`'C:\'` 这类以反斜杠结尾的值不会吞掉后续 SQL）；
- `COPY ... FROM stdin` 的 TEXT/CSV 数据块：`\N`、反斜杠转义、CSV 引号、quoted 字段内
  的 CR/CRLF/LF 原样保留、引号内的 `\.` 行不提前终止；
  支持 `WITH (FORMAT csv|text, DELIMITER ..., NULL ..., HEADER ...)`；text 格式的
  `NULL ''`（空字符串作为 NULL 标记）不支持，会报参数错误（pg_dump 默认输出不使用该选项）；
- `pg_dump --inserts` / `--column-inserts`（含 `OVERRIDING SYSTEM VALUE` 和 SQL
  bytea 字面量）；
- 普通/唯一/复合/表达式/INCLUDE/GIN 等索引的导入策略：
  - 普通 btree/hash 索引正常创建；
  - `INCLUDE (...)` 列剥离，按 key 列建普通索引并告警；
  - `WITH (fillfactor=...)` 存储参数和 `TABLESPACE ...` 剥离并告警（表级
    `CREATE TABLE ... WITH (...)` 也同样剥离）；
  - 部分非唯一索引剥离 `WHERE` 谓词按全量索引导入并告警；
  - 部分唯一索引、表达式索引以及 gin/gist/brin 等非 btree/hash 索引跳过并告警，
    不会中止整个导入；
- `ALTER ... OWNER TO ...`、`ALTER SEQUENCE ... OWNED BY ...`、`GRANT`/`REVOKE`、
  `ALTER DEFAULT PRIVILEGES`、`ALTER TABLE ... ALTER COLUMN ... SET STATISTICS`
  会跳过；`CREATE MATERIALIZED VIEW`/`ALTER MATERIALIZED VIEW`/
  `REFRESH MATERIALIZED VIEW`/`COMMENT ON MATERIALIZED VIEW`、物化视图列注释与关联索引、
  `CREATE EXTENSION` 及其关联注释跳过并告警（物化视图按 schema 限定名匹配，不会误跳过
  其它 schema 同名普通表的索引）；
- 其它顶层 SQL（如 `INSERT`）交由 Lealone SQL 引擎执行；
- autoCommit 导入返回前会等待本次创建索引的异步重建完成并检查索引访问门禁
  （索引构建失败/被移除时导入报错，不会静默成功）；等待期间不会与 embedded
  scheduler 线程并发驱动同一构建任务；
- 显式事务中创建的 StandardSecondaryIndex 在当前事务内同步构建（可见本事务未提交
  行），提交/回滚与索引元数据一致，大表多索引 dump 不会在事务内触发 pending
  standard index reconcile 失败；同步构建遇到唯一键冲突等失败会直接抛出使 CREATE INDEX
  失败并清理，不会静默发布空索引；identity 列会按目标列类型（smallint/integer/bigint）
  设置序列表边界；
- 显式事务中导入 `CREATE INDEX ... USING hash` 会自动转为 btree 索引并告警；
  直接 SQL 在显式事务里对含有本事务未提交写入的表执行 `CREATE HASH INDEX` 会被明确
  拒绝（50100），避免异步 hash 构建看不到未提交行而生成空索引；
- 导入器在 `CREATE INDEX`/`ALTER TABLE` 等可能建索引的语句后会及时泵送/等待索引构建
  完成（server 模式也会在 FK/约束校验前完成索引构建），避免大表外键校验退化；
- 支持 TCP server 模式的 autoCommit 与显式事务 `BEGIN; RESTORE; COMMIT/ROLLBACK`
  （嵌套查询/约束校验不会重入外层 RESTORE；并发会话不会继承导入的 bytea/错误上下文）；
- 包含全新 schema 的 pg_dump 可以在显式事务中 `BEGIN; RESTORE; COMMIT/ROLLBACK`。

## 限制/注意

- 不直接解析 PostgreSQL 物理数据目录/`pg_basebackup`，也不解析 `pg_dump -Fc`
  二进制归档（请先 `pg_restore -f` 转 plain SQL）；
- 单条 SQL 语句（按字符数）和单行 COPY 数据上限 16MiB；实际生效上限按 JVM 最大堆
  收紧为 `min(16MiB, max(1MiB, maxMemory/64))`（如 64MiB 堆约 1MiB、256MiB 堆约
  4MiB、1GiB 及以上堆 16MiB），超过会报受控 `22001` 错误（不会 OOM 关闭数据库）；dollar-tag 名称最长 63 字符，超长按普通 `$` 处理并受
  16MiB 语句上限保护；未闭合 dollar-quote 会一直读到文件末尾并按 SQL 解析失败报错；
  RESTORE 失败时的异常 SQL 上下文和超长值错误消息会截断到约 512 字符并带 dump 行号
  （包括延迟执行的序列注释与索引构建失败）；
- 不支持 `--quote-all-identifiers`（类型名也被加引号时会解析失败）；
  需要时用默认 pg_dump（只对必要标识符加引号）；
- 当前 Lealone 引擎的对象名查找始终大小写不敏感（`database_to_upper=false` 只影响
  元数据中保留的拼写，不会让 quoted `"Foo"`/`"foo"` 共存）；大小写不同的 quoted
  标识符在两种配置下都可能冲突；
- `numeric` 的 `NaN`/`Infinity`/`-Infinity`、`interval`、数组类型（`int[]`/`text[]`）、
  domain/enum/composite type、分区表（`PARTITION BY` / `ATTACH PARTITION`）、
  `CREATE VIEW`/`CREATE FUNCTION`/`CREATE TRIGGER`/`CREATE RULE`、
  行级安全（`CREATE POLICY`/`ENABLE ROW LEVEL SECURITY`）、一元位运算 `~`、
  `SIMILAR TO` 等对象/表达式语义不支持或会报受控/语法错误；导入前应筛选/转换；`ALTER COLUMN ... SET STORAGE/COMPRESSION`
  跳过（不迁移存储参数），`CREATE UNLOGGED TABLE` 降级为普通表；
  非部分唯一表达式/opclass 索引无法安全降级时会报不支持错误，避免静默丢失唯一约束；
- `char(n)` 的尾随空格补齐语义与 PostgreSQL 不完全一致；
- `GENERATED ALWAYS AS IDENTITY` 降级为序列 + DEFAULT，允许显式指定 id
  （PostgreSQL 会拒绝非 DEFAULT 值）；
- `OWNER TO`/`OWNED BY` 被忽略：导入的序列不归属表，DROP TABLE 后序列需显式 DROP；
- 部分唯一索引被跳过，原 PostgreSQL 中的部分唯一约束不会生效；
- `DEFERRABLE` 约束在导入后立即校验；`ALTER DEFAULT PRIVILEGES`/`SET STATISTICS`
  不影响数据导入，但也不会迁移到 Lealone；
- 文件路径由管理员受信控制（与 RUNSCRIPT/RESTORE 类似，不做 COPY 的路径根目录限制）。

## 回归测试

[PgDumpImportTest](../lealone-test/src/test/java/com/lealone/test/sql/ddl/PgDumpImportTest.java)
使用真实 PostgreSQL 15/16/17 Docker 镜像运行 `pg_dump --format=plain` 生成的
fixture（`lealone-test/src/test/resources/pgdump/` 下）：

- `pg15.sql`（PostgreSQL 15.20）、`pg16.sql`（16.15）、`pg17.sql`（17.1）
- `pg16_inserts.sql`、`pg16_column_inserts.sql`
- `pg16_bytea_escape_copy.sql`、`pg16_bytea_escape_inserts.sql`（真实 PG16
  `bytea_output=escape` 的 COPY 与 INSERT 输出）

并覆盖 schema/普通表（含 `UNLOGGED`）、NULL、bytea（hex/escape 纯 ASCII/非 BMP
UTF-8/八进制/反斜杠/默认值）、numeric、JSON/JSONB、timestamp/timestamptz、
序列边界/CYCLE/AS integer/setval、identity smallint/int 边界、约束
（主键/唯一/检查/外键/DEFERRABLE/MATCH/SET DEFAULT/NOT VALID）、普通/唯一/部分/
表达式/INCLUDE/GIN/opclass/COLLATE/文本列索引、列级 COLLATE、SET STORAGE/COMPRESSION、
物化视图及跨 schema 同名表、表级 reloptions、命名 dollar-quote/`$$` 嵌套、注释、
owner/default privileges/statistics、POSTGRESQL DUMP 显式事务提交/回滚、
并发 DDL 锁冲突失败、CSV 引号/CRLF/`\.`、BOM、同行多语句、保留字序列名、
错误行号/截断、`pg_catalog.nextval` 等回归场景。
开发期间另用临时探针验证过：真实 TCP server 150k 行 dump 的 autoCommit/显式事务、
并发 reader、FK 大表性能、显式事务嵌套查询不重入和跨会话 bytea 隔离；非连续主键
`ALTER TABLE ADD PRIMARY KEY` 重启后索引类型/唯一性；以及 TCP/嵌入模式取消与锁等待取消。
这些 server/重启/取消场景目前未纳入仓库自动化测试，回归时需另行复验。
