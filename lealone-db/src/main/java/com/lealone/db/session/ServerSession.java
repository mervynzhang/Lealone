/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.session;

import java.io.InputStream;
import java.sql.Connection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.trace.Trace;
import com.lealone.common.trace.TraceSystem;
import com.lealone.common.util.SmallLRUCache;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.ConnectionSetting;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.Constants;
import com.lealone.db.DataHandler;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbSetting;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.ManualCloseable;
import com.lealone.db.Procedure;
import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncHandler;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.async.Future;
import com.lealone.db.auth.User;
import com.lealone.db.command.Command;
import com.lealone.db.command.SQLCommand;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.index.Index;
import com.lealone.db.lock.Lock;
import com.lealone.db.result.Result;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.TriggerObject;
import com.lealone.db.table.Table;
import com.lealone.db.util.ExpiringMap;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueLob;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.server.protocol.AckPacket;
import com.lealone.server.protocol.AckPacketHandler;
import com.lealone.server.protocol.Packet;
import com.lealone.server.protocol.session.SessionInitAck;
import com.lealone.sql.ParsedSQLStatement;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.PreparedSQLStatement.YieldableCommand;
import com.lealone.sql.SQLEngine;
import com.lealone.sql.SQLParser;
import com.lealone.sql.SQLStatement;
import com.lealone.storage.lob.LobStorage;
import com.lealone.transaction.Transaction;

/**
 * A session represents an embedded database connection. When using the server
 * mode, this object resides on the server side and communicates with a
 * InternalSession object on the client side.
 *
 * @author H2 Group
 * @author zhh
 */
public class ServerSession extends SessionBase implements InternalSession {

    private static final Logger logger = LoggerFactory.getLogger(ServerSession.class);
    /**
     * The prefix of generated identifiers. It may not have letters, because
     * they are case sensitive.
     */
    private static final String SYSTEM_IDENTIFIER_PREFIX = "_";

    private volatile boolean closing;
    private volatile Thread closingThread;

    private Database database;
    private ConnectionInfo connectionInfo;
    private final User user;
    private final int id;
    private final ArrayList<Lock> locks = new ArrayList<>();
    private Random random;
    private int lockTimeout;
    private long lastIdentity;
    private long lastScopeIdentity;
    private HashMap<String, Table> localTempTables;
    private HashMap<String, Index> localTempTableIndexes;
    private HashMap<String, Constraint> localTempTableConstraints;
    private HashMap<String, TriggerObject> localTempTableTriggers;
    private int throttle;
    private long lastThrottle;
    private PreparedSQLStatement currentCommand;
    private int currentCommandSavepointId;
    private int currentCommandUndoLogId;
    private long currentCommandSavepointWatermark;
    private int currentCommandLockIndex; // 执行当前命令过程中会占用各种锁，记下在locks中的开始位置
    private int currentCommandNestedConnectionIndex;
    // 当前命令开始时in-place DDL字段快照的序号边界；语句失败回滚时只逆序
    // 恢复/丢弃本命令新增的记录，避免复用事务已有锁时残留失败语句的内存修改。
    private long currentCommandInPlaceSequence;
    // 当前命令开始时的TDO对象map变更序号边界；失败语句回滚时撤销本命令的
    // TDO add/remove/rename并清理新增对象/释放id。
    private long currentCommandTdoSequence;
    // 命令代数：失败语句遗留的lock handler通过它判断自己是否已过期；
    // 重试/new-layout replacement会获得新代数，不影响后续合法handler。
    private static final int MAX_RETAINED_FAILED_COMMAND_SERIALS = 1024;
    private static final int MAX_RETAINED_ROLLED_BACK_TRANSACTIONS = 256;
    private long commandSerialCounter;
    private long currentCommandSerial;
    // 有界窗口：只保留最近失败的命令代数(事务结束后还会清空)，避免长生命周期
    // session执行大量失败语句后集合无界增长。
    private final LinkedHashSet<Long> failedCommandSerials = new LinkedHashSet<>();
    private final java.util.IdentityHashMap<Transaction, Boolean> rolledBackTransactions = //
            new java.util.IdentityHashMap<>();
    private final ArrayDeque<Transaction> rolledBackTransactionOrder = new ArrayDeque<>();
    // 当前命令回滚边界所属的事务generation；命令执行期间事务被提交/回滚后会置空/刷新
    private Transaction currentCommandTransaction;
    // 当前命令开始时的side-effect sequence边界；语句回滚时用于精确撤销
    // 没有进入storage undo log的副作用(hash索引pending变更/rowMetaVersions缓存)。
    private long currentCommandSideEffectSequence;
    private boolean allowLiterals;
    private String currentSchemaName;
    private String[] schemaSearchPath;
    private Trace trace;
    private DataHandler currentDataHandler;
    private HashMap<Integer, DataHandler> dataHandlers;
    private HashMap<String, ValueLob> unlinkLobMapAtCommit;
    private HashMap<String, ValueLob> unlinkLobMapAtRollback;
    private boolean containsLargeObject;
    private int systemIdentifier;
    private HashMap<String, Procedure> procedures;
    private boolean autoCommitAtTransactionEnd;
    private volatile long cancelAt;
    private volatile Runnable statementCancelPump;

    public Runnable getStatementCancelPump() {
        return statementCancelPump;
    }

    public void setStatementCancelPump(Runnable pump) {
        this.statementCancelPump = pump;
    }

    public void pumpStatementCancel(int row) {
        Runnable pump = statementCancelPump;
        if (pump != null && (row & 63) == 0) {
            pump.run();
        }
    }
    private final long sessionStart = System.currentTimeMillis();
    private long transactionStart;
    private long currentCommandStart;
    private HashMap<String, Value> variables;
    private HashSet<Result> temporaryResults;
    private int queryTimeout;
    private boolean commitOrRollbackDisabled;
    private int modificationId;
    private int objectId;
    private int queryCacheSize;
    private SmallLRUCache<String, PreparedSQLStatement> queryCache;
    private long modificationMetaID = -1;

    private boolean containsDDL;
    private boolean containsDatabaseStatement;

    // 其他线程(比如调度线程)也会读写，需要volatile保证可见性
    private volatile Transaction transaction;

    private ArrayList<Connection> nestedConnections;
    private ArrayList<ServerSession> nestedConnectionSessions;
    private ArrayList<ServerSession> nestedSessions;
    private ServerSession sharedTransactionParent;

    public ServerSession(Database database, User user, int id) {
        this.database = database;
        this.queryTimeout = database.getSettings().maxQueryTimeout;
        this.queryCacheSize = database.getSettings().queryCacheSize;
        this.user = user;
        this.id = id;
        this.lockTimeout = database.getSettings().defaultLockTimeout;
        this.currentSchemaName = Constants.SCHEMA_MAIN;
        currentDataHandler = database;
    }

    @Override
    public int getId() {
        return id;
    }

    public Database getDatabase() {
        return database;
    }

    public void setDatabase(Database database) {
        this.database = database;
    }

    public void setQueryCacheSize(int queryCacheSize) {
        this.queryCacheSize = queryCacheSize;
        if (queryCacheSize <= 0) {
            clearQueryCache();
        }
    }

    public void clearQueryCache() {
        if (queryCache != null) {
            queryCache.clear();
            queryCache = null;
        }
    }

    public boolean isQueryCacheEnabled() {
        return queryCacheSize > 0;
    }

    public boolean setCommitOrRollbackDisabled(boolean x) {
        boolean old = commitOrRollbackDisabled;
        commitOrRollbackDisabled = x;
        return old;
    }

    private void initVariables() {
        if (variables == null) {
            variables = database.newStringMap();
        }
    }

    /**
     * Set the value of the given variable for this session.
     *
     * @param name the name of the variable (may not be null)
     * @param value the new value (may not be null)
     */
    public void setVariable(String name, Value value) {
        // 在父session也能访问子session创建的变量
        if (getTransaction().getParentTransaction() != null) {
            ((ServerSession) getTransaction().getParentTransaction().getSession()).setVariable(name,
                    value);
        }
        initVariables();
        modificationId++;
        Value old;
        if (value == ValueNull.INSTANCE) {
            old = variables.remove(name);
        } else {
            // link LOB values, to make sure we have our own object
            if (value instanceof ValueLob)
                value = ((ValueLob) value).link(database, LobStorage.TABLE_ID_SESSION_VARIABLE);
            old = variables.put(name, value);
        }
        if (old != null) {
            // close the old value (in case it is a lob)
            if (old instanceof ValueLob)
                ((ValueLob) old).unlink(database);
            old.close();
        }
    }

    /**
     * Get the value of the specified user defined variable. This method always
     * returns a value; it returns ValueNull.INSTANCE if the variable doesn't
     * exist.
     *
     * @param name the variable name
     * @return the value, or NULL
     */
    public Value getVariable(String name) {
        initVariables();
        Value v = variables.get(name);
        return v == null ? ValueNull.INSTANCE : v;
    }

    /**
     * Get the list of variable names that are set for this session.
     *
     * @return the list of names
     */
    public String[] getVariableNames() {
        if (variables == null) {
            return new String[0];
        }
        String[] list = new String[variables.size()];
        variables.keySet().toArray(list);
        return list;
    }

    /**
     * Get the local temporary table if one exists with that name, or null if
     * not.
     *
     * @param name the table name
     * @return the table, or null
     */
    public Table findLocalTempTable(String name) {
        if (localTempTables == null) {
            return null;
        }
        return localTempTables.get(name);
    }

    public ArrayList<Table> getLocalTempTables() {
        if (localTempTables == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(localTempTables.values());
    }

    /**
     * Add a local temporary table to this session.
     *
     * @param table the table to add
     * @throws DbException if a table with this name already exists
     */
    public void addLocalTempTable(Table table) {
        if (localTempTables == null) {
            localTempTables = database.newStringMap();
        }
        if (localTempTables.get(table.getName()) != null) {
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1, table.getSQL());
        }
        modificationId++;
        localTempTables.put(table.getName(), table);
    }

    /**
     * Drop and remove the given local temporary table from this session.
     *
     * @param table the table
     */
    public void removeLocalTempTable(Table table) {
        modificationId++;
        localTempTables.remove(table.getName());
        synchronized (database) {
            removeLocalTempTriggersForTable(table);
            table.getSchema().removeTriggersForLocalTempTable(this, table);
            table.removeChildrenAndResources(this, null);
            finishLocalTempTableRemoval(table);
        }
    }

    private void finishLocalTempTableRemoval(Table table) {
        int id = table.getId();
        long token = id > 0 && database != null ? database.getObjectIdToken(id) : 0L;
        table.invalidate();
        if (id > 0 && database != null) {
            try {
                database.clearObjectId(id, table, token);
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * Get the local temporary index if one exists with that name, or null if
     * not.
     *
     * @param name the table name
     * @return the table, or null
     */
    public Index findLocalTempTableIndex(String name) {
        if (localTempTableIndexes == null) {
            return null;
        }
        return localTempTableIndexes.get(name);
    }

    public HashMap<String, Index> getLocalTempTableIndexes() {
        if (localTempTableIndexes == null) {
            return new HashMap<>();
        }
        return localTempTableIndexes;
    }

    /**
     * Add a local temporary index to this session.
     *
     * @param index the index to add
     * @throws DbException if a index with this name already exists
     */
    public void addLocalTempTableIndex(Index index) {
        if (localTempTableIndexes == null) {
            localTempTableIndexes = database.newStringMap();
        }
        if (localTempTableIndexes.get(index.getName()) != null) {
            throw DbException.get(ErrorCode.INDEX_ALREADY_EXISTS_1, index.getSQL());
        }
        localTempTableIndexes.put(index.getName(), index);
    }

    /**
     * Drop and remove the given local temporary index from this session.
     *
     * @param index the index
     */
    public void removeLocalTempTableIndex(Index index) {
        if (localTempTableIndexes != null) {
            localTempTableIndexes.remove(index.getName());
            synchronized (database) {
                index.removeChildrenAndResources(this, null);
            }
        }
    }

    public java.util.Collection<TriggerObject> getLocalTempTriggers() {
        if (localTempTableTriggers == null || localTempTableTriggers.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        return new ArrayList<>(localTempTableTriggers.values());
    }

    public TriggerObject findLocalTempTrigger(String name) {
        if (localTempTableTriggers == null) {
            return null;
        }
        return localTempTableTriggers.get(name);
    }

    public void addLocalTempTrigger(TriggerObject trigger) {
        if (localTempTableTriggers == null) {
            localTempTableTriggers = database.newStringMap();
        }
        TriggerObject existing = localTempTableTriggers.get(trigger.getName());
        if (existing != null && existing != trigger) {
            throw DbException.get(ErrorCode.TRIGGER_ALREADY_EXISTS_1, trigger.getName());
        }
        localTempTableTriggers.put(trigger.getName(), trigger);
    }

    public void removeLocalTempTrigger(TriggerObject trigger) {
        if (localTempTableTriggers == null || trigger == null) {
            return;
        }
        String name = trigger.getName();
        if (name != null && localTempTableTriggers.get(name) == trigger) {
            localTempTableTriggers.remove(name);
        }
    }

    private void removeLocalTempTriggersForTable(Table table) {
        if (localTempTableTriggers == null || localTempTableTriggers.isEmpty()) {
            return;
        }
        ArrayList<TriggerObject> toRemove = new ArrayList<>();
        for (TriggerObject trigger : localTempTableTriggers.values()) {
            if (trigger != null && trigger.getTable() == table) {
                toRemove.add(trigger);
            }
        }
        for (int i = 0; i < toRemove.size(); i++) {
            TriggerObject trigger = toRemove.get(i);
            int triggerId = trigger.getId();
            long triggerToken = triggerId > 0 && database != null
                    ? database.getObjectIdToken(triggerId)
                    : 0L;
            removeLocalTempTrigger(trigger);
            trigger.invalidate();
            if (triggerId > 0 && database != null) {
                try {
                    database.clearObjectId(triggerId, trigger, triggerToken);
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Get the local temporary constraint if one exists with that name, or
     * null if not.
     *
     * @param name the constraint name
     * @return the constraint, or null
     */
    public Constraint findLocalTempTableConstraint(String name) {
        if (localTempTableConstraints == null) {
            return null;
        }
        return localTempTableConstraints.get(name);
    }

    /**
     * Get the map of constraints for all constraints on local, temporary
     * tables, if any. The map's keys are the constraints' names.
     *
     * @return the map of constraints, or null
     */
    public HashMap<String, Constraint> getLocalTempTableConstraints() {
        if (localTempTableConstraints == null) {
            return new HashMap<>();
        }
        return localTempTableConstraints;
    }

    /**
     * Add a local temporary constraint to this session.
     *
     * @param constraint the constraint to add
     * @throws DbException if a constraint with the same name already exists
     */
    public void addLocalTempTableConstraint(Constraint constraint) {
        if (localTempTableConstraints == null) {
            localTempTableConstraints = database.newStringMap();
        }
        String name = constraint.getName();
        if (localTempTableConstraints.get(name) != null) {
            throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, constraint.getSQL());
        }
        localTempTableConstraints.put(name, constraint);
    }

    /**
     * Drop and remove the given local temporary constraint from this session.
     *
     * @param constraint the constraint
     */
    public void removeLocalTempTableConstraint(Constraint constraint) {
        if (localTempTableConstraints != null && constraint != null) {
            Constraint removed = localTempTableConstraints.remove(constraint.getName());
            if (removed == null || removed.isInvalid() || constraint.getTable() == null) {
                return;
            }
            synchronized (database) {
                constraint.removeChildrenAndResources(this, null);
            }
        }
    }

    public User getUser() {
        return user;
    }

    public int getLockTimeout() {
        return lockTimeout;
    }

    public void setLockTimeout(int lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public ParsedSQLStatement parseStatement(String sql) {
        return createParser().parse(sql);
    }

    /**
     * Parse and prepare the given SQL statement. This method also checks the rights.
     *
     * @param sql the SQL statement
     * @return the prepared statement
     */
    public PreparedSQLStatement prepareStatement(String sql) {
        return prepareStatement(sql, false);
    }

    /**
     * Parse and prepare the given SQL statement.
     *
     * @param sql the SQL statement
     * @param rightsChecked true if the rights have already been checked
     * @return the prepared statement
     */
    public PreparedSQLStatement prepareStatement(String sql, boolean rightsChecked) {
        Table.lockLayoutPrepare();
        try {
            SQLParser parser = createParser();
            parser.setRightsChecked(rightsChecked);
            PreparedSQLStatement p = parser.parse(sql).prepare();
            return p;
        } finally {
            Table.unlockLayoutPrepare();
        }
    }

    public PreparedSQLStatement prepareStatementLocal(String sql) {
        Table.lockLayoutPrepare();
        try {
            SQLParser parser = createParser();
            PreparedSQLStatement p = parser.parse(sql).prepare();
            return p;
        } finally {
            Table.unlockLayoutPrepare();
        }
    }

    @Override
    public SQLCommand createSQLCommand(String sql, int fetchSize, boolean prepared) {
        if (prepared) {
            Table.lockLayoutPrepare();
            try {
                SQLParser parser = createParser();
                return parser.parse(sql);
            } finally {
                Table.unlockLayoutPrepare();
            }
        }
        return prepareStatement(sql, fetchSize);
    }

    /**
     * Parse and prepare the given SQL statement.
     * This method also checks if the connection has been closed.
     *
     * @param sql the SQL statement
     * @return the prepared statement
     */
    public PreparedSQLStatement prepareStatement(String sql, int fetchSize) {
        Table.lockLayoutPrepare();
        try {
            if (closed) {
                throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "session closed");
            }
            PreparedSQLStatement ps;
            if (queryCacheSize > 0) {
                if (queryCache == null) {
                    queryCache = SmallLRUCache.newInstance(queryCacheSize);
                    modificationMetaID = database.getModificationMetaId();
                } else {
                    long newModificationMetaID = database.getModificationMetaId();
                    if (newModificationMetaID != modificationMetaID) {
                        queryCache.clear();
                        modificationMetaID = newModificationMetaID;
                    } else {
                        ps = queryCache.get(sql);
                        if (ps != null && ps.canReuse()) {
                            ps.reuse();
                            return ps;
                        }
                    }
                }
            }
            SQLParser parser = createParser();
            ps = parser.parse(sql).prepare();
            if (queryCache != null) {
                if (ps.isCacheable()) {
                    queryCache.put(sql, ps);
                }
            }
            if (fetchSize != -1)
                ps.setFetchSize(fetchSize);
            return ps;
        } finally {
            Table.unlockLayoutPrepare();
        }
    }

    private short executingStatements;
    private RuntimeException pendingDdlRollbackError;

    private void captureDdlActionError() {
        RuntimeException e = Table.takeThreadDdlActionError();
        if (e != null) {
            if (pendingDdlRollbackError == null) {
                pendingDdlRollbackError = e;
            } else {
                pendingDdlRollbackError.addSuppressed(e);
            }
        }
    }

    public RuntimeException takePendingDdlRollbackError() {
        RuntimeException e = pendingDdlRollbackError;
        pendingDdlRollbackError = null;
        return e;
    }

    public boolean isExecutingStatement() {
        return executingStatements > 0;
    }

    public void startCurrentCommand(PreparedSQLStatement statement) {
        boolean firstCommand = executingStatements == 0;
        if (firstCommand) {
            currentCommand = statement;
            if (queryTimeout > 0) {
                long now = System.currentTimeMillis();
                currentCommandStart = now;
                cancelAt = now + queryTimeout;
            } else {
                cancelAt = 0;
            }
            Transaction t = getTransaction();
            currentCommandTransaction = t;
            currentCommandSavepointId = t.getSavepointId();
            currentCommandUndoLogId = t.getCurrentUndoLogId();
            currentCommandSavepointWatermark = t.getSavepointCreationWatermark();
            currentCommandSideEffectSequence = t.getSideEffectSequence();
            // 记录当前命令开始前的锁数量，rollbackCurrentCommand只解除本命令新增的锁，
            // 不能把上一条成功语句留下的锁一起释放。
            currentCommandLockIndex = getLockStack().size();
            currentCommandNestedConnectionIndex = nestedConnections == null ? 0
                    : nestedConnections.size();
            currentCommandInPlaceSequence = database.getInPlaceUpdateSequence();
            currentCommandTdoSequence = TransactionalDbObjects.getChangeSequence();
            currentCommandSerial = ++commandSerialCounter;
        }
        // savepoint回滚目前不会撤销DDL产生的事务外副作用(表内存结构/alter history)，
        // 在事务仍有活跃savepoint时直接拒绝DDL，避免回滚到savepoint后出现永久不一致。
        // 无论executingStatements是否为0都要检查：嵌套命令入口(包括预编译DDL等)
        // 可能直接调用update()/query()而不经过顶层命令计数分支。
        checkDdlAllowed(statement);
        if (firstCommand)
            executingStatements = 1;
        else
            executingStatements++;
        // 在一个事务中可能会执行多条语句，所以记录一下其中有哪些类型
        if (statement.isDatabaseStatement())
            containsDatabaseStatement = true;
        else if (statement.isDDL())
            containsDDL = true;
    }

    /**
     * Reject DDL execution while the session transaction (or any parent
     * transaction, such as a nested or sharding parent) has active savepoints.
     * The rollback of a savepoint cannot undo transaction-external DDL side
     * effects (in-memory table layout / alter history), so executing DDL under
     * an active savepoint would leave permanent inconsistency.
     */
    public void checkDdlAllowed(PreparedSQLStatement statement) {
        if (statement == null || !statement.isDDL())
            return;
        Transaction t = peekTransaction();
        if (hasSavepointsInChain(t)) {
            throw DbException.getUnsupportedException(
                    "DDL statements are not supported while the transaction has active savepoints: "
                            + statement.getSQL());
        }
    }

    private static boolean hasSavepointsInChain(Transaction t) {
        while (t != null) {
            if (t.hasSavepoints())
                return true;
            t = t.getParentTransaction();
        }
        return false;
    }

    private void closeCurrentCommand() {
        // 关闭后一些DML语句才可以重用
        if (currentCommand != null) {
            currentCommand.close();
            currentCommand = null;
        }
    }

    public <T> void stopCurrentCommand(PreparedSQLStatement statement,
            AsyncResultHandler<T> asyncHandler, AsyncResult<T> asyncResult) {
        SystemOutline.createNode(SystemOutlineNode.stopCurrentCommand);
        // 执行rollback命令时executingStatements会置0，然后再执行stopCurrentCommand
        // 此时executingStatements不需要再减了
        if (executingStatements > 0 && --executingStatements > 0) {
            statement.close();
            // 增加记录时，如果触发TableAnalyzer，下面的语句会导致错误
            // setStatus(SessionStatus.STATEMENT_RUNNING); // 切回RUNNING状态
            return;
        }
        boolean isCommitCommand = currentCommand != null
                && currentCommand.getType() == SQLStatement.COMMIT;
        closeTemporaryResults();
        closeCurrentCommand();

        if (asyncResult != null && asyncHandler != null) {
            if (isAutoCommit() || isCommitCommand) {
                // 不阻塞当前线程，异步提交事务，等到事务日志写成功后再给客户端返回语句的执行结果
                asyncCommit(asyncHandler, asyncResult);
            } else {
                // 先置null再通知客户端：客户端被唤醒后可能立刻执行下一条语句并设置新的
                // YieldableCommand，晚一步再置null会把新命令清掉，WAITING的语句永远不会被重新调度
                endYieldableCommand();
                // 当前语句是在一个手动提交的事务中进行，提前给客户端返回语句的执行结果
                asyncHandler.handle(asyncResult);
            }
        } else {
            if (isAutoCommit() || isCommitCommand) {
                // 阻塞当前线程，可能需要等事务日志写完为止
                try {
                    commit();
                } finally {
                    endYieldableCommand();
                }
            } else {
                endYieldableCommand();
            }
        }
    }

    public void rollbackCurrentCommand() {
        rollbackCurrentCommand(null);
    }

    /**
     * Discard the partial in-memory/TDO effects of a DDL attempt that returned
     * -1 for retry (waiting for another transaction's lock) after it already
     * released its newly acquired locks.
     */
    public void rollbackRetryAttempt() {
        Transaction t = peekTransaction();
        if (t == null) {
            return;
        }
        RuntimeException actionError = null;
        try {
            database.rollbackTransactionActionsSince(t, currentCommandInPlaceSequence);
            // DDL rollback actions executed here record failures in a thread-local;
            // capture immediately instead of letting the next unlockAll discard it.
            actionError = Table.takeThreadDdlActionError();
        } finally {
            database.rollbackTdoChangesSince(this, t, currentCommandTdoSequence);
            markCurrentCommandFailed();
        }
        if (actionError != null) {
            throw actionError;
        }
    }

    public long getCurrentCommandSerial() {
        return currentCommandSerial;
    }

    public long getCurrentCommandInPlaceSequence() {
        return currentCommandInPlaceSequence;
    }

    public boolean isCommandValid(long commandSerial) {
        if (commandSerial <= 0) {
            return true;
        }
        return !failedCommandSerials.contains(Long.valueOf(commandSerial));
    }

    void markTransactionRolledBack(Transaction t) {
        if (t != null) {
            if (rolledBackTransactions.put(t, Boolean.TRUE) == null) {
                rolledBackTransactionOrder.addLast(t);
            }
            while (rolledBackTransactionOrder.size() > MAX_RETAINED_ROLLED_BACK_TRANSACTIONS) {
                Transaction oldest = rolledBackTransactionOrder.pollFirst();
                if (oldest != null) {
                    rolledBackTransactions.remove(oldest);
                }
            }
        }
    }

    public boolean isTransactionRolledBack(Transaction t) {
        return t != null && rolledBackTransactions.containsKey(t);
    }

    private void markCurrentCommandFailed() {
        if (currentCommandSerial > 0) {
            failedCommandSerials.add(Long.valueOf(currentCommandSerial));
            while (failedCommandSerials.size() > MAX_RETAINED_FAILED_COMMAND_SERIALS) {
                Long oldest = failedCommandSerials.iterator().next();
                failedCommandSerials.remove(oldest);
            }
        }
        // 重试/替换语句会继续复用当前command状态但不经过startCurrentCommand，
        // 给它分配新代数，确保旧失败语句的handler不会再被执行。
        currentCommandSerial = ++commandSerialCounter;
    }

    private void clearTransactionTracking() {
        failedCommandSerials.clear();
        rolledBackTransactions.clear();
        rolledBackTransactionOrder.clear();
    }

    private void rollbackCurrentCommand(InternalSession newSession) {
        markCurrentCommandFailed();
        Table.releaseLayoutLeasesForSession(this);
        Table.takeThreadDdlActionError(); // discard stale thread-local from earlier operations
        if (closed || (closing && Thread.currentThread() != closingThread)) {
            // Another thread owns session close/rollback. Do not touch the
            // shared transaction, lock stack or nested connections here; the
            // closing thread's rollbackInternal() will unwind them as a single
            // owner.
            return;
        }
        Transaction t = peekTransaction();
        // 命令执行期间事务可能已提交/回滚并开启新事务(例如RUNSCRIPT中的SET
        // TRANSACTION_ISOLATION_LEVEL)。旧savepoint token属于旧事务generation，
        // 不能直接传给新事务——新事务里相同数值的token可能恰好对应失败语句的
        // 中间状态，会把回滚变成只回滚后缀而保留部分写入。
        boolean sameTransaction = t == null || currentCommandTransaction == t;
        boolean rollbackSucceeded = true;
        if (t != null) {
            int savepointId = sameTransaction ? currentCommandSavepointId : 0;
            int startUndoLogId = sameTransaction ? currentCommandUndoLogId : 0;
            long sideEffectBoundary = sameTransaction ? currentCommandSideEffectSequence : 0L;
            long savepointWatermark = sameTransaction ? currentCommandSavepointWatermark : 0L;
            try {
                checkCommitRollback();
                // 命令执行期间嵌套ROLLBACK TO SAVEPOINT可能已经让命令开始时的
                // savepoint token失效；rollbackToCommandStart会把它解析到截断后的
                // generation base，保证失败命令的部分写入仍被完整回滚。
                t.rollbackToCommandStart(savepointId, startUndoLogId, sideEffectBoundary,
                        savepointWatermark);
            } catch (Throwable e) {
                // 这里是语句异常处理的收尾路径: 回滚保存点失败(比如事务已经被别的线程结束掉)
                // 不能把异常抛出去——抛出去会让语句永远结束不了, 客户端只能一直等。
                // 但绝不能在此后释放本命令新增的锁继续返回错误：那会让其他事务看到
                // 未回滚的部分写入并获取锁(脏读/锁泄漏)。
                rollbackSucceeded = false;
                logger.warn("Failed to rollback command in rollbackCurrentCommand", e);
            }
        }
        if (!rollbackSucceeded) {
            if (!rollbackWholeTransactionAfterCommandFailure()) {
                Transaction current = peekTransaction();
                if (current != null)
                    current.setRollbackOnly();
            }
            return;
        }
        if (!sameTransaction) {
            // 新事务对应当前命令从锁列表起点开始；旧事务的锁已由unlockAll清空。
            currentCommandLockIndex = 0;
            currentCommandNestedConnectionIndex = 0;
        }
        rollbackNestedConnectionsSince(
                sameTransaction ? currentCommandNestedConnectionIndex : 0);
        // 在释放本命令新增锁之前按命令边界逆序恢复/丢弃本命令的in-place字段快照。
        // 复用事务先前成功语句已持有的锁时unlock handler不会触发，必须由命令
        // 生命周期显式回滚，否则失败语句的内存修改会在后续commit被保留。
        long inPlaceMarker = sameTransaction ? currentCommandInPlaceSequence : 0L;
        database.rollbackInPlaceUpdatesSince(t, inPlaceMarker);
        long tdoMarker = sameTransaction ? currentCommandTdoSequence : 0L;
        database.rollbackTdoChangesSince(this, t, tdoMarker);
        // rollbackTo期间若通过removeLock移除了命令开始前的锁，边界已经在removeLock中收缩
        ArrayList<Lock> lockStack = getLockStack();
        InternalSession lockSession = getSharedRootSession();
        int start = currentCommandLockIndex;
        int size = lockStack.size();
        if (start < size) {
            // 只解除当前语句拥有的锁
            // 先解除副作用undo锁(HashIndexUndo/RowMetaVersion)，再释放行锁等普通锁；
            // 否则等待中的事务可能先拿到行锁并修改rowMetaVersions/索引，随后旧事务的
            // undo又覆盖新值。
            ArrayList<Lock> list = new ArrayList<>(lockStack.subList(start, size));
            for (int i = 0; i < list.size(); i++) {
                Lock lock = list.get(i);
                if (isSideEffectUndoLock(lock)) {
                    lock.unlock(lockSession, false, newSession);
                    lockStack.remove(lock);
                }
            }
            for (int i = 0; i < list.size(); i++) {
                Lock lock = list.get(i);
                if (!isSideEffectUndoLock(lock)) {
                    lock.unlock(lockSession, false, newSession);
                    lockStack.remove(lock);
                }
            }
        }
        // 回滚过程中若前面语句的锁被移除，命令边界也要收缩到当前锁数量；
        // 重复调用rollbackCurrentCommand时不能再去解锁更早的锁。
        if (currentCommandLockIndex > lockStack.size()) {
            currentCommandLockIndex = lockStack.size();
        }
        if (currentCommandNestedConnectionIndex > (nestedConnections == null ? 0
                : nestedConnections.size())) {
            currentCommandNestedConnectionIndex = nestedConnections == null ? 0
                    : nestedConnections.size();
        }
        captureDdlActionError();
    }

    private boolean rollbackWholeTransactionAfterCommandFailure() {
        if (sharedTransactionParent != null) {
            // Never roll back the parent transaction from a shared child;
            // mark the shared transaction rollback-only and let the root
            // statement/transaction unwind it.
            return false;
        }
        try {
            if (peekTransaction() == null) {
                // 事务已经被其他线程结束，没有未提交写入可回滚；释放会话遗留的
                // 锁对象并清掉会话引用，避免锁泄漏。
                unlockAll(false);
                endTransaction();
                sessionStatus = SessionStatus.TRANSACTION_NOT_START;
                return true;
            }
            // 命令边界回滚失败时整体回滚当前事务，确保没有部分写入残留，
            // 同时通过正常的unlockAll释放本事务的全部锁。
            rollback(true);
            return true;
        } catch (Throwable e) {
            logger.warn("Failed to roll back whole transaction after command rollback failure", e);
            return false;
        }
    }

    public void asyncCommit() {
        asyncCommit(null, null);
    }

    public <T> void asyncCommit(AsyncResultHandler<T> asyncHandler, AsyncResult<T> asyncResult) {
        if (sharedTransactionParent != null) {
            DbException e = DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
            if (asyncHandler != null) {
                endYieldableCommand();
                deliverAsyncFailure(asyncHandler, e);
                wakeSchedulerAfterCommit();
                return;
            }
            throw e;
        }
        if (asyncHandler == null) {
            // 没有结果回调时无法异步把失败送达调用方(例如DDL commit action失败
            // 只留在日志里)，退化为同步提交，让错误直接可见。
            commit();
            return;
        }
        // 提交完成可能在调度线程中把transaction置null，先取出局部引用
        Transaction t = transaction;
        if (t == null) {
            // 包含子查询的场景
            asyncHandler.handle(asyncResult);
            return;
        }
        try {
            beforeCommit();
        } catch (Throwable e) {
            // 提交前校验失败(例如rollback-only)不能回滚事务：事务保持打开等待显式rollback
            endYieldableCommand();
            if (sessionStatus == SessionStatus.TRANSACTION_COMMITTING)
                sessionStatus = SessionStatus.TRANSACTION_NOT_COMMIT;
            RuntimeException ddlError = takePendingDdlRollbackError();
            if (ddlError != null && ddlError != e)
                e.addSuppressed(ddlError);
            deliverAsyncFailure(asyncHandler, e);
            wakeSchedulerAfterCommit();
            notifyCloseAfterCommitIfReady();
            return;
        }
        final AtomicBoolean completed = new AtomicBoolean();
        Runnable success = () -> {
            if (completed.compareAndSet(false, true))
                completeAsyncCommit(t, asyncHandler, asyncResult);
        };
        AsyncHandler<Throwable> failure = e -> {
            if (completed.compareAndSet(false, true))
                failAsyncCommit(t, e, asyncHandler, asyncResult);
        };
        try {
            t.asyncCommit(success, failure);
        } catch (Throwable e) {
            if (completed.compareAndSet(false, true)) {
                failAsyncCommit(t, e, asyncHandler, asyncResult);
            } else {
                throw toRuntime(e);
            }
        }
    }

    private <T> void completeAsyncCommit(Transaction expected, AsyncResultHandler<T> asyncHandler,
            AsyncResult<T> asyncResult) {
        try {
            Throwable failure = null;
            try {
                RuntimeException ddlError = commitFinal(expected);
                if (ddlError != null)
                    failure = ddlError;
            } catch (Throwable e) {
                failure = e;
                cleanupAfterCommitFailure(expected, e);
            }
            if (failure == null) {
                RuntimeException pending = takePendingDdlRollbackError();
                if (pending != null)
                    failure = pending;
            }
            deliverAsyncResult(asyncHandler, asyncResult, failure);
        } finally {
            wakeSchedulerAfterCommit();
            notifyCloseAfterCommitIfReady();
        }
    }

    private <T> void failAsyncCommit(Transaction expected, Throwable e,
            AsyncResultHandler<T> asyncHandler, AsyncResult<T> asyncResult) {
        try {
            if (expected != null && (transaction != expected || expected.isClosed())) {
                cleanupAfterCommitFailure(expected, e);
            } else {
                // 事务未关闭：提交在校验阶段被拒(例如并发setRollbackOnly)，
                // 保持事务打开，只结束当前命令并清理本命令的pending DDL错误。
                endYieldableCommand();
                if (sessionStatus == SessionStatus.TRANSACTION_COMMITTING)
                    sessionStatus = SessionStatus.TRANSACTION_NOT_COMMIT;
                RuntimeException ddlError = takePendingDdlRollbackError();
                if (ddlError != null && ddlError != e)
                    e.addSuppressed(ddlError);
            }
            deliverAsyncFailure(asyncHandler, e);
        } finally {
            wakeSchedulerAfterCommit();
            notifyCloseAfterCommitIfReady();
        }

        if (asyncHandler == null)
            throw toRuntime(e);
    }

    private static <T> void deliverAsyncResult(AsyncResultHandler<T> handler,
            AsyncResult<T> result, Throwable failure) {
        if (handler == null) {
            if (failure != null)
                throw toRuntime(failure);
            return;
        }
        AsyncResult<T> ar = result;
        if (failure != null) {
            ar = new AsyncResult<>();
            ar.setCause(failure);
        }
        try {
            handler.handle(ar);
        } catch (Throwable t) {
            logger.warn("Async commit result handler failed", t);
        }
    }

    private static <T> void deliverAsyncFailure(AsyncResultHandler<T> handler, Throwable failure) {
        if (handler == null) {
            throw toRuntime(failure);
        }
        AsyncResult<T> ar = new AsyncResult<>();
        ar.setCause(failure);
        try {
            handler.handle(ar);
        } catch (Throwable t) {
            logger.warn("Async commit failure handler failed", t);
        }
    }

    private static RuntimeException toRuntime(Throwable t) {
        if (t instanceof RuntimeException)
            return (RuntimeException) t;
        return DbException.convert(t);
    }

    private void wakeSchedulerAfterCommit() {
        InternalScheduler scheduler = getScheduler();
        if (scheduler != null)
            scheduler.wakeUp();
    }

    public void commit() {
        if (sharedTransactionParent != null)
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
        try {
            Transaction t = transaction;
            if (t != null) {
                beforeCommit();
                try {
                    t.commit();
                } catch (Throwable e) {
                    cleanupAfterCommitFailure(t, e);
                    throw toRuntime(e);
                }
                RuntimeException ddlError = commitFinal(null);
                if (ddlError != null)
                    throw ddlError;
            }
        } finally {
            notifyCloseAfterCommitIfReady();
        }
    }

    private void beforeCommit() {
        if (transaction != null && transaction.isRollbackOnly()) {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Transaction is marked rollback-only");
        }
        addLobTask();
        checkCommitRollback();
        checkDataModification();
        sessionStatus = SessionStatus.TRANSACTION_COMMITTING;
    }

    private void checkCommitRollback() {
        if (commitOrRollbackDisabled && locks.size() > 0) {
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
        }
    }

    private void checkDataModification() {
        // 手动提交时，如果更新了数据，让缓存失效，这样其他还没结束的事务就算开启了缓存也能读到新数据
        if (!isAutoCommit() && transaction.getSavepointId() > 0)
            database.getNextModificationDataId();
    }

    private void endTransaction() {
        containsDDL = false;
        containsDatabaseStatement = false;
        clearTransactionTracking();
        wakeUpWaitingSchedulers();
        transactionStart = 0;
        transaction = null;
        if (executingStatements > 0) {
            // 命令执行期间事务结束(嵌套命令里的commit/rollback)后，新事务的
            // 命令回滚边界从savepoint 0和锁列表起点开始。
            currentCommandTransaction = null;
            currentCommandSavepointId = 0;
            currentCommandUndoLogId = 0;
            currentCommandSavepointWatermark = 0;
            currentCommandSideEffectSequence = 0;
            currentCommandLockIndex = 0;
            currentCommandNestedConnectionIndex = 0;
            currentCommandInPlaceSequence = database.getInPlaceUpdateSequence();
            currentCommandTdoSequence = TransactionalDbObjects.getChangeSequence();
        }
    }

    private void unlinkLob(HashMap<String, ValueLob> lobMap) {
        if (lobMap != null) {
            for (ValueLob v : lobMap.values()) {
                v.unlink(v.getHandler());
                v.close();
            }
        }
    }

    private void addLobTask() {
        if (containsLargeObject) {
            unlinkLob(unlinkLobMapAtCommit);
            unlinkLobMapAtCommit = null;
            unlinkLobMapAtRollback = null;
            containsLargeObject = false;

            if (dataHandlers != null) {
                HashMap<Integer, DataHandler> dHandlers = dataHandlers;
                dataHandlers = null;
                transaction.addLobTask(() -> {
                    for (DataHandler dh : dHandlers.values())
                        dh.getLobStorage().save();
                });
            }
        }
    }

    // 迟到的提交回调不能清掉session里已经换上的下一个事务
    private RuntimeException commitFinal(Transaction expected) {
        if (expected != null && transaction != expected) {
            // 新事务已经安装到session上，不能清理新事务的状态，但旧事务的锁必须释放，
            // 否则会一直泄漏并阻塞其他事务。
            commitOrRollbackNestedConnections(true);
            unlockAll(expected, true);
            return takePendingDdlRollbackError();
        }
        commitOrRollbackNestedConnections(true);
        if (!containsDDL) {
            // do not clean the temp tables if the last command was a create/drop
            cleanTempTables(false);
            if (autoCommitAtTransactionEnd) {
                autoCommit = true;
                autoCommitAtTransactionEnd = false;
            }
        }
        unlockAll(true);
        // commit-time DDL commit action失败必须归属当前提交语句并由调用方立即
        // 返回错误，不能留在pendingDdlRollbackError里污染下一条语句。
        RuntimeException pendingDdlError = takePendingDdlRollbackError();
        clean();
        endTransaction();
        endYieldableCommand();
        sessionStatus = SessionStatus.TRANSACTION_NOT_START;
        return pendingDdlError;
    }

    /**
     * 提交失败/事务被回滚后的会话收尾：回滚仍存活的事务、释放会话级锁并执行
     * DDL rollback actions、清掉会话命令状态，保证下一条语句能重新开始。
     */
    private void cleanupAfterCommitFailure(Transaction expected, Throwable cause) {
        if (expected != null && expected != transaction) {
            // 会话已经切换到其他事务，只释放旧事务的锁，不能清理当前事务/命令状态
            commitOrRollbackNestedConnections(false);
            try {
                unlockAll(expected, false);
            } catch (Throwable t) {
                if (cause != t)
                    cause.addSuppressed(t);
            }
            RuntimeException ddlError = takePendingDdlRollbackError();
            if (ddlError != null && ddlError != cause)
                cause.addSuppressed(ddlError);
            return;
        }
        commitOrRollbackNestedConnections(false);
        Transaction current = transaction;
        markTransactionRolledBack(current);
        ArrayList<DbObject> tdoAdded = current == null ? null
                : database.rollbackTdoMapsSince(current, 0L);
        if (current != null && !current.isClosed()) {
            try {
                current.rollback();
            } catch (Throwable t) {
                if (cause != t)
                    cause.addSuppressed(t);
            }
        }
        // 先执行事务级DDL/内存回滚动作(此时新增对象仍可用)，再清理失败新增对象。
        try {
            database.completeTransactionActions(current, false);
            RuntimeException actionError = Table.takeThreadDdlActionError();
            if (actionError != null) {
                cause.addSuppressed(actionError);
            }
        } catch (Throwable t) {
            if (cause != t)
                cause.addSuppressed(t);
        }
        if (tdoAdded != null) {
            try {
                database.cleanupFailedAddedObjects(tdoAdded);
            } catch (Throwable t) {
                if (cause != t)
                    cause.addSuppressed(t);
            }
        }
        cleanTempTables(false);
        try {
            unlockAll(false);
        } catch (Throwable t) {
            if (cause != t)
                cause.addSuppressed(t);
        }
        clearTransactionTracking();
        if (containsLargeObject) {
            unlinkLob(unlinkLobMapAtRollback);
            unlinkLobMapAtCommit = null;
            unlinkLobMapAtRollback = null;
            containsLargeObject = false;
        }
        if (autoCommitAtTransactionEnd) {
            autoCommit = true;
            autoCommitAtTransactionEnd = false;
        }
        if (containsDatabaseStatement) {
            LealoneDatabase.getInstance().copy();
            containsDatabaseStatement = false;
        }
        if (containsDDL) {
            Database db = this.database;
            db.copy();
            containsDDL = false;
        }
        clearQueryCache();
        transaction = null;
        transactionStart = 0;
        wakeUpWaitingSchedulers();
        clean();
        executingStatements = 0;
        endYieldableCommand();
        sessionStatus = SessionStatus.TRANSACTION_NOT_START;
        RuntimeException ddlError = takePendingDdlRollbackError();
        if (ddlError != null && ddlError != cause)
            cause.addSuppressed(ddlError);
    }

    private void commitOrRollbackNestedConnections(boolean commit) {
        if (nestedConnections != null) {
            for (int i = 0; i < nestedConnections.size(); i++) {
                Connection conn = nestedConnections.get(i);
                ServerSession nestedSession = nestedConnectionSessions != null
                        && i < nestedConnectionSessions.size()
                                ? nestedConnectionSessions.get(i)
                                : null;
                try {
                    if (nestedSession != null && nestedSession.sharedTransactionParent == this) {
                        // Trigger connection shares the parent transaction; the
                        // parent commit/rollback already covers its writes.
                    } else if (nestedSession != null && !nestedSession.isClosed()) {
                        // Nested trigger sessions always run with autoCommit=false.
                        // Drive their commit/rollback directly (scheduler-safe and
                        // independent of the parent's temporary autoCommit flag).
                        if (commit)
                            nestedSession.commit();
                        else
                            nestedSession.rollback();
                    } else {
                        if (commit)
                            conn.commit();
                        else
                            conn.rollback();
                    }
                } catch (Exception e) {
                } finally {
                    try {
                        conn.close();
                    } catch (Exception e) {
                    }
                    try {
                        if (nestedSession != null && !nestedSession.isClosed())
                            nestedSession.close();
                    } catch (Exception e) {
                    }
                }
            }
            nestedConnections = null;
            nestedConnectionSessions = null;
        }
        if (nestedSessions != null) {
            for (ServerSession s : nestedSessions) {
                try {
                    if (s != null && s.sharedTransactionParent != this && !s.isClosed()
                            && s.peekTransaction() != null) {
                        if (commit)
                            s.commit();
                        else
                            s.rollback();
                    }
                } catch (Exception e) {
                } finally {
                    try {
                        s.close();
                    } catch (Exception e) {
                    }
                }
            }
            nestedSessions = null;
        }
    }

    private void rollbackNestedConnectionsSince(int startIndex) {
        if (nestedConnections == null || nestedConnections.size() <= startIndex) {
            return;
        }
        for (int i = nestedConnections.size() - 1; i >= startIndex; i--) {
            Connection conn = nestedConnections.get(i);
            ServerSession ns = nestedConnectionSessions != null
                    && i < nestedConnectionSessions.size() ? nestedConnectionSessions.get(i)
                            : null;
            try {
                if (ns != null && ns.sharedTransactionParent != this && !ns.isClosed()
                        && ns.peekTransaction() != null) {
                    ns.rollback();
                }
            } catch (Throwable ignore) {
            } finally {
                try {
                    conn.close();
                } catch (Throwable ignore) {
                }
                try {
                    if (ns != null && !ns.isClosed())
                        ns.close();
                } catch (Throwable ignore) {
                }
            }
        }
        while (nestedConnections.size() > startIndex)
            nestedConnections.remove(nestedConnections.size() - 1);
        if (nestedConnectionSessions != null) {
            while (nestedConnectionSessions.size() > startIndex)
                nestedConnectionSessions.remove(nestedConnectionSessions.size() - 1);
        }
    }

    /**
     * Fully roll back the current transaction.
     */
    public void rollback() {
        if (sharedTransactionParent != null)
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
        try {
            RuntimeException ddlError = rollbackInternal(false);
            if (ddlError != null)
                throw ddlError;
        } finally {
            notifyCloseAfterCommitIfReady();
        }
    }

    private void rollback(boolean force) {
        if (sharedTransactionParent != null)
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
        try {
            RuntimeException ddlError = rollbackInternal(force);
            if (ddlError != null) {
                if (force)
                    logger.warn("DDL rollback action failed", ddlError);
                else
                    throw ddlError;
            }
        } finally {
            notifyCloseAfterCommitIfReady();
        }
    }

    private RuntimeException rollbackInternal(boolean force) {
        if (transaction == null)
            return takePendingDdlRollbackError();
        // 事务里改过数据再回滚时, 会话的语句缓存里可能还留着回滚前的语句/游标状态:
        // 实测回滚后"另一个会话"能看到数据已恢复, 而本会话复用的缓存语句仍然读到旧结果
        // —— 静默错数据。有改动就清一次语句缓存; 没改动不清, 避免影响自动提交下的性能。
        boolean hadChanges = transaction.getSavepointId() > 0;
        commitOrRollbackNestedConnections(false);
        if (!force)
            checkCommitRollback();
        Transaction rollbackTx = transaction;
        markTransactionRolledBack(rollbackTx);
        ArrayList<DbObject> tdoAdded = rollbackTx == null ? null
                : database.rollbackTdoMapsSince(rollbackTx, 0L);
        Throwable txError = null;
        try {
            transaction.rollback();
        } catch (Throwable t) {
            txError = t;
            logger.warn("Failed to rollback transaction", t);
        }
        // 先执行事务级DDL/内存回滚动作(此时本命令新增对象仍然可用)，
        // 再清理失败新增对象；与rollbackCurrentCommand的顺序保持一致，
        // 避免像CREATE TABLE+ALTER TABLE同事务ROLLBACK时在已关闭表上执行回滚。
        try {
            database.completeTransactionActions(rollbackTx, false);
            RuntimeException actionError = Table.takeThreadDdlActionError();
            if (actionError != null) {
                throw actionError;
            }
        } catch (Throwable t) {
            if (txError == null)
                txError = t;
            else if (txError != t)
                txError.addSuppressed(t);
        }
        Transaction stray = peekTransaction();
        if (stray != null && stray != rollbackTx) {
            // A rollback action must not leave a lazily-created transaction
            // alive in the transaction manager/session.
            try {
                stray.rollback();
            } catch (Throwable t) {
                if (txError == null)
                    txError = t;
                else if (txError != t)
                    txError.addSuppressed(t);
            } finally {
                if (transaction == stray)
                    transaction = null;
            }
        }
        if (tdoAdded != null) {
            try {
                database.cleanupFailedAddedObjects(tdoAdded);
            } catch (Throwable t) {
                if (txError == null)
                    txError = t;
                else if (txError != t)
                    txError.addSuppressed(t);
            }
        }
        // 即使transaction.rollback()抛出(例如abort marker写入失败)，也必须完成
        // session级锁释放/事务引用清理，否则session关闭路径会泄漏锁和事务。
        try {
            cleanTempTables(false);
        } catch (Throwable t) {
            if (txError == null)
                txError = t;
            else if (txError != t)
                txError.addSuppressed(t);
        }
        try {
            unlockAll(false);
        } catch (Throwable t) {
            if (txError == null)
                txError = t;
            else if (txError != t)
                txError.addSuppressed(t);
        }
        endTransaction();

        if (containsLargeObject) {
            unlinkLob(unlinkLobMapAtRollback);
            unlinkLobMapAtCommit = null;
            unlinkLobMapAtRollback = null;
            containsLargeObject = false;
        }
        if (autoCommitAtTransactionEnd) {
            autoCommit = true;
            autoCommitAtTransactionEnd = false;
        }
        if (containsDatabaseStatement) {
            LealoneDatabase.getInstance().copy();
            containsDatabaseStatement = false;
        }
        if (containsDDL) {
            Database db = this.database;
            db.copy();
            containsDDL = false;
        }
        if (hadChanges)
            clearQueryCache();
        clean();
        executingStatements = 0; // 回滚时置0，否则出现锁超时异常时会导致严重错误
        endYieldableCommand();
        sessionStatus = SessionStatus.TRANSACTION_NOT_START;
        // 回滚DDL action失败必须归属当前ROLLBACK语句/响应并清掉，不能留给下一条语句。
        RuntimeException ddlError = takePendingDdlRollbackError();
        if (txError != null) {
            if (ddlError != null && ddlError != txError)
                txError.addSuppressed(ddlError);
            throw toRuntime(txError);
        }
        return ddlError;
    }

    /**
     * Partially roll back the current transaction.
     *
     * @param index the position to which should be rolled back 
     */
    public void rollbackTo(int index) {
        if (transaction != null) {
            checkCommitRollback();
            transaction.rollbackToSavepoint(index);
        }
    }

    /**
     * Create a savepoint that is linked to the current log position.
     *
     * @param name the savepoint name
     */
    public void addSavepoint(String name) {
        getTransaction().addSavepoint(name);
    }

    /**
     * Undo all operations back to the log position of the given savepoint.
     *
     * @param name the savepoint name
     */
    public void rollbackToSavepoint(String name) {
        if (transaction != null) {
            checkCommitRollback();
            transaction.rollbackToSavepoint(name);
            // 让语句缓存变得无效
            clearQueryCache();
        }
    }

    @Override
    public void cancel() {
        cancelAt = System.currentTimeMillis();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed || closing) {
                return;
            }
            closing = true;
            closingThread = Thread.currentThread();
        }
        {
            try {
                database.checkPowerOff();
                if (sharedTransactionParent == null) {
                    try {
                        if (peekTransaction() != null) {
                            if (fastPath) {
                                rollbackFastPathSession();
                            } else {
                                rollbackInternal(true);
                            }
                        } else {
                            commitOrRollbackNestedConnections(false);
                        }
                    } catch (Throwable t) {
                        logger.warn("Failed to rollback transaction while closing session", t);
                        try {
                            commitOrRollbackNestedConnections(false);
                        } catch (Throwable ignore) {
                        }
                    }
                } else {
                    // Trigger connection shares its parent's transaction; closing
                    // it must not commit/rollback or end that transaction.
                    transaction = null;
                    commitOrRollbackNestedConnections(false);
                }
                closeAllCache();
                cleanTempTables(true);
                if (peekTransaction() != null) {
                    // Defensive: cleanup helpers must not leave a lazily
                    // created transaction on a session that is being closed.
                    try {
                        rollbackInternal(true);
                    } catch (Throwable t) {
                        logger.warn("Failed to clean stray transaction during close", t);
                    }
                }
                database.removeSession(this);
                if (getScheduler() != null)
                    getScheduler().removeSession(this);
            } finally {
                super.close();
                closingThread = null;
            }
        }
    }

    private void rollbackFastPathSession() {
        Transaction t = peekTransaction();
        if (t == null)
            return;
        Throwable error = null;
        try {
            // FastPath sessions (index rebuilders, IO helpers) use transactions
            // only as read/snapshot scopes; commit the scope so materialized
            // read state is not undone, while still releasing the transaction.
            t.commit();
        } catch (Throwable x) {
            error = x;
        }
        try {
            unlockAll(error == null);
        } catch (Throwable x) {
            if (error == null)
                error = x;
        }
        endTransaction();
        if (error instanceof RuntimeException)
            throw (RuntimeException) error;
        if (error instanceof Error)
            throw (Error) error;
        if (error != null)
            throw DbException.convert(error);
    }

    /**
     * Add a lock for the given DbObject. The object is unlocked on commit or rollback.
     *
     * @param lock the lock that is locked
     */
    @Override
    public void addLock(Lock lock) {
        ArrayList<Lock> lockStack = getLockStack();
        if (DbException.ASSERT) {
            DbException.assertTrue(lockStack.indexOf(lock) < 0);
        }
        lockStack.add(lock);
    }

    @Override
    public void removeLock(Lock lock) {
        ArrayList<Lock> lockStack = getLockStack();
        int index = lockStack.indexOf(lock);
        if (index >= 0) {
            lockStack.remove(index);
            // 移除命令开始前已有的锁时，保持边界仍指向本命令新增锁的起点
            if (executingStatements > 0 && index < currentCommandLockIndex) {
                currentCommandLockIndex--;
            }
        }
    }

    public void unlockLast() {
        ArrayList<Lock> lockStack = getLockStack();
        int size = lockStack.size();
        if (size > 0) {
            Lock lock = lockStack.remove(size - 1);
            if (executingStatements > 0 && size - 1 < currentCommandLockIndex) {
                currentCommandLockIndex--;
            }
            lock.unlock(this, true, null);
        }
    }

    private void unlockAll(boolean succeeded) {
        Table.releaseLayoutLeasesForSession(this);
        Table.takeThreadDdlActionError();
        Transaction owner = transaction;
        if (owner != null) {
            database.completeTransactionActions(owner, succeeded);
            if (!succeeded) {
                database.rollbackTdoChangesSince(this, owner, 0L);
            }
        }
        int size = locks.size();
        if (size > 0) {
            // 两阶段解锁：先执行副作用undo/commit锁(HashIndexUndo/RowMetaVersion)，
            // 再释放行锁、PageLock、DbObjectLock等普通锁。这样undo不会覆盖等待事务
            // 新写入的状态，commit时索引pending变更也会在行锁释放前可见。
            // 使用快照迭代并以indexOf确认仍在当前锁栈中：unlock handler可能删除
            // 锁，缓存size后get(i)会越界/漏锁。
            ArrayList<Lock> snapshot = new ArrayList<>(locks);
            for (int pass = 0; pass < 2; pass++) {
                boolean sideEffectPass = pass == 0;
                for (int i = 0; i < snapshot.size(); i++) {
                    Lock lock = snapshot.get(i);
                    if (isSideEffectUndoLock(lock) == sideEffectPass) {
                        int index = locks.indexOf(lock);
                        if (index < 0) {
                            continue;
                        }
                        locks.remove(index);
                        if (executingStatements > 0 && index < currentCommandLockIndex) {
                            currentCommandLockIndex--;
                        }
                        lock.unlock(this, succeeded, null);
                    }
                }
            }
            // handler执行期间可能加入新锁，也一并释放避免泄漏。
            int guard = 0;
            while (!locks.isEmpty() && guard++ < 64) {
                ArrayList<Lock> remaining = new ArrayList<>(locks);
                locks.clear();
                for (int i = 0; i < remaining.size(); i++) {
                    try {
                        remaining.get(i).unlock(this, succeeded, null);
                    } catch (RuntimeException ignore) {
                    }
                }
            }
            if (!locks.isEmpty()) {
                locks.clear();
            }
        }
        if (owner != null) {
            database.finishTdoTransaction(owner, succeeded);
        }
        currentCommandLockIndex = 0;
        currentCommandNestedConnectionIndex = 0;
        captureDdlActionError();
    }

    private void unlockAll(Transaction expected, boolean succeeded) {
        Table.releaseLayoutLeasesForSession(this);
        Table.takeThreadDdlActionError();
        if (expected != null) {
            database.completeTransactionActions(expected, succeeded);
            if (!succeeded) {
                database.rollbackTdoChangesSince(this, expected, 0L);
            }
        }
        int size = locks.size();
        ArrayList<Lock> sideEffectLocks = null;
        ArrayList<Lock> otherLocks = null;
        for (int i = size - 1; i >= 0; i--) {
            Lock lock = locks.get(i);
            Transaction owner = lock.getTransaction();
            if (owner == expected || (owner != null && owner.getParentTransaction() == expected)) {
                if (isSideEffectUndoLock(lock)) {
                    if (sideEffectLocks == null)
                        sideEffectLocks = new ArrayList<>();
                    sideEffectLocks.add(lock);
                } else {
                    if (otherLocks == null)
                        otherLocks = new ArrayList<>();
                    otherLocks.add(lock);
                }
            }
        }
        if (sideEffectLocks != null) {
            for (int i = 0; i < sideEffectLocks.size(); i++) {
                Lock lock = sideEffectLocks.get(i);
                int index = locks.indexOf(lock);
                if (index >= 0) {
                    locks.remove(index);
                    if (executingStatements > 0 && index < currentCommandLockIndex)
                        currentCommandLockIndex--;
                    lock.unlock(this, succeeded, null);
                }
            }
        }
        if (otherLocks != null) {
            for (int i = 0; i < otherLocks.size(); i++) {
                Lock lock = otherLocks.get(i);
                int index = locks.indexOf(lock);
                if (index >= 0) {
                    locks.remove(index);
                    if (executingStatements > 0 && index < currentCommandLockIndex)
                        currentCommandLockIndex--;
                    lock.unlock(this, succeeded, null);
                }
            }
        }
        if (expected != null) {
            database.finishTdoTransaction(expected, succeeded);
        }
        captureDdlActionError();
    }

    private static boolean isSideEffectUndoLock(Lock lock) {
        String type = lock.getLockType();
        return "RowMetaVersion".equals(type) || "HashIndexUndo".equals(type);
    }

    private void cleanTempTables(boolean closeSession) {
        if (localTempTables != null && localTempTables.size() > 0) {
            synchronized (database) {
                for (Table table : new ArrayList<>(localTempTables.values())) {
                    if (closeSession || table.getOnCommitDrop()) {
                        modificationId++;
                        table.setModified();
                        localTempTables.remove(table.getName());
                        removeLocalTempTriggersForTable(table);
                        table.getSchema().removeTriggersForLocalTempTable(this, table);
                        table.removeChildrenAndResources(this, null);
                        finishLocalTempTableRemoval(table);
                    } else if (table.getOnCommitTruncate()) {
                        table.truncate(this);
                    }
                }
            }
        }
    }

    public Random getRandom() {
        if (random == null) {
            random = new Random();
        }
        return random;
    }

    public Trace getTrace() {
        if (trace != null && !closed) {
            return trace;
        }
        String traceModuleName = "jdbc[" + id + "]";
        if (closed) {
            return new TraceSystem().getTrace(traceModuleName);
        }
        if (connectionInfo != null) {
            initTraceSystem(connectionInfo, database.getStoragePath());
        } else {
            traceSystem = database.getTraceSystem();
        }
        if (traceSystem == null)
            trace = Trace.NO_TRACE;
        else
            trace = traceSystem.getTrace(traceModuleName);
        return trace;
    }

    public void setLastIdentity(long last) {
        this.lastIdentity = last;
        this.lastScopeIdentity = last;
    }

    public long getLastIdentity() {
        return lastIdentity;
    }

    public void setLastScopeIdentity(long last) {
        this.lastScopeIdentity = last;
    }

    public long getLastScopeIdentity() {
        return lastScopeIdentity;
    }

    public void setThrottle(int throttle) {
        this.throttle = throttle;
    }

    /**
     * Wait for some time if this session is throttled (slowed down).
     */
    public void throttle() {
        if (currentCommandStart == 0) {
            currentCommandStart = System.currentTimeMillis();
        }
        if (throttle == 0) {
            return;
        }
        long time = System.currentTimeMillis();
        if (lastThrottle + Constants.THROTTLE_DELAY > time) {
            return;
        }
        lastThrottle = time + throttle;
        try {
            Thread.sleep(throttle);
        } catch (Exception e) {
            // ignore InterruptedException
        }
    }

    /**
     * Check if the current transaction is canceled by calling
     * Statement.cancel() or because a session timeout was set and expired.
     *
     * @throws DbException if the transaction is canceled
     */
    public void checkCanceled() {
        throttle();
        if (cancelAt == 0) {
            return;
        }
        long time = System.currentTimeMillis();
        if (time >= cancelAt) {
            cancelAt = 0;
            throw DbException.get(ErrorCode.STATEMENT_WAS_CANCELED);
        }
    }

    /**
     * Get the cancel time.
     *
     * @return the time or 0 if not set
     */
    public long getCancel() {
        return cancelAt;
    }

    public Command getCurrentCommand() {
        return currentCommand;
    }

    public long getCurrentCommandStart() {
        return currentCommandStart;
    }

    public boolean getAllowLiterals() {
        return allowLiterals;
    }

    public void setAllowLiterals(boolean b) {
        this.allowLiterals = b;
    }

    public void setCurrentSchema(Schema schema) {
        modificationId++;
        this.currentSchemaName = schema.getName();
    }

    public void setCurrentSchemaName(String currentSchemaName) {
        modificationId++;
        this.currentSchemaName = currentSchemaName;
    }

    public String getCurrentSchemaName() {
        return currentSchemaName;
    }

    /**
     * Create a nested connection. This connection is used when initializing
     * triggers, and when calling user defined functions.
     *
     * @param columnList if the url should be 'jdbc:lealone:columnlist:connection'
     * @return the nested connection
     */
    public Connection createNestedConnection(boolean columnList) {
        if (sharedTransactionParent != null) {
            // Nested function/StatementList connections opened from a trigger
            // connection must share the same parent transaction too, otherwise
            // their writes would be rolled back when the trigger child closes.
            return createTriggerConnection(columnList);
        }
        String url = columnList ? Constants.CONN_URL_COLUMNLIST : Constants.CONN_URL_INTERNAL;
        // 使用新session
        ServerSession session = createNestedSession(false);
        Connection conn = createConnection(session, getUser().getName(), url);
        if (nestedConnections == null) {
            nestedConnections = new ArrayList<>();
            nestedConnectionSessions = new ArrayList<>();
        }
        nestedConnections.add(conn);
        nestedConnectionSessions.add(session);
        return conn;
    }

    /**
     * Create a nested connection whose statements execute in this session's
     * current transaction (used by triggers). Sharing the parent transaction
     * makes trigger DML atomic with the outer statement/transaction, avoids
     * independent child commits, and lets parent/child access the same
     * schema/sequence/row locks reentrantly.
     */
    public Connection createTriggerConnection(boolean columnList) {
        String url = columnList ? Constants.CONN_URL_COLUMNLIST : Constants.CONN_URL_INTERNAL;
        ServerSession child = database.createSession(getUser(), getScheduler());
        child.setAutoCommit(false);
        copySessionSettingsTo(child);
        child.transaction = getTransaction();
        child.sharedTransactionParent = this;
        Connection conn = createConnection(child, getUser().getName(), url);
        if (nestedConnections == null) {
            nestedConnections = new ArrayList<>();
            nestedConnectionSessions = new ArrayList<>();
        }
        nestedConnections.add(conn);
        nestedConnectionSessions.add(child);
        return conn;
    }

    public ServerSession getSharedTransactionParent() {
        return sharedTransactionParent;
    }

    private void copySessionSettingsTo(ServerSession child) {
        child.lockTimeout = lockTimeout;
        child.queryTimeout = queryTimeout;
        child.currentSchemaName = currentSchemaName;
        child.schemaSearchPath = schemaSearchPath;
        child.transactionIsolationLevel = transactionIsolationLevel;
    }

    private void removeClosedNestedConnection(ServerSession child) {
        if (nestedConnectionSessions != null) {
            int index = nestedConnectionSessions.indexOf(child);
            if (index >= 0) {
                nestedConnectionSessions.remove(index);
                if (nestedConnections != null && index < nestedConnections.size()) {
                    nestedConnections.remove(index);
                }
            }
        }
    }

    public void closeNestedConnection(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.close();
        } catch (Throwable ignore) {
        } finally {
            if (nestedConnections != null) {
                int index = nestedConnections.indexOf(conn);
                if (index >= 0) {
                    nestedConnections.remove(index);
                    if (nestedConnectionSessions != null
                            && index < nestedConnectionSessions.size()) {
                        nestedConnectionSessions.remove(index);
                    }
                }
            }
        }
    }

    private ArrayList<Lock> getLockStack() {
        return getSharedRootSession().locks;
    }

    private ServerSession getSharedRootSession() {
        ServerSession s = this;
        int depth = 0;
        while (s.sharedTransactionParent != null && depth++ < 1024) {
            s = s.sharedTransactionParent;
        }
        return s;
    }

    @Override
    public void setAutoCommit(boolean autoCommit) {
        if (sharedTransactionParent != null && autoCommit)
            throw DbException.get(ErrorCode.COMMIT_ROLLBACK_NOT_ALLOWED);
        super.setAutoCommit(autoCommit);
    }

    public long getMaxNestedTransactionId() {
        if (nestedSessions == null)
            return 0;
        long max = 0;
        for (ServerSession s : nestedSessions) {
            long tid = s.getTransaction().getTransactionId();
            if (tid > max)
                max = tid;
        }
        return max;
    }

    public ServerSession createNestedSession() {
        return createNestedSession(true);
    }

    private ServerSession createNestedSession(boolean add) {
        if (sharedTransactionParent != null) {
            ServerSession session = database.createSession(getUser(), getScheduler());
            session.setAutoCommit(false);
            copySessionSettingsTo(session);
            session.transaction = getTransaction();
            session.sharedTransactionParent = this;
            if (add) {
                if (nestedSessions == null) {
                    nestedSessions = new ArrayList<>();
                }
                nestedSessions.add(session);
            }
            return session;
        }
        ServerSession session = database.createSession(getUser(), getScheduler());
        session.setAutoCommit(isAutoCommit());
        if (add) {
            if (nestedSessions == null) {
                nestedSessions = new ArrayList<>();
            }
            nestedSessions.add(session);
        }
        session.getTransaction().setParentTransaction(getTransaction());
        return session;
    }

    public static Connection createConnection(ServerSession session, String user, String url) {
        try {
            Class<?> jdbcConnectionClass = Class.forName(Constants.REFLECTION_JDBC_CONNECTION);
            Connection conn = (Connection) jdbcConnectionClass
                    .getConstructor(Session.class, String.class, String.class, String.class)
                    .newInstance(session, user, url, session.getDatabase().getName());
            if (!session.isAutoCommit())
                conn.setAutoCommit(false);
            return conn;
        } catch (Exception e) {
            throw DbException.convert(e);
        }
    }

    @Override
    public DataHandler getDataHandler() {
        return currentDataHandler;
    }

    public void setDataHandler(DataHandler dh) {
        currentDataHandler = dh;
    }

    public void addDataHandler(int tableId, DataHandler dataHandler) {
        if (dataHandlers == null) {
            dataHandlers = new HashMap<>();
        }
        dataHandlers.put(tableId, dataHandler);
    }

    public void unlinkAtCommit(ValueLob v) {
        if (DbException.ASSERT) {
            DbException.assertTrue(v.isLinked());
        }
        if (unlinkLobMapAtCommit == null) {
            unlinkLobMapAtCommit = new HashMap<>();
        }
        unlinkLobMapAtCommit.put(v.toString(), v);
        containsLargeObject = true;
    }

    public void unlinkAtRollback(ValueLob v) {
        if (DbException.ASSERT) {
            DbException.assertTrue(v.isLinked());
        }
        if (unlinkLobMapAtRollback == null) {
            unlinkLobMapAtRollback = new HashMap<>();
        }
        unlinkLobMapAtRollback.put(v.toString(), v);
        containsLargeObject = true;
    }

    /**
     * Get the next system generated identifiers. The identifier returned does
     * not occur within the given SQL statement.
     *
     * @param sql the SQL statement
     * @return the new identifier
     */
    public String getNextSystemIdentifier(String sql) {
        String identifier;
        do {
            identifier = SYSTEM_IDENTIFIER_PREFIX + systemIdentifier++;
        } while (sql.indexOf(identifier) >= 0);
        return identifier;
    }

    /**
     * Add a procedure to this session.
     *
     * @param procedure the procedure to add
     */
    public void addProcedure(Procedure procedure) {
        if (procedures == null) {
            procedures = database.newStringMap();
        }
        procedures.put(procedure.getName(), procedure);
    }

    /**
     * Remove a procedure from this session.
     *
     * @param name the name of the procedure to remove
     */
    public void removeProcedure(String name) {
        if (procedures != null) {
            procedures.remove(name);
        }
    }

    /**
     * Get the procedure with the given name, or null
     * if none exists.
     *
     * @param name the procedure name
     * @return the procedure or null
     */
    public Procedure getProcedure(String name) {
        if (procedures == null) {
            return null;
        }
        return procedures.get(name);
    }

    public void setSchemaSearchPath(String[] schemas) {
        modificationId++;
        this.schemaSearchPath = schemas;
    }

    public String[] getSchemaSearchPath() {
        return schemaSearchPath;
    }

    @Override
    public int hashCode() {
        return id;
    }

    @Override
    public String toString() {
        return "#" + id + " (user: " + user.getName() + ")";
    }

    /**
     * Begin a transaction.
     */
    public void begin() {
        autoCommitAtTransactionEnd = true;
        autoCommit = false;
    }

    public long getSessionStart() {
        return sessionStart;
    }

    public long getTransactionStart() {
        if (transactionStart == 0) {
            transactionStart = System.currentTimeMillis();
        }
        return transactionStart;
    }

    public Lock[] getLocks() {
        // copy the data without synchronizing
        ArrayList<Lock> lockStack = getLockStack();
        int size = lockStack.size();
        ArrayList<Lock> copy = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            try {
                copy.add(lockStack.get(i));
            } catch (Exception e) {
                // ignore
                break;
            }
        }
        Lock[] list = new Lock[copy.size()];
        copy.toArray(list);
        return list;
    }

    /**
     * Remember the result set and close it as soon as the transaction is
     * committed (if it needs to be closed). This is done to delete temporary
     * files as soon as possible, and free object ids of temporary tables.
     *
     * @param result the temporary result set
     */
    public void addTemporaryResult(Result result) {
        if (!result.needToClose()) {
            return;
        }
        if (temporaryResults == null) {
            temporaryResults = new HashSet<>();
        }
        if (temporaryResults.size() < 100) {
            // reference at most 100 result sets to avoid memory problems
            temporaryResults.add(result);
        }
    }

    /**
     * Close all temporary result set. This also deletes all temporary files
     * held by the result sets.
     */
    public void closeTemporaryResults() {
        if (temporaryResults != null) {
            for (Result result : temporaryResults) {
                result.close();
            }
            temporaryResults = null;
        }
    }

    public void setQueryTimeout(int queryTimeout) {
        int max = database.getSettings().maxQueryTimeout;
        if (max != 0 && (max < queryTimeout || queryTimeout == 0)) {
            // the value must be at most max
            queryTimeout = max;
        }
        this.queryTimeout = queryTimeout;
        // must reset the cancel at here,
        // otherwise it is still used
        this.cancelAt = 0;
    }

    public int getQueryTimeout() {
        return queryTimeout;
    }

    public int getModificationId() {
        return modificationId;
    }

    @Override
    public void setConnectionInfo(ConnectionInfo ci) {
        connectionInfo = ci;
    }

    @Override
    public ConnectionInfo getConnectionInfo() {
        return connectionInfo;
    }

    public Value getTransactionId() {
        Transaction t = transaction;
        if (t == null) {
            return ValueNull.INSTANCE;
        }
        return ValueString.get(Long.toString(t.getTransactionId()));
    }

    /**
     * Get the next object id.
     *
     * @return the next object id
     */
    public int nextObjectId() {
        return objectId++;
    }

    @Override
    public Transaction getTransaction() {
        if (closed || (closing && Thread.currentThread() != closingThread)) {
            throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "session closed");
        }
        Transaction t = transaction;
        if (t != null) {
            // 事务可能已经被异步提交或回滚了，不能再把已结束的事务返回给调用方，
            // 否则后续每条语句都会报Transaction is closed
            if (!t.isClosed())
                return t;
            transaction = null;
        }

        RunMode runMode = getRunMode();
        t = database.getTransactionEngine().beginTransaction(runMode, transactionIsolationLevel,
                getScheduler());
        t.setSession(this);

        sessionStatus = SessionStatus.TRANSACTION_NOT_COMMIT;
        this.transaction = t;
        if (executingStatements > 0) {
            // 命令执行期间旧事务结束后新建的事务，其回滚边界从当前事务的起点开始；
            // 已存在的旧锁留给旧事务的unlockAll处理，不能算作当前命令新增锁。
            currentCommandTransaction = t;
            currentCommandSavepointId = t.getSavepointId();
            currentCommandUndoLogId = t.getCurrentUndoLogId();
            currentCommandSavepointWatermark = t.getSavepointCreationWatermark();
            currentCommandSideEffectSequence = t.getSideEffectSequence();
            currentCommandLockIndex = locks.size();
            currentCommandNestedConnectionIndex = nestedConnections == null ? 0
                    : nestedConnections.size();
            currentCommandTdoSequence = TransactionalDbObjects.getChangeSequence();
        }
        return t;
    }

    /**
     * 返回当前会话已经打开的事务，但绝不创建新事务。
     * 如果事务还没开始或已经结束(closed)，返回 null。
     */
    public Transaction peekTransaction() {
        Transaction t = transaction;
        if (t == null || t.isClosed())
            return null;
        return t;
    }

    public SQLParser getParser() {
        return createParser();
    }

    private static final AtomicReferenceFieldUpdater<ServerSession, SessionStatus> statusUpdater = //
            AtomicReferenceFieldUpdater.newUpdater(ServerSession.class, SessionStatus.class,
                    "sessionStatus");

    private volatile SessionStatus sessionStatus = SessionStatus.TRANSACTION_NOT_START;

    @Override
    public SessionStatus getStatus() {
        // 如果session的调度器检测到session处于等待状态时要尝试一下主动唤醒，
        // 否则在新session中加锁有可能导致旧session一直占用锁从而陷入死循环
        if (sessionStatus == SessionStatus.WAITING) {
            wakeUpIfNeeded();
        }
        return sessionStatus;
    }

    public boolean needYieldOrWait() {
        SessionStatus status = getStatus();
        return status == SessionStatus.STATEMENT_YIELDED || status == SessionStatus.WAITING;
    }

    @Override
    public boolean compareAndSet(SessionStatus expect, SessionStatus update) {
        return statusUpdater.compareAndSet(this, expect, update);
    }

    @Override
    public void setStatus(SessionStatus sessionStatus) {
        this.sessionStatus = sessionStatus;
    }

    // 等锁状态打包成不可变对象整体替换，其他线程(比如调度线程)读到的总是一致的快照
    private static class LockWaitInfo {
        final ServerSession lockedBy; // 持有锁的事务所在的session，可能为null
        final Transaction lockedByTransaction;
        final Object lockedObject;
        final long lockStartTime;

        LockWaitInfo(ServerSession lockedBy, Transaction lockedByTransaction, Object lockedObject,
                long lockStartTime) {
            this.lockedBy = lockedBy;
            this.lockedByTransaction = lockedByTransaction;
            this.lockedObject = lockedObject;
            this.lockStartTime = lockStartTime;
        }
    }

    private volatile LockWaitInfo lockWaitInfo;

    @Override
    public synchronized void setLockedBy(SessionStatus sessionStatus, Transaction lockedByTransaction,
            Object lockedObject) {
        if (lockedByTransaction != null) {
            LockWaitInfo old = lockWaitInfo;
            // 重试时不能重置等待起点，否则LOCK_TIMEOUT永远不会触发
            long lockStartTime = old != null ? old.lockStartTime : System.currentTimeMillis();
            Session s = lockedByTransaction.getSession();
            lockWaitInfo = new LockWaitInfo(s instanceof ServerSession ? (ServerSession) s : null,
                    lockedByTransaction, lockedObject, lockStartTime);
        } else {
            lockWaitInfo = null;
        }
        this.sessionStatus = sessionStatus;
    }

    private InternalScheduler scheduler;

    @Override
    public InternalScheduler getScheduler() {
        return scheduler;
    }

    @Override
    public void setScheduler(InternalScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public void setScheduler(Scheduler scheduler) {
        this.scheduler = (InternalScheduler) scheduler;
    }

    @Override
    public <T> AsyncCallback<T> createCallback() {
        return AsyncCallback.create(SchedulerThread.isScheduler());
    }

    @Override
    public <T> AsyncCallback<T> createCallback(boolean async) {
        return createCallback();
    }

    private volatile boolean syncMode = true;

    public boolean isSyncMode() {
        return syncMode;
    }

    private void toSyncMode() {
        syncMode = true;
        // Scheduler scheduler = getScheduler();
        // scheduler.removeSession(this);
    }

    private void toAsyncMode() {
        syncMode = false;
        // Scheduler scheduler = getScheduler();
        // scheduler.addSession(this);
    }

    @Override
    public <T> void execute(boolean async, AsyncCallback<T> ac, AsyncTask task) {
        AsyncTask wrappedTask = () -> {
            final InternalSession previousExecuting = InternalSession
                    .getCurrentExecutingSession();
            InternalSession.setCurrentExecutingSession(this);
            try {
                task.run();
            } finally {
                InternalSession.setCurrentExecutingSession(previousExecuting);
            }
        };
        if (DbException.ASSERT) {
            DbException.assertTrue(
                    getScheduler() == null || getScheduler() == SchedulerThread.currentScheduler());
        }
        try {
            if (SchedulerThread.isScheduler()) {
                getSessionInfo().submitTask(wrappedTask);
            } else {
                if (async) {
                    if (isSyncMode()) {
                        toAsyncMode();
                    }
                    getSessionInfo().submitTask(wrappedTask);
                    getScheduler().wakeUp();
                } else {
                    if (!isSyncMode()) {
                        CountDownLatch latch = new CountDownLatch(1);
                        getSessionInfo().submitTask(() -> {
                            toSyncMode();
                            latch.countDown();
                        });
                        getScheduler().wakeUp();
                        latch.await();
                    }
                    wrappedTask.run();
                }
            }
        } catch (Throwable t) {
            ac.setAsyncResult(t);
        }
    }

    @Override
    public boolean isServer() {
        return true;
    }

    private volatile YieldableCommand yieldableCommand;
    private Runnable closeAfterCommitAction;
    // close-after-commit只登记一次：异步提交期间重复的closeSession/timeout
    // 检查不能反复链式包裹action，否则会形成无限链/StackOverflow/重复close。
    private boolean closeRequested;
    // 异步提交期间(TRANSACTION_COMMITTING)阻止同一session执行下一条命令：
    // ServerSessionInfo.runSessionTasks在当前任务返回后只检查getYieldableCommand()!=null，
    // 不会再检查canExecuteNextCommand，所以用一个不可执行的占位命令让队列在此处停住。
    private static final YieldableCommand COMMITTING_YIELDABLE_COMMAND = new YieldableCommand(-1,
            new PreparedSQLStatement.Yieldable<Object>() {
                @Override
                public void run() {
                }

                @Override
                public void stop() {
                }

                @Override
                public boolean isStopped() {
                    return false;
                }

                @Override
                public Object getResult() {
                    return null;
                }

                @Override
                public int getPriority() {
                    return 0;
                }

                @Override
                public Session getSession() {
                    return null;
                }

                @Override
                public PreparedSQLStatement getStatement() {
                    return null;
                }

                @Override
                public void handleException(Throwable t) {
                }
            }, -1);

    private void endYieldableCommand() {
        yieldableCommand = null;
        // 语句结束了，等锁状态一起清掉，避免下一条语句用到上一条语句的等待起点
        reset();
    }

    @Override
    public synchronized void setYieldableCommand(YieldableCommand yieldableCommand) {
        this.yieldableCommand = yieldableCommand;
    }

    private synchronized void endYieldableCommandIfMatch(YieldableCommand c) {
        if (yieldableCommand == c) {
            yieldableCommand = null;
            reset();
        }
    }

    public synchronized void endYieldableCommandIfMatch(PreparedSQLStatement.Yieldable<?> yieldable) {
        YieldableCommand c = yieldableCommand;
        if (c != null && c.getYieldable() == yieldable) {
            yieldableCommand = null;
            reset();
        }
    }

    /**
     * Whether there is a real in-flight yieldable statement. Unlike
     * getYieldableCommand(), this is false when the session only holds the
     * TRANSACTION_COMMITTING scheduler barrier (protocol COMMIT has no
     * yieldable command), so close paths must use this method to tell an
     * unfinished statement apart from an in-progress async commit.
     */
    public boolean hasActiveYieldableCommand() {
        return yieldableCommand != null;
    }

    /**
     * Register a close action to run once the in-progress async commit leaves
     * TRANSACTION_COMMITTING. Returns false when the session is not currently
     * committing so the caller can close it immediately.
     */
    public boolean registerCloseAfterCommit(Runnable action) {
        if (action == null)
            return false;
        synchronized (this) {
            if (sessionStatus != SessionStatus.TRANSACTION_COMMITTING || closed)
                return false;
            if (!closeRequested && closeAfterCommitAction == null) {
                closeAfterCommitAction = action;
                closeRequested = true;
            }
        }
        // 与提交线程把状态从COMMITTING改回NOT_START存在竞争；加锁后再检查
        // 一次，保证状态已离开COMMITTING时不会漏掉关闭动作。
        notifyCloseAfterCommitIfReady();
        return true;
    }

    /**
     * Whether a close-after-commit request has already been accepted for this
     * session. Timeout checks use this to avoid registering/logging the same
     * close request on every scheduler round while the commit is in flight.
     */
    public boolean isCloseRequested() {
        synchronized (this) {
            return closeRequested;
        }
    }

    public void notifyCloseAfterCommitIfReady() {
        Runnable action;
        synchronized (this) {
            if (closeAfterCommitAction == null
                    || sessionStatus == SessionStatus.TRANSACTION_COMMITTING)
                return;
            action = closeAfterCommitAction;
            closeAfterCommitAction = null;
        }
        try {
            action.run();
        } catch (Throwable t) {
            logger.warn("Close-after-commit action failed", t);
        }
    }

    @Override
    public YieldableCommand getYieldableCommand() {
        YieldableCommand command = yieldableCommand;
        if (command == null && sessionStatus == SessionStatus.TRANSACTION_COMMITTING)
            return COMMITTING_YIELDABLE_COMMAND;
        return command;
    }

    @Override
    public YieldableCommand getYieldableCommand(boolean checkTimeout, TimeoutListener timeoutListener) {
        YieldableCommand c = yieldableCommand;
        if (c == null)
            return null;
        if (c.getYieldable().isStopped()) {
            endYieldableCommandIfMatch(c);
            return null;
        }
        if (cancelAt != 0 && System.currentTimeMillis() >= cancelAt
                && (sessionStatus == SessionStatus.WAITING
                        || sessionStatus == SessionStatus.RETRYING_RETURN_ACK)) {
            if (timeoutListener != null) {
                DbException e = DbException.get(ErrorCode.STATEMENT_WAS_CANCELED);
                timeoutListener.onTimeout(yieldableCommand, e);
                if (sharedTransactionParent != null) {
                    retryForLockTimeout();
                } else {
                    cancelAt = 0;
                    rollback(true);
                }
                return null;
            } else if (sessionStatus == SessionStatus.WAITING) {
                retryForLockTimeout();
            }
        }
        wakeUpIfNeeded();
        // session处于以下状态时不会被当成候选的对象
        switch (sessionStatus) {
        case WAITING:
            if (cancelAt != 0 && System.currentTimeMillis() >= cancelAt) {
                if (timeoutListener != null) {
                    DbException e = DbException.get(ErrorCode.STATEMENT_WAS_CANCELED);
                    timeoutListener.onTimeout(yieldableCommand, e);
                    if (sharedTransactionParent != null) {
                        retryForLockTimeout();
                    } else {
                        cancelAt = 0;
                        rollback(true);
                    }
                } else {
                    // Embedded scheduler has no network timeout listener:
                    // wake the waiting command non-destructively so the owning
                    // thread observes cancelAt and fails with 57014.
                    retryForLockTimeout();
                }
            } else if (checkTimeout) {
                DbException e = buildLockTimeoutError();
                if (e != null) {
                    if (timeoutListener != null)
                        timeoutListener.onTimeout(yieldableCommand, e);
                    if (sharedTransactionParent != null) {
                        // Non-destructive timeout signal; the executing child
                        // thread will surface the error and roll back its command.
                        retryForLockTimeout();
                    } else {
                        rollback(true);
                    }
                }
            }
            // 存储引擎可能通过SchedulerLock提前唤醒，需要重新加上
            LockWaitInfo info = lockWaitInfo;
            if (info != null && info.lockedBy != null) {
                info.lockedBy.addWaitingScheduler(getScheduler());
            }
        case TRANSACTION_COMMITTING:
        case STATEMENT_RUNNING:
            return null;
        }
        return yieldableCommand;
    }

    // 当前事务申请锁失败被挂起时，只是把session变成等待状态，然后用lockedByTransaction指向占有锁的事务，
    // 等lockedByTransaction提交或回滚后，不需要修改被挂起事务的状态，只需要唤醒被挂起事务的调度线程重试即可。
    private void wakeUpIfNeeded() {
        LockWaitInfo info = lockWaitInfo;
        if (info != null && info.lockedByTransaction.isClosed()) {
            reset(SessionStatus.RETRYING_RETURN_ACK);
        }
    }

    // 等锁超时检查，超时返回错误(事务已经回滚)，没超时返回null。
    // 只能在执行这条语句的线程里调用，因为它会回滚事务
    @Override
    public Throwable getLockTimeoutError() {
        DbException e = buildLockTimeoutError();
        if (e != null) {
            if (sharedTransactionParent != null) {
                // A shared trigger child must not roll back the parent
                // transaction; clear only its wait state so the statement
                // error path propagates and rolls back to its command savepoint.
                reset(SessionStatus.TRANSACTION_NOT_START);
            } else {
                rollback(true);
            }
        }
        return e;
    }

    // 只判断等锁是否超时，不改变session状态，可以在其他线程里调用
    @Override
    public boolean isLockWaitTimeout() {
        return buildLockTimeoutError() != null;
    }

    // 等锁超时后只把session标成就绪，让重试这条语句的线程自己抛超时错误，
    // 不能在这里回滚事务或者执行语句，否则会跟执行语句的线程互相破坏状态
    @Override
    public boolean retryForLockTimeout() {
        // 等待起点不能重置，否则重试时又变成从头开始等，LOCK_TIMEOUT永远不会触发
        return compareAndSet(SessionStatus.WAITING, SessionStatus.RETRYING_RETURN_ACK);
    }

    // 只根据快照构造错误，不修改任何状态，可能在其他线程里调用
    private DbException buildLockTimeoutError() {
        LockWaitInfo info = lockWaitInfo;
        Transaction self = transaction;
        if (info == null || self == null)
            return null;
        if (System.currentTimeMillis() - info.lockStartTime <= getLockTimeout())
            return null;
        Transaction lockedByTransaction = info.lockedByTransaction;
        String lockedObjectStr = info.lockedObject == null ? "null" : info.lockedObject.toString();
        // 发生死锁了
        LockWaitInfo lockedByInfo = info.lockedBy != null ? info.lockedBy.lockWaitInfo : null;
        if (lockedByInfo != null && lockedByInfo.lockedByTransaction == self) {
            String msg = getMsg(self.getTransactionId(), this, lockedByTransaction);
            msg += "\r\n" + getMsg(lockedByTransaction.getTransactionId(),
                    lockedByTransaction.getSession(), self);
            msg += ", the locked object: " + lockedObjectStr;
            return DbException.get(ErrorCode.DEADLOCK_1, msg);
        } else {
            String msg = getMsg(self.getTransactionId(), this, lockedByTransaction);
            return DbException.get(ErrorCode.LOCK_TIMEOUT_1, lockedObjectStr, msg);
        }
    }

    private static String getMsg(long tid, InternalSession session, Transaction transaction) {
        return "transaction #" + tid + " in session " + session + " wait for transaction #"
                + transaction.getTransactionId() + " in session " + transaction.getSession();
    }

    public boolean canExecuteNextCommand() {
        if (sessionStatus == SessionStatus.RETRYING
                || sessionStatus == SessionStatus.RETRYING_RETURN_ACK
                || sessionStatus == SessionStatus.TRANSACTION_COMMITTING
                || sessionStatus == SessionStatus.STATEMENT_RUNNING)
            return false;
        // 在同一session中，只有前面一条SQL执行完后才可以执行下一条
        return yieldableCommand == null;
    }

    private synchronized void reset(SessionStatus sessionStatus) {
        this.sessionStatus = sessionStatus;
        reset();
    }

    private void reset() {
        lockWaitInfo = null;
    }

    private void clean() {
        reset();
    }

    @Override
    public void setNetworkTimeout(int milliseconds) {
        if (connectionInfo != null)
            connectionInfo.setNetworkTimeout(milliseconds);
    }

    @Override
    public int getNetworkTimeout() {
        return connectionInfo != null ? connectionInfo.getNetworkTimeout() : -1;
    }

    @Override
    public void cancelStatement(int statementId) {
        PreparedSQLStatement command = currentCommand;
        if (command != null && command.getId() == statementId) {
            cancelAt = System.currentTimeMillis();
        }
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet,
            AckPacketHandler<R, P> ackPacketHandler) {
        throw DbException.getInternalError();
    }

    @Override
    public <R, P extends AckPacket> Future<R> send(Packet packet, int packetId,
            AckPacketHandler<R, P> ackPacketHandler) {
        throw DbException.getInternalError();
    }

    private ExpiringMap<Integer, ManualCloseable> cache; // 缓存PreparedStatement和结果集
    private SmallLRUCache<String, InputStream> lobCache; // 大多数情况下都不使用lob，所以延迟初始化

    private void closeAllCache() {
        if (cache != null) {
            cache.close();
            cache = null;
        }
        if (lobCache != null) {
            for (InputStream in : lobCache.values()) {
                try {
                    in.close();
                } catch (Throwable t) {
                    // ignore
                }
            }
            lobCache = null;
        }
    }

    public void setCache(ExpiringMap<Integer, ManualCloseable> cache) {
        this.cache = cache;
    }

    public void addCache(Integer k, ManualCloseable v) {
        cache.put(k, v);
    }

    public ManualCloseable getCache(Integer k) {
        return cache.get(k);
    }

    public ManualCloseable removeCache(Integer k, boolean ifAvailable) {
        return cache.remove(k, ifAvailable);
    }

    public SmallLRUCache<String, InputStream> getLobCache() {
        if (lobCache == null) {
            lobCache = SmallLRUCache.newInstance(Math.max(SysProperties.SERVER_CACHED_OBJECTS,
                    SysProperties.SERVER_RESULT_SET_FETCH_SIZE * 5));
        }
        return lobCache;
    }

    private int transactionIsolationLevel = Connection.TRANSACTION_READ_COMMITTED; // 默认是读已提交级别

    public int getTransactionIsolationLevel() {
        return transactionIsolationLevel;
    }

    public void setTransactionIsolationLevel(String transactionIsolationLevel) {
        switch (transactionIsolationLevel.toUpperCase()) {
        case "READ_COMMITTED":
            this.transactionIsolationLevel = Connection.TRANSACTION_READ_COMMITTED;
            break;
        case "REPEATABLE_READ":
            this.transactionIsolationLevel = Connection.TRANSACTION_REPEATABLE_READ;
            break;
        case "SERIALIZABLE":
            this.transactionIsolationLevel = Connection.TRANSACTION_SERIALIZABLE;
            break;
        case "READ_UNCOMMITTED":
            this.transactionIsolationLevel = Connection.TRANSACTION_READ_UNCOMMITTED;
            break;
        default:
            throw DbException.getInvalidValueException("transaction isolation level",
                    transactionIsolationLevel);
        }
    }

    public void setTransactionIsolationLevel(int transactionIsolationLevel) {
        switch (transactionIsolationLevel) {
        case Connection.TRANSACTION_READ_COMMITTED:
        case Connection.TRANSACTION_REPEATABLE_READ:
        case Connection.TRANSACTION_SERIALIZABLE:
        case Connection.TRANSACTION_READ_UNCOMMITTED:
            break;
        default:
            throw DbException.getInvalidValueException("transaction isolation level",
                    transactionIsolationLevel);
        }
        this.transactionIsolationLevel = transactionIsolationLevel;
    }

    private String valueVectorFactoryName;

    public String getValueVectorFactoryName() {
        return valueVectorFactoryName;
    }

    public void setValueVectorFactoryName(String valueVectorFactoryName) {
        this.valueVectorFactoryName = valueVectorFactoryName;
    }

    private int expressionCompileThreshold;

    public int getExpressionCompileThreshold() {
        return expressionCompileThreshold;
    }

    public void setExpressionCompileThreshold(int expressionCompileThreshold) {
        this.expressionCompileThreshold = expressionCompileThreshold;
    }

    private String olapOperatorFactoryName;

    public String getOlapOperatorFactoryName() {
        return olapOperatorFactoryName;
    }

    public void setOlapOperatorFactoryName(String olapOperatorFactoryName) {
        this.olapOperatorFactoryName = olapOperatorFactoryName;
    }

    private int olapThreshold;

    public int getOlapThreshold() {
        return olapThreshold;
    }

    public void setOlapThreshold(int olapThreshold) {
        this.olapThreshold = olapThreshold;
    }

    private int olapBatchSize;

    public int getOlapBatchSize() {
        return olapBatchSize;
    }

    public void setOlapBatchSize(int olapBatchSize) {
        this.olapBatchSize = olapBatchSize;
    }

    public Map<String, String> getSettings() {
        Map<String, String> settings = new LinkedHashMap<>(SessionSetting.values().length);
        for (SessionSetting setting : SessionSetting.values()) {
            Object v = "";
            switch (setting) {
            case LOCK_TIMEOUT:
                v = lockTimeout;
                break;
            case QUERY_TIMEOUT:
                v = queryTimeout;
                break;
            case SCHEMA:
                v = currentSchemaName;
                break;
            case SCHEMA_SEARCH_PATH:
                v = schemaSearchPath;
                break;
            case VARIABLE:
                continue;
            case THROTTLE:
                v = throttle;
                break;
            case TRANSACTION_ISOLATION_LEVEL:
                v = transactionIsolationLevel;
                break;
            case VALUE_VECTOR_FACTORY_NAME:
                v = valueVectorFactoryName;
                break;
            case EXPRESSION_COMPILE_THRESHOLD:
                v = expressionCompileThreshold;
                break;
            case OLAP_OPERATOR_FACTORY_NAME:
                v = olapOperatorFactoryName;
                break;
            case OLAP_THRESHOLD:
                v = olapThreshold;
                break;
            case OLAP_BATCH_SIZE:
                v = olapBatchSize;
                break;
            }
            settings.put(setting.name(), v == null ? "null" : v.toString());
        }
        return settings;
    }

    @Override
    public void addWaitingScheduler(Scheduler scheduler) {
        if (getScheduler() != null)
            getScheduler().addWaitingScheduler(scheduler);
    }

    @Override
    public void wakeUpWaitingSchedulers() {
        if (getScheduler() != null)
            getScheduler().wakeUpWaitingSchedulers();
    }

    public void wakeUpWaitingSchedulers(boolean reset) {
        if (getScheduler() != null)
            getScheduler().wakeUpWaitingSchedulers(reset);
    }

    @Override
    public boolean isQueryCommand() {
        PreparedSQLStatement c = currentCommand;
        return c != null && c.isQuery();
    }

    private boolean redoLogEnabled = true;

    @Override
    public boolean isRedoLogEnabled() {
        return redoLogEnabled;
    }

    public void setRedoLogEnabled(boolean redoLogEnabled) {
        this.redoLogEnabled = redoLogEnabled;
    }

    private boolean fastPath;

    public boolean isFastPath() {
        return fastPath;
    }

    public void setFastPath(boolean fastPath) {
        this.fastPath = fastPath;
    }

    private boolean markClosed;

    public void markClosed() {
        markClosed = true;
    }

    public boolean isMarkClosed() {
        return markClosed;
    }

    private SQLEngine sqlEngine;

    public void setSQLEngine(SQLEngine sqlEngine) {
        this.sqlEngine = sqlEngine;
    }

    public SQLParser createParser() {
        if (sqlEngine != null)
            return sqlEngine.createParser(this);
        else
            return database.createParser(this);
    }

    private String version;

    public String getVersion() {
        return version == null ? Constants.getVersion() : version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public int executeUpdateLocal(String sql) {
        return prepareStatementLocal(sql).executeUpdate().get();
    }

    public int executeUpdateLocal(PreparedSQLStatement stmt) {
        return stmt.executeUpdate().get();
    }

    public Result executeQueryLocal(String sql) {
        return prepareStatementLocal(sql).executeQuery(-1).get();
    }

    public Result executeQueryLocal(String sql, int maxRows, boolean scrollable) {
        return prepareStatementLocal(sql).executeQuery(maxRows, scrollable).get();
    }

    public Result executeQueryLocal(PreparedSQLStatement stmt) {
        return stmt.executeQuery(-1).get();
    }

    public Result executeNestedQueryLocal(String sql) {
        // 使用新session
        try (ServerSession session = database.createSession(getUser(), getScheduler())) {
            session.setAutoCommit(isAutoCommit());
            session.getTransaction().setParentTransaction(getTransaction());
            return session.executeQueryLocal(sql);
        }
    }

    @Override
    public void init() {
        ConnectionInfo ci = connectionInfo;
        if (ci == null)
            return;
        String[] keys = ci.getKeys();
        if (keys.length == 0)
            return;
        boolean autoCommit = isAutoCommit();
        setAutoCommit(false);
        setAllowLiterals(true);
        boolean ignoreUnknownSetting = ci.getProperty(ConnectionSetting.IGNORE_UNKNOWN_SETTINGS, false);
        for (String key : ci.getKeys()) {
            if (SessionSetting.contains(key) || DbSetting.contains(key)) {
                try {
                    String sql = "SET " + getDatabase().quoteIdentifier(key) + " '" + ci.getProperty(key)
                            + "'";
                    executeUpdateLocal(sql);
                } catch (DbException e) {
                    if (!ignoreUnknownSetting) {
                        close();
                        throw e;
                    }
                }
            }
        }
        commit();
        setAutoCommit(autoCommit);
        setAllowLiterals(false);
    }

    public void setDeterministic(boolean deterministic) {
    }

    public boolean isValid() {
        return true;
    }

    public boolean isReplicationMode() {
        return false;
    }

    public String getReplicationName() {
        return null;
    }

    public SessionInitAck createSessionInitAck(int clientVersion) {
        return new SessionInitAck(clientVersion, isAutoCommit(), null, getRunMode(), false, 0);
    }

    public Transaction getParentTransaction() {
        return null;
    }
}
