# PostgreSQL 逻辑备份导入（pg_dump --format=plain）

Lealone 支持直接导入 PostgreSQL `pg_dump --format=plain` 生成的 SQL 脚本，
无需经过 PostgreSQL 协议插件，也不需要读取 PostgreSQL 数据目录。

## 用法

```sql
RESTORE FROM POSTGRESQL DUMP '/path/to/dump.sql';
```

需要管理员用户执行；脚本在**当前数据库**中执行（通常先 `USE`/连接目标租户库）。
默认按 pg_dump 的习惯执行：每执行完一条顶层语句或一个 COPY 数据块，若会话处于
autoCommit 状态则提交。也可以用 `BEGIN; RESTORE ...; COMMIT;` 控制事务边界。

如果备份是自定义/归档格式（`pg_dump -Fc` / `-Ft`），先用 `pg_restore -f dump.sql`
转成 plain SQL 即可：

```bash
pg_restore -f dump.sql backup.dump
```

## 已支持的内容

- `pg_dump --format=plain` 的 psql 元命令（如 `\restrict` / `\unrestrict`）自动忽略；
- `SET ...`、`SELECT pg_catalog.set_config(...)` 等会话设置语句忽略；
- `CREATE SCHEMA`、`CREATE TABLE`、`CREATE SEQUENCE`、`CREATE [UNIQUE] INDEX`；
- `ALTER TABLE ... ADD CONSTRAINT`（PRIMARY KEY / UNIQUE / FOREIGN KEY / CHECK）；
- `ALTER SEQUENCE ... RESTART WITH`、序列 `setval(...)` 转成重启序列；
- `pg_dump` 生成的 identity 列 `ALTER TABLE ... ADD GENERATED ... AS IDENTITY (...)`
  转成序列 + `DEFAULT NEXT VALUE FOR`；
- `nextval('schema.seq'::regclass)` 转成 `NEXT VALUE FOR schema.seq`；
- `COMMENT ON TABLE/COLUMN/SEQUENCE/INDEX/SCHEMA`（索引注释等保留）；
- 常见 PostgreSQL 类型：`character varying`、`text`、`integer/bigint`、`numeric`、
  `double precision`、`boolean`、`date`、`time/timestamp [without/with time zone]`、
  `bytea`、`uuid`、`json/jsonb`（Lealone 中按字符串类型存储）；
- `COPY ... FROM stdin` 的 PostgreSQL TEXT 数据块（`\N`、反斜杠转义、bytea `\x...`）
  以及基本 CSV 选项（FORMAT/DELIMITER/NULL/HEADER）；
- 其它顶层 SQL（如 `INSERT`）交由 Lealone SQL 引擎执行。

## 忽略/限制

- `ALTER ... OWNER TO ...`、`ALTER SEQUENCE ... OWNED BY ...`、`GRANT`/`REVOKE`
  会跳过（Lealone 用户/权限模型与 PostgreSQL 不同）；
- `CREATE INDEX ... WHERE (...)` 的部分索引谓词会被去掉（记录 warning），
  即按普通/唯一索引导入；不保证 PostgreSQL 部分索引的精确过滤语义；
- `timestamp with time zone` 映射为 Lealone `TIMESTAMP` 并按本机时区转换；
- `json/jsonb` 映射为 `VARCHAR`，不导入 PostgreSQL 的二进制 JSONB 存储细节；
- `CREATE FUNCTION/TRIGGER/TYPE/DOMAIN/EXTENSION` 等 Lealone 不支持或语法不同的
  DDL 会交给 SQL 引擎，可能报错并中止导入；
- 不支持 `--quote-all-identifiers`（pg_dump 会把类型名也加引号）；
- 不直接解析 PostgreSQL 物理数据目录/`pg_basebackup`，也不解析 `pg_dump -Fc`
  二进制归档（先 `pg_restore -f` 转 plain SQL）。

## 回归测试

[PgDumpImportTest](../lealone-test/src/test/java/com/lealone/test/sql/ddl/PgDumpImportTest.java)
使用真实 PostgreSQL 15/16/17 Docker 镜像运行 `pg_dump --format=plain` 生成的
fixture（`lealone-test/src/test/resources/pgdump/pg15.sql`、`pg16.sql`、`pg17.sql`），
覆盖普通表、NULL、bytea、numeric、JSON/JSONB、timestamp/timestamptz、序列、
主键/唯一/检查/外键约束、普通/唯一/部分索引、schema、注释、owner 语句等。
