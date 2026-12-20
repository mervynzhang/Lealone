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

导入**非幂等**：目标已有同名对象时会报对象已存在；默认 autoCommit 模式下失败时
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
  `DEFERRABLE`/`INITIALLY DEFERRED` 等约束时序选项会剥离（导入后按立即约束执行）；
- `ALTER SEQUENCE ... RESTART WITH`；
- `pg_catalog.setval(seq, value, is_called)` 按 PostgreSQL 语义恢复序列状态：
  支持 `is_called=false/true`、序列边界（MAXVALUE/MINVALUE）耗尽、CYCLE 回绕、
  正/负增量以及 bigint/as integer/as smallint 边界；
- `pg_dump` 生成的 identity 列 `ALTER TABLE ... ADD GENERATED [ALWAYS|BY DEFAULT]
  AS IDENTITY (...)` 转成序列 + `DEFAULT NEXT VALUE FOR`（`ALWAYS` 的显式值禁止语义
  不强校验）；
- `nextval('schema.seq'::regclass)` / `pg_catalog.nextval(...)` 转成
  `NEXT VALUE FOR schema.seq`（只改写真实 SQL 调用，不修改字符串/dollar-quoted 文本）；
- 保留字/引号序列名在 `nextval`/`setval`/identity 重写中保持正确引用；
- `COMMENT ON TABLE/COLUMN/SEQUENCE/INDEX/SCHEMA`（序列注释延后到 setval 之后执行，
  显式事务中也能正常提交/回滚）；
- 常见 PostgreSQL 类型：
  - `character varying`、`text`（映射为可索引的 `VARCHAR`）、`integer/bigint/smallint`、
    `numeric`（不含 NaN/Infinity）、`double precision`、`boolean`、`date`、
    `time/timestamp [without|with time zone]`（`timestamp with time zone` 按 Lealone
    `TIMESTAMP` 本机时区转换；`time with time zone` 映射为 `VARCHAR` 保留文本）、
    `bytea`、`uuid`、`json/jsonb`（映射为 `VARCHAR` 字符串）；
  - `bytea` 同时支持 COPY/SQL 字面量的 `\x...` hex 格式以及 `bytea_output=escape`
    的 `\ooo`/`\\` 转义格式；
- `COPY ... FROM stdin` 的 TEXT/CSV 数据块：`\N`、反斜杠转义、CSV 引号、quoted 字段内
  的 CR/CRLF/LF 原样保留、引号内的 `\.` 行不提前终止；
  支持 `WITH (FORMAT csv|text, DELIMITER ..., NULL ..., HEADER ...)`；
- `pg_dump --inserts` / `--column-inserts`（含 `OVERRIDING SYSTEM VALUE` 和 SQL
  bytea 字面量）；
- 普通/唯一/复合/表达式/INCLUDE/GIN 等索引的导入策略：
  - 普通 btree/hash 索引正常创建；
  - `INCLUDE (...)` 列剥离，按 key 列建普通索引并告警；
  - 部分非唯一索引剥离 `WHERE` 谓词按全量索引导入并告警；
  - 部分唯一索引、表达式索引以及 gin/gist/brin 等非 btree/hash 索引跳过并告警，
    不会中止整个导入；
- `ALTER ... OWNER TO ...`、`ALTER SEQUENCE ... OWNED BY ...`、`GRANT`/`REVOKE`、
  `ALTER DEFAULT PRIVILEGES`、`ALTER TABLE ... ALTER COLUMN ... SET STATISTICS`
  会跳过；`CREATE MATERIALIZED VIEW`/`REFRESH MATERIALIZED VIEW`、`CREATE EXTENSION`
  跳过并告警；
- 其它顶层 SQL（如 `INSERT`）交由 Lealone SQL 引擎执行；
- autoCommit 导入返回前会等待本次创建索引的异步重建完成并检查索引访问门禁；
  显式事务提交后后台索引重建仍遵循 Lealone 构建期可见性保证（可立即查询/更新，
  包括旧行与新行）。

## 限制/注意

- 不直接解析 PostgreSQL 物理数据目录/`pg_basebackup`，也不解析 `pg_dump -Fc`
  二进制归档（请先 `pg_restore -f` 转 plain SQL）；
- 单条 SQL 语句和单行 COPY 数据上限 16MiB，超过会报受控错误（不会 OOM 关闭数据库）；
- 不支持 `--quote-all-identifiers`（类型名也被加引号时会解析失败）；
  需要时用默认 pg_dump（只对必要标识符加引号）；
- 默认 `database_to_upper=true` 的 Lealone 数据库会把未加引号标识符转大写，
  且大小写不同的 quoted 标识符（如 `"Foo"`/`"foo"`）会冲突；需要保留大小写敏感性时
  请使用 `database_to_upper=false` 的数据库；
- `numeric` 的 `NaN`/`Infinity`/`-Infinity`、`interval`、数组类型（`int[]`/`text[]`）、
  domain/enum/composite type、`CREATE VIEW`/`CREATE FUNCTION`/`CREATE TRIGGER`/
  `CREATE RULE` 等对象语义不支持或可能报错；导入前应筛选/转换；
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

并覆盖 schema/普通表、NULL、bytea（hex/escape/默认值）、numeric、JSON/JSONB、
timestamp/timestamptz、序列边界/CYCLE/AS integer/setval、identity、约束
（主键/唯一/检查/外键/DEFERRABLE）、普通/唯一/部分/表达式/INCLUDE/GIN/文本列索引、
注释、owner/default privileges/statistics、POSTGRESQL DUMP 显式事务提交/回滚、
并发 DDL 锁冲突失败、CSV 引号/CRLF/`\.`、BOM、同行多语句、保留字序列名、
dollar-quoted 注释与 `pg_catalog.nextval` 等回归场景。
