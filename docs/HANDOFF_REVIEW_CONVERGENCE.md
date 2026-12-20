# Handoff：评审修复 / PostgreSQL 兼容收敛（暂停点）

> 写于 2026-12-19。用户要求先停止继续修复/复审循环，等子代理返回后交接。
> **当前工作区干净，HEAD = `f1f16ca55`。**

---

## 1. 目标与当前状态

目标：持续执行

1. 修复代码评审发现的问题；
2. 编译 + 回归测试；
3. 按模块拆分提交；
4. 派全新上下文子代理（后续统一要求 `ssdl/test#max`）复审；
5. 直到复审不再发现 Critical / High 问题。

同时补充了一轮 PostgreSQL 15–19 standalone/single-host 兼容特性。

**当前状态：任务暂停，尚未达到“无 Critical/High”终点。**

- 分支：`master`
- HEAD：`f1f16ca55` (`fix(sql): 修复七轮复审发现的 FOR UPDATE 缓存与内部查询缓存保留问题`)
- 自 `66b0422f1` 以来共有 **41 个提交**，见 `git log --oneline 66b0422f1..HEAD`。
- 工作区无未提交修改（`git status` 干净）。
- 最后一轮已编译/测试状态：
  - 主源码：SAPMachine JDK 21 `javac` 编译通过
  - 测试源码：编译通过
  - 当前会话新增/相关测试：**320 项通过**
  - 其中 `DmlWaitRetrySecondRoundAuditTest.multiRowInsertWaitRetainsIndexAndDoesNotSkipRows` 曾在整套并发运行时超时一次，单独运行和整套重跑均通过；若后续复现，优先查锁等待/调度时序。

### 最近 5 个已提交修复（第七轮）

- `14733983e` `fix(client): 修复七轮复审发现的关闭边界、回调幂等与连接池问题`
- `ee42dc158` `fix(storage): 修复七轮复审发现的序列引用、savepoint 生成与提交副作用问题`
- `94361d8bf` `fix(sql): 修复七轮复审发现的 split 布局版本、索引回滚与权限级联回滚问题`
- `f1f16ca55` `fix(sql): 修复七轮复审发现的 FOR UPDATE 缓存与内部查询缓存保留问题`

此前还有六轮左右修复提交，覆盖：
- 首轮全面评审的 Critical/High/Medium
- PostgreSQL 15–19 函数/聚合、DDL/约束/生成列、窗口函数、COPY、JSON 等特性
- 反复的干净上下文复审修复（net/client、storage/tx、index/backup、DDL/parser、DML/COPY/window、functions/regex）

---

## 2. 本轮被中断的工作

用户要求“现在就停”时，已中断 4 个准备处理**第八轮复审问题**的 `ssdl/test#max` 修复子代理：

- client/net
- storage
- DDL
- query/scheduler

中断前它们尚未落盘修改；工作区仍为干净 HEAD `f1f16ca55`。**不要假设这些问题已修。**

---

## 3. 第八轮复审尚未处理的 Critical / High 问题

下面是最新一轮复审（针对 `14733983e / ee42dc158 / 94361d8bf / f1f16ca55`）未完成修复的问题。

### Critical

1. **模块循环依赖：`lealone-db` 反向 import `lealone-sql.StatementBase`**
   - `lealone-db/src/main/java/com/lealone/db/index/ViewIndex.java:32,190,199,249,253-256`
   - `lealone-db` 只依赖 `lealone-sci`，`lealone-sql` 依赖 `lealone-db`。干净模块编译会失败，不能靠改 POM 解决。
   - 建议：在 `lealone-sci` 的 `IQuery`（或新接口）增加 default `queryNoCache(int maxRows)`，`Query/StatementBase` 实现，`ViewIndex` 只依赖接口，去掉 `StatementBase` import/cast。

### High — Client / Net

2. **`TcpClientConnection` 在持有 `callbackLock` 时同步执行回调 handler，存在死锁风险**
   - `lealone-net/src/main/java/com/lealone/net/TcpClientConnection.java:225-238,77-85,118-130,281-298`
   - `handleResponse/failAsyncCallback/close/checkTimeout` 持锁调用 `handleAckPacket/setAsyncResult/setDbException/checkTimeout`。
   - 建议：锁内只 claim/remove callback，释放锁后再执行回调；超时先在锁内收集再锁外完成。

3. **`ClientSession.close()` 超时 fallback 可能关闭共享 TCP 连接及所有 sibling session**
   - `lealone-client/src/main/java/com/lealone/client/session/ClientSession.java:243-267,374-379`
   - `TcpClientConnection.close()` 会关闭所有共享连接上的 session。
   - 建议：`closeTcp=true` 仅限 exclusive 连接；共享连接只 detach 当前 session/资源。

4. **`JdbcConnection.close()` 关闭 cached prepared statements 仍可能无界阻塞**
   - `lealone-client/src/main/java/com/lealone/client/jdbc/JdbcConnection.java:478-479,133-144`
   - `JdbcPreparedStatement.java:743-755` 的 `executeCloseTask(...).get()` 没有超时。
   - 建议：统一 bounded wait（`SCHEDULER_TASK_TIMEOUT_MS`），超时 fallback 本地清理。

5. **`executeJdbcTaskForClose` 可在已关闭/stale session 上接受任务**
   - `JdbcConnection.java:133-151`、`JdbcPreparedStatement.java:740-755`
   - `AutoReconnectSession.isClosed()` 不能证明底层可用。
   - 建议：校验捕获 session 仍是当前且未关闭；`ClientSession.execute` 仅允许该 session 自己的 close task 绕过 closing 限制。

### High — Storage / Transaction

6. **`Sequence` 的 `LIVE_REDIRECTS` ThreadLocal 重定向泄漏且返回旧配置**
   - `lealone-db/src/main/java/com/lealone/db/schema/Sequence.java:163-230,700-768`
   - rollback 后仍保留旧的 `oldRef -> newSequence`；scheduler 线程间泄漏；`getNext()` 不填充 redirect，getter 看到旧 increment/cache。
   - 建议：去掉 ThreadLocal，改显式 volatile replacement/live 链接（提交时更新、回滚清空），setter 也走 live；
   - 相关：`onUpdateComplete()` 后旧 sequence 引用仍绕过 `Database.getDependentTable()` 依赖检查（`Sequence.java:880-889` / `Column.java:1406-1412` / `Database.java:1513-1536`），旧引用需视为 live sequence alias。

7. **`Schema.remove/removeInternal` 非幂等，重复 remove handler 解锁时抛 `BitField.clear(-1)`**
   - `lealone-db/src/main/java/com/lealone/db/schema/Schema.java:327-339,349-353`
   - 同列/同表重复引用同一 `Sequence`（如 `CREATE TABLE t(a INT SEQUENCE s, b INT SEQUENCE s)`）会注册重复 remove handler；第二次 `clearObjectId(-1)` 越界。
   - `DbObjectLock.java:37-45` 的 `unlock()` 中 handler 抛异常会中断剩余 handler 且不释放底层锁。
   - 建议：`removeInternal` 幂等（`isInvalid`/`id>0` 防护）；`DbObjectLock.unlock` 在 `finally` 清 handlers/释放锁；deferred action 执行也需异常安全；`Table.sequences` 去重。

### High — DDL / Layout

8. **布局版本推断有歧义时会破坏已转换行**
   - `StandardTable.java:1566-1607,1579-1602`、`TableAlterHistoryRecord.java:1480-1549`
   - ADD/DROP 后列数相同且无法区分版本时，当前 tie-break 选最低版本，会把目标布局行再次套用历史（例如 `CREATE t(a,b); ADD x; DROP b;` 后新布局 `[a,x]` 被推断成 v0，回放后值丢失）。
   - 建议：不要在歧义时选最低版本/破坏性 replay；优先保留/恢复 per-row 版本证据（split/GC/restart 路径），或在无法唯一判断时保守不转换/报错；`matchesChangeTypeAt` 不要把 NULL 当匹配证据；history count 不匹配时不要盲目返回 `targetVersion`。

9. **stacked `DROP COLUMN` 回滚用物理位置恢复错误列值**
   - `Table.java:1795-1806`（snapshot identities 存在但未用于 drop rollback）
   - 两个 DROP 在同一事务中时，`snapshot.columns[position]` 取到更早物理布局的错误列。
   - 建议：使用 `snapshot.columnIdentities` 映射到该 DDL 的 `oldColumns` 后再恢复。

### High / Medium — Query / Scheduler / Other

10. **`EmbeddedScheduler` 未同步 `GlobalScheduler` 的 excluded sync timeout 修复**
    - `lealone-sci/src/main/java/com/lealone/db/scheduler/EmbeddedScheduler.java:203-210,395-413`
    - `checkLockTimeout()` 仍因 `getYieldableCommand()==null` 提前 return；`getNextBestCommand()` 跳过 excluded session 时也不检查 timeout。
    - 建议：镜像 GlobalScheduler，对 WAITING + `isLockWaitTimeout()` 做非破坏性 `retryForLockTimeout()`。

11. **`Statement.executeQuery(String)` 未调用 `setResultSet`/generation 跟踪**
    - `lealone-client/src/main/java/com/lealone/client/jdbc/JdbcStatement.java:88-107,458-468,1157-1161`
    - 重复 `executeQuery` 不关闭旧结果集，`getResultSet()==null`，`Statement.close()` 不关闭它。
    - 建议：与另一条执行路径一致调用 `setResultSet(resultSet)` 并加测试。

12. **内部缓存消费者仍有遗漏**
    - `SubQuery.java` / `TableAnalyzer.java` 仍调用 `query(...)` 而非 `queryNoCache(...)`（它们上轮不在 agent 允许编辑列表内）。
    - 可在恢复后补：`SubQuery.query.queryNoCache(2)` / `TableAnalyzer` 用 `queryNoCache`。

---

## 4. 第八轮复审中的 Medium（建议一并处理）

- `AOTransactionMap.putIfAbsent` 对 SIGHTLESS committed hidden record 返回不可解 `NEED_RETRY`；应区分为 duplicate/conflict，仅对 active uncommitted lock owner wait。
- `AOTransaction` stale savepoint token 在 undo-log ID 复用后可能 rollback 到新 generation 的操作；应拒绝 invalidated token。
- `TransactionalDbObjects.copy()` 会清空另一事务仍在使用的 deferred commit/rollback actions；deferred actions 需绑定 snapshot/owner/version。
- DDL `alterRowsIfNeeded` 里 caller-row explicit version 会禁用同页其他行的 inference。
- `rowMetaVersions` 在 DELETE/UPDATE 的清理不具备事务回滚性，且 compound map 操作非原子；需要 transaction-aware 或 commit/rollback 恢复。
- `NonUniqueHashIndex.update()` remove 时 `rowKeys==null` 仍可能 NPE；`Table.hashIndexKeyOwnedByRow` 反射失败会 fail-closed；建议 hash index 暴露 contains/ownership API，直接 index remove 路径也安全。
- `ClientSessionFactory` 注册 scheduler 前 TCP 连接关闭会导致已关闭 orphan 留在 `ClientScheduler.sessions`；整个创建/注册/send 流程应 `try/catch/finally` 清理并完成 callback。
- `JdbcConnection.closing` 已在部分路径修复，但继续核对 `isClosed()/checkClosed()/setSession()` 并发语义。
- `TcpClientConnection` timeout/response/close 并发下回调重复完成风险（上一轮已有 idempotent claim，继续核查所有路径）。
- 测试覆盖：客户端/TCP/net 修复需要真实 TCP 测试；很多审计用例目前在 `/tmp/opencode`，未提交到仓库。尽量把关键回归纳入仓库。

---

## 5. 环境 / 工具注意事项

- **没有 Maven**：`mvn` 不在 PATH，且未找到可用 `mvn` 二进制。
- 编译方式：
  - JDK 21：`/usr/lib/jvm/sapmachine-21/bin/javac`
  - 模块 classpath：`find . -path '*/target/classes' -type d | tr '\n' ':'`
  - 依赖 jar：`find ~/.m2/repository -name '*.jar' | tr '\n' ':'`
  - 本轮验证 class 输出：`/tmp/opencode/classes11`，测试输出：`/tmp/opencode/testclasses11`
  - 注意：**全仓一起 javac 不能发现 Maven 模块边界问题**（如 `lealone-db -> lealone-sql` 循环依赖），需按模块实际 classpath 分别编译 `lealone-db` 等。
- 测试运行：
  - `lealone-test/src/test/resources` + 各模块 `src/main/resources`
  - JUnit：`org.junit.runner.JUnitCore <classes>`
  - 部分旧测试要求 `localhost:9210` 正在运行的测试服务（`JdbcStatementTest`、`ExecuteServiceTest`、`Connection refused` 类）否则失败，属环境前提。
  - 当前 320 项列表可由 `git diff --name-only 66b0422f1 -- lealone-test/src/test/java` + 未跟踪测试类生成，或查看 `/tmp/opencode/all_session_tests11_run.txt`（如临时目录保留）。
- 提交签名：全局开启 GPG 但无 secret key，提交需 `git -c commit.gpgsign=false commit ...`。
- 后续子代理必须设置 `model: ssdl/test#max`（用户明确要求 reasoning 用 max）。
- 子代理做审核时要求：只读、输出 `file:line`、严重级别、复现/原因、修复建议；修复子代理需按模块拆分、互不重叠文件，完成后编译 + 跑测试 + 拆分提交。
- 之前还有旧交接文档 `docs/HANDOFF.md`（不同轮次工作），本文件是本次收敛循环的暂停点交接。

---

## 6. 建议的恢复顺序

1. 先修 Critical 模块循环依赖：`ViewIndex` 通过 `lealone-sci` 接口调用 `queryNoCache`，不要 import `lealone-sql`；单独编译 `lealone-db` 验证。
2. 修 Client/Net High（callbackLock、shared close fallback、bounded close、stale close task、factory orphan）。
3. 修 Storage High（Sequence redirect、Schema.remove 幂等、DbObjectLock finally、savepoint token、deferred actions）。
4. 修 DDL High（布局推断歧义、stacked DROP rollback、caller version inference、rowMetaVersions、hash index）。
5. 补 `EmbeddedScheduler` timeout、`Statement.executeQuery` 结果集跟踪、`SubQuery/TableAnalyzer` no-cache。
6. 全量编译（含按模块边界编译）+ 320 项回归（补真实 TCP/close 测试）。
7. 按模块拆分提交（含新增测试），再派全新 `ssdl/test#max` 子代理复审；重复直到无 Critical/High。

---

## 7. 2026-12-20 收敛完成（最终状态）

**任务达成：新一轮只读复审未发现 Critical/High。**

- 分支：`master`，工作区干净。
- 最终 HEAD：`0c76858f1`（`fix(client): 以连接级预留原子化池复用与关闭竞态`）。
- 最终验证：`/tmp/opencode/round38_all_tests.log` — `OK (1059 tests)`（`all_session_tests22.txt` + `ConcurrencyCheckpointTest`，`classes144/testclasses144` 对应 HEAD）。
- 最终复审：
  - `rev38-db`（HEAD `3d3f278c9`，DB/DDL/Index/SQL 源码此后未变）：**No Critical/High found**。
  - `rev39-client`（HEAD `0c76858f1`）：**No Critical/High found**；既有 Client/Net 51 类 178 项全绿。
  - 残余仅 Medium/Low 加固项（如连接级预留绑定 attempt、旧格式 format v1 marker、O(N) 构建期唯一校验、部分异常日志/测试入库建议等）。

### 第七轮之后主要修复（按模块）

- 客户端/网络：NioEventLoop 关闭 pending 连接回调隔离；ClientScheduler 生命周期状态/有界直写补偿/await 周期超时/固定 250ms 检查；BIO 读写模式锁与无阻塞进度写、读超时看门狗、TCP_NODELAY；NIO 非阻塞 connect 超时；BIO NetClient 所有权移交 handoff 与 failover；连接池 `ConcurrentHashMap`/`CopyOnWriteArrayList`、poolLock、`AsyncConnectionPool` 幂等 close、连接级预留防关闭中连接复用（`tryReserveForReuse`/`reservedSessions`）、NIO/toBio 共享调度器 NetClient 不误关。
- DDL/索引：在线标准索引活跃写者对账与持久化构建完成标记（`IndexKey.buildMarker` 显式持久化 + `IndexKeyType` token 编解码；marker 不进入用户 key/范围/排序/游标/rekey 路径）；未提交 `DROP INDEX` 期间保留构建/对账、回滚恢复；TRUNCATE 与 builder 串行化；在线唯一索引构建期冲突校验与 NULL 语义；reconcile error fail-loud 与 DROP 清理；并行恢复/历史范围比较修复；本地临时触发器/权限/序列/objectId 生命周期。
- AOTE/存储：关闭 map 与 redo 批次隔离（仅未注册丢弃 map 跳过，durable map 失败 fail-loud）；AOTransactionMap 先注销再删除；`removeStorageMap` 按 raw map 身份幂等。
- SQL 优化器：DISTINCT/MIN/MAX/GROUP BY 跳过构建中的二级索引，避免半成品索引错误结果。

### 失败排查入口（如后续回归）

- 最终测试 build/class：`/tmp/opencode/classes144`、`/tmp/opencode/testclasses144`。
- 关键探针目录：`/tmp/opencode/rev38-*`、`/tmp/opencode/rev39-client*`、`/tmp/opencode/rev37-*`、`/tmp/opencode/rev36-*`、`/tmp/opencode/rev35-*`、`/tmp/opencode/rev34-*` 等。
- 测试服务：运行 `all_session_tests22.txt` 前需在 9210 启动临时 `com.lealone.main.Lealone`（`-baseDir /tmp/... -port 9210`），完成后关闭。
