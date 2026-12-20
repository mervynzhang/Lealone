/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.table;

import java.text.CollationKey;
import java.text.Collator;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.Utils;
import com.lealone.db.Constants;
import com.lealone.db.DataHandler;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.auth.Right;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.constraint.ConstraintReferential;
import com.lealone.db.constraint.ConstraintUnique;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexBase;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexOperator;
import com.lealone.db.index.IndexType;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.index.standard.IndexKey;
import com.lealone.db.index.standard.StandardPrimaryIndex;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.Lockable;
import com.lealone.db.result.Result;
import com.lealone.db.row.Row;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.SchemaObjectBase;
import com.lealone.db.schema.Sequence;
import com.lealone.db.schema.TriggerObject;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.value.CompareMode;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.sql.IExpression;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMapCursor;
import com.lealone.storage.page.IPageReference;
import com.lealone.storage.page.PageListener;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.TransactionMapCursor;

/**
 * This is the base class for most tables.
 * A table contains a list of columns and a list of rows.
 *
 * @author H2 Group
 * @author zhh
 */
public abstract class Table extends SchemaObjectBase {

    // 以下两种类型都要持久化表的数据，区别是TYPE_CACHED同样持久化索引数据，而TYPE_MEMORY不持久化索引数据。

    /**
     * The table type that means this table is a regular persistent table.
     */
    public static final int TYPE_CACHED = 0;

    /**
     * The table type that means this table is a regular persistent table.
     */
    public static final int TYPE_MEMORY = 1;

    /**
     * The columns of this table.
     */
    protected volatile Column[] columns;

    /**
     * Protected tables are not listed in the meta data and are excluded when
     * using the SCRIPT command.
     */
    protected boolean isHidden;

    /**
     * The compare mode used for this table.
     */
    private final CompareMode compareMode;
    private volatile HashMap<String, Column> columnMap;
    private final boolean persistIndexes;
    private final boolean persistData;

    private volatile ArrayList<TriggerObject> triggers;
    private ArrayList<Constraint> constraints;
    private ArrayList<Constraint> fireConstraints; // 不包括主键或唯一约束
    private ArrayList<Sequence> sequences;
    private ArrayList<TableView> views;

    private boolean checkForeignKeyConstraints = true;
    private boolean onCommitDrop;
    private boolean onCommitTruncate;
    private Row nullRow;

    private volatile int version;
    private String packageName;
    private String codePath;
    // Set when an explicit ROLLBACK cannot atomically restore a table layout
    // (for example a concurrent committed row value no longer convertible to
    // the old column type). The table must fail loudly instead of serving a
    // half-restored schema/row layout.
    private volatile RuntimeException layoutUnavailableError;

    public interface PendingLayoutRestore {
        boolean restore(ServerSession session);
    }

    // A retryable CHANGE TYPE rollback that could not complete because a
    // concurrent writer's row/index state is still uncommitted. Access is
    // failed closed with retryable LOCK_TIMEOUT until a retry succeeds; a
    // non-retryable failure still marks the layout unavailable.
    private volatile PendingLayoutRestore pendingLayoutRestore;
    private final Object pendingLayoutRestoreMonitor = new Object();
    private static final class PendingStandardIndexRepair {
        final Column[] oldColumns;
        final Column[] newColumns;
        final int changedPosition;

        PendingStandardIndexRepair(Column[] oldColumns, Column[] newColumns,
                int changedPosition) {
            this.oldColumns = oldColumns;
            this.newColumns = newColumns;
            this.changedPosition = changedPosition;
        }
    }

    private final Object pendingStandardIndexRepairLock = new Object();
    private final ArrayList<PendingStandardIndexRepair> pendingStandardIndexRepairs = new ArrayList<>();
    private final ThreadLocal<Boolean> PENDING_STD_REPAIR_EXECUTING = ThreadLocal
            .withInitial(() -> Boolean.FALSE);
    private final Object durableCorrectionLock = new Object();
    private static final java.util.Set<Table> TABLES_WITH_PENDING_RESTORE = java.util.concurrent.ConcurrentHashMap
            .newKeySet();
    private static final ThreadLocal<Integer> PENDING_LAYOUT_RESTORE_DEPTH = new ThreadLocal<>();

    protected static boolean isExecutingPendingLayoutRestore() {
        Integer depth = PENDING_LAYOUT_RESTORE_DEPTH.get();
        return depth != null && depth.intValue() > 0;
    }

    public boolean hasPendingLayoutRestore() {
        return pendingLayoutRestore != null;
    }

    public boolean isRetryableLayoutConcurrencyError(Throwable t) {
        return t instanceof DbException
                && ((DbException) t).getErrorCode() == ErrorCode.LOCK_TIMEOUT_1;
    }

    public void setPendingLayoutRestore(PendingLayoutRestore restore) {
        if (restore == null) {
            clearPendingLayoutRestore(null);
            return;
        }
        synchronized (pendingLayoutRestoreMonitor) {
            PendingLayoutRestore existing = pendingLayoutRestore;
            if (existing == null) {
                pendingLayoutRestore = restore;
            } else if (existing != restore) {
                // Stacked DDL rollback actions are executed in reverse order and
                // may each register a retryable restore. Keep them as an ordered
                // FIFO chain: the earlier registered (later DDL) restore finishes
                // first, then the next one runs, so the table unwinds all the way
                // to the transaction-start layout instead of overwriting/skipping.
                pendingLayoutRestore = session -> {
                    if (!existing.restore(session)) {
                        return false;
                    }
                    return restore.restore(session);
                };
            }
            TABLES_WITH_PENDING_RESTORE.add(this);
        }
        scheduleDeferredCleanup(() -> runPendingLayoutRestoreBackground());
    }

    private void clearPendingLayoutRestore(PendingLayoutRestore expected) {
        synchronized (pendingLayoutRestoreMonitor) {
            if (expected == null || pendingLayoutRestore == expected) {
                pendingLayoutRestore = null;
                TABLES_WITH_PENDING_RESTORE.remove(this);
            }
        }
    }

    public static boolean retryAllPendingLayoutRestores(ServerSession session) {
        if (TABLES_WITH_PENDING_RESTORE.isEmpty()) {
            return false;
        }
        Database db = session == null ? null : session.getDatabase();
        ArrayList<Table> pending = new ArrayList<>(TABLES_WITH_PENDING_RESTORE);
        boolean retriedAny = false;
        for (int i = 0; i < pending.size(); i++) {
            Table table = pending.get(i);
            if (table == null)
                continue;
            if (db != null && table.database != null && table.database != db
                    && table.database.getId() != db.getId())
                continue;
            table.retryPendingLayoutRestore(session);
            retriedAny = true;
        }
        return retriedAny;
    }

    /**
     * Retry pending layout restores only for tables mentioned by the DDL SQL.
     * An unrelated pending restore must not block another table's DDL.
     */
    public static boolean retryPendingLayoutRestoresForSql(ServerSession session,
            String sql) {
        if (TABLES_WITH_PENDING_RESTORE.isEmpty()) {
            return false;
        }
        Database db = session == null ? null : session.getDatabase();
        String lowerSql = sql == null ? null : sql.toLowerCase(java.util.Locale.ROOT);
        ArrayList<Table> pending = new ArrayList<>(TABLES_WITH_PENDING_RESTORE);
        boolean retriedAny = false;
        for (int i = 0; i < pending.size(); i++) {
            Table table = pending.get(i);
            if (table == null)
                continue;
            if (db != null && table.database != null && table.database != db
                    && table.database.getId() != db.getId())
                continue;
            if (sql != null && !sqlMentionsTable(sql, lowerSql, table.getName()))
                continue;
            table.retryPendingLayoutRestore(session);
            retriedAny = true;
        }
        return retriedAny;
    }

    private static boolean sqlMentionsTable(String sql, String lowerSql, String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        // Exact quoted identifier (with doubled-quote escaping) preserves
        // case-sensitive table names.
        String quoted = "\"" + name.replace("\"", "\"\"") + "\"";
        if (sql.contains(quoted)) {
            return true;
        }
        String lowerName = name.toLowerCase(java.util.Locale.ROOT);
        int from = 0;
        while (from <= lowerSql.length() - lowerName.length()) {
            int idx = lowerSql.indexOf(lowerName, from);
            if (idx < 0) {
                return false;
            }
            char before = idx > 0 ? lowerSql.charAt(idx - 1) : ' ';
            char after = idx + lowerName.length() < lowerSql.length()
                    ? lowerSql.charAt(idx + lowerName.length())
                    : ' ';
            if (!isSqlIdentifierChar(before) && !isSqlIdentifierChar(after)) {
                return true;
            }
            from = idx + 1;
        }
        return false;
    }

    private static boolean isSqlIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#';
    }

    public void retryPendingLayoutRestore(ServerSession session) {
        PendingLayoutRestore restore = pendingLayoutRestore;
        if (restore == null) {
            return;
        }
        if (isInvalid() || database == null) {
            clearPendingLayoutRestore(null);
            return;
        }
        Integer depth = PENDING_LAYOUT_RESTORE_DEPTH.get();
        if (depth != null && depth.intValue() > 0) {
            return;
        }
        synchronized (pendingLayoutRestoreMonitor) {
            restore = pendingLayoutRestore;
            if (restore == null) {
                return;
            }
            if (isInvalid() || database == null) {
                clearPendingLayoutRestore(null);
                return;
            }
            if (session == null) {
                // Low-level/null-session access must never execute the restore
                // with a null session (which would NPE and turn a transient
                // state into a permanently unavailable table).
                ServerSession cleanup = createLayoutRestoreCleanupSession(database);
                if (cleanup == null) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1, "table " + getName(),
                            "pending CHANGE TYPE rollback needs an internal session");
                }
                try {
                    retryPendingLayoutRestore(cleanup);
                    closeLayoutRestoreCleanupSession(cleanup, true);
                    cleanup = null;
                } finally {
                    closeLayoutRestoreCleanupSession(cleanup, false);
                }
                return;
            }
            PENDING_LAYOUT_RESTORE_DEPTH.set(Integer.valueOf(1));
            try {
                boolean done;
                try {
                    done = restore.restore(session);
                } catch (RuntimeException e) {
                    if (isRetryableLayoutConcurrencyError(e)) {
                        throw e;
                    }
                    if (pendingLayoutRestore == restore) {
                        clearPendingLayoutRestore(restore);
                    }
                    markLayoutUnavailable(e);
                    throw e;
                }
                if (done) {
                    if (pendingLayoutRestore == restore) {
                        clearPendingLayoutRestore(restore);
                    }
                    return;
                }
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1, "table " + getName(),
                        "pending CHANGE TYPE rollback is still blocked");
            } finally {
                PENDING_LAYOUT_RESTORE_DEPTH.remove();
            }
        }
    }

    protected static ServerSession createLayoutRestoreCleanupSession(Database db) {
        if (db == null || !db.isInitialized()) {
            return null;
        }
        ServerSession cleanup = new ServerSession(db, db.getSystemUser(), -1);
        ServerSession systemSession = db.getSystemSession();
        if (systemSession != null) {
            cleanup.setScheduler(systemSession.getScheduler());
        }
        cleanup.setAutoCommit(false);
        cleanup.getTransaction();
        return cleanup;
    }

    protected static boolean closeLayoutRestoreCleanupSession(ServerSession cleanup,
            boolean commit) {
        if (cleanup == null) {
            return false;
        }
        boolean committed = false;
        if (commit) {
            try {
                cleanup.commit();
                committed = true;
            } catch (Throwable e) {
                try {
                    cleanup.rollback();
                } catch (Throwable ignore) {
                }
            }
        } else {
            try {
                cleanup.rollback();
            } catch (Throwable ignore) {
            }
        }
        try {
            cleanup.setAutoCommit(true);
        } catch (Throwable ignore) {
        }
        Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
        if (publishDepth != null && publishDepth.intValue() > 0) {
            // Never call Database.removeSession (synchronized on Database)
            // while holding the layout publish gate: a concurrent createSession
            // holds the Database monitor and waits for the publish gate.
            final ServerSession toClose = cleanup;
            scheduleDeferredCleanup(() -> {
                try {
                    toClose.close();
                } catch (Throwable ignore) {
                }
                return true;
            });
        } else {
            try {
                cleanup.close();
            } catch (Throwable ignore) {
            }
        }
        return committed;
    }

    public static ServerSession createInternalCleanupSession(Database db) {
        return createLayoutRestoreCleanupSession(db);
    }

    public static void closeInternalCleanupSession(ServerSession cleanup, boolean commit) {
        closeLayoutRestoreCleanupSession(cleanup, commit);
    }

    private boolean runPendingLayoutRestoreBackground() {
        PendingLayoutRestore restore = pendingLayoutRestore;
        if (restore == null) {
            return true;
        }
        Database db = database;
        if (db == null || !db.isInitialized()) {
            return true;
        }
        ServerSession cleanup = null;
        boolean done = false;
        try {
            cleanup = createLayoutRestoreCleanupSession(db);
            if (cleanup == null) {
                return true;
            }
            retryPendingLayoutRestore(cleanup);
            done = pendingLayoutRestore == null || pendingLayoutRestore != restore;
            if (done) {
                closeLayoutRestoreCleanupSession(cleanup, true);
                cleanup = null;
            }
            return done;
        } catch (Throwable t) {
            return pendingLayoutRestore == null || pendingLayoutRestore != restore;
        } finally {
            closeLayoutRestoreCleanupSession(cleanup, false);
        }
    }

    public void markLayoutUnavailable(Throwable cause) {
        if (layoutUnavailableError == null) {
            DbException e = DbException.convert(cause);
            layoutUnavailableError = DbException.getInternalError(
                    "Table layout rollback failed for " + getName() + " (id=" + getId()
                            + "); the table is unavailable until manually recovered: "
                            + e.getMessage());
        }
    }

    public RuntimeException getLayoutUnavailableError() {
        return layoutUnavailableError;
    }

    protected void checkLayoutAvailable() {
        RuntimeException e = layoutUnavailableError;
        if (e != null) {
            throw e;
        }
        reconcilePendingStandardIndexes();
        checkPendingStandardIndexReconcileError();
        if (!isExecutingPendingStandardIndexRepair()) {
            if (!isExecutingPendingLayoutRestore()) {
                retryPendingStandardIndexRepairIfAny();
                throwIfPendingStandardIndexRepair();
            }
        }
    }

    // Table layout (columns + version + alter-history visibility) is published
    // atomically under this lock. Only short in-memory publish/rollback steps
    // may hold the write lock: never hold it across a user transaction, a
    // transaction lock wait or a scheduler/storage async yield.
    private final ReentrantReadWriteLock layoutLock = new ReentrantReadWriteLock();
    private static final ThreadLocal<Long> LAYOUT_PUBLISH_DEADLINE = new ThreadLocal<>();

    protected static long getCurrentLayoutPublishDeadline() {
        Long deadline = LAYOUT_PUBLISH_DEADLINE.get();
        return deadline == null ? -1L : deadline.longValue();
    }
    // Serializes publishers on this table between waiting for an existing
    // publisher and claiming publish ownership. Without it two threads can
    // both observe layoutPublishing == false and race to overwrite
    // layoutPublishOwner/layoutLock, leaving the write lock owned by one
    // thread while another thread's owner fields win (leaked layout lock).
    private final java.util.concurrent.locks.ReentrantLock layoutPublishStartLock = new java.util.concurrent.locks.ReentrantLock();

    // Global prepare/publish coordination: statement parse+prepare must not
    // observe a table layout swap halfway through (expression columns resolved
    // before publish and index plan built after publish would carry
    // inconsistent column ids). A publish sets a global publish intent before
    // it drains statement leases; new prepares without a layout lease wait for
    // the publish to finish, while nested prepares of an already executing
    // statement (which holds a layout lease) and the publishing DDL thread
    // itself are allowed so a publisher never deadlocks against a reader that
    // re-enters prepare. The publisher never holds a global write lock while
    // waiting for statement leases to drain.
    private static final Object LAYOUT_PREPARE_GATE = new Object();
    private static int activeLayoutPrepares;
    private static int pendingLayoutPublishes;
    private static final ThreadLocal<Integer> LAYOUT_PREPARE_DEPTH = new ThreadLocal<>();
    private static final ThreadLocal<Integer> LAYOUT_PUBLISH_DEPTH = new ThreadLocal<>();
    private static final ThreadLocal<Integer> LAYOUT_PUMP_DEPTH = new ThreadLocal<>();
    private static final Object THREAD_LAYOUT_LEASE_LOCK = new Object();
    private static final IdentityHashMap<Thread, Integer> THREAD_LAYOUT_LEASES = new IdentityHashMap<>();

    private static void adjustThreadLayoutLeaseCount(Thread owner, int delta) {
        if (owner == null) {
            return;
        }
        synchronized (THREAD_LAYOUT_LEASE_LOCK) {
            Integer current = THREAD_LAYOUT_LEASES.get(owner);
            int next = (current == null ? 0 : current.intValue()) + delta;
            if (next <= 0) {
                THREAD_LAYOUT_LEASES.remove(owner);
            } else {
                THREAD_LAYOUT_LEASES.put(owner, Integer.valueOf(next));
            }
        }
    }

    private static boolean threadHoldsAnyLayoutLease(Thread thread) {
        if (thread == null) {
            return false;
        }
        synchronized (THREAD_LAYOUT_LEASE_LOCK) {
            Integer current = THREAD_LAYOUT_LEASES.get(thread);
            return current != null && current.intValue() > 0;
        }
    }

    private static boolean currentThreadMayPrepareDuringPublish() {
        Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
        if (publishDepth != null && publishDepth.intValue() > 0) {
            return true;
        }
        Integer pumpDepth = LAYOUT_PUMP_DEPTH.get();
        if (pumpDepth != null && pumpDepth.intValue() > 0) {
            return true;
        }
        return threadHoldsAnyLayoutLease(Thread.currentThread());
    }

    public static void lockLayoutPrepare() {
        Integer depth = LAYOUT_PREPARE_DEPTH.get();
        int d = depth == null ? 0 : depth.intValue();
        if (d > 0) {
            LAYOUT_PREPARE_DEPTH.set(Integer.valueOf(d + 1));
            return;
        }
        boolean interrupted = false;
        Thread current = Thread.currentThread();
        synchronized (LAYOUT_PREPARE_GATE) {
            while (pendingLayoutPublishes > 0 && !currentThreadMayPrepareDuringPublish()) {
                try {
                    LAYOUT_PREPARE_GATE.wait(10);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            activeLayoutPrepares++;
        }
        LAYOUT_PREPARE_DEPTH.set(Integer.valueOf(1));
        if (interrupted) {
            current.interrupt();
        }
    }

    public static void unlockLayoutPrepare() {
        Integer depth = LAYOUT_PREPARE_DEPTH.get();
        int d = depth == null ? 0 : depth.intValue();
        if (d <= 1) {
            LAYOUT_PREPARE_DEPTH.remove();
            if (d == 1) {
                synchronized (LAYOUT_PREPARE_GATE) {
                    if (activeLayoutPrepares > 0) {
                        activeLayoutPrepares--;
                    }
                    if (activeLayoutPrepares == 0) {
                        LAYOUT_PREPARE_GATE.notifyAll();
                    }
                }
            }
        } else {
            LAYOUT_PREPARE_DEPTH.set(Integer.valueOf(d - 1));
        }
    }

    // Statement-level layout leases: DML/query yieldables pin the table layout
    // for the duration of the statement (a short lease, never a user
    // transaction). DDL layout publishes wait until active statement leases
    // drain, then swap columns/version/history while new statements wait.
    private final Object layoutGate = new Object();
    private int activeLayoutLeases;
    private int layoutPublishWaiters;
    private boolean layoutPublishing;
    private Thread layoutPublishOwner;
    private int layoutPublishDepth;
    // Set while destructive/index-detaching DDL transactions are uncommitted
    // (DROP TABLE/DROP INDEX/DROP CONSTRAINT). Each owning transaction holds a
    // gate mode; multiple owners may coexist (for example an uncommitted DROP
    // TABLE plus a concurrent DROP INDEX), and clearing one owner must never
    // drop another owner's gate. A full gate (blocks reads and writes) always
    // dominates a write-only gate (constraint drop).
    private static final int DROP_GATE_WRITE_ONLY = 1;
    private static final int DROP_GATE_FULL = 2;
    private final Object dropGateLock = new Object();
    private IdentityHashMap<Transaction, Integer> dropGateOwners;
    // Per-thread reentrant lease depth. Keyed by the thread that acquired the
    // lease (not the thread that later releases it), so a yieldable released
    // from another scheduler thread cannot leave a stale depth behind.
    private final HashMap<Thread, Integer> localLayoutLeaseDepths = new HashMap<>();
    private final ThreadLocal<Integer> layoutPumpDepth = new ThreadLocal<>();

    public static final class LayoutLease {
        final Table table;
        final Thread owner;
        final ServerSession session;
        boolean released;

        LayoutLease(Table table, Thread owner, ServerSession session) {
            this.table = table;
            this.owner = owner;
            this.session = session;
        }

        public Table getTable() {
            return table;
        }
    }

    private static final Object SESSION_LEASE_LOCK = new Object();
    private static final IdentityHashMap<ServerSession, ArrayList<LayoutLease>> SESSION_LAYOUT_LEASES = new IdentityHashMap<>();

    private static void registerSessionLease(ServerSession session, LayoutLease lease) {
        if (session == null) {
            return;
        }
        synchronized (SESSION_LEASE_LOCK) {
            ArrayList<LayoutLease> leases = SESSION_LAYOUT_LEASES.get(session);
            if (leases == null) {
                leases = new ArrayList<>(2);
                SESSION_LAYOUT_LEASES.put(session, leases);
            }
            leases.add(lease);
        }
    }

    private static void unregisterSessionLease(LayoutLease lease) {
        if (lease.session == null) {
            return;
        }
        synchronized (SESSION_LEASE_LOCK) {
            ArrayList<LayoutLease> leases = SESSION_LAYOUT_LEASES.get(lease.session);
            if (leases != null) {
                leases.remove(lease);
                if (leases.isEmpty()) {
                    SESSION_LAYOUT_LEASES.remove(lease.session);
                }
            }
        }
    }

    /**
     * Release every layout lease held on behalf of a session. Used before a
     * session rolls back/commits so DDL rollback/commit handlers (which need
     * the layout publish gate) cannot deadlock against the failing statement's
     * own lease.
     */
    public static void releaseLayoutLeasesForSession(ServerSession session) {
        if (session == null) {
            return;
        }
        ArrayList<LayoutLease> leases;
        synchronized (SESSION_LEASE_LOCK) {
            leases = SESSION_LAYOUT_LEASES.remove(session);
        }
        if (leases != null) {
            for (int i = 0; i < leases.size(); i++) {
                LayoutLease lease = leases.get(i);
                if (lease != null) {
                    lease.table.releaseLayoutLease(lease);
                }
            }
        }
    }

    // Per-thread suppression flag used while scanning raw rows for snapshots
    // and validation. Earlier code temporarily set table version to 0, which
    // corrupted concurrent DML layout decisions.
    private final ThreadLocal<Integer> alterSuppression = new ThreadLocal<>();

    // In-memory cache of alter-history records published by this process.
    // Other sessions may not see the uncommitted table_alter_history row (or
    // may have an older MVCC snapshot), so layout readers merge the cache with
    // the persistent history table.
    private final Object alterHistoryCacheLock = new Object();
    private HashMap<Integer, TableAlterHistoryRecord> alterHistoryCache;
    private long alterHistoryEpoch;

    // Per transaction snapshots of columns changed by SET/DROP EXPRESSION. The
    // first snapshot for a column is the pre-transaction state; later statements
    // in the same transaction reuse it instead of stacking FIFO handlers.
    // Keyed by the column's stable identity, not its mutable name.
    private HashMap<Long, HashMap<Long, Column>> columnRollbackSnapshots;

    // Per transaction LIFO actions for rollback-able ALTER TABLE changes.
    private HashMap<Long, ArrayList<Runnable>> ddlRollbackActions;

    // Per transaction commit-time cleanup actions (for example deferred index drops).
    private HashMap<Long, ArrayList<Runnable>> ddlCommitActions;
    // Number of pending centralized DDL actions per transaction; used to run
    // table-level cleanup (rowConversions/column snapshots/materialization)
    // once the last action of this table for the transaction completes.
    private HashMap<Long, Integer> ddlActionPending;

    // Per transaction log of rows physically converted by lazy alter-history
    // materialization, used to safely revert secondary indexes on ROLLBACK.
    private HashMap<Long, ArrayList<RowConversion>> rowConversions;

    // In-memory per-row physical layout versions for lazily materialized rows.
    // Page splits create new page references whose page-level metaVersion can
    // be reset, so keep the row's known materialized version keyed by row key.
    // The map is intentionally bounded: version 0 rows are not recorded (no
    // entry is equivalent to version 0) and entries are removed/transferred on
    // delete, rollback and primary key changes.
    private static final int MAX_ROW_META_VERSIONS = 16384;
    private final Map<Long, Integer> rowMetaVersions = Collections.synchronizedMap(
            new LinkedHashMap<Long, Integer>(64, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Integer> eldest) {
                    return size() > MAX_ROW_META_VERSIONS;
                }
            });

    // Durable per-row physical layout evidence. Unlike the bounded in-memory
    // cache above, entries for rows whose physical layout lags behind the table
    // layout are persisted in the alter-history table (under negative versions)
    // so restarts and LRU eviction never lose the exact row layout version.
    private final Object durableRowMetaLock = new Object();
    private HashMap<Long, TableAlterHistory.DeferredRowMeta> durableRowMetaVersions;
    private int nextDurableRowMetaSlot = -1;
    private volatile boolean durableRowMetaLoaded;
    // Deferred durable-row insert operations that contended while row-meta
    // monitors were held. Flushed after leaving the monitor so the scheduler
    // is never pumped while holding rowMetaVersions/durableRowMetaLock.
    private static final class PendingDeferredRowAdd {
        final ServerSession session;
        final int tableId;
        final int slot;
        final long rowKey;
        final int metaVersion;
        final Table table;
        final TableAlterHistory.DeferredRowAddAttempt attempt;

        PendingDeferredRowAdd(ServerSession session, int tableId, int slot, long rowKey,
                int metaVersion, Table table,
                TableAlterHistory.DeferredRowAddAttempt attempt) {
            this.session = session;
            this.tableId = tableId;
            this.slot = slot;
            this.rowKey = rowKey;
            this.metaVersion = metaVersion;
            this.table = table;
            this.attempt = attempt;
        }
    }

    private static final ThreadLocal<ArrayList<PendingDeferredRowAdd>> PENDING_DEFERRED_ROW_ADDS = //
            new ThreadLocal<>();

    // Undo log for rowMetaVersions mutations. The map is only a physical
    // layout-version cache, but losing entries on transaction rollback forces
    // expensive/fragile inference later, so DELETE/UPDATE/insert cleanup and
    // DDL materialization updates are restored on rollback and discarded on
    // commit. Each mutation batch pushes a lightweight session lock; statement
    // rollback only unlocks the failed statement's suffix of the session lock
    // stack, and transaction commit/rollback finishes the remaining undo state.
    private HashMap<Long, RowMetaVersionTxnState> rowMetaVersionTxns;
    // Object-id generation tokens captured when an index drop is scheduled,
    // used by finalizeDroppedIndex to release only the exact dropped object's
    // id and never a reallocated id.
    private final Map<Index, Long> droppedIndexTokens = Collections
            .synchronizedMap(new IdentityHashMap<Index, Long>());
    private static final class RowMetaVersionUndo {
        final long rowKey;
        final Integer oldVersion;
        final Integer newVersion;
        final long sequence;
        TableAlterHistory.DeferredRowMeta oldDurable;
        TableAlterHistory.DeferredRowMeta newDurable;
        final int deferredOldSlot;
        boolean disarmed;
        boolean materializedDurable;

        RowMetaVersionUndo(long rowKey, Integer oldVersion, Integer newVersion, long sequence,
                TableAlterHistory.DeferredRowMeta oldDurable,
                TableAlterHistory.DeferredRowMeta newDurable, int deferredOldSlot) {
            this.rowKey = rowKey;
            this.oldVersion = oldVersion;
            this.newVersion = newVersion;
            this.sequence = sequence;
            this.oldDurable = oldDurable;
            this.newDurable = newDurable;
            this.deferredOldSlot = deferredOldSlot;
        }
    }

    private final class RowMetaVersionTxnState {
        final long transactionId;
        final Transaction transaction;
        final ArrayList<RowMetaVersionUndo> undos = new ArrayList<>();
        final Transaction.SavepointRollbackListener listener;
        boolean completed;

        RowMetaVersionTxnState(Transaction transaction) {
            this.transactionId = transaction.getTransactionId();
            this.transaction = transaction;
            this.listener = new Transaction.SavepointRollbackListener() {
                @Override
                public void onRollbackToSavepoint(int savepointToken, int toUndoLogId) {
                    rollbackRowMetaToSideEffectBoundary(RowMetaVersionTxnState.this, -1L);
                }

                @Override
                public void onRollbackToSavepoint(int savepointToken, int toUndoLogId,
                        long sideEffectSequence) {
                    rollbackRowMetaToSideEffectBoundary(RowMetaVersionTxnState.this,
                            sideEffectSequence);
                }
            };
        }
    }

    private final class RowMetaVersionLock extends Lock {
        private final RowMetaVersionTxnState state;
        private final int undoIndex;

        RowMetaVersionLock(RowMetaVersionTxnState state, int undoIndex) {
            this.state = state;
            this.undoIndex = undoIndex;
        }

        @Override
        public String getLockType() {
            return "RowMetaVersion";
        }

        @Override
        public void unlock(InternalSession oldSession, boolean succeeded,
                InternalSession newSession) {
            if (state != null) {
                finishRowMetaVersionLock(state, undoIndex, succeeded);
            }
            super.unlock(oldSession, succeeded, newSession);
        }
    }

    private final DbObjectLock dbObjectLock = new DbObjectLock(DbObjectType.TABLE_OR_VIEW);

    public Table(Schema schema, int id, String name, boolean persistIndexes, boolean persistData) {
        super(schema, id, name);
        compareMode = database.getCompareMode();
        columnMap = database.newStringMap();
        this.persistIndexes = persistIndexes;
        this.persistData = persistData;
    }

    @Override
    public DbObjectType getType() {
        return DbObjectType.TABLE_OR_VIEW;
    }

    // 只在打开数据库的时候调用，也就是只有一个线程调用
    public void setVersion(int v) {
        layoutLock.writeLock().lock();
        try {
            version = v;
        } finally {
            layoutLock.writeLock().unlock();
        }
    }

    public int getVersion() {
        layoutLock.readLock().lock();
        try {
            return version;
        } finally {
            layoutLock.readLock().unlock();
        }
    }

    // 修改表结构时也只有一个线程调用
    public int incrementAndGetVersion() {
        layoutLock.writeLock().lock();
        try {
            int v = version + 1;
            version = v;
            return v;
        } finally {
            layoutLock.writeLock().unlock();
        }
    }

    public void lockLayoutRead() {
        layoutLock.readLock().lock();
    }

    public void unlockLayoutRead() {
        layoutLock.readLock().unlock();
    }

    public void lockLayoutWrite() {
        layoutLock.writeLock().lock();
    }

    public void unlockLayoutWrite() {
        layoutLock.writeLock().unlock();
    }

    public void markDropInProgress(Transaction transaction) {
        if (transaction == null) {
            return;
        }
        synchronized (dropGateLock) {
            if (dropGateOwners == null) {
                dropGateOwners = new IdentityHashMap<>(2);
            }
            dropGateOwners.put(transaction, Integer.valueOf(DROP_GATE_FULL));
        }
    }

    /**
     * Mark a transaction as having an uncommitted constraint drop on this
     * table. Unlike DROP TABLE/INDEX (which detach storage/index maps and must
     * block every statement), dropping a constraint only removes shared
     * constraint lists, so reads stay safe while new DML must wait until the
     * dropping transaction commits or rolls back.
     */
    public void markDropInProgressForWritesOnly(Transaction transaction) {
        if (transaction == null) {
            return;
        }
        synchronized (dropGateLock) {
            if (dropGateOwners == null) {
                dropGateOwners = new IdentityHashMap<>(2);
            }
            Integer current = dropGateOwners.get(transaction);
            if (current == null || current.intValue() != DROP_GATE_FULL) {
                dropGateOwners.put(transaction, Integer.valueOf(DROP_GATE_WRITE_ONLY));
            }
        }
    }

    public void clearDropInProgress() {
        synchronized (dropGateLock) {
            dropGateOwners = null;
        }
    }

    public void clearDropInProgress(Transaction owner) {
        if (owner == null) {
            clearDropInProgress();
            return;
        }
        synchronized (dropGateLock) {
            if (dropGateOwners == null) {
                return;
            }
            dropGateOwners.remove(owner);
            if (dropGateOwners.isEmpty()) {
                dropGateOwners = null;
            }
        }
    }

    public boolean isDropInProgress() {
        synchronized (dropGateLock) {
            return dropGateOwners != null && !dropGateOwners.isEmpty();
        }
    }

    private static boolean isSameTransactionChain(Transaction a, Transaction b) {
        if (a == null || b == null) {
            return false;
        }
        Transaction t = a;
        for (int depth = 0; t != null && depth < 64; depth++) {
            if (t == b) {
                return true;
            }
            t = t.getParentTransaction();
        }
        return false;
    }

    private static boolean isDropGateOwnerBlocking(Transaction owner) {
        // The gate owner stays blocking until its explicit
        // clearDropInProgress(owner) runs from the commit/rollback action.
        // isClosed()/commitTimestamp alone are not sufficient: rollback
        // closes the transaction before DDL rollback actions restore
        // constraints, and a failed commit may still roll back the drop.
        return owner != null;
    }

    /**
     * Highest blocking gate mode for a session: DROP_GATE_FULL dominates,
     * DROP_GATE_WRITE_ONLY applies to writes only, 0 means no gate blocks this
     * session. The owning transaction (and nested children) is exempt.
     */
    private int getBlockingDropGateMode(ServerSession session) {
        synchronized (dropGateLock) {
            if (dropGateOwners == null || dropGateOwners.isEmpty()) {
                return 0;
            }
            Transaction current = session == null ? null : session.peekTransaction();
            int mode = 0;
            Iterator<Map.Entry<Transaction, Integer>> it = dropGateOwners.entrySet()
                    .iterator();
            while (it.hasNext()) {
                Map.Entry<Transaction, Integer> entry = it.next();
                Transaction owner = entry.getKey();
                if (owner == null) {
                    it.remove();
                    continue;
                }
                if (isSameTransactionChain(current, owner)
                        || isSameTransactionChain(owner, current)) {
                    continue;
                }
                if (!isDropGateOwnerBlocking(owner)) {
                    it.remove();
                    continue;
                }
                int ownerMode = entry.getValue() == null ? DROP_GATE_FULL
                        : entry.getValue().intValue();
                if (ownerMode > mode) {
                    mode = ownerMode;
                }
            }
            if (dropGateOwners.isEmpty()) {
                dropGateOwners = null;
            }
            return mode;
        }
    }

    private boolean isDropInProgressActive(ServerSession session) {
        return getBlockingDropGateMode(session) != 0;
    }

    /**
     * Wait until no other active transaction holds uncommitted row changes on
     * this table. Used by destructive/layout DDL before mutating storage maps
     * or restoring a layout. Returns false when the timeout expires.
     */
    public boolean waitForNoOtherActiveWriteTransaction(ServerSession session, long timeoutMs) {
        if (!hasActiveWriteTransaction(session)) {
            return true;
        }
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs
                : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        boolean interrupted = false;
        while (true) {
            if (!hasActiveWriteTransaction(session)) {
                if (interrupted) {
                    current.interrupt();
                }
                return true;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                if (interrupted) {
                    current.interrupt();
                }
                return false;
            }
            if (SchedulerThread.isScheduler() && session != null) {
                pumpScheduler(session);
                Thread.yield();
            } else {
                try {
                    Thread.sleep(Math.min(remaining, 5));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
    }

    private void sleepOrPump(ServerSession session, long remaining, boolean[] interrupted) {
        if (SchedulerThread.isScheduler() && session != null) {
            pumpScheduler(session);
            Thread.yield();
        } else {
            try {
                Thread.sleep(Math.min(remaining, 5));
            } catch (InterruptedException e) {
                interrupted[0] = true;
            }
        }
    }

    /**
     * Acquire the layout publish gate for DDL that must not overlap another
     * active write transaction. Active writers are waited for *before* setting
     * the global publish intent, so their commit/rollback statements can still
     * prepare; if a writer appears in the gap, the gate is released and the
     * wait is retried instead of blocking inside the gate (which would
     * deadlock the writer's commit prepare against pendingLayoutPublishes).
     */
    public void acquireLayoutPublishForDdl(ServerSession session, String operation) {
        int timeout = session != null ? session.getLockTimeout()
                : (getDatabase() == null ? 2000
                        : getDatabase().getSettings().defaultLockTimeout);
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout
                : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        boolean[] interrupted = new boolean[1];
        try {
            while (true) {
                while (hasActiveWriteTransaction(session)) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table " + getName() + " (" + operation + ")",
                                "another transaction has uncommitted changes on table "
                                        + getName());
                    }
                    sleepOrPump(session, remaining, interrupted);
                }
                lockLayoutPublish(session);
                if (!hasActiveWriteTransaction(session)) {
                    return;
                }
                unlockLayoutPublish();
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + getName() + " (" + operation + ")",
                            "another transaction has uncommitted changes on table " + getName());
                }
                Thread.yield();
            }
        } finally {
            if (interrupted[0]) {
                current.interrupt();
            }
        }
    }

    /**
     * Acquire the layout publish gate for CHANGE TYPE rekey while only waiting
     * for transactions that are already past the plain uncommitted-overlay
     * stage (published commit timestamp awaiting ul.commit, finalize, or
     * rollback compensation). Ordinary active writers may still be handled by
     * the hash index active-transaction overlay, matching existing hash-only
     * concurrent CHANGE TYPE semantics.
     */
    public void acquireLayoutPublishForChangeType(ServerSession session, String operation) {
        int timeout = session != null ? session.getLockTimeout()
                : (getDatabase() == null ? 2000
                        : getDatabase().getSettings().defaultLockTimeout);
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout
                : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        boolean[] interrupted = new boolean[1];
        try {
            while (true) {
                while (hasUnfinalizingWriteTransaction(session)) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table " + getName() + " (" + operation + ")",
                                "another transaction is finalizing its commit on table "
                                        + getName());
                    }
                    sleepOrPump(session, remaining, interrupted);
                }
                lockLayoutPublish(session);
                if (!hasUnfinalizingWriteTransaction(session)) {
                    return;
                }
                unlockLayoutPublish();
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + getName() + " (" + operation + ")",
                            "another transaction is finalizing its commit on table "
                                    + getName());
                }
                Thread.yield();
            }
        } finally {
            if (interrupted[0]) {
                current.interrupt();
            }
        }
    }

    /**
     * DML entry gate for an uncommitted constraint drop: wait (bounded by the
     * session lock timeout) until the dropping transaction finishes before
     * mutating rows, so constraint checks can never race with a DROP
     * CONSTRAINT that has not committed yet.
     */
    public void waitForConstraintDropGate(ServerSession session) {
        if (isDropInProgressActive(session)) {
            int timeout = lockTimeout(session);
            long deadline = timeout > 0 ? System.currentTimeMillis() + timeout
                    : System.currentTimeMillis();
            boolean[] interrupted = new boolean[1];
            try {
                while (isDropInProgressActive(session)) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table " + getName() + " (DROP CONSTRAINT)",
                                "another transaction has an uncommitted constraint drop on table "
                                        + getName());
                    }
                    sleepOrPump(session, remaining, interrupted);
                }
            } finally {
                if (interrupted[0]) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public void acquireLayoutPublishForDdl(ServerSession session, String operation,
            Table... tables) {
        if (tables == null || tables.length == 0) {
            return;
        }
        ArrayList<Table> ordered = new ArrayList<>(tables.length);
        for (int i = 0; i < tables.length; i++) {
            Table t = tables[i];
            if (t != null && !ordered.contains(t)) {
                ordered.add(t);
            }
        }
        if (ordered.isEmpty()) {
            return;
        }
        ordered.sort(Comparator.comparingInt(t -> t.getId()));
        int timeout = session != null ? session.getLockTimeout()
                : (getDatabase() == null ? 2000
                        : getDatabase().getSettings().defaultLockTimeout);
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout
                : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        boolean[] interrupted = new boolean[1];
        try {
            while (true) {
                // Wait for active writers before setting any publish intent so
                // their commit/rollback statements can still prepare.
                Table activeWriterTable = null;
                for (int i = 0; i < ordered.size(); i++) {
                    if (ordered.get(i).hasActiveWriteTransaction(session)) {
                        activeWriterTable = ordered.get(i);
                        break;
                    }
                }
                if (activeWriterTable != null) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table " + activeWriterTable.getName() + " (" + operation + ")",
                                "another transaction has uncommitted changes on table "
                                        + activeWriterTable.getName());
                    }
                    sleepOrPump(session, remaining, interrupted);
                    continue;
                }
                int locked = 0;
                try {
                    for (int i = 0; i < ordered.size(); i++) {
                        ordered.get(i).lockLayoutPublish(session);
                        locked++;
                    }
                } catch (RuntimeException e) {
                    for (int i = locked - 1; i >= 0; i--) {
                        try {
                            ordered.get(i).unlockLayoutPublish();
                        } catch (RuntimeException ignore) {
                        }
                    }
                    throw e;
                }
                Table writerAfterGate = null;
                for (int i = 0; i < ordered.size(); i++) {
                    if (ordered.get(i).hasActiveWriteTransaction(session)) {
                        writerAfterGate = ordered.get(i);
                        break;
                    }
                }
                if (writerAfterGate == null) {
                    return; // all gates held by caller
                }
                for (int i = locked - 1; i >= 0; i--) {
                    try {
                        ordered.get(i).unlockLayoutPublish();
                    } catch (RuntimeException ignore) {
                    }
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + writerAfterGate.getName() + " (" + operation + ")",
                            "another transaction has uncommitted changes on table "
                                    + writerAfterGate.getName());
                }
                Thread.yield();
            }
        } finally {
            if (interrupted[0]) {
                current.interrupt();
            }
        }
    }

    /**
     * Non-blocking writer check used once the publish gate is already held
     * (blocking there would prevent the writer's commit statement from
     * preparing).
     */
    public void ensureNoOtherActiveWriteTransaction(ServerSession session, String operation) {
        if (hasActiveWriteTransaction(session)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "table " + getName() + " (" + operation + ")",
                    "another transaction has uncommitted changes on table " + getName());
        }
    }

    public void checkNoOtherActiveWriteTransaction(ServerSession session, String operation) {
        int timeout = session != null ? session.getLockTimeout()
                : (getDatabase() == null ? 2000
                        : getDatabase().getSettings().defaultLockTimeout);
        if (!waitForNoOtherActiveWriteTransaction(session, timeout)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "table " + getName() + " (" + operation + ")",
                    "another transaction has uncommitted changes on table " + getName());
        }
    }

    /**
     * Pin the current table layout for one DML/query statement execution.
     * Release exactly once from {@link #releaseLayoutLease()}; the lease is not
     * thread-owned and may be released by a scheduler thread on async
     * completion.
     */
    public LayoutLease acquireLayoutLease(ServerSession session) {
        return acquireLayoutLease(session, true);
    }

    public LayoutLease acquireLayoutLease(ServerSession session, boolean forWrite) {
        boolean interrupted = false;
        int timeout = lockTimeout(session);
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        while (true) {
            synchronized (layoutGate) {
                Integer localDepth = localLayoutLeaseDepths.get(current);
                boolean reentrant = localDepth != null && localDepth.intValue() > 0;
                boolean inPump = layoutPumpDepth.get() != null;
                Integer prepareDepth = LAYOUT_PREPARE_DEPTH.get();
                boolean holdsPrepareRead = prepareDepth != null && prepareDepth.intValue() > 0;
                boolean ownerPublishing = layoutPublishing && layoutPublishOwner == current;
                boolean dropBlocked;
                if (ownerPublishing) {
                    dropBlocked = false;
                } else {
                    int dropMode = getBlockingDropGateMode(session);
                    dropBlocked = dropMode == DROP_GATE_FULL
                            || (forWrite && dropMode == DROP_GATE_WRITE_ONLY);
                }
                boolean allowed;
                if (dropBlocked) {
                    allowed = false;
                } else if (layoutPublishing) {
                    // A nested operation on the publishing thread itself (for
                    // example validation inside a DDL publish section) may pin
                    // the layout; an already active statement (reentrant lease
                    // on this table) may keep its pinned layout while it
                    // finishes, but a new statement must wait for publication.
                    allowed = ownerPublishing || reentrant || inPump;
                } else {
                    // A thread holding the prepare read lock blocks the DDL
                    // writer; it must be allowed to acquire its statement lease
                    // or writer/reader would deadlock.
                    allowed = reentrant || inPump || holdsPrepareRead
                            || layoutPublishWaiters == 0;
                }
                if (allowed) {
                    activeLayoutLeases++;
                    adjustThreadLayoutLeaseCount(current, 1);
                    localLayoutLeaseDepths.put(current, Integer
                            .valueOf(reentrant ? localDepth.intValue() + 1 : 1));
                    LayoutLease lease = new LayoutLease(this, current, session);
                    registerSessionLease(session, lease);
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return lease;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table layout of " + getName(),
                            "waiting for an in-progress DDL layout publish");
                }
                if (!(SchedulerThread.isScheduler() && session != null)) {
                    try {
                        layoutGate.wait(Math.min(remaining, 10));
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
            pumpScheduler(session);
            Thread.yield();
        }
    }

    public LayoutLease acquireLayoutLease() {
        return acquireLayoutLease(null);
    }

    private int lockTimeout(ServerSession session) {
        if (session != null) {
            return session.getLockTimeout();
        }
        return getDatabase() == null ? 0 : getDatabase().getSettings().defaultLockTimeout;
    }

    private void pumpScheduler(ServerSession session) {
        if (session == null || !SchedulerThread.isScheduler()) {
            return;
        }
        Integer depth = layoutPumpDepth.get();
        if (depth != null && depth.intValue() > 0) {
            return; // avoid recursive pumping
        }
        layoutPumpDepth.set(Integer.valueOf(1));
        Integer globalPump = LAYOUT_PUMP_DEPTH.get();
        LAYOUT_PUMP_DEPTH.set(Integer.valueOf(globalPump == null ? 1 : globalPump.intValue() + 1));
        try {
            if (session.getScheduler() instanceof InternalSchedulerBase) {
                ((InternalSchedulerBase) session.getScheduler())
                        .executeNextStatementExcluding(session);
            } else if (session.getScheduler() != null) {
                session.getScheduler().executeNextStatement();
            }
        } catch (Throwable ignore) {
        } finally {
            layoutPumpDepth.remove();
            Integer remaining = LAYOUT_PUMP_DEPTH.get();
            if (remaining == null || remaining.intValue() <= 1) {
                LAYOUT_PUMP_DEPTH.remove();
            } else {
                LAYOUT_PUMP_DEPTH.set(Integer.valueOf(remaining.intValue() - 1));
            }
        }
    }

    public void releaseLayoutLease(LayoutLease lease) {
        if (lease == null) {
            return;
        }
        if (lease.released) {
            return;
        }
        synchronized (lease) {
            if (lease.released) {
                return;
            }
            lease.released = true;
        }
        synchronized (layoutGate) {
            if (activeLayoutLeases > 0) {
                activeLayoutLeases--;
            }
            adjustThreadLayoutLeaseCount(lease.owner, -1);
            Integer localDepth = localLayoutLeaseDepths.get(lease.owner);
            if (localDepth != null) {
                if (localDepth.intValue() <= 1) {
                    localLayoutLeaseDepths.remove(lease.owner);
                } else {
                    localLayoutLeaseDepths.put(lease.owner,
                            Integer.valueOf(localDepth.intValue() - 1));
                }
            }
            if (activeLayoutLeases == 0) {
                layoutGate.notifyAll();
            }
        }
        unregisterSessionLease(lease);
    }

    /**
     * Legacy untracked release retained for callers that acquired through the
     * no-argument API. New code must release the returned LayoutLease token.
     */
    public void releaseLayoutLease() {
        Thread current = Thread.currentThread();
        synchronized (layoutGate) {
            if (activeLayoutLeases > 0) {
                activeLayoutLeases--;
            }
            adjustThreadLayoutLeaseCount(current, -1);
            Integer localDepth = localLayoutLeaseDepths.get(current);
            if (localDepth != null) {
                if (localDepth.intValue() <= 1) {
                    localLayoutLeaseDepths.remove(current);
                } else {
                    localLayoutLeaseDepths.put(current, Integer.valueOf(localDepth.intValue() - 1));
                }
            }
            if (activeLayoutLeases == 0) {
                layoutGate.notifyAll();
            }
        }
    }

    public int getActiveLayoutLeases() {
        synchronized (layoutGate) {
            return activeLayoutLeases;
        }
    }

    public boolean isLayoutPublishing() {
        synchronized (layoutGate) {
            return layoutPublishing;
        }
    }

    /**
     * Acquire the layout publish critical section used by DDL: publish intent
     * blocks new statement leases/prepares, waits for active statement leases
     * and in-progress prepares to drain, then swaps the in-memory layout under
     * the layout write lock. The global prepare gate is never held while
     * waiting for statement leases to drain, so a statement holding a layout
     * lease may still run a nested prepare without deadlocking against us.
     * Must not be held across storage I/O or a user transaction.
     */
    public void lockLayoutPublish() {
        lockLayoutPublish(null);
    }

    /**
     * Non-blocking variant of {@link #lockLayoutPublish(ServerSession)} for
     * deferred cleanup fast paths running inside TDO Actions.run or a
     * statement prepare: it never waits for prepares, leases, writers or a
     * competing publisher. Returns false when the caller must defer cleanup to
     * a background retry queue instead. On success the caller owns the publish
     * gate and must call {@link #unlockLayoutPublish()}.
     */
    public boolean tryLockLayoutPublishNoWait(ServerSession session) {
        Thread current = Thread.currentThread();
        synchronized (layoutGate) {
            if (layoutPublishOwner == current) {
                layoutPublishDepth++;
                return true;
            }
        }
        if (!layoutPublishStartLock.tryLock()) {
            return false;
        }
        boolean publishIntentRegistered = false;
        boolean ownerSet = false;
        boolean writeLocked = false;
        boolean success = false;
        try {
            synchronized (LAYOUT_PREPARE_GATE) {
                Integer prepareDepth = LAYOUT_PREPARE_DEPTH.get();
                int ownPrepares = prepareDepth != null && prepareDepth.intValue() > 0 ? 1 : 0;
                if (activeLayoutPrepares > ownPrepares) {
                    return false;
                }
                pendingLayoutPublishes++;
                publishIntentRegistered = true;
                LAYOUT_PREPARE_GATE.notifyAll();
            }
            synchronized (layoutGate) {
                if (layoutPublishing) {
                    return false;
                }
                Integer ownDepth = localLayoutLeaseDepths.get(current);
                int ownLeases = ownDepth != null ? ownDepth.intValue() : 0;
                if (activeLayoutLeases > ownLeases) {
                    return false;
                }
                layoutPublishing = true;
                layoutPublishOwner = current;
                layoutPublishDepth = 1;
                ownerSet = true;
            }
            Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
            LAYOUT_PUBLISH_DEPTH.set(Integer.valueOf(
                    publishDepth == null ? 1 : publishDepth.intValue() + 1));
            if (!layoutLock.writeLock().tryLock()) {
                return false;
            }
            writeLocked = true;
            LAYOUT_PUBLISH_DEADLINE.set(
                    Long.valueOf(System.currentTimeMillis() + lockTimeout(session)));
            success = true;
            return true;
        } finally {
            if (!success) {
                if (writeLocked) {
                    try {
                        layoutLock.writeLock().unlock();
                    } catch (RuntimeException ignore) {
                    }
                }
                LAYOUT_PUBLISH_DEADLINE.remove();
                if (ownerSet) {
                    synchronized (layoutGate) {
                        layoutPublishDepth = 0;
                        layoutPublishOwner = null;
                        layoutPublishing = false;
                        layoutGate.notifyAll();
                    }
                    Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
                    if (publishDepth == null || publishDepth.intValue() <= 1) {
                        LAYOUT_PUBLISH_DEPTH.remove();
                    } else {
                        LAYOUT_PUBLISH_DEPTH
                                .set(Integer.valueOf(publishDepth.intValue() - 1));
                    }
                }
                if (publishIntentRegistered) {
                    synchronized (LAYOUT_PREPARE_GATE) {
                        if (pendingLayoutPublishes > 0) {
                            pendingLayoutPublishes--;
                        }
                        LAYOUT_PREPARE_GATE.notifyAll();
                    }
                }
                layoutPublishStartLock.unlock();
            } else {
                layoutPublishStartLock.unlock();
            }
        }
    }

    public void lockLayoutPublish(ServerSession session) {
        boolean interrupted = false;
        int timeout = lockTimeout(session);
        long deadline = timeout > 0 ? System.currentTimeMillis() + timeout : System.currentTimeMillis();
        Thread current = Thread.currentThread();
        synchronized (layoutGate) {
            if (layoutPublishOwner == current) {
                layoutPublishDepth++;
                return;
            }
        }
        layoutPublishStartLock.lock();
        try {
        boolean waiter = false;
        boolean publishIntentRegistered = false;
        boolean ownerSet = false;
        boolean writeLocked = false;
        synchronized (LAYOUT_PREPARE_GATE) {
            pendingLayoutPublishes++;
            publishIntentRegistered = true;
            LAYOUT_PREPARE_GATE.notifyAll();
        }
        synchronized (layoutGate) {
            layoutPublishWaiters++;
            waiter = true;
        }
        try {
            // Wait until no other publisher is active. New statements on this
            // table are already kept out by layoutPublishWaiters.
            while (true) {
                synchronized (layoutGate) {
                    if (!layoutPublishing) {
                        break;
                    }
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table layout of " + getName(),
                                "waiting for active DML statements to finish");
                    }
                    if (!(SchedulerThread.isScheduler() && session != null)) {
                        try {
                            layoutGate.wait(Math.min(remaining, 10));
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                }
                pumpScheduler(session);
                Thread.yield();
            }
            // Drain in-progress prepares before blocking new ones through the
            // publish intent. In-progress prepares that were already inside
            // prepare/createYieldable may acquire their statement lease; they
            // are allowed by the holdsPrepareRead rule while layoutPublishing
            // is still false.
            while (true) {
                boolean preparesDone;
                synchronized (LAYOUT_PREPARE_GATE) {
                    // Do not wait for this thread's own outer prepare read
                    // lock: a cleanup/DDL path invoked from inside its own
                    // prepare (for example deferred drop cleanup triggered by
                    // a metadata lookup) must not self-wait until timeout.
                    Integer prepareDepth = LAYOUT_PREPARE_DEPTH.get();
                    int ownPrepares = prepareDepth != null && prepareDepth.intValue() > 0 ? 1 : 0;
                    preparesDone = activeLayoutPrepares <= ownPrepares;
                }
                if (preparesDone) {
                    break;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table layout of " + getName(),
                            "waiting for statement preparation to finish");
                }
                if (!(SchedulerThread.isScheduler() && session != null)) {
                    synchronized (LAYOUT_PREPARE_GATE) {
                        if (activeLayoutPrepares > 0) {
                            try {
                                LAYOUT_PREPARE_GATE.wait(Math.min(remaining, 10));
                            } catch (InterruptedException e) {
                                interrupted = true;
                            }
                        }
                    }
                }
                pumpScheduler(session);
                Thread.yield();
            }
            // Establish the exclusive publish owner before draining leases so
            // no new statement can acquire a lease on this table.
            synchronized (layoutGate) {
                layoutPublishing = true;
                layoutPublishOwner = current;
                layoutPublishDepth = 1;
                ownerSet = true;
                if (waiter) {
                    layoutPublishWaiters--;
                    waiter = false;
                    layoutGate.notifyAll();
                }
            }
            Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
            LAYOUT_PUBLISH_DEPTH.set(Integer.valueOf(
                    publishDepth == null ? 1 : publishDepth.intValue() + 1));
            while (true) {
                synchronized (layoutGate) {
                    // Ignore leases owned by the publishing thread itself:
                    // waiting for our own lease can never make progress and
                    // would time out (for example cleanup triggered while the
                    // same thread still holds a statement layout lease).
                    Integer ownDepth = localLayoutLeaseDepths.get(current);
                    int ownLeases = ownDepth != null ? ownDepth.intValue() : 0;
                    if (activeLayoutLeases <= ownLeases) {
                        break;
                    }
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table layout of " + getName(),
                                "waiting for active DML statements to finish");
                    }
                    if (!(SchedulerThread.isScheduler() && session != null)) {
                        try {
                            layoutGate.wait(Math.min(remaining, 10));
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                }
                pumpScheduler(session);
                Thread.yield();
            }
            layoutLock.writeLock().lock();
            writeLocked = true;
            LAYOUT_PUBLISH_DEADLINE.set(Long.valueOf(deadline));
        } catch (Throwable t) {
            if (writeLocked) {
                try {
                    layoutLock.writeLock().unlock();
                } catch (RuntimeException ignore) {
                }
            }
            LAYOUT_PUBLISH_DEADLINE.remove();
            if (ownerSet) {
                synchronized (layoutGate) {
                    layoutPublishDepth = 0;
                    layoutPublishOwner = null;
                    layoutPublishing = false;
                    layoutGate.notifyAll();
                }
                Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
                if (publishDepth == null || publishDepth.intValue() <= 1) {
                    LAYOUT_PUBLISH_DEPTH.remove();
                } else {
                    LAYOUT_PUBLISH_DEPTH.set(Integer.valueOf(publishDepth.intValue() - 1));
                }
            }
            if (waiter) {
                synchronized (layoutGate) {
                    layoutPublishWaiters--;
                    layoutGate.notifyAll();
                }
            }
            if (publishIntentRegistered) {
                synchronized (LAYOUT_PREPARE_GATE) {
                    if (pendingLayoutPublishes > 0) {
                        pendingLayoutPublishes--;
                    }
                    LAYOUT_PREPARE_GATE.notifyAll();
                }
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw DbException.convert(t);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        } finally {
            layoutPublishStartLock.unlock();
        }
    }

    public void unlockLayoutPublish() {
        Thread current = Thread.currentThread();
        synchronized (layoutGate) {
            if (layoutPublishOwner != current || layoutPublishDepth <= 0) {
                throw DbException.getInternalError(
                        "unlockLayoutPublish by non-owner thread for table " + getName());
            }
            if (layoutPublishDepth > 1) {
                layoutPublishDepth--;
                return;
            }
            // Validate owner/state before releasing the layout write lock and
            // clear the owner fields first so a same-thread reentrant unlock
            // cannot race with a new publisher.
            layoutPublishDepth = 0;
            layoutPublishOwner = null;
        }
        try {
            layoutLock.writeLock().unlock();
        } finally {
            try {
                synchronized (layoutGate) {
                    layoutPublishing = false;
                    layoutGate.notifyAll();
                }
            } finally {
                LAYOUT_PUBLISH_DEADLINE.remove();
                Integer publishDepth = LAYOUT_PUBLISH_DEPTH.get();
                if (publishDepth == null || publishDepth.intValue() <= 1) {
                    LAYOUT_PUBLISH_DEPTH.remove();
                } else {
                    LAYOUT_PUBLISH_DEPTH.set(Integer.valueOf(publishDepth.intValue() - 1));
                }
                synchronized (LAYOUT_PREPARE_GATE) {
                    if (pendingLayoutPublishes > 0) {
                        pendingLayoutPublishes--;
                    }
                    LAYOUT_PREPARE_GATE.notifyAll();
                }
            }
        }
    }

    /**
     * Acquire layout publish gates for several tables in a deterministic
     * order (by object id) so concurrent multi-table DDL cannot deadlock.
     */
    public static void lockLayoutPublish(ServerSession session, Table... tables) {
        if (tables == null || tables.length == 0) {
            return;
        }
        ArrayList<Table> ordered = new ArrayList<>(tables.length);
        for (int i = 0; i < tables.length; i++) {
            Table t = tables[i];
            if (t != null && !ordered.contains(t)) {
                ordered.add(t);
            }
        }
        ordered.sort(Comparator.comparingInt(t -> t.getId()));
        int locked = 0;
        try {
            for (int i = 0; i < ordered.size(); i++) {
                ordered.get(i).lockLayoutPublish(session);
                locked++;
            }
        } catch (RuntimeException e) {
            for (int i = locked - 1; i >= 0; i--) {
                try {
                    ordered.get(i).unlockLayoutPublish();
                } catch (RuntimeException ignore) {
                }
            }
            throw e;
        }
    }

    public static void unlockLayoutPublish(Table... tables) {
        if (tables == null || tables.length == 0) {
            return;
        }
        ArrayList<Table> ordered = new ArrayList<>(tables.length);
        for (int i = 0; i < tables.length; i++) {
            Table t = tables[i];
            if (t != null && !ordered.contains(t)) {
                ordered.add(t);
            }
        }
        ordered.sort(Comparator.comparingInt(t -> t.getId()));
        for (int i = ordered.size() - 1; i >= 0; i--) {
            ordered.get(i).unlockLayoutPublish();
        }
    }

    public void beginAlterSuppression() {
        Integer depth = alterSuppression.get();
        alterSuppression.set(Integer.valueOf(depth == null ? 1 : depth.intValue() + 1));
    }

    public void endAlterSuppression() {
        Integer depth = alterSuppression.get();
        if (depth == null || depth.intValue() <= 1) {
            alterSuppression.remove();
        } else {
            alterSuppression.set(Integer.valueOf(depth.intValue() - 1));
        }
    }

    protected boolean isAlterSuppressed() {
        Integer depth = alterSuppression.get();
        return depth != null && depth.intValue() > 0;
    }

    public void cacheAlterHistoryRecord(int version, TableAlterHistoryRecord record) {
        if (record == null) {
            return;
        }
        synchronized (alterHistoryCacheLock) {
            if (alterHistoryCache == null) {
                alterHistoryCache = new HashMap<>();
            }
            alterHistoryCache.put(Integer.valueOf(version), record);
            alterHistoryEpoch++;
        }
    }

    public void uncacheAlterHistoryRecord(int version) {
        synchronized (alterHistoryCacheLock) {
            if (alterHistoryCache != null) {
                alterHistoryCache.remove(Integer.valueOf(version));
            }
            alterHistoryEpoch++;
        }
    }

    protected void clearAlterHistoryCache() {
        synchronized (alterHistoryCacheLock) {
            if (alterHistoryCache != null) {
                alterHistoryCache.clear();
            }
            alterHistoryEpoch++;
        }
    }

    public static void invalidateAlterHistoryCache(com.lealone.db.Database db, int tableId) {
        invalidateAlterHistoryCache(db, null, tableId);
    }

    public static void invalidateAlterHistoryCache(com.lealone.db.Database db,
            ServerSession session, int tableId) {
        if (db == null || tableId <= 0) {
            return;
        }
        ArrayList<com.lealone.db.schema.SchemaObject> objects = session != null
                ? db.getAllSchemaObjectsForDdl(session, DbObjectType.TABLE_OR_VIEW)
                : db.getAllSchemaObjects(DbObjectType.TABLE_OR_VIEW);
        if (objects != null) {
            for (int i = 0; i < objects.size(); i++) {
                com.lealone.db.schema.SchemaObject obj = objects.get(i);
                if (obj instanceof Table && obj.getId() == tableId) {
                    ((Table) obj).clearAlterHistoryCache();
                    return;
                }
            }
        }
    }

    private TableAlterHistoryRecord getCachedAlterHistoryRecord(int version) {
        synchronized (alterHistoryCacheLock) {
            return alterHistoryCache == null ? null
                    : alterHistoryCache.get(Integer.valueOf(version));
        }
    }

    /**
     * Read alter-history records for versions [versionMin, versionMax], using
     * the persistent history table as the base and filling records that are
     * not visible to this session (uncommitted/other MVCC snapshot) from the
     * in-memory publication cache. Records are returned in ascending version
     * order starting at versionMin.
     */
    protected ArrayList<TableAlterHistoryRecord> getAlterHistoryRecords(ServerSession session,
            int versionMin, int versionMax) {
        ArrayList<TableAlterHistoryRecord> records = new ArrayList<>();
        if (versionMax < versionMin) {
            return records;
        }
        int expected = versionMax - versionMin + 1;
        // Fast path: all records already published by this process are in the
        // in-memory cache. Avoid a storage read (and any scheduler wait) while
        // the caller holds the table layout write lock.
        boolean allCached = true;
        for (int v = versionMin; v <= versionMax; v++) {
            TableAlterHistoryRecord cached = getCachedAlterHistoryRecord(v);
            if (cached == null) {
                allCached = false;
                break;
            }
            records.add(cached);
        }
        if (allCached) {
            return records;
        }
        records.clear();
        ArrayList<TableAlterHistoryRecord> dbRecords = getDatabase().getTableAlterHistory()
                .getRecords(session, getId(), versionMin, versionMax);
        int dbCount = Math.min(dbRecords.size(), expected);
        for (int i = 0; i < dbCount; i++) {
            TableAlterHistoryRecord cached = getCachedAlterHistoryRecord(versionMin + i);
            if (cached != null && !cached.sameDefinition(dbRecords.get(i))) {
                // A persistent record is missing before this one (deleted or
                // otherwise corrupted history). Do not let the in-memory
                // publication cache hide the gap.
                return dbRecords;
            }
            records.add(dbRecords.get(i));
        }
        for (int v = versionMin + dbCount; v <= versionMax; v++) {
            TableAlterHistoryRecord cached = getCachedAlterHistoryRecord(v);
            if (cached == null) {
                break;
            }
            records.add(cached);
        }
        return records;
    }

    @Override
    public void rename(String newName) {
        super.rename(newName);
        if (constraints != null) {
            for (int i = 0, size = constraints.size(); i < size; i++) {
                Constraint constraint = constraints.get(i);
                constraint.rebuild();
            }
        }
    }

    /**
     * Close the table object and flush changes.
     *
     * @param session the session
     */
    public void close(ServerSession session) {
        // nothing to do
    }

    public boolean tryExclusiveLock(ServerSession session) {
        return dbObjectLock.tryExclusiveLock(session);
    }

    public DbObjectLock getDdlLock() {
        return dbObjectLock;
    }

    /**
     * Try to lock the table for DDL and report whether this call added a new
     * lock to the session. Callers that fail to acquire a later lock release
     * only newly acquired locks before returning -1 so a retry never holds a
     * mutex while waiting for another DDL lock.
     */
    public boolean tryExclusiveLock(ServerSession session, boolean[] newlyAcquired) {
        int before = session == null ? 0 : session.getLocks().length;
        boolean ok = dbObjectLock.tryExclusiveLock(session);
        if (ok && newlyAcquired != null && newlyAcquired.length > 0) {
            newlyAcquired[0] = session != null && session.getLocks().length > before;
        }
        return ok;
    }

    public void releaseExclusiveLock(ServerSession session) {
        if (session != null) {
            try {
                session.removeLock(dbObjectLock);
            } finally {
                try {
                    Transaction tx = session.peekTransaction();
                    Database db = database != null ? database : session.getDatabase();
                    if (tx != null && db != null) {
                        db.completeTransactionActionsForLock(tx, dbObjectLock, false);
                    }
                } catch (RuntimeException ignore) {
                }
                dbObjectLock.unlockFast();
            }
        } else {
            dbObjectLock.unlockFast();
        }
    }

    /**
     * Create an index for this table
     *
     * @param session the session
     * @param indexName the name of the index
     * @param indexId the id
     * @param cols the index columns
     * @param indexType the index type
     * @param create whether this is a new index
     * @param indexComment the comment
     * @return the index
     */
    public Index addIndex(ServerSession session, String indexName, int indexId, IndexColumn[] cols,
            IndexType indexType, boolean create, String indexComment, DbObjectLock lock) {
        throw newUnsupportedException();
    }

    private DbException newUnsupportedException() {
        return DbException.getUnsupportedException(getTableType().toString());
    }

    public void analyze(ServerSession session, int sample) {
    }

    public void analyze(ServerSession session, int sample, Column[] analyzeColumns) {
        analyze(session, sample);
    }

    /**
     * Add a row to the table and all indexes.
     *
     * @param session the session
     * @param row the row
     * @throws DbException if a constraint was violated
     */
    public void addRow(ServerSession session, Row row) {
        addRow(session, row, AsyncResultHandler.emptyHandler());
    }

    public void addRow(ServerSession session, Row row, AsyncResultHandler<Integer> handler) {
        throw newUnsupportedException();
    }

    /**
     * Update a row from the table and all indexes.
     *
     * @param session the session
     * @param oldRow the old row
     * @param newRow the new row
     */
    public void updateRow(ServerSession session, Row oldRow, Row newRow, int[] updateColumns,
            boolean isLockedBySelf) {
        updateRow(session, oldRow, newRow, updateColumns, isLockedBySelf,
                AsyncResultHandler.emptyHandler());
    }

    public void updateRow(ServerSession session, Row oldRow, Row newRow, int[] updateColumns,
            boolean isLockedBySelf, AsyncResultHandler<Integer> handler) {
        throw newUnsupportedException();
    }

    /**
     * Remove a row from the table and all indexes.
     *
     * @param session the session
     * @param row the row
     */
    public void removeRow(ServerSession session, Row row) {
        removeRow(session, row, false, AsyncResultHandler.emptyHandler());
    }

    public void removeRow(ServerSession session, Row row, boolean isLockedBySelf,
            AsyncResultHandler<Integer> handler) {
        throw newUnsupportedException();
    }

    public int tryLockRow(ServerSession session, Row row) {
        throw newUnsupportedException();
    }

    /**
     * Remove all rows from the table and indexes.
     *
     * @param session the session
     */
    public void truncate(ServerSession session) {
        throw newUnsupportedException();
    }

    /**
     * Whether another active transaction currently holds uncommitted row
     * changes on this table. TRUNCATE clears the underlying storage maps
     * directly and cannot be rolled back, so it must not run concurrently with
     * an active writer whose commit would otherwise be silently lost.
     */
    public boolean hasActiveWriteTransaction(ServerSession session) {
        return false;
    }

    /**
     * Whether any active transaction (including the caller's own transaction)
     * has uncommitted row changes on this table.
     */
    public boolean hasAnyActiveWriteTransaction(ServerSession session) {
        return hasActiveWriteTransaction(session);
    }

    /**
     * Whether another transaction on this table has published its commit
     * state but not yet finalized (or is still rolling back its failed
     * publish). Plain uncommitted writers are not included.
     */
    public boolean hasUnfinalizingWriteTransaction(ServerSession session) {
        return false;
    }

    public void repair(ServerSession session) {
        throw newUnsupportedException();
    }

    public void recover() {
    }

    /**
     * Check if this table supports ALTER TABLE.
     *
     * @throws DbException if it is not supported
     */
    public void checkSupportAlter() {
        throw newUnsupportedException();
    }

    @Override
    public void checkRename() {
        throw newUnsupportedException();
    }

    /**
     * Get the table type
     *
     * @return the table type
     */
    public abstract TableType getTableType();

    /**
     * Get the scan index to iterate through all rows.
     *
     * @param session the session
     * @return the index
     */
    public abstract Index getScanIndex(ServerSession session);

    /**
     * Get all indexes for this table.
     *
     * @return the list of indexes
     */
    public ArrayList<Index> getIndexes() {
        return null;
    }

    /**
     * Data-access view of the table indexes: fails closed when the table
     * layout was marked unavailable. Metadata enumeration (INFORMATION_SCHEMA,
     * DROP TABLE cleanup) must use {@link #getIndexes()} instead so it can
     * still inspect/destroy a table whose layout is inconsistent.
     */
    public ArrayList<Index> getIndexesForData() {
        checkLayoutAvailable();
        if (!isExecutingPendingStandardIndexRepair()) {
            if (!isExecutingPendingLayoutRestore()) {
                retryPendingStandardIndexRepairIfAny();
            }
        }
        throwIfPendingStandardIndexRepair();
        return getIndexes();
    }

    protected boolean hasPendingStandardIndexRepairs() {
        synchronized (pendingStandardIndexRepairLock) {
            return !pendingStandardIndexRepairs.isEmpty();
        }
    }

    protected boolean isExecutingPendingStandardIndexRepair() {
        return Boolean.TRUE.equals(PENDING_STD_REPAIR_EXECUTING.get());
    }

    protected void throwIfPendingStandardIndexRepair() {
        if (hasPendingStandardIndexRepairs() && !isExecutingPendingStandardIndexRepair()
                && !isExecutingPendingLayoutRestore()) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "table " + getName() + " (pending standard index repair)",
                    "standard index repair is still pending");
        }
    }

    /**
     * Get the last data modification id.
     *
     * @return the modification id
     */
    public abstract long getMaxDataModificationId();

    /**
     * Check if the table is deterministic.
     *
     * @return true if it is
     */
    public abstract boolean isDeterministic();

    /**
     * Check if this table can be referenced.
     *
     * @return true if it can
     */
    public boolean canReference() {
        return true;
    }

    /**
     * Check if this table can be dropped.
     *
     * @return true if it can
     */
    public abstract boolean canDrop();

    /**
     * Check if the row count can be retrieved quickly.
     *
     * @return true if it can
     */
    public abstract boolean canGetRowCount();

    /**
     * Get the row count for this table.
     *
     * @param session the session
     * @return the row count
     */
    public abstract long getRowCount(ServerSession session);

    /**
     * Get the approximated row count for this table.
     *
     * @return the approximated row count
     */
    public abstract long getRowCountApproximation();

    public long getDiskSpaceUsed() {
        return 0;
    }

    /**
     * Get the row id column if this table has one.
     *
     * @return the row id column, or null
     */
    public Column getRowIdColumn() {
        return null;
    }

    /**
     * Add all objects that this table depends on to the hash set.
     *
     * @param dependencies the current set of dependencies
     */
    public void addDependencies(Set<DbObject> dependencies) {
        if (dependencies.contains(this)) {
            // avoid endless recursion
            return;
        }
        if (sequences != null) {
            for (Sequence s : sequences) {
                dependencies.add(s);
            }
        }
        if (columns != null)
            for (Column col : columns) {
                col.getDependencies(dependencies);
            }
        if (constraints != null) {
            for (Constraint c : constraints) {
                c.getDependencies(dependencies);
            }
        }
        dependencies.add(this);
    }

    @Override
    public List<DbObject> getChildren() {
        return getChildren(null);
    }

    public List<DbObject> getChildren(ServerSession session) {
        ArrayList<DbObject> children = Utils.newSmallArrayList();
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            children.addAll(indexes);
        }
        if (constraints != null) {
            children.addAll(constraints);
        }
        ArrayList<TriggerObject> triggerSnapshot = snapshotTriggers();
        if (triggerSnapshot != null) {
            children.addAll(triggerSnapshot);
        }
        if (sequences != null) {
            children.addAll(sequences);
        }
        if (views != null) {
            children.addAll(views);
        }
        ArrayList<Right> rights = session != null ? database.getAllRightsForDdl(session)
                : database.getAllRights();
        for (Right right : rights) {
            if (right.getGrantedObject() == this) {
                children.add(right);
            }
        }
        return children;
    }

    protected static final class RebindPlan {
        final ArrayList<Runnable> appliers = new ArrayList<>();
    }

    protected void setColumns(Column[] columns) {
        setColumns(columns, null);
    }

    protected void setColumns(Column[] columns, ServerSession session) {
        Column[] oldColumns = this.columns;
        HashMap<String, Column> newColumnMap = database.newStringMap();
        if (columns != null) {
            for (int i = 0, len = columns.length; i < len; i++) {
                Column col = columns[i];
                if (col.getType() == Value.UNKNOWN) {
                    throw DbException.get(ErrorCode.UNKNOWN_DATA_TYPE_1, col.getSQL());
                }
                String columnName = col.getName();
                if (newColumnMap.containsKey(columnName)) {
                    throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, columnName);
                }
                newColumnMap.put(columnName, col);
                col.setTable(this, i);
            }
        }
        // Compute (and validate) every index/constraint rebind before
        // publishing anything. A rebind failure must never leave the table
        // with new columns but old index/constraint bindings.
        RebindPlan plan = columns == null ? null : prepareRebind(oldColumns, columns, session);
        // Publish the columns array and name map together; readers use the
        // volatile fields and never observe a half-built map.
        this.columns = columns;
        this.columnMap = newColumnMap;
        if (plan != null) {
            applyRebind(plan);
        }
        // Layout publication is a metadata change: bump the modification meta
        // id inside the publish critical section so statements prepared before
        // the swap are recompiled (their cached plans carry old column ids)
        // before they can execute against the new layout.
        if (database != null && !database.isStarting()) {
            database.getNextModificationMetaId();
        }
    }

    /**
     * Rebind cached index/constraint column references after a layout swap.
     * Runs inside the layout publish critical section so no statement can
     * observe a half-rebound metadata state.
     */
    protected void rebindIndexes(Column[] oldColumns, Column[] newColumns) {
        applyRebind(prepareRebind(oldColumns, newColumns, null));
    }

    protected RebindPlan prepareRebind(Column[] oldColumns, Column[] newColumns,
            ServerSession session) {
        RebindPlan plan = new RebindPlan();
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            for (int i = 0, size = indexes.size(); i < size; i++) {
                Index index = indexes.get(i);
                if (index instanceof IndexBase) {
                    final IndexBase base = (IndexBase) index;
                    final IndexBase.RebindState state = base.prepareRebindColumns(newColumns);
                    if (state != null) {
                        plan.appliers.add(() -> base.applyRebindState(state));
                    }
                }
            }
        }
        if (constraints != null) {
            for (int i = 0, size = constraints.size(); i < size; i++) {
                Constraint constraint = constraints.get(i);
                if (constraint instanceof ConstraintUnique) {
                    ConstraintUnique cu = (ConstraintUnique) constraint;
                    if (cu.getColumns() != null) {
                        final ConstraintUnique fcu = cu;
                        final IndexColumn[] newCols = IndexBase.rebindIndexColumns(cu.getColumns(),
                                newColumns);
                        plan.appliers.add(() -> fcu.setColumns(newCols));
                    }
                } else if (constraint instanceof ConstraintReferential) {
                    ConstraintReferential ref = (ConstraintReferential) constraint;
                    final ConstraintReferential fref = ref;
                    if (ref.getTable() == this && ref.getColumns() != null) {
                        final IndexColumn[] newCols = IndexBase
                                .rebindIndexColumns(ref.getColumns(), newColumns);
                        plan.appliers.add(() -> fref.setColumns(newCols));
                    }
                    if (ref.getRefTable() == this && ref.getRefColumns() != null) {
                        final IndexColumn[] newRefCols = IndexBase
                                .rebindIndexColumns(ref.getRefColumns(), newColumns);
                        plan.appliers.add(() -> fref.setRefColumns(newRefCols));
                    }
                }
            }
        }
        rebindReferencingConstraints(newColumns, session, plan);
        return plan;
    }

    protected void applyRebind(RebindPlan plan) {
        if (plan == null) {
            return;
        }
        for (int i = 0; i < plan.appliers.size(); i++) {
            plan.appliers.get(i).run();
        }
    }

    private void rebindReferencingConstraints(Column[] newColumns, ServerSession session,
            RebindPlan plan) {
        Schema schema = getSchema();
        if (schema == null) {
            return;
        }
        ArrayList<Table> tables = schema.getAllTablesAndViewsForDdl(session);
        if (tables == null || tables.isEmpty()) {
            return;
        }
        for (int i = 0, size = tables.size(); i < size; i++) {
            Table t = tables.get(i);
            if (t == null || t == this) {
                continue;
            }
            ArrayList<Constraint> cs = t.getConstraints();
            if (cs == null) {
                continue;
            }
            for (int j = 0, csize = cs.size(); j < csize; j++) {
                Constraint c = cs.get(j);
                if (c instanceof ConstraintReferential) {
                    ConstraintReferential cr = (ConstraintReferential) c;
                    if (cr.getRefTable() == this && cr.getRefColumns() != null) {
                        final ConstraintReferential fcr = cr;
                        final IndexColumn[] newRefCols = IndexBase
                                .rebindIndexColumns(cr.getRefColumns(), newColumns);
                        plan.appliers.add(() -> fcr.setRefColumns(newRefCols));
                    }
                }
            }
        }
    }

    public void setNewColumns(Column[] columns) {
        setNewColumns(null, columns);
    }

    public void setNewColumns(ServerSession session, Column[] columns) {
    }

    public Column[] getOldColumns() {
        return columns;
    }

    /**
     * Restore the column layout in place (used when a DDL statement fails and
     * has to roll back already applied column changes).
     */
    public void restoreColumns(Column[] columns) {
        restoreColumns(null, columns);
    }

    public void restoreColumns(ServerSession session, Column[] columns) {
        setColumns(columns, session);
    }

    /**
     * Restore rows that were materialized with an extra column block during a
     * failed ALTER TABLE ADD COLUMN. This is a fallback for failures that happen
     * after the alter-history record was installed; validation failures are
     * normally detected before any row is touched.
     */
    public void restoreAddedColumnsData(ServerSession session, int position, int addedCount,
            int oldColumnCount, int oldVersion) {
        if (addedCount <= 0) {
            return;
        }
        Index scan = getScanIndex(session);
        if (scan == null) {
            return;
        }
        Cursor cursor = scan.find(session, null, null);
        while (cursor.next()) {
            Row row = cursor.get();
            if (row == null) {
                continue;
            }
            Value[] values = row.getColumns();
            if (values != null && values.length == oldColumnCount + addedCount
                    && position >= 0 && position + addedCount <= values.length) {
                Value[] restored = new Value[oldColumnCount];
                System.arraycopy(values, 0, restored, 0, position);
                System.arraycopy(values, position + addedCount, restored, position,
                        oldColumnCount - position);
                row.setColumns(restored);
            }
            restoreRowMetaVersion(row, oldVersion);
        }
    }

    protected static PageListener getLockPageListener(Lockable lockable) {
        if (lockable == null) {
            return null;
        }
        try {
            Lock lock = lockable.getLock();
            return lock == null ? null : lock.getPageListener();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Per-row page-lock view used while relocating a row after page splits.
     * Rows created before a split share the old page's PageLock; updating that
     * shared lock's PageListener would move every row to one split leaf and
     * make rows in other leaves skip DDL conversion. A per-row wrapper keeps
     * the relocated leaf listener local to this row without changing the
     * page-level lock semantics (isPageLock() stays true).
     */
    private static final class RowPageLock extends Lock {
        private volatile PageListener pageListener;
        // Explicit physical layout version of this row when it was materialized
        // (or otherwise verified) lazily. -1 means it is unknown and must be
        // derived from the actual leaf page metadata.
        private volatile int rowMetaVersion = -1;

        RowPageLock(PageListener pageListener) {
            this.pageListener = pageListener;
        }

        int getRowMetaVersion() {
            return rowMetaVersion;
        }

        void setRowMetaVersion(int rowMetaVersion) {
            this.rowMetaVersion = rowMetaVersion;
        }

        @Override
        public String getLockType() {
            return "PageLock";
        }

        @Override
        public PageListener getPageListener() {
            return pageListener;
        }

        @Override
        public void setPageListener(PageListener pageListener) {
            this.pageListener = pageListener;
        }

        @Override
        public boolean isPageLock() {
            return true;
        }
    }

    protected void recordRowMetaVersion(long rowKey, int metaVersion) {
        synchronized (rowMetaVersions) {
            if (metaVersion <= 0) {
                rowMetaVersions.remove(rowKey);
                return;
            }
            rowMetaVersions.put(rowKey, Integer.valueOf(metaVersion));
        }
    }

    protected void recordRowMetaVersion(ServerSession session, long rowKey, int metaVersion) {
        mutateRowMetaVersions(session, new long[] { rowKey }, new Integer[] {
                metaVersion <= 0 ? null : Integer.valueOf(metaVersion) });
    }

    /**
     * Record physical layout evidence including version 0. Used when a DDL
     * snapshot observes a row that is known to be at the initial layout, so a
     * later ambiguous CHANGE TYPE chain can still trust its exact version
     * instead of guessing between old and target layouts.
     */
    protected void recordRowLayoutVersionPreserveZero(ServerSession session, long rowKey,
            int metaVersion) {
        if (metaVersion < 0) {
            return;
        }
        mutateRowMetaVersions(session, new long[] { rowKey },
                new Integer[] { Integer.valueOf(metaVersion) }, true);
    }

    /**
     * Record physical layout evidence without attaching it to the current
     * transaction's side-effect undo. Used for rows whose physical layout was
     * not mutated by this transaction (for example a row left at its old
     * layout because another active transaction owns it).
     */
    protected void recordRowLayoutVersionPreserveZeroDirect(long rowKey, int metaVersion) {
        if (metaVersion < 0) {
            return;
        }
        synchronized (rowMetaVersions) {
            rowMetaVersions.put(rowKey, Integer.valueOf(metaVersion));
        }
    }

    protected void recordRowMetaVersions(ServerSession session, long[] rowKeys,
            int metaVersion) {
        recordRowMetaVersions(session, rowKeys, metaVersion, false);
    }

    protected void recordRowMetaVersions(ServerSession session, long[] rowKeys, int metaVersion,
            boolean persistDurable) {
        if (rowKeys == null || rowKeys.length == 0) {
            return;
        }
        Integer value = metaVersion <= 0 ? null : Integer.valueOf(metaVersion);
        Integer[] newValues = new Integer[rowKeys.length];
        for (int i = 0; i < rowKeys.length; i++) {
            newValues[i] = value;
        }
        mutateRowMetaVersions(session, rowKeys, newValues, persistDurable);
    }

    /**
     * Record row-meta evidence for a pure physical-layout materialization.
     * The physical column conversion is not undone by transaction rollback, so
     * its row-meta/durable evidence must persist independently as well.
     */
    protected void recordMaterializedRowMetaVersions(ServerSession session, long[] rowKeys,
            int metaVersion, boolean persistDurable, java.util.HashSet<Long> physicallyConvertedKeys) {
        if (rowKeys == null || rowKeys.length == 0) {
            return;
        }
        if (physicallyConvertedKeys == null || physicallyConvertedKeys.isEmpty()) {
            recordRowMetaVersions(session, rowKeys, metaVersion, persistDurable);
            return;
        }
        long[] converted = new long[rowKeys.length];
        long[] other = new long[rowKeys.length];
        int convertedCount = 0;
        int otherCount = 0;
        for (int i = 0; i < rowKeys.length; i++) {
            if (physicallyConvertedKeys.contains(Long.valueOf(rowKeys[i]))) {
                converted[convertedCount++] = rowKeys[i];
            } else {
                other[otherCount++] = rowKeys[i];
            }
        }
        if (convertedCount == 0) {
            recordRowMetaVersions(session, rowKeys, metaVersion, persistDurable);
            return;
        }
        long[] convertedKeys = new long[convertedCount];
        System.arraycopy(converted, 0, convertedKeys, 0, convertedCount);
        long[] otherKeys = new long[otherCount];
        System.arraycopy(other, 0, otherKeys, 0, otherCount);
        Integer[] oldMemory = new Integer[convertedCount];
        TableAlterHistory.DeferredRowMeta[] oldDurable = new TableAlterHistory.DeferredRowMeta[convertedCount];
        for (int i = 0; i < convertedCount; i++) {
            long key = convertedKeys[i];
            synchronized (rowMetaVersions) {
                oldMemory[i] = rowMetaVersions.get(key);
            }
            oldDurable[i] = getDurableRowMetaEntry(key);
        }
        long[] persistKeys = new long[convertedCount];
        int persistCount = 0;
        for (int i = 0; i < convertedCount; i++) {
            if (persistDurable || oldDurable[i] != null) {
                persistKeys[persistCount++] = convertedKeys[i];
            }
        }
        if (persistCount == 0) {
            if (otherCount > 0) {
                recordRowMetaVersions(session, otherKeys, metaVersion, false);
            }
            recordRowMetaVersions(session, convertedKeys, metaVersion, false);
            return;
        }
        if (persistCount < persistKeys.length) {
            long[] trimmed = new long[persistCount];
            System.arraycopy(persistKeys, 0, trimmed, 0, persistCount);
            persistKeys = trimmed;
        }
        // Persist durable target pins for physically converted rows in an
        // independent cleanup transaction so they survive the caller
        // transaction's rollback.
        ServerSession cleanup = createLayoutRestoreCleanupSession(database);
        boolean cleanupOk = false;
        if (cleanup != null) {
            try {
                recordRowMetaVersions(cleanup, persistKeys, metaVersion, true);
                cleanupOk = closeLayoutRestoreCleanupSession(cleanup, true);
            } catch (Throwable t) {
                closeLayoutRestoreCleanupSession(cleanup, false);
            }
        }
        if (!cleanupOk) {
            recordRowMetaVersions(session, rowKeys, metaVersion, persistDurable);
            return;
        }
        TableAlterHistory.DeferredRowMeta[] newDurable = new TableAlterHistory.DeferredRowMeta[convertedCount];
        for (int i = 0; i < convertedCount; i++) {
            for (int p = 0; p < persistCount; p++) {
                if (persistKeys[p] == convertedKeys[i]) {
                    newDurable[i] = getDurableRowMetaEntry(convertedKeys[i]);
                    break;
                }
            }
        }
        if (otherCount > 0) {
            recordRowMetaVersions(session, otherKeys, metaVersion, persistDurable);
        }
        // Restore the pre-materialization memory row-meta versions and hide
        // the cleanup-persisted durable entries while recording the memory
        // undo in the caller transaction; otherwise the caller's own durable
        // write would duplicate/conflict with the cleanup transaction.
        synchronized (rowMetaVersions) {
            for (int i = 0; i < convertedCount; i++) {
                setRowMetaVersionDirect(convertedKeys[i], oldMemory[i]);
            }
        }
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions != null) {
                for (int p = 0; p < persistCount; p++) {
                    durableRowMetaVersions.remove(Long.valueOf(persistKeys[p]));
                }
            }
        }
        boolean hasTx = session != null && session.peekTransaction() != null;
        int undoStart = 0;
        if (hasTx) {
            synchronized (rowMetaVersions) {
                if (rowMetaVersionTxns != null) {
                    RowMetaVersionTxnState state = rowMetaVersionTxns
                            .get(session.peekTransaction().getTransactionId());
                    if (state != null && !state.completed) {
                        undoStart = state.undos.size();
                    }
                }
            }
        }
        recordRowMetaVersions(session, convertedKeys, metaVersion, false);
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null) {
                durableRowMetaVersions = new HashMap<>();
            }
            for (int i = 0; i < convertedCount; i++) {
                if (newDurable[i] != null) {
                    durableRowMetaVersions.put(Long.valueOf(convertedKeys[i]), newDurable[i]);
                }
            }
        }
        if (hasTx) {
            synchronized (rowMetaVersions) {
                RowMetaVersionTxnState state = rowMetaVersionTxns == null ? null
                        : rowMetaVersionTxns.get(session.peekTransaction().getTransactionId());
                if (state != null && !state.completed) {
                    boolean[] matched = new boolean[convertedCount];
                    for (int i = state.undos.size() - 1; i >= 0; i--) {
                        RowMetaVersionUndo undo = state.undos.get(i);
                        for (int k = 0; k < convertedCount; k++) {
                            if (!matched[k] && undo.rowKey == convertedKeys[k]) {
                                matched[k] = true;
                                if (!undo.materializedDurable) {
                                    undo.oldDurable = oldDurable[k];
                                }
                                undo.newDurable = newDurable[k];
                                undo.materializedDurable = newDurable[k] != null;
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    protected int getRecordedRowMetaVersion(long rowKey) {
        Integer v;
        synchronized (rowMetaVersions) {
            v = rowMetaVersions.get(rowKey);
        }
        if (v != null) {
            return v.intValue();
        }
        TableAlterHistory.DeferredRowMeta durable = getDurableRowMetaEntry(rowKey);
        return durable != null ? durable.metaVersion : -1;
    }

    /**
     * Whether a row's recorded physical layout version proves its stored
     * columns match the given table layout version. Used by hash index read
     * probes to skip alter-history replay on the common current-layout path.
     */
    public boolean isRowLayoutRecordedCurrent(long rowKey, int targetVersion) {
        if (targetVersion <= 0) {
            return true;
        }
        return getRecordedRowMetaVersion(rowKey) == targetVersion;
    }

    protected boolean hasRecordedRowMetaVersion(long rowKey) {
        synchronized (rowMetaVersions) {
            if (rowMetaVersions.containsKey(rowKey)) {
                return true;
            }
        }
        return getDurableRowMetaEntry(rowKey) != null;
    }

    protected void clearRowMetaVersions() {
        clearRowMetaVersions(null);
    }

    protected void clearRowMetaVersions(ServerSession session) {
        synchronized (rowMetaVersions) {
            rowMetaVersions.clear();
            if (rowMetaVersionTxns != null) {
                ArrayList<RowMetaVersionTxnState> states = new ArrayList<>(
                        rowMetaVersionTxns.values());
                for (int i = 0; i < states.size(); i++) {
                    completeRowMetaState(states.get(i));
                }
                rowMetaVersionTxns.clear();
            }
        }
        TableAlterHistory history = database == null ? null : database.getTableAlterHistory();
        boolean removePersistent;
        synchronized (durableRowMetaLock) {
            removePersistent = session != null && history != null && history.isReady()
                    && !history.isHistoryTable(this) && durableRowMetaVersions != null
                    && !durableRowMetaVersions.isEmpty();
            durableRowMetaVersions = null;
            nextDurableRowMetaSlot = -1;
            // Reload durable evidence if this table is used again (for example
            // when a TRUNCATE/rollback restored the persisted rows).
            durableRowMetaLoaded = false;
        }
        if (removePersistent) {
            history.removeAllDeferredRows(session, getId());
        }
    }

    protected void removeRowMetaVersion(long rowKey) {
        synchronized (rowMetaVersions) {
            rowMetaVersions.remove(rowKey);
        }
    }

    protected void removeRowMetaVersion(ServerSession session, long rowKey) {
        mutateRowMetaVersions(session, new long[] { rowKey }, new Integer[] { null });
    }

    protected void removeRecordedRowMetaVersion(long rowKey, int metaVersion) {
        synchronized (rowMetaVersions) {
            Integer current = rowMetaVersions.get(rowKey);
            if (current != null && current.intValue() == metaVersion) {
                rowMetaVersions.remove(rowKey);
            }
        }
    }

    protected void transferRowMetaVersion(long oldKey, long newKey) {
        if (oldKey == newKey) {
            return;
        }
        synchronized (rowMetaVersions) {
            Integer v = rowMetaVersions.remove(oldKey);
            if (v != null) {
                rowMetaVersions.put(newKey, v);
            }
        }
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions != null) {
                TableAlterHistory.DeferredRowMeta moved = durableRowMetaVersions.remove(oldKey);
                if (moved != null) {
                    durableRowMetaVersions.put(newKey, moved);
                }
            }
        }
    }

    protected void transferRowMetaVersion(ServerSession session, long oldKey, long newKey) {
        if (oldKey == newKey) {
            return;
        }
        ensureDurableRowMetaLoaded(session);
        Integer v;
        synchronized (rowMetaVersions) {
            v = rowMetaVersions.get(oldKey);
        }
        TableAlterHistory.DeferredRowMeta durable = getDurableRowMetaEntry(oldKey);
        boolean hadDurable = durable != null;
        if (v == null) {
            if (!hadDurable) {
                return;
            }
            v = Integer.valueOf(durable.metaVersion);
        }
        mutateRowMetaVersions(session, new long[] { oldKey, newKey },
                new Integer[] { null, v }, hadDurable);
    }

    private void mutateRowMetaVersions(ServerSession session, long[] rowKeys,
            Integer[] newValues) {
        mutateRowMetaVersions(session, rowKeys, newValues, false);
    }

    private void mutateRowMetaVersions(ServerSession session, long[] rowKeys,
            Integer[] newValues, boolean persistDurable) {
        mutateRowMetaVersions(session, rowKeys, newValues, persistDurable, -1);
    }

    private void mutateRowMetaVersions(ServerSession session, long[] rowKeys,
            Integer[] newValues, boolean persistDurable, int persistBelowVersion) {
        ensureDurableRowMetaLoaded(session);
        try {
            synchronized (rowMetaVersions) {
                mutateRowMetaVersions0(session, rowKeys, newValues, persistDurable,
                        persistBelowVersion);
            }
        } catch (RuntimeException e) {
            // The statement failed while holding the monitors: do not persist
            // deferred evidence queued for this failed mutation.
            PENDING_DEFERRED_ROW_ADDS.remove();
            throw e;
        }
        flushPendingDeferredRowAdds();
    }

    private static void queuePendingDeferredRowAdd(ServerSession session, int tableId,
            int slot, long rowKey, int metaVersion, Table table,
            TableAlterHistory.DeferredRowAddAttempt attempt) {
        ArrayList<PendingDeferredRowAdd> pending = PENDING_DEFERRED_ROW_ADDS.get();
        if (pending == null) {
            pending = new ArrayList<>(2);
            PENDING_DEFERRED_ROW_ADDS.set(pending);
        }
        pending.add(new PendingDeferredRowAdd(session, tableId, slot, rowKey, metaVersion,
                table, attempt));
    }

    private static void flushPendingDeferredRowAdds() {
        ArrayList<PendingDeferredRowAdd> pending = PENDING_DEFERRED_ROW_ADDS.get();
        if (pending == null || pending.isEmpty()) {
            return;
        }
        PENDING_DEFERRED_ROW_ADDS.remove();
        RuntimeException firstError = null;
        for (int i = 0; i < pending.size(); i++) {
            PendingDeferredRowAdd add = pending.get(i);
            try {
                if (add.table == null || add.table.database == null) {
                    continue;
                }
                TableAlterHistory history = add.table.database.getTableAlterHistory();
                if (history == null || !history.isReady()
                        || history.isHistoryTable(add.table)) {
                    continue;
                }
                if (add.attempt != null) {
                    if (add.attempt.isCompleted()) {
                        continue;
                    }
                    // 异步在途操作必须先等待它完成；只有真正同步wait/retry
                    // 结果才会以同一key重试，绝不重复插入同一主键。
                    history.finishDeferredRowAdd(add.attempt);
                } else {
                    history.addDeferredRow(add.session, add.tableId, add.slot, add.rowKey,
                            add.metaVersion);
                }
            } catch (RuntimeException e) {
                if (firstError == null) {
                    firstError = e;
                } else {
                    firstError.addSuppressed(e);
                }
            }
        }
        if (firstError != null) {
            throw firstError;
        }
    }

    private void mutateRowMetaVersions0(ServerSession session, long[] rowKeys,
            Integer[] newValues, boolean persistDurable, int persistBelowVersion) {
        if (rowKeys == null || rowKeys.length == 0) {
            return;
        }
        Transaction transaction = session != null ? session.peekTransaction() : null;
        // Never lazily create a new transaction inside a rollback/cleanup action:
        // an orphan transaction would stay open in the transaction manager and
        // its history changes would never be committed/rolled back consistently.
        if (transaction == null) {
            for (int i = 0; i < rowKeys.length; i++) {
                setRowMetaVersionDirect(rowKeys[i], newValues[i]);
            }
            return;
        }
        RowMetaVersionTxnState state = null;
        int undoIndex = 0;
        long sequence = -1L;
        for (int i = 0; i < rowKeys.length; i++) {
            long rowKey = rowKeys[i];
            Integer oldValue = rowMetaVersions.get(rowKey);
            Integer newValue = newValues[i];
            boolean memoryChanged = !(oldValue == null ? newValue == null
                    : oldValue.equals(newValue));
            TableAlterHistory.DeferredRowMeta oldDurable = getDurableRowMetaEntry(rowKey);
            boolean wantDurableDelete = newValue == null && oldDurable != null;
            boolean wantDurablePersist = newValue != null && (persistDurable
                    || (persistBelowVersion > 0 && newValue.intValue() < persistBelowVersion));
            if (!memoryChanged && oldDurable == null && !wantDurablePersist) {
                continue;
            }
            if (sequence < 0) {
                sequence = transaction.nextSideEffectSequence();
            }
            if (state == null) {
                if (rowMetaVersionTxns == null) {
                    rowMetaVersionTxns = new HashMap<>();
                }
                long tid = transaction.getTransactionId();
                state = rowMetaVersionTxns.get(tid);
                if (state == null || state.completed) {
                    state = new RowMetaVersionTxnState(transaction);
                    rowMetaVersionTxns.put(tid, state);
                    transaction.addSavepointRollbackListener(state.listener);
                }
                undoIndex = state.undos.size();
            }
            TableAlterHistory.DeferredRowMeta newDurable = oldDurable;
            boolean[] deferredRemoval = new boolean[1];
            if (session != null && (oldDurable != null || wantDurablePersist
                    || wantDurableDelete)) {
                newDurable = applyDurableRowMeta(session, rowKey, oldDurable, newValue,
                        wantDurablePersist, deferredRemoval);
            }
            state.undos.add(new RowMetaVersionUndo(rowKey, oldValue, newValue, sequence,
                    oldDurable, newDurable,
                    deferredRemoval[0] && oldDurable != null ? oldDurable.slot
                            : Integer.MIN_VALUE));
            setRowMetaVersionDirect(rowKey, newValue);
        }
        if (state == null) {
            return;
        }
        RowMetaVersionLock lock = new RowMetaVersionLock(state, undoIndex);
        try {
            lock.lockFast(transaction, null, null);
        } catch (RuntimeException e) {
            // Adding the session lock failed; undo the map changes we just made
            // so the cache never holds uncommitted mutations without an undo
            // path.
            try {
                session.removeLock(lock);
            } catch (RuntimeException ignore) {
            }
            for (int i = state.undos.size() - 1; i >= undoIndex; i--) {
                RowMetaVersionUndo undo = state.undos.remove(i);
                restoreRowMetaUndo(undo);
            }
            if (state.undos.isEmpty()) {
                completeRowMetaState(state);
            }
            throw e;
        }
    }

    private static boolean sameRowMetaVersion(Integer a, Integer b) {
        return a == null ? b == null : a.equals(b);
    }

    private void restoreRowMetaUndo(RowMetaVersionUndo undo) {
        if (undo.disarmed) {
            return;
        }
        boolean physicalNew = undo.newVersion != null
                && physicalRowMatchesLayout(undo.rowKey, undo.newVersion.intValue());
        boolean restoreDurable = true;
        boolean memoryMatched = false;
        synchronized (rowMetaVersions) {
            Integer current = rowMetaVersions.get(undo.rowKey);
            // CAS-style check: if another transaction already changed the entry,
            // never overwrite the newer value with a stale undo.
            if (sameRowMetaVersion(current, undo.newVersion)) {
                memoryMatched = true;
                if (physicalNew) {
                    restoreDurable = false;
                } else {
                    setRowMetaVersionDirect(undo.rowKey, undo.oldVersion);
                }
            }
        }
        boolean durableMatched = false;
        if (restoreDurable) {
            synchronized (durableRowMetaLock) {
                TableAlterHistory.DeferredRowMeta currentDurable = durableRowMetaVersions == null
                        ? null
                        : durableRowMetaVersions.get(Long.valueOf(undo.rowKey));
                if (sameDeferredRowMeta(currentDurable, undo.newDurable)
                        && (!undo.materializedDurable || memoryMatched)) {
                    durableMatched = true;
                    if (durableRowMetaVersions != null) {
                        if (undo.oldDurable == null) {
                            durableRowMetaVersions.remove(Long.valueOf(undo.rowKey));
                        } else {
                            durableRowMetaVersions.put(Long.valueOf(undo.rowKey),
                                    undo.oldDurable);
                        }
                    }
                }
            }
        }
        if (restoreDurable && undo.materializedDurable && undo.newDurable != null
                && memoryMatched && durableMatched) {
            scheduleDurableRowMetaCorrection(undo.rowKey, undo.oldDurable, undo.newDurable);
        }
    }

    private void scheduleDurableRowMetaCorrection(long rowKey,
            TableAlterHistory.DeferredRowMeta oldEntry,
            TableAlterHistory.DeferredRowMeta staleEntry) {
        scheduleDeferredCleanup(() -> correctDurableRowMeta(rowKey, oldEntry, staleEntry));
    }

    private boolean correctDurableRowMeta(long rowKey,
            TableAlterHistory.DeferredRowMeta oldEntry,
            TableAlterHistory.DeferredRowMeta staleEntry) {
        synchronized (durableCorrectionLock) {
            if (database == null || staleEntry == null) {
                return true;
            }
            TableAlterHistory history = database.getTableAlterHistory();
            if (history == null || !history.isReady() || history.isHistoryTable(this)) {
                return true;
            }
            ServerSession cleanup = createLayoutRestoreCleanupSession(database);
            if (cleanup == null) {
                return false;
            }
            boolean closed = false;
            boolean committed = false;
            TableAlterHistory.DeferredRowMeta mapBefore = null;
            TableAlterHistory.DeferredRowMeta result = null;
            boolean applyOld = false;
            boolean mapWritten = false;
            try {
                synchronized (durableRowMetaLock) {
                    mapBefore = durableRowMetaVersions == null ? null
                            : durableRowMetaVersions.get(Long.valueOf(rowKey));
                    applyOld = sameDeferredRowMeta(mapBefore, oldEntry);
                    try {
                        if (!history.removeDeferredRowIfPossible(cleanup, getId(),
                                staleEntry.slot)) {
                            return false;
                        }
                        if (applyOld && oldEntry != null) {
                            boolean[] removal = new boolean[1];
                            result = applyDurableRowMeta(cleanup, rowKey, null,
                                    Integer.valueOf(oldEntry.metaVersion), true, removal);
                            if (result == null) {
                                return false;
                            }
                            if (durableRowMetaVersions == null) {
                                durableRowMetaVersions = new HashMap<>();
                            }
                            durableRowMetaVersions.put(Long.valueOf(rowKey), result);
                            mapWritten = true;
                        } else if (applyOld) {
                            if (durableRowMetaVersions != null) {
                                durableRowMetaVersions.remove(Long.valueOf(rowKey));
                            }
                            mapWritten = true;
                        }
                        // If !applyOld a newer durable entry won; only drop the
                        // stale history row and leave the map untouched.
                    } catch (Throwable t) {
                        // Still holding durableRowMetaLock: no other writer can
                        // have changed the map since mapBefore was read.
                        if (durableRowMetaVersions == null) {
                            durableRowMetaVersions = new HashMap<>();
                        }
                        if (mapBefore == null) {
                            durableRowMetaVersions.remove(Long.valueOf(rowKey));
                        } else {
                            durableRowMetaVersions.put(Long.valueOf(rowKey), mapBefore);
                        }
                        throw t;
                    }
                }
                flushPendingDeferredRowAdds();
                committed = closeLayoutRestoreCleanupSession(cleanup, true);
                closed = true;
                if (!committed) {
                    return false;
                }
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                if (!committed && mapWritten) {
                    TableAlterHistory.DeferredRowMeta expected = applyOld && oldEntry != null
                            ? result
                            : null;
                    restoreDurableMapEntryIfCurrent(rowKey, expected, mapBefore);
                }
                if (!closed) {
                    closeLayoutRestoreCleanupSession(cleanup, false);
                }
            }
        }
    }

    private void restoreDurableMapEntryIfCurrent(long rowKey,
            TableAlterHistory.DeferredRowMeta expected,
            TableAlterHistory.DeferredRowMeta fallback) {
        synchronized (durableRowMetaLock) {
            TableAlterHistory.DeferredRowMeta current = durableRowMetaVersions == null ? null
                    : durableRowMetaVersions.get(Long.valueOf(rowKey));
            if (!sameDeferredRowMeta(current, expected)) {
                return;
            }
            if (durableRowMetaVersions == null) {
                durableRowMetaVersions = new HashMap<>();
            }
            if (fallback == null) {
                durableRowMetaVersions.remove(Long.valueOf(rowKey));
            } else {
                durableRowMetaVersions.put(Long.valueOf(rowKey), fallback);
            }
        }
    }

    private void restoreDurableMapEntry(long rowKey,
            TableAlterHistory.DeferredRowMeta entry) {
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null) {
                durableRowMetaVersions = new HashMap<>();
            }
            if (entry == null) {
                durableRowMetaVersions.remove(Long.valueOf(rowKey));
            } else {
                durableRowMetaVersions.put(Long.valueOf(rowKey), entry);
            }
        }
    }

    private boolean physicalRowMatchesLayout(long rowKey, int targetVersion) {
        int expected = getLayoutColumnCount(targetVersion);
        if (expected < 0) {
            return false;
        }
        try {
            StorageMap<?, ?> raw = getRawPrimaryStorageMapForRowMetaCheck();
            if (raw == null) {
                return false;
            }
            @SuppressWarnings("rawtypes")
            StorageMap rawMap = raw;
            Object v = rawMap.get(ValueLong.get(rowKey));
            if (v instanceof Row) {
                Row r = (Row) v;
                return r.getColumns() != null && r.getColumns().length == expected;
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    protected StorageMap<?, ?> getRawPrimaryStorageMapForRowMetaCheck() {
        return null;
    }

    public void addPendingStandardIndexReconcile(Index index) {
    }

    public void markPendingStandardIndexReconcileFailure(Index index, RuntimeException error) {
    }

    protected void reconcilePendingStandardIndexes() {
    }

    protected void checkPendingStandardIndexReconcileError() {
    }

    public void checkIndexAccessGate() {
    }

    public boolean isPendingStandardIndexReconcileError(Throwable error) {
        return false;
    }

    protected boolean isHoldingLayoutLock() {
        Integer depth = LAYOUT_PUBLISH_DEPTH.get();
        return (depth != null && depth.intValue() > 0)
                || layoutLock.isWriteLockedByCurrentThread()
                || layoutLock.getReadHoldCount() > 0;
    }

    public ArrayList<Transaction> snapshotActiveWriteTransactions() {
        return new ArrayList<>();
    }

    public boolean hasActiveWriterChanges(ServerSession session,
            ArrayList<Transaction> initialWriters) {
        return false;
    }

    private int getLayoutColumnCount(int targetVersion) {
        int currentVersion = version;
        int count = columns == null ? 0 : columns.length;
        if (targetVersion == currentVersion) {
            return count;
        }
        try {
            ArrayList<TableAlterHistoryRecord> records = null;
            if (targetVersion > currentVersion) {
                ServerSession session = database != null && database.isInitialized()
                        ? database.getSystemSession()
                        : null;
                records = getAlterHistoryRecords(session, currentVersion + 1, targetVersion);
                if (records.size() != targetVersion - currentVersion) {
                    return -1;
                }
                for (int v = currentVersion + 1; v <= targetVersion; v++) {
                    TableAlterHistoryRecord record = getCachedAlterHistoryRecord(v);
                    if (record == null) {
                        int index = v - (currentVersion + 1);
                        if (index < 0 || index >= records.size()) {
                            return -1;
                        }
                        record = records.get(index);
                    }
                    if (record.isAddColumn()) {
                        count += record.getAddColumnCount();
                    } else if (record.isDropColumn()) {
                        count -= 1;
                    }
                }
                return count;
            } else {
                for (int v = currentVersion; v > targetVersion; v--) {
                    TableAlterHistoryRecord record = getCachedAlterHistoryRecord(v);
                    if (record == null) {
                        if (records == null) {
                            ServerSession session = database != null && database.isInitialized()
                                    ? database.getSystemSession()
                                    : null;
                            records = getAlterHistoryRecords(session, targetVersion + 1,
                                    currentVersion);
                        }
                        int index = v - (targetVersion + 1);
                        if (index < 0 || index >= records.size()) {
                            return -1;
                        }
                        record = records.get(index);
                    }
                    if (record.isAddColumn()) {
                        count -= record.getAddColumnCount();
                    } else if (record.isDropColumn()) {
                        count += 1;
                    }
                }
                return count;
            }
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static boolean sameDeferredRowMeta(TableAlterHistory.DeferredRowMeta a,
            TableAlterHistory.DeferredRowMeta b) {
        if (a == b) {
            return true;
        }
        return a != null && b != null && a.rowKey == b.rowKey && a.metaVersion == b.metaVersion
                && a.slot == b.slot;
    }

    private void ensureDurableRowMetaLoaded(ServerSession session) {
        if (durableRowMetaLoaded) {
            return;
        }
        TableAlterHistory history = database == null ? null : database.getTableAlterHistory();
        if (history == null || !history.isReady() || history.isHistoryTable(this)) {
            return;
        }
        ServerSession loadSession = session;
        if (loadSession == null) {
            try {
                loadSession = database.getSystemSession();
            } catch (RuntimeException e) {
                return;
            }
        }
        if (loadSession == null) {
            return;
        }
        synchronized (durableRowMetaLock) {
            if (durableRowMetaLoaded) {
                return;
            }
            HashMap<Long, TableAlterHistory.DeferredRowMeta> loaded = history
                    .getDeferredRows(loadSession, getId());
            durableRowMetaVersions = loaded;
            int minSlot = 0;
            for (TableAlterHistory.DeferredRowMeta meta : loaded.values()) {
                if (meta.slot < minSlot) {
                    minSlot = meta.slot;
                }
            }
            nextDurableRowMetaSlot = minSlot <= -1 ? minSlot - 1 : -1;
            if (nextDurableRowMetaSlot >= 0 || nextDurableRowMetaSlot <= Integer.MIN_VALUE + 1) {
                throw DbException.getInternalError("Deferred row meta slot exhausted for table "
                        + getName() + " (id=" + getId() + ")");
            }
            durableRowMetaLoaded = true;
        }
    }

    protected void loadDurableRowMetaVersions(ServerSession session) {
        ensureDurableRowMetaLoaded(session);
    }

    /**
     * Whether any durable per-row layout evidence is older than the given
     * version. An eager ADD version may only be used as an inference floor
     * when no row was left behind below it (for example a row skipped because
     * another active transaction owned its lock).
     */
    protected boolean hasDurableRowMetaBelow(int version) {
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null || durableRowMetaVersions.isEmpty()) {
                return false;
            }
            for (TableAlterHistory.DeferredRowMeta meta : durableRowMetaVersions.values()) {
                if (meta.metaVersion < version) {
                    return true;
                }
            }
            return false;
        }
    }

    private TableAlterHistory.DeferredRowMeta getDurableRowMetaEntry(long rowKey) {
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null) {
                return null;
            }
            return durableRowMetaVersions.get(Long.valueOf(rowKey));
        }
    }

    protected boolean hasDurableRowMetaEntry(long rowKey) {
        return getDurableRowMetaEntry(rowKey) != null;
    }

    protected boolean hasDurableRowMetaAt(long rowKey, int metaVersion) {
        TableAlterHistory.DeferredRowMeta entry = getDurableRowMetaEntry(rowKey);
        return entry != null && entry.metaVersion == metaVersion;
    }

    private volatile int nonAddHistoryVersion = -1;
    private volatile long nonAddHistoryEpoch = -1;
    private volatile boolean nonAddHistoryValue;

    /**
     * Whether the alter history up to the given version contains a structural
     * or type change that can make a target-layout row ambiguous with an older
     * layout after evidence loss. Rows inserted/updated at such a layout pin
     * their exact layout version durably.
     */
    protected boolean layoutHistoryHasNonAdd(ServerSession session, int version) {
        if (version <= 0) {
            return false;
        }
        long epoch;
        synchronized (alterHistoryCacheLock) {
            epoch = alterHistoryEpoch;
        }
        if (nonAddHistoryVersion == version && nonAddHistoryEpoch == epoch) {
            return nonAddHistoryValue;
        }
        ArrayList<TableAlterHistoryRecord> records = getAlterHistoryRecords(session, 1, version);
        boolean nonAdd = records.size() != version;
        if (!nonAdd) {
            for (int i = 0; i < records.size(); i++) {
                if (!records.get(i).isAddColumn()) {
                    nonAdd = true;
                    break;
                }
            }
        }
        nonAddHistoryVersion = version;
        nonAddHistoryEpoch = epoch;
        nonAddHistoryValue = nonAdd;
        return nonAdd;
    }

    private TableAlterHistory.DeferredRowMeta applyDurableRowMeta(ServerSession session,
            long rowKey, TableAlterHistory.DeferredRowMeta oldEntry, Integer newValue,
            boolean persistIfAbsent, boolean[] deferredRemoval) {
        TableAlterHistory history = database == null ? null : database.getTableAlterHistory();
        if (session == null || history == null || !history.isReady()
                || history.isHistoryTable(this)) {
            return oldEntry;
        }
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null) {
                durableRowMetaVersions = new HashMap<>();
            }
            if (newValue == null) {
                if (oldEntry != null) {
                    if (!history.removeDeferredRowIfPossible(session, getId(), oldEntry.slot)) {
                        deferredRemoval[0] = true;
                    }
                    durableRowMetaVersions.remove(Long.valueOf(rowKey));
                }
                return null;
            }
            int version = newValue.intValue();
            if (oldEntry != null && oldEntry.metaVersion == version) {
                return oldEntry;
            }
            if (oldEntry == null && !persistIfAbsent) {
                return null;
            }
            int slot;
            int attempts = 0;
            while (true) {
                slot = nextDurableRowMetaSlot;
                if (slot >= 0 || slot <= Integer.MIN_VALUE + 1) {
                    throw DbException.getInternalError("Deferred row meta slot exhausted for table "
                            + getName() + " (id=" + getId() + ")");
                }
                nextDurableRowMetaSlot = slot - 1;
                try {
                    TableAlterHistory.DeferredRowAddAttempt attempt = history
                            .addDeferredRowIfPossible(session, getId(), slot, rowKey, version);
                    if (attempt.isCompleted()) {
                        break;
                    }
                    if (attempt.isInFlight() || attempt.needsRetry()) {
                        // The history row is currently locked or the insert is
                        // still in flight asynchronously: defer completion
                        // until after row-meta monitors are released (never
                        // pump the scheduler while holding them, and never
                        // re-submit the same key while an insert is in flight).
                        queuePendingDeferredRowAdd(session, getId(), slot, rowKey, version, this,
                                attempt);
                        break;
                    }
                    queuePendingDeferredRowAdd(session, getId(), slot, rowKey, version, this,
                            attempt);
                    break;
                } catch (DbException e) {
                    // A slot left behind by a concurrent/rolled-back cleanup
                    // must not be reused; advance to the next free slot
                    // instead of silently losing the evidence row.
                    if (isDuplicateKeyError(e) && ++attempts < 1024) {
                        continue;
                    }
                    throw e;
                }
            }
            if (oldEntry != null) {
                if (!history.removeDeferredRowIfPossible(session, getId(), oldEntry.slot)) {
                    deferredRemoval[0] = true;
                }
            }
            TableAlterHistory.DeferredRowMeta entry = new TableAlterHistory.DeferredRowMeta(
                    rowKey, slot, version);
            durableRowMetaVersions.put(Long.valueOf(rowKey), entry);
            return entry;
        }
    }

    // Caller must hold rowMetaVersions monitor.
    private void completeRowMetaState(RowMetaVersionTxnState state) {
        if (state.completed) {
            return;
        }
        state.completed = true;
        state.undos.clear();
        if (rowMetaVersionTxns != null
                && rowMetaVersionTxns.get(state.transactionId) == state) {
            rowMetaVersionTxns.remove(state.transactionId);
        }
        try {
            state.transaction.removeSavepointRollbackListener(state.listener);
        } catch (Throwable ignore) {
            // transaction may already be closed
        }
    }

    private void rollbackRowMetaToSideEffectBoundary(RowMetaVersionTxnState state,
            long sideEffectBoundary) {
        ArrayList<RowMetaVersionUndo> restore = null;
        synchronized (rowMetaVersions) {
            if (state.completed) {
                return;
            }
            int i = state.undos.size() - 1;
            while (i >= 0 && state.undos.get(i).sequence > sideEffectBoundary) {
                RowMetaVersionUndo undo = state.undos.remove(i);
                if (restore == null) {
                    restore = new ArrayList<>();
                }
                restore.add(undo);
                i--;
            }
            if (state.undos.isEmpty()) {
                completeRowMetaState(state);
            }
        }
        if (restore != null) {
            for (int i = 0; i < restore.size(); i++) {
                restoreRowMetaUndo(restore.get(i));
            }
        }
    }

    private void setRowMetaVersionDirect(long rowKey, Integer version) {
        if (version == null) {
            rowMetaVersions.remove(rowKey);
        } else {
            rowMetaVersions.put(rowKey, version);
        }
    }

    private void disarmRowMetaVersionUndos(long rowKey) {
        synchronized (rowMetaVersions) {
            if (rowMetaVersionTxns == null) {
                return;
            }
            for (RowMetaVersionTxnState state : rowMetaVersionTxns.values()) {
                if (state.completed) {
                    continue;
                }
                for (int i = 0; i < state.undos.size(); i++) {
                    RowMetaVersionUndo undo = state.undos.get(i);
                    if (undo.rowKey == rowKey) {
                        undo.disarmed = true;
                    }
                }
            }
        }
    }

    private void scheduleCommittedDeferredRowCleanup(RowMetaVersionTxnState state) {
        if (state == null || state.undos.isEmpty()) {
            return;
        }
        Database db = database;
        if (db == null) {
            return;
        }
        TableAlterHistory history = db.getTableAlterHistory();
        if (history == null || !history.isReady() || history.isHistoryTable(this)) {
            return;
        }
        int tableId = getId();
        for (int i = 0; i < state.undos.size(); i++) {
            RowMetaVersionUndo undo = state.undos.get(i);
            if (undo.deferredOldSlot != Integer.MIN_VALUE) {
                history.scheduleDeferredRowRemoval(db, tableId, undo.deferredOldSlot,
                        undo.rowKey);
            }
        }
    }

    private void finishRowMetaVersionLock(RowMetaVersionTxnState state, int undoIndex,
            boolean succeeded) {
        ArrayList<RowMetaVersionUndo> restore = null;
        synchronized (rowMetaVersions) {
            if (state.completed) {
                return;
            }
            if (succeeded) {
                scheduleCommittedDeferredRowCleanup(state);
                completeRowMetaState(state);
                return;
            }
            // Roll back in LIFO order up to this lock's first undo entry. A
            // lock created later in the same statement/transaction sees an
            // already truncated list and does nothing; older locks keep their
            // own undo entries until their own rollback/commit handles them.
            if (undoIndex < state.undos.size()) {
                restore = new ArrayList<>(state.undos.size() - undoIndex);
                for (int i = state.undos.size() - 1; i >= undoIndex; i--) {
                    restore.add(state.undos.remove(i));
                }
            }
            if (state.undos.isEmpty()) {
                completeRowMetaState(state);
            }
        }
        if (restore != null) {
            for (int i = 0; i < restore.size(); i++) {
                restoreRowMetaUndo(restore.get(i));
            }
        }
    }

    protected static int getExplicitRowMetaVersion(Row row) {
        if (row == null) {
            return -1;
        }
        Lock lock = row.getLock();
        if (lock instanceof RowPageLock) {
            return ((RowPageLock) lock).getRowMetaVersion();
        }
        return -1;
    }

    /**
     * Resolve the physical layout version of a row for lazy ALTER history
     * replay. Row locks carry the per-row version of an uncommitted
     * insert/update; a RowPageLock remembers the version assigned when the row
     * was lazily materialized; plain page locks fall back to the page
     * reference metadata. When a row's lock still points at a stale page from
     * before a split, its own stale reference version is used so old-layout
     * rows are still converted, while explicitly tracked rows keep their
     * recorded version.
     */
    protected static int resolveRowMetaVersionForAlter(Row row, IPageReference actualRef,
            int pageMetaVersion) {
        if (row == null) {
            return pageMetaVersion;
        }
        Lock lock = row.getLock();
        if (lock == null) {
            return pageMetaVersion;
        }
        if (!lock.isPageLock()) {
            try {
                return lock.getMetaVersion();
            } catch (RuntimeException e) {
                return pageMetaVersion;
            }
        }
        int explicit = getExplicitRowMetaVersion(row);
        if (explicit >= 0) {
            return explicit;
        }
        PageListener listener = getLockPageListener(row);
        IPageReference ref = listener != null ? listener.getPageReference() : null;
        if (ref != null && ref != actualRef) {
            try {
                return ref.getMetaVersion();
            } catch (RuntimeException e) {
                // fall through to actual leaf metadata
            }
        }
        if (ref != null) {
            try {
                return ref.getMetaVersion();
            } catch (RuntimeException e) {
                // fall through
            }
        }
        if (actualRef != null) {
            try {
                return actualRef.getMetaVersion();
            } catch (RuntimeException e) {
                // fall through
            }
        }
        try {
            return row.getMetaVersion();
        } catch (RuntimeException e) {
            return pageMetaVersion;
        }
    }

    /**
     * Resolve the physical layout version of a row for validation after
     * relocating it to its actual leaf page. This avoids replaying already
     * applied alter-history records when the row's lock still points at a
     * split predecessor page whose metaVersion was reset.
     */
    protected static int resolveRowMetaVersionForValidation(Row row, Row actualRow,
            IPageReference actualRef) {
        Row target = actualRow != null ? actualRow : row;
        if (target == null) {
            return 0;
        }
        Lock lock = target.getLock();
        if (lock != null && !lock.isPageLock()) {
            try {
                return lock.getMetaVersion();
            } catch (RuntimeException e) {
                // fall through
            }
        }
        int explicit = getExplicitRowMetaVersion(target);
        if (explicit < 0 && row != target) {
            explicit = getExplicitRowMetaVersion(row);
        }
        if (explicit >= 0) {
            return explicit;
        }
        if (actualRef != null) {
            try {
                return actualRef.getMetaVersion();
            } catch (RuntimeException e) {
                // fall through
            }
        }
        PageListener listener = getLockPageListener(target);
        if (listener != null && listener.getPageReference() != null) {
            try {
                return listener.getPageReference().getMetaVersion();
            } catch (RuntimeException e) {
                // fall through
            }
        }
        try {
            return target.getMetaVersion();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    protected static Row relocateRow(Row row) {
        if (row == null) {
            return null;
        }
        Lockable moved = relocateLockable(row);
        if (moved instanceof Row) {
            Row movedRow = (Row) moved;
            if (movedRow.getColumns() != null || row.getColumns() == null) {
                return movedRow;
            }
        }
        return row;
    }

    protected static IPageReference getActualLeafReference(Row row) {
        if (row == null) {
            return null;
        }
        Row actual = relocateRow(row);
        IPageReference ref = getActualPageReference(actual);
        if (ref == null && actual != row) {
            ref = getActualPageReference(row);
        }
        if (ref == null) {
            PageListener listener = getLockPageListener(actual);
            if (listener == null && actual != row) {
                listener = getLockPageListener(row);
            }
            if (listener != null) {
                ref = listener.getPageReference();
            }
        }
        return ref;
    }

    protected static void ensurePerRowPageLock(Row row) {
        if (row == null) {
            return;
        }
        Lock lock = row.getLock();
        if (lock == null || !lock.isPageLock() || lock instanceof RowPageLock) {
            return;
        }
        PageListener listener = lock.getPageListener();
        if (listener == null) {
            return;
        }
        RowPageLock newLock = new RowPageLock(listener);
        // Preserve the page reference's physical layout version as explicit
        // per-row evidence before later relocation can swap the page listener.
        IPageReference ref = listener.getPageReference();
        if (ref != null) {
            try {
                int metaVersion = ref.getMetaVersion();
                if (metaVersion > 0) {
                    newLock.setRowMetaVersion(metaVersion);
                }
            } catch (RuntimeException e) {
                // ignore; page metadata may be unavailable during relocation
            }
        }
        row.compareAndSetLock(lock, newLock);
    }

    private static void preserveRowMetaVersionEvidence(Row source, Row target, int evidence) {
        if (source == null || target == null || source == target) {
            return;
        }
        if (evidence < 0) {
            evidence = getExplicitRowMetaVersion(source);
        }
        if (evidence <= 0) {
            PageListener listener = getLockPageListener(source);
            IPageReference ref = listener != null ? listener.getPageReference() : null;
            if (ref != null) {
                try {
                    evidence = ref.getMetaVersion();
                } catch (RuntimeException e) {
                    evidence = -1;
                }
            }
        }
        if (evidence <= 0) {
            return;
        }
        ensurePerRowPageLock(target);
        Lock targetLock = target.getLock();
        if (targetLock instanceof RowPageLock) {
            RowPageLock pageLock = (RowPageLock) targetLock;
            if (pageLock.getRowMetaVersion() < evidence) {
                pageLock.setRowMetaVersion(evidence);
            }
        } else if (targetLock != null && !targetLock.isPageLock()) {
            try {
                if (targetLock.getMetaVersion() < evidence) {
                    targetLock.setMetaVersion(evidence);
                }
            } catch (RuntimeException e) {
                // best effort; keep the existing lock evidence
            }
        }
    }

    private static final PageListener FORCE_RELOCATE_LISTENER = new PageListener(null);

    protected static Lockable relocateLockable(Lockable lockable) {
        if (lockable == null) {
            return null;
        }
        if (lockable instanceof Row) {
            Row row = (Row) lockable;
            int evidence = getExplicitRowMetaVersion(row);
            ensurePerRowPageLock(row);
            if (evidence < 0) {
                evidence = getExplicitRowMetaVersion(row);
            }
            PageListener listener = getLockPageListener(row);
            IPageReference ref = listener != null ? listener.getPageReference() : null;
            if (ref != null) {
                try {
                    // Force the page reference to resolve the key through the
                    // BTree root and bind this row's lock to the real leaf.
                    Lockable moved = ref.markDirtyPage(row, FORCE_RELOCATE_LISTENER);
                    if (moved != null) {
                        if (moved instanceof Row && moved != row) {
                            preserveRowMetaVersionEvidence(row, (Row) moved, evidence);
                        }
                        return moved;
                    }
                } catch (RuntimeException e) {
                    // fall back to the current lock page
                }
            }
            return row;
        }
        for (int i = 0; i < 4; i++) {
            PageListener listener = getLockPageListener(lockable);
            if (listener == null || listener.getPageReference() == null) {
                break;
            }
            IPageReference oldRef = listener.getPageReference();
            Lockable moved;
            try {
                moved = oldRef.markDirtyPage(lockable, listener);
            } catch (RuntimeException e) {
                break;
            }
            if (moved == null) {
                break;
            }
            lockable = moved;
            PageListener movedListener = getLockPageListener(lockable);
            if (movedListener == null || movedListener.getPageReference() == null
                    || movedListener.getPageReference() == oldRef) {
                break;
            }
        }
        return lockable;
    }

    protected static IPageReference resolveActualPageReference(Object key,
            IPageReference candidate) {
        if (key instanceof Row) {
            IPageReference actual = getActualPageReference((Row) key);
            if (actual != null) {
                return actual;
            }
        }
        IPageReference ref = candidate;
        for (int i = 0; i < 4 && ref != null; i++) {
            PageListener listener = ref.getPageListener();
            if (listener == null) {
                break;
            }
            Lockable moved;
            try {
                moved = ref.markDirtyPage(key, listener);
            } catch (RuntimeException e) {
                break;
            }
            if (moved == null) {
                break;
            }
            PageListener movedListener = getLockPageListener(moved);
            if (movedListener == null || movedListener.getPageReference() == null
                    || movedListener.getPageReference() == ref) {
                break;
            }
            ref = movedListener.getPageReference();
        }
        return ref;
    }

    protected static IPageReference getActualPageReference(Lockable lockable) {
        Lockable actual = relocateLockable(lockable);
        if (actual == null) {
            return null;
        }
        PageListener listener = getLockPageListener(actual);
        return listener == null ? null : listener.getPageReference();
    }

    protected static void setLockablePageMetaVersion(Lockable lockable, IPageReference actualRef,
            int rowMetaVersion, int pageMetaVersion) {
        if (lockable == null) {
            return;
        }
        Lock lock = lockable.getLock();
        if (lock != null) {
            if (actualRef != null) {
                lock.setPageListener(actualRef.getPageListener());
            }
            if (!lock.isPageLock()) {
                lock.setMetaVersion(rowMetaVersion);
            } else if (lock instanceof RowPageLock && rowMetaVersion >= 0) {
                ((RowPageLock) lock).setRowMetaVersion(rowMetaVersion);
            }
        }
        if (actualRef != null) {
            actualRef.setMetaVersion(pageMetaVersion);
            try {
                actualRef.markDirtyPage(lockable, actualRef.getPageListener());
            } catch (RuntimeException e) {
                // best effort; page may have been GCed concurrently
            }
        } else if (lock != null && lock.isPageLock()) {
            PageListener listener = lock.getPageListener();
            if (listener != null && listener.getPageReference() != null) {
                listener.getPageReference().setMetaVersion(pageMetaVersion);
            }
        }
    }

    /**
     * Update a row's per-row lock layout evidence without advancing the page
     * metaVersion. Used when a page still contains old-layout rows (for
     * example rows locked by another active transaction) and therefore must
     * not be durably marked as fully converted to the target layout.
     */
    protected static void setLockableRowMetaVersionOnly(Lockable lockable,
            IPageReference actualRef, int rowMetaVersion) {
        if (lockable == null) {
            return;
        }
        Lock lock = lockable.getLock();
        if (lock != null) {
            if (actualRef != null) {
                lock.setPageListener(actualRef.getPageListener());
            }
            if (!lock.isPageLock()) {
                lock.setMetaVersion(rowMetaVersion);
            } else if (lock instanceof RowPageLock && rowMetaVersion >= 0) {
                ((RowPageLock) lock).setRowMetaVersion(rowMetaVersion);
            }
        }
    }

    protected void restoreRowMetaVersion(Row row, int metaVersion) {
        restoreRowMetaVersion(row, metaVersion, metaVersion);
    }

    private void restoreRowMetaVersion(Row row, RowSnapshot snapshot) {
        int pageVersion = snapshot.pageMetaVersion >= 0 ? snapshot.pageMetaVersion
                : snapshot.metaVersion;
        restoreRowMetaVersion(row, snapshot.metaVersion, pageVersion);
    }

    private void restoreRowMetaVersion(Row row, int rowMetaVersion, int pageMetaVersion) {
        if (row == null || row.getLock() == null) {
            return;
        }
        Lockable actual = relocateLockable(row);
        if (actual == null) {
            actual = row;
        }
        IPageReference ref = getActualPageReference(actual);
        if (ref == null) {
            PageListener listener = getLockPageListener(actual);
            if (listener != null) {
                ref = listener.getPageReference();
            }
        }
        setLockablePageMetaVersion(actual, ref, rowMetaVersion, pageMetaVersion);
        if (actual != row) {
            setLockablePageMetaVersion(row, ref, rowMetaVersion, pageMetaVersion);
        }
        recordRowMetaVersion(row.getKey(), rowMetaVersion);
    }

    /**
     * Return the row values converted to the table layout at targetVersion
     * without mutating the stored row or evaluating defaults/sequences.
     * Subclasses with lazy alter-history support override this.
     */
    public Value[] getRowValuesForValidation(ServerSession session, Row row, int targetVersion) {
        return getRowValuesForValidation(session, row, targetVersion,
                new Column.AlterValidationContext(session));
    }

    public Value[] getRowValuesForValidation(ServerSession session, Row row, int targetVersion,
            Column.AlterValidationContext context) {
        Value[] values = row.getColumns();
        return values == null ? null : values.clone();
    }

    /**
     * Variant used by online index builds. The returned array must be aligned
     * to the table layout at targetVersion even when an ADD COLUMN validation
     * is deferred for side-effecting defaults/computed columns: deferred slots
     * are filled with ValueNull placeholders and reported in deferredColumns so
     * the builder can decide whether only unrelated columns are needed or the
     * row must be safely materialized first.
     */
    public Value[] getRowValuesForBuild(ServerSession session, Row row, int targetVersion,
            Column.AlterValidationContext context, BitSet deferredColumns) {
        Value[] values = row.getColumns();
        return values == null ? null : values.clone();
    }

    /**
     * Try to materialize an old-layout row to the current table layout for an
     * online index build. Must not touch rows owned by another active
     * transaction. Returns true when the physical row changed and the caller
     * should re-read it.
     */
    public boolean materializeRowForBuild(ServerSession session, long rowKey) {
        return false;
    }

    /**
     * Reconstruct the column identities of a physical row layout at
     * rowMetaVersion by walking the table alter history backwards from the
     * current (targetVersion) column layout. Columns dropped by a later history
     * record get an unknown placeholder identity; surviving columns keep their
     * stable identities so snapshots can be mapped across stacked DDL changes.
     */
    private long[] resolveSnapshotColumnIdentities(ServerSession session, int rowMetaVersion,
            int targetVersion, int valueCount) {
        Column[] currentColumns = columns;
        if (currentColumns == null) {
            throw snapshotIdentityError("table has no columns");
        }
        long[] identities = new long[currentColumns.length];
        for (int i = 0; i < identities.length; i++) {
            identities[i] = currentColumns[i].getIdentity();
        }
        if (rowMetaVersion >= targetVersion) {
            if (identities.length != valueCount) {
                throw snapshotIdentityError("columns=" + valueCount + ", targetColumns="
                        + identities.length + ", versions=" + rowMetaVersion + ".." + targetVersion);
            }
            return identities;
        }
        if (rowMetaVersion < 0) {
            rowMetaVersion = 0;
        }
        ArrayList<TableAlterHistoryRecord> records = getAlterHistoryRecords(session,
                rowMetaVersion + 1, targetVersion);
        if (records.size() != targetVersion - rowMetaVersion) {
            throw DbException.getInternalError("Incomplete table alter history for table "
                    + getName() + " (id=" + getId() + "): versions " + (rowMetaVersion + 1) + ".."
                    + targetVersion + " expected " + (targetVersion - rowMetaVersion)
                    + " records but found " + records.size());
        }
        ArrayList<Long> layout = new ArrayList<>(identities.length);
        for (long identity : identities) {
            layout.add(Long.valueOf(identity));
        }
        long unknown = Long.MIN_VALUE;
        for (int i = records.size() - 1; i >= 0; i--) {
            TableAlterHistoryRecord record = records.get(i);
            if (record.isAddColumn()) {
                int position = record.getAddColumnPosition();
                int count = record.getAddColumnCount();
                if (position < 0 || count < 0 || position + count > layout.size()) {
                    throw snapshotIdentityError("invalid ADD COLUMN history position=" + position
                            + ", count=" + count + ", layoutSize=" + layout.size());
                }
                for (int j = 0; j < count; j++) {
                    layout.remove(position);
                }
            } else if (record.isDropColumn()) {
                int position = record.getDropColumnPosition();
                if (position < 0 || position > layout.size()) {
                    throw snapshotIdentityError("invalid DROP COLUMN history position=" + position
                            + ", layoutSize=" + layout.size());
                }
                layout.add(position, Long.valueOf(unknown));
            } else if (!record.isChangeType()) {
                throw snapshotIdentityError("unsupported alter history record at version "
                        + (rowMetaVersion + 1 + i));
            }
        }
        if (layout.size() != valueCount) {
            throw snapshotIdentityError("layoutSize=" + layout.size() + ", columns=" + valueCount
                    + ", versions=" + rowMetaVersion + ".." + targetVersion);
        }
        long[] result = new long[layout.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = layout.get(i).longValue();
        }
        return result;
    }

    private RuntimeException snapshotIdentityError(String detail) {
        return DbException.getInternalError("Unable to resolve snapshot column identities for table "
                + getName() + " (id=" + getId() + "): " + detail);
    }

    /**
     * Hook used by snapshotRows to infer a pending row layout version when all
     * explicit/page evidence is missing. StandardTable overrides this with the
     * full history/type inference implementation.
     */
    protected int inferRowMetaVersionForSnapshot(ServerSession session, Value[] values,
            int minVersion, int targetVersion, int targetColumnCount) {
        return minVersion;
    }

    /**
     * Verify a row whose page/lock evidence already claims the target layout
     * (or a newer one) against its actual values. StandardTable overrides this
     * to force history inference when the physical row shape/type does not
     * match the claimed layout (for example after a stale page metaVersion).
     */
    protected int verifyRowLayoutVersionForSnapshot(ServerSession session, Value[] values,
            int metaVersion, int targetVersion, int targetColumnCount) {
        return metaVersion;
    }

    /**
     * Snapshot physical row values and page metadata versions before an ALTER
     * TABLE that may lazily rewrite rows, so an immediate statement failure can
     * restore the exact pre-statement state. Explicit transaction rollback must
     * not blindly restore these snapshots after transaction undo; it uses the
     * layout-aware restore methods below instead.
     */
    public ArrayList<RowSnapshot> snapshotRows(ServerSession session) {
        ArrayList<RowSnapshot> snapshots = new ArrayList<>();
        Index scan = getScanIndex(session);
        if (scan == null) {
            return snapshots;
        }
        int savedVersion = getVersion();
        Column[] targetColumns = getColumns();
        int targetColumnCount = targetColumns == null ? 0 : targetColumns.length;
        ArrayList<Long> evidenceKeys = null;
        ArrayList<Integer> evidenceVersions = null;
        lockLayoutRead();
        beginAlterSuppression();
        try {
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                Value[] cols = row.getColumns();
                if (cols == null) {
                    continue;
                }
                int metaVersion = 0;
                int pageVersion = -1;
                if (row.getLock() != null) {
                    boolean snapshotCopy = isActiveOtherTransactionSnapshotCopy(row, session);
                    Row actualRow = row;
                    IPageReference ref = null;
                    if (!snapshotCopy) {
                        try {
                            actualRow = relocateRow(row);
                        } catch (RuntimeException e) {
                            // Do not silently downgrade to 0: evidence resolution and
                            // inference below must decide or fail loudly.
                            actualRow = row;
                        }
                        try {
                            ref = getActualLeafReference(actualRow);
                        } catch (RuntimeException e) {
                            ref = null;
                        }
                        if (ref == null) {
                            PageListener listener = getLockPageListener(actualRow);
                            if (listener != null) {
                                ref = listener.getPageReference();
                            }
                        }
                    }
                    if (snapshotCopy) {
                        // Another active transaction's uncommitted row: snapshot
                        // its committed visible copy and the lock's layout version,
                        // never the live physical row behind the lock.
                        int recordedMeta = getRecordedRowMetaVersion(row.getKey());
                        boolean evidenceKnown = false;
                        if (recordedMeta >= 0 && recordedMeta <= savedVersion) {
                            metaVersion = recordedMeta;
                            evidenceKnown = true;
                        }
                        if (!evidenceKnown) {
                            try {
                                metaVersion = row.getLock().getMetaVersion();
                            } catch (RuntimeException e) {
                                metaVersion = 0;
                            }
                        }
                        if (metaVersion >= savedVersion) {
                            // The row lock's metaVersion can be advanced by
                            // other DDL/row operations while the visible copy
                            // still carries an older physical layout; verify
                            // the actual values instead of blindly trusting it.
                            int verified = verifyRowLayoutVersionForSnapshot(session, cols,
                                    metaVersion, savedVersion, targetColumnCount);
                            if (verified != metaVersion) {
                                metaVersion = verified;
                            }
                        } else {
                            metaVersion = inferRowMetaVersionForSnapshot(session, cols,
                                    metaVersion, savedVersion, targetColumnCount);
                        }
                        pageVersion = metaVersion;
                    } else {
                        metaVersion = resolveRowMetaVersionForValidation(row, actualRow, ref);
                        int recordedMeta = getRecordedRowMetaVersion(row.getKey());
                        boolean evidenceKnown = false;
                        if (recordedMeta >= 0 && recordedMeta <= savedVersion) {
                            metaVersion = recordedMeta;
                            evidenceKnown = true;
                        }
                        if (ref != null) {
                            try {
                                pageVersion = ref.getMetaVersion();
                            } catch (RuntimeException e) {
                                pageVersion = -1;
                            }
                        }
                        boolean pageLocked = actualRow.getLock() != null
                                && actualRow.getLock().isPageLock();
                        if (!evidenceKnown && metaVersion < savedVersion && pageLocked
                                && getExplicitRowMetaVersion(actualRow) < 0
                                && (actualRow == row || getExplicitRowMetaVersion(row) < 0)) {
                            metaVersion = inferRowMetaVersionForSnapshot(session, cols,
                                    metaVersion, savedVersion, targetColumnCount);
                        } else if (!evidenceKnown && metaVersion >= savedVersion) {
                            int verified = verifyRowLayoutVersionForSnapshot(session, cols,
                                    metaVersion, savedVersion, targetColumnCount);
                            if (verified != metaVersion) {
                                metaVersion = verified;
                            }
                        }
                    }
                }
                if (pageVersion < 0) {
                    pageVersion = metaVersion;
                } else if (pageVersion < metaVersion) {
                    pageVersion = metaVersion;
                }
                long[] columnIdentities = resolveSnapshotColumnIdentities(session, metaVersion,
                        savedVersion, cols.length);
                snapshots.add(new RowSnapshot(row.getKey(), cols.clone(), metaVersion,
                        pageVersion, columnIdentities));
                // Pin the observed physical layout version (including version
                // 0) as evidence for later inference after a stacked DDL or
                // evidence-loss scenario. Batch all updates into a single
                // transaction side-effect undo record instead of one
                // RowMetaVersionLock per row, and only record rows whose
                // evidence actually changes.
                boolean snapshotCopy = isActiveOtherTransactionSnapshotCopy(row, session);
                boolean needsDurablePin = !snapshotCopy && metaVersion < savedVersion
                        && !hasDurableRowMetaAt(row.getKey(), metaVersion);
                if (!snapshotCopy && session != null && session.peekTransaction() != null
                        && (getRecordedRowMetaVersion(row.getKey()) != metaVersion
                                || needsDurablePin)) {
                    if (evidenceKeys == null) {
                        evidenceKeys = new ArrayList<>();
                        evidenceVersions = new ArrayList<>();
                    }
                    evidenceKeys.add(Long.valueOf(row.getKey()));
                    evidenceVersions.add(Integer.valueOf(metaVersion));
                }
            }
            if (evidenceKeys != null && !evidenceKeys.isEmpty()) {
                int count = evidenceKeys.size();
                long[] keys = new long[count];
                Integer[] versions = new Integer[count];
                for (int i = 0; i < count; i++) {
                    keys[i] = evidenceKeys.get(i).longValue();
                    versions[i] = evidenceVersions.get(i);
                }
                // Pin lagging physical layouts durably so a later restart or
                // LRU eviction cannot lose the row's exact layout version.
                mutateRowMetaVersions(session, keys, versions, false, savedVersion);
            }
        } finally {
            endAlterSuppression();
            unlockLayoutRead();
        }
        return snapshots;
    }

    public void restoreRows(ServerSession session, ArrayList<RowSnapshot> snapshots) {
        restoreRowsFromSnapshots(session, snapshots);
    }

    private boolean isOwnerActiveOtherTransaction(Transaction owner, ServerSession session) {
        // A transaction that has published its commit timestamp but has not
        // finalized yet (or is still rolling back its failed publish) still
        // owns its row locks and may be mutating index state. Treat it as
        // active until it is fully closed.
        if (owner == null || owner.isClosed()) {
            return false;
        }
        Transaction current = session == null ? null : session.peekTransaction();
        if (isSameTransactionChain(owner, current) || isSameTransactionChain(current, owner)) {
            return false;
        }
        return true;
    }

    private void checkRestoreAllowed(ServerSession session, String operation) {
        if (hasActiveWriteTransaction(session)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "table " + getName() + " (" + operation + ")",
                    "another transaction has uncommitted changes during layout restore on table "
                            + getName());
        }
    }

    /**
     * Whether the row is a visible snapshot copy returned to this transaction
     * for another active transaction's uncommitted change (the lock's live
     * lockable is the physical row behind the copy).
     */
    protected static boolean isCommittedSnapshotCopy(Row row) {
        if (row == null) {
            return false;
        }
        Lock lock = row.getLock();
        if (lock == null || lock.isPageLock()) {
            return false;
        }
        Lockable live = lock.getLockable();
        return live != null && live != row;
    }

    /**
     * Whether the row is a visible snapshot copy for another *active*
     * transaction's uncommitted change. A copy left behind by the current
     * transaction that has already been rolled back/closed is not an active
     * writer and must be relocated to its physical row for rollback restore.
     */
    protected boolean isActiveOtherTransactionSnapshotCopy(Row row, ServerSession session) {
        if (!isCommittedSnapshotCopy(row)) {
            return false;
        }
        Lock lock = row.getLock();
        Transaction owner = lock == null ? null : lock.getTransaction();
        if (owner == null || owner.isClosed()) {
            return false;
        }
        Transaction current = session == null ? null : session.peekTransaction();
        if (isSameTransactionChain(owner, current) || isSameTransactionChain(current, owner)) {
            return false;
        }
        return true;
    }

    /**
     * Whether an active other transaction's row has already been materialized
     * or updated under the new CHANGE TYPE layout. Restoring the old layout
     * while such a row is uncommitted is not safe and must stay retryable.
     */
    private boolean isActiveRowOnNewLayout(Row row, Column[] oldColumns, Column[] newColumns,
            int changedPosition, int newVersion) {
        Lock lock = row == null ? null : row.getLock();
        if (lock == null || lock.isPageLock()) {
            return false;
        }
        if (lock.getMetaVersion() >= newVersion) {
            return true;
        }
        Lockable live = lock.getLockable();
        if (live instanceof Row) {
            Value[] liveColumns = ((Row) live).getColumns();
            if (liveColumns != null && changedPosition < liveColumns.length
                    && oldColumns[changedPosition].getType() != newColumns[changedPosition]
                            .getType()) {
                Value v = liveColumns[changedPosition];
                if (v != null && v != ValueNull.INSTANCE
                        && v.getType() != oldColumns[changedPosition].getType()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Rows visible to the current transaction, including committed base rows
     * hidden by another active transaction's uncommitted update/delete (as
     * snapshot copies carrying the committed base columns). Used by CHANGE
     * TYPE rollback so rekey plans never consume another transaction's
     * uncommitted new value.
     */
    private ArrayList<Row> getVisibleRowsForChangeTypeRollback(ServerSession session) {
        ArrayList<Row> rows = new ArrayList<>();
        Index scan = getScanIndex(session);
        if (scan == null) {
            return rows;
        }
        if (session == null || session.peekTransaction() == null) {
            // Rollback/cleanup actions run after the user transaction is already
            // closed; never call getTransactionMap(session) here because it would
            // lazily create and leak a new transaction. Use the raw physical rows.
            return getPhysicalRows(session, -1);
        }
        if (scan instanceof StandardPrimaryIndex) {
            TransactionMap<Row, Row> map = ((StandardPrimaryIndex) scan)
                    .getTransactionMap(session);
            TransactionMapCursor<Row, Row> cursor = map.cursor();
            while (cursor.next()) {
                Row row = cursor.getValue();
                if (row != null && row.getColumns() != null) {
                    rows.add(row);
                }
            }
        } else {
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row != null && row.getColumns() != null) {
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private boolean hasStandardSecondaryIndex(ArrayList<Index> indexes) {
        if (indexes == null) {
            return false;
        }
        for (int i = 0; i < indexes.size(); i++) {
            if (indexes.get(i) instanceof StandardSecondaryIndex) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRekeyDroppedRow(ArrayList<Index> indexes, long rowKey,
            int rollbackTargetVersion) {
        if (indexes == null) {
            return false;
        }
        for (int i = 0; i < indexes.size(); i++) {
            Index index = indexes.get(i);
            if (index instanceof HashIndex) {
                Integer sourceVersion = ((HashIndex<?>) index)
                        .getRekeyDroppedSourceLayoutVersion(rowKey);
                if (sourceVersion != null
                        && sourceVersion.intValue() < rollbackTargetVersion) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isRowLockedByTransaction(Row row, long transactionId) {
        if (row == null || transactionId < 0) {
            return false;
        }
        Lock lock = row.getLock();
        if (lock == null) {
            return false;
        }
        com.lealone.transaction.Transaction t = lock.getTransaction();
        return t != null && t.getTransactionId() == transactionId;
    }

    public boolean hasStandardIndexForChangeType(Column[] oldColumns, Column[] newColumns,
            int changedPosition) {
        if (oldColumns == null || newColumns == null || changedPosition < 0
                || changedPosition >= oldColumns.length
                || changedPosition >= newColumns.length) {
            return false;
        }
        return hasStandardSecondaryIndex(
                findChangeTypeAffectedIndexes(oldColumns, newColumns, changedPosition));
    }

    private ArrayList<Row> getPhysicalRows(ServerSession session, long transactionId) {
        return getPhysicalRows(session, transactionId, false);
    }

    private ArrayList<Row> getPhysicalRows(ServerSession session, long transactionId,
            boolean includeTombstones) {
        ArrayList<Row> rows = new ArrayList<>();
        Index scan = getScanIndex(session);
        if (scan == null) {
            return rows;
        }
        if (scan instanceof StandardPrimaryIndex) {
            StorageMap<?, ?> raw = ((StandardPrimaryIndex) scan).getDataMap().getRawMap();
            StorageMapCursor<?, ?> cursor = raw.cursor();
            while (cursor.next()) {
                Object v = cursor.getValue();
                if (!(v instanceof Row)) {
                    continue;
                }
                Row row = (Row) v;
                if (row.getColumns() == null && !includeTombstones) {
                    continue;
                }
                Lock lock = row.getLock();
                Transaction owner = lock != null ? lock.getTransaction() : null;
                if (isOwnerActiveOtherTransaction(owner, session)
                        && !(includeTombstones && isRowLockedByTransaction(row, transactionId))) {
                    // Never silently skip rows owned by another active
                    // transaction while restoring a layout: rebuilding
                    // schema/indexes from an incomplete row set corrupts the
                    // table. Fail atomically instead so the caller can mark
                    // the layout unavailable.
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + getName(),
                            "another transaction has uncommitted changes on table " + getName());
                }
                rows.add(row);
            }
        } else {
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row r = cursor.get();
                if (r != null && (includeTombstones || r.getColumns() != null)) {
                    rows.add(r);
                }
            }
        }
        return rows;
    }

    private static long currentTransactionId(ServerSession session) {
        try {
            Transaction t = session == null ? null : session.peekTransaction();
            return t == null ? -1 : t.getTransactionId();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    public void restoreRowsFromSnapshots(ServerSession session,
            ArrayList<RowSnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return;
        }
        checkRestoreAllowed(session, "snapshot restore");
        HashMap<Long, RowSnapshot> byKey = snapshotMap(snapshots);
        Index scan = getScanIndex(session);
        if (scan == null) {
            return;
        }
        long tid = currentTransactionId(session);
        Column[] currentColumns = columns;
        int currentVersion = getVersion();
        beginAlterSuppression();
        try {
            for (Row row : getPhysicalRows(session, tid)) {
                RowSnapshot snapshot = byKey.get(row.getKey());
                if (snapshot == null) {
                    continue;
                }
                Value[] current = row.getColumns();
                Value[] restored = snapshot.columns.clone();
                // Preserve columns that were modified concurrently after the
                // snapshot (by stable column identity) instead of overwriting
                // them with stale snapshot values. Only map current array
                // positions through currentColumns when the row is physically
                // in the target layout: a mixed-layout (still old physical
                // length) row read with new column positions would copy one
                // column's value into another column's slot.
                int physicalVersion = resolvePhysicalRowMetaVersion(session, row);
                boolean atTargetLayout = current != null && currentColumns != null
                        && current.length == currentColumns.length
                        && physicalVersion >= currentVersion;
                if (atTargetLayout && snapshot.columnIdentities != null
                        && snapshot.columnIdentities.length == snapshot.columns.length) {
                    for (int j = 0; j < snapshot.columnIdentities.length; j++) {
                        long identity = snapshot.columnIdentities[j];
                        if (identity == 0) {
                            continue;
                        }
                        int currentPos = -1;
                        for (int k = 0; k < currentColumns.length; k++) {
                            if (currentColumns[k] != null
                                    && currentColumns[k].getIdentity() == identity) {
                                currentPos = k;
                                break;
                            }
                        }
                        if (currentPos >= 0 && currentPos < current.length) {
                            Value cv = current[currentPos];
                            Value sv = snapshot.columns[j];
                            if (!sameValues(new Value[] { cv }, new Value[] { sv })) {
                                restored[j] = cv;
                            }
                        }
                    }
                } else if (current != null && current.length == snapshot.columns.length
                        && physicalVersion == snapshot.metaVersion) {
                    // Row still carries the same physical layout as the
                    // snapshot: positions align and no column may be shifted.
                    for (int j = 0; j < snapshot.columns.length; j++) {
                        Value cv = current[j];
                        Value sv = snapshot.columns[j];
                        if (!sameValues(new Value[] { cv }, new Value[] { sv })) {
                            restored[j] = cv;
                        }
                    }
                }
                if (current == null || !sameValues(current, restored)) {
                    updateSecondaryIndexKeys(session, row.getKey(), current, restored, true, false);
                }
                row.setColumns(restored);
                restoreRowMetaVersion(row, snapshot);
            }
        } finally {
            endAlterSuppression();
        }
    }

    protected int resolvePhysicalRowMetaVersion(ServerSession session, Row row) {
        if (row == null) {
            return 0;
        }
        Row actual = row;
        try {
            actual = relocateRow(row);
        } catch (RuntimeException e) {
            actual = row;
        }
        IPageReference ref = null;
        try {
            ref = getActualLeafReference(actual);
        } catch (RuntimeException e) {
            ref = null;
        }
        if (ref == null) {
            PageListener listener = getLockPageListener(actual);
            if (listener != null) {
                ref = listener.getPageReference();
            }
        }
        int metaVersion = resolveRowMetaVersionForValidation(row, actual, ref);
        int recorded = getRecordedRowMetaVersion(row.getKey());
        if (recorded >= 0 && recorded <= getVersion()) {
            metaVersion = recorded;
        }
        return metaVersion;
    }

    protected static boolean sameValues(Value[] a, Value[] b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            Value va = a[i] == null ? ValueNull.INSTANCE : a[i];
            Value vb = b[i] == null ? ValueNull.INSTANCE : b[i];
            if (va != vb && !va.equals(vb)) {
                return false;
            }
        }
        return true;
    }

    private static final class RowConversion {
        final long rowKey;
        final Value[] newValues;
        final int version;

        RowConversion(long rowKey, Value[] newValues, int version) {
            this.rowKey = rowKey;
            this.newValues = newValues;
            this.version = version;
        }
    }

    private boolean holdsTableLock(ServerSession session) {
        for (Lock lock : session.getLocks()) {
            if (lock == dbObjectLock) {
                return true;
            }
        }
        return false;
    }

    protected void recordRowConversion(ServerSession session, long rowKey, Value[] newValues,
            int version) {
        if (newValues == null || session == null || !holdsTableLock(session)
                || session.getTransaction() == null) {
            return;
        }
        long tid = session.getTransaction().getTransactionId();
        if (rowConversions == null) {
            rowConversions = new HashMap<>();
        }
        ArrayList<RowConversion> list = rowConversions.get(tid);
        if (list == null) {
            list = new ArrayList<>();
            rowConversions.put(tid, list);
        }
        list.add(new RowConversion(rowKey, newValues.clone(), version));
    }

    public void discardRowConversions(ServerSession session, int version) {
        if (session == null) {
            return;
        }
        long tid = currentTransactionId(session);
        if (tid != -1) {
            discardRowConversions(tid, version);
        }
    }

    public void discardRowConversions(long tid, int version) {
        if (rowConversions == null) {
            return;
        }
        ArrayList<RowConversion> list = rowConversions.get(tid);
        if (list == null) {
            return;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            RowConversion conversion = list.get(i);
            if (conversion.version == version) {
                list.remove(i);
                removeRecordedRowMetaVersion(conversion.rowKey, conversion.version);
            }
        }
        if (list.isEmpty()) {
            rowConversions.remove(tid);
        }
    }

    private ArrayList<RowConversion> getRowConversions(long tid, int version) {
        ArrayList<RowConversion> result = new ArrayList<>();
        if (rowConversions == null) {
            return result;
        }
        ArrayList<RowConversion> list = rowConversions.get(tid);
        if (list == null) {
            return result;
        }
        for (RowConversion c : list) {
            if (c.version == version) {
                result.add(c);
            }
        }
        return result;
    }

    private static HashMap<Long, ArrayList<Value[]>> conversionValuesByRow(
            ArrayList<RowConversion> conversions) {
        HashMap<Long, ArrayList<Value[]>> map = new HashMap<>();
        for (RowConversion c : conversions) {
            ArrayList<Value[]> list = map.get(c.rowKey);
            if (list == null) {
                list = new ArrayList<>(1);
                map.put(c.rowKey, list);
            }
            list.add(c.newValues);
        }
        return map;
    }

    private static boolean supportsColumns(Index index, Value[] columns) {
        if (columns == null) {
            return false;
        }
        int[] ids = index.getColumnIds();
        if (ids == null) {
            return true;
        }
        for (int id : ids) {
            if (id < 0 || id >= columns.length) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDuplicateKeyError(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof DbException) {
                int code = ((DbException) cur).getErrorCode();
                if (code == ErrorCode.DUPLICATE_KEY_1) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static void rethrow(Throwable error) {
        if (error instanceof RuntimeException) {
            throw (RuntimeException) error;
        }
        if (error instanceof Error) {
            throw (Error) error;
        }
        throw DbException.convert(error);
    }

    private static boolean indexKeyOwnedByRow(Index index, long rowKey, Value[] columns) {
        return indexKeyOwnedByRow(null, index, rowKey, columns);
    }

    private static boolean indexKeyOwnedByRow(ServerSession session, Index index, long rowKey,
            Value[] columns) {
        if (columns == null) {
            return false;
        }
        if (index instanceof StandardSecondaryIndex) {
            StandardSecondaryIndex si = (StandardSecondaryIndex) index;
            IndexKey key;
            try {
                key = si.convertToKey(new Row(rowKey, columns));
            } catch (RuntimeException e) {
                return false;
            }
            if (key == null) {
                return false;
            }
            @SuppressWarnings("unchecked")
            StorageMap<IndexKey, IndexKey> raw = (StorageMap<IndexKey, IndexKey>) si.getDataMap()
                    .getRawMap();
            IndexKey current = raw.get(key);
            return current != null && current.getKey() == rowKey
                    && current.getLockedValue() != null;
        }
        if (index.getIndexType().isHash()) {
            return NonUniqueHashIndex.hashIndexKeyOwnedByRow(index, session, rowKey, columns);
        }
        return true;
    }

    private static boolean sameSecondaryIndexKey(Index index, long rowKey, Value[] oldColumns,
            Value[] newColumns) {
        if (index instanceof StandardSecondaryIndex) {
            StandardSecondaryIndex si = (StandardSecondaryIndex) index;
            try {
                IndexKey a = si.convertToKey(new Row(rowKey, oldColumns));
                IndexKey b = si.convertToKey(new Row(rowKey, newColumns));
                if (a == null || b == null) {
                    return a == b;
                }
                return si.getDataMap().getKeyType().compare(a, b) == 0;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (index instanceof HashIndex) {
            Value a = ((HashIndex<?>) index).getIndexKeyFromColumns(oldColumns);
            Value b = ((HashIndex<?>) index).getIndexKeyFromColumns(newColumns);
            if (a == null || b == null) {
                return a == b;
            }
            return a.equals(b);
        }
        int[] ids = index.getColumnIds();
        if (ids == null) {
            return false;
        }
        for (int id : ids) {
            if (id < 0 || id >= oldColumns.length || id >= newColumns.length) {
                return false;
            }
            Value a = oldColumns[id];
            Value b = newColumns[id];
            if (a == b) {
                continue;
            }
            boolean an = a == null || a == ValueNull.INSTANCE;
            boolean bn = b == null || b == ValueNull.INSTANCE;
            if (an || bn) {
                if (an != bn) {
                    return false;
                }
                continue;
            }
            if (a.getType() != b.getType() || !a.equals(b)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Apply a secondary index key change through the fast path, with explicit
     * ownership checks and reversion so conversion failures and DDL
     * transaction rollback never leave corrupted or removed foreign keys.
     */
    public void updateSecondaryIndexKeys(ServerSession session, long rowKey,
            Value[] removeColumns, Value[] addColumns, boolean ignoreDuplicateAdd) {
        updateSecondaryIndexKeys(session, rowKey, removeColumns, addColumns, ignoreDuplicateAdd,
                false);
    }

    void updateSecondaryIndexKeys(ServerSession session, long rowKey, Value[] removeColumns,
            Value[] addColumns, boolean ignoreDuplicateAdd, boolean bestEffort) {
        ArrayList<Index> indexes = getIndexesForData();
        if (session == null || removeColumns == null && addColumns == null || indexes == null
                || indexes.size() <= 1) {
            return;
        }
        boolean fastPath = session.isFastPath();
        session.setFastPath(true);
        try {
            int currentColumnCount = getColumns().length;
            // When addColumns does not have the current table layout (for
            // example during DDL rollback row restore before restoreColumns,
            // or when converting rows from an older layout), index column
            // positions cannot be trusted for that array. Layout-only ADD/DROP
            // keeps the indexed value unchanged, so leave the index alone and
            // let restoreColumns/rebind make it read the restored layout.
            boolean addCompatible = addColumns != null
                    && addColumns.length == currentColumnCount;
            boolean removeCompatible = removeColumns != null
                    && removeColumns.length == currentColumnCount;
            boolean[] added = new boolean[indexes.size()];
            boolean[] removed = new boolean[indexes.size()];
            for (int i = 1; i < indexes.size(); i++) {
                Index index = indexes.get(i);
                if (index.getIndexType().isDelegate()) {
                    continue;
                }
                if (!addCompatible) {
                    continue;
                }
                boolean canRemove = removeCompatible && supportsColumns(index, removeColumns);
                boolean canAdd = supportsColumns(index, addColumns);
                if (!canRemove && !canAdd) {
                    continue;
                }
                IndexOperator operator = index.getIndexOperator();
                if (operator != null && operator.hasPendingOperations(session)) {
                    operator.drain(session);
                }
                if (canRemove && canAdd
                        && sameSecondaryIndexKey(index, rowKey, removeColumns, addColumns)) {
                    continue;
                }
                // Ownership/contains checks make hash index conversion
                // updates idempotent (no duplicate row keys and no NPE when
                // removing a missing key) and prevent removing another row's
                // unique hash entry.
                boolean checkOwnership = index instanceof StandardSecondaryIndex
                        || index.getIndexType().isHash();
                boolean needAdd = canAdd
                        && (!checkOwnership
                                || !indexKeyOwnedByRow(session, index, rowKey, addColumns));
                boolean needRemove = canRemove
                        && (!checkOwnership
                                || indexKeyOwnedByRow(session, index, rowKey, removeColumns));
                if (!needAdd && !needRemove) {
                    continue;
                }
                boolean failed = false;
                Throwable failure = null;
                boolean waitOrRetry = false;
                if (needAdd) {
                    final Throwable[] error = new Throwable[1];
                    final int[] waitCode = new int[1];
                    AsyncResultHandler<Integer> handler = ar -> {
                        if (!ar.isSucceeded()) {
                            if (ar.getCause() != null) {
                                error[0] = ar.getCause();
                            }
                        } else {
                            Integer r = ar.getResult();
                            if (r != null && (r.intValue() == Transaction.OPERATION_NEED_WAIT
                                    || r.intValue() == Transaction.OPERATION_NEED_RETRY)) {
                                waitCode[0] = r.intValue();
                            }
                        }
                    };
                    try {
                        index.add(session, new Row(rowKey, addColumns), handler);
                    } catch (RuntimeException e) {
                        error[0] = e;
                    }
                    if (error[0] != null || waitCode[0] != 0) {
                        if (ignoreDuplicateAdd && isDuplicateKeyError(error[0])) {
                            continue;
                        }
                        failed = true;
                        failure = error[0];
                        waitOrRetry = waitCode[0] != 0;
                    } else {
                        added[i] = true;
                    }
                }
                if (!failed && needRemove) {
                    final Throwable[] error = new Throwable[1];
                    final int[] waitCode = new int[1];
                    AsyncResultHandler<Integer> handler = ar -> {
                        if (!ar.isSucceeded()) {
                            if (ar.getCause() != null) {
                                error[0] = ar.getCause();
                            }
                        } else {
                            Integer r = ar.getResult();
                            if (r != null && (r.intValue() == Transaction.OPERATION_NEED_WAIT
                                    || r.intValue() == Transaction.OPERATION_NEED_RETRY)) {
                                waitCode[0] = r.intValue();
                            }
                        }
                    };
                    try {
                        index.remove(session, new Row(rowKey, removeColumns), removeColumns, true,
                                handler);
                        if (error[0] != null || waitCode[0] != 0) {
                            failed = true;
                            failure = error[0];
                            waitOrRetry = waitCode[0] != 0;
                        } else {
                            removed[i] = true;
                        }
                    } catch (RuntimeException e) {
                        failed = true;
                        failure = e;
                    }
                }
                if (failed) {
                    revertSecondaryIndexChanges(session, indexes, rowKey, removeColumns, addColumns,
                            added, removed, i);
                    if (!bestEffort) {
                        if (failure != null) {
                            rethrow(failure);
                        }
                        if (waitOrRetry) {
                            throw DbObjectLock.LOCKED_EXCEPTION;
                        }
                    }
                }
            }
            Transaction t = session.peekTransaction();
            if (t != null) {
                t.markSideEffectStateCurrent();
            }
        } finally {
            session.setFastPath(fastPath);
        }
    }

    private static void revertSecondaryIndexChanges(ServerSession session,
            ArrayList<Index> indexes, long rowKey, Value[] removeColumns, Value[] addColumns,
            boolean[] added, boolean[] removed, int upto) {
        for (int j = upto; j >= 1; j--) {
            Index index = indexes.get(j);
            if (index.getIndexType().isDelegate()) {
                continue;
            }
            boolean checkOwnership = index instanceof StandardSecondaryIndex
                    || index.getIndexType().isHash();
            if (added[j] && addColumns != null && supportsColumns(index, addColumns)
                    && (!checkOwnership
                            || indexKeyOwnedByRow(session, index, rowKey, addColumns))) {
                try {
                    index.remove(session, new Row(rowKey, addColumns), addColumns, true,
                            AsyncResultHandler.emptyHandler());
                } catch (RuntimeException ignore) {
                }
            }
            if (removed[j] && removeColumns != null && supportsColumns(index, removeColumns)
                    && (!checkOwnership
                            || !indexKeyOwnedByRow(session, index, rowKey, removeColumns))) {
                try {
                    index.add(session, new Row(rowKey, removeColumns), ar -> {
                    });
                } catch (RuntimeException ignore) {
                }
            }
        }
    }

    private static void addDistinctCandidate(ArrayList<Value[]> candidates, Value[] values) {
        if (values == null) {
            return;
        }
        for (Value[] existing : candidates) {
            if (sameValues(existing, values)) {
                return;
            }
        }
        candidates.add(values);
    }

    private void syncSecondaryIndexesForRow(ServerSession session, long rowKey,
            Value[] beforeValues, Value[] finalValues, ArrayList<Value[]> conversionValues,
            boolean bestEffort) {
        if (finalValues == null || beforeValues == null && conversionValues == null) {
            return;
        }
        ArrayList<Value[]> removeCandidates = new ArrayList<>();
        addDistinctCandidate(removeCandidates, beforeValues);
        if (conversionValues != null) {
            for (Value[] converted : conversionValues) {
                addDistinctCandidate(removeCandidates, converted);
            }
        }
        for (Value[] candidate : removeCandidates) {
            if (sameValues(candidate, finalValues)) {
                continue;
            }
            // Ownership/contains checks inside updateSecondaryIndexKeys skip
            // already-applied final keys and non-owned remove keys, so distinct
            // conversion candidates converge without double-applying changes.
            updateSecondaryIndexKeys(session, rowKey, candidate, finalValues, true, bestEffort);
        }
    }

    private static Value[] dropAddedColumns(Value[] values, int position, int addedCount,
            int oldColumnCount) {
        Value[] restored = new Value[oldColumnCount];
        System.arraycopy(values, 0, restored, 0, position);
        System.arraycopy(values, position + addedCount, restored, position,
                oldColumnCount - position);
        return restored;
    }

    private static boolean matchesConversion(Value[] current,
            ArrayList<Value[]> conversionValues) {
        if (current == null || conversionValues == null) {
            return false;
        }
        for (Value[] converted : conversionValues) {
            if (converted != null && current.length == converted.length
                    && sameValues(current, converted)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Revert rows materialized by ALTER TABLE ADD COLUMN during an explicit
     * transaction rollback. Transaction undo has already run, so rows that
     * still carry the old layout are left untouched and never overwritten with
     * pre-DDL snapshots.
     */
    public void restoreRowsForAddColumnRollback(ServerSession session, int position,
            int addedCount, int oldColumnCount, int oldVersion,
            ArrayList<RowSnapshot> snapshots, long tid, int version) {
        if (addedCount <= 0) {
            return;
        }
        checkRestoreAllowed(session, "ADD COLUMN rollback");
        HashMap<Long, RowSnapshot> byKey = snapshotMap(snapshots);
        HashMap<Long, ArrayList<Value[]>> conversions = conversionValuesByRow(
                getRowConversions(tid, version));
        beginAlterSuppression();
        try {
            for (Row row : getPhysicalRows(session, tid)) {
                RowSnapshot snapshot = byKey.get(row.getKey());
                Value[] current = row.getColumns();
                if (current == null) {
                    if (snapshot != null) {
                        restoreRowMetaVersion(row, snapshot);
                    }
                    continue;
                }
                Value[] restored = null;
                ArrayList<Value[]> conversionValues = conversions.get(row.getKey());
                if (conversionValues != null && !matchesConversion(current, conversionValues)) {
                    // Transaction undo restored an older physical layout (for
                    // example a row updated before a pending DROP+ADD chain).
                    // Leave it for the earlier DDL rollback actions.
                    restored = current;
                } else if (current.length == oldColumnCount + addedCount && position >= 0
                        && position + addedCount <= current.length) {
                    restored = dropAddedColumns(current, position, addedCount, oldColumnCount);
                } else if (current.length == oldColumnCount) {
                    restored = current;
                }
                if (restored != null && restored != current) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, restored,
                            conversionValues, true);
                    row.setColumns(restored);
                    // Dropping the added columns restores the oldColumns layout,
                    // whose physical version is oldVersion (the snapshot may
                    // describe an even older pending lazy layout).
                    restoreRowMetaVersion(row, oldVersion);
                } else if (conversionValues != null && current != null) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, current,
                            conversionValues, true);
                    if (snapshot != null) {
                        restoreRowMetaVersion(row, snapshot);
                    } else {
                        restoreRowMetaVersion(row, oldVersion);
                    }
                } else if (snapshot != null) {
                    restoreRowMetaVersion(row, snapshot);
                } else {
                    restoreRowMetaVersion(row, oldVersion);
                }
            }
            cleanupStaleDurableRowMetaAboveVersion(oldVersion);
        } finally {
            endAlterSuppression();
        }
    }

    /**
     * Revert rows materialized by ALTER TABLE DROP COLUMN during an explicit
     * transaction rollback, preserving transaction-undo results on rows whose
     * old layout was already restored by undo.
     */
    public void restoreRowsForDropColumnRollback(ServerSession session, int position,
            int oldColumnCount, int oldVersion, ArrayList<RowSnapshot> snapshots, long tid,
            int version) {
        restoreRowsForDropColumnRollback(session, position, oldColumnCount, oldVersion, snapshots,
                tid, version, getColumns());
    }

    /**
     * Revert rows materialized by ALTER TABLE DROP COLUMN rollback using the
     * pre-DROP column layout for stable column-identity mapping. All row
     * restorations are computed before any row is mutated so an unmappable
     * snapshot fails before leaving a partially restored table.
     */
    public void restoreRowsForDropColumnRollback(ServerSession session, int position,
            int oldColumnCount, int oldVersion, ArrayList<RowSnapshot> snapshots, long tid,
            int version, Column[] dropTargetColumns) {
        checkRestoreAllowed(session, "DROP COLUMN rollback");
        HashMap<Long, RowSnapshot> byKey = snapshotMap(snapshots);
        HashMap<Long, ArrayList<Value[]>> conversions = conversionValuesByRow(
                getRowConversions(tid, version));
        beginAlterSuppression();
        try {
            ArrayList<Row> rows = getPhysicalRows(session, tid);
            int rowCount = rows.size();
            Value[][] currentValues = new Value[rowCount][];
            Value[][] restoredValues = new Value[rowCount][];
            for (int r = 0; r < rowCount; r++) {
                Row row = rows.get(r);
                RowSnapshot snapshot = byKey.get(row.getKey());
                Value[] current = row.getColumns();
                if (current == null) {
                    restoredValues[r] = null;
                    continue;
                }
                Value[] restored = null;
                if (current.length == oldColumnCount - 1 && position >= 0
                        && position <= oldColumnCount - 1) {
                    restored = new Value[oldColumnCount];
                    System.arraycopy(current, 0, restored, 0, position);
                    // Snapshots can be captured on an older, not-yet-materialized
                    // physical layout (for example two stacked DROP COLUMNs in
                    // one transaction). Map the dropped column by its stable
                    // identity to this DDL's old layout instead of blindly
                    // indexing snapshot.columns[position].
                    Value dropped;
                    if (snapshot != null) {
                        dropped = mapSnapshotColumnValue(snapshot, dropTargetColumns, position);
                    } else {
                        // Row committed by another transaction under the new
                        // (dropped-column) layout while this DROP was uncommitted.
                        // Restore the dropped column from its default, or fail
                        // before any row mutation instead of silently writing NULL.
                        Column droppedColumn = dropTargetColumns[position];
                        dropped = null;
                        if (droppedColumn.getDefaultExpression() != null) {
                            dropped = getDefaultValue(session, droppedColumn);
                        }
                        if (dropped == null)
                            dropped = ValueNull.INSTANCE;
                        // Validate NOT NULL / CHECK / precision constraints
                        // before any row or layout mutation; fail closed instead
                        // of restoring a constraint-violating row.
                        dropped = droppedColumn.validateConvertUpdateSequence(session, dropped);
                    }
                    restored[position] = dropped == null ? ValueNull.INSTANCE : dropped;
                    System.arraycopy(current, position, restored, position + 1,
                            oldColumnCount - position - 1);
                } else if (current.length == oldColumnCount) {
                    restored = current;
                }
                currentValues[r] = current;
                restoredValues[r] = restored;
            }
            for (int r = 0; r < rowCount; r++) {
                Row row = rows.get(r);
                RowSnapshot snapshot = byKey.get(row.getKey());
                Value[] current = currentValues[r];
                if (current == null) {
                    if (snapshot != null) {
                        restoreRowMetaVersion(row, snapshot);
                    }
                    continue;
                }
                Value[] restored = restoredValues[r];
                ArrayList<Value[]> conversionValues = conversions.get(row.getKey());
                if (restored != null && restored != current) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, restored,
                            conversionValues, true);
                    row.setColumns(restored);
                } else if (conversionValues != null && current != null) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, current,
                            conversionValues, true);
                }
                // This rollback restores the pre-DROP (oldColumns) layout, whose
                // version is oldVersion. The snapshot may describe an even older
                // physical layout (pending lazy DDL), so using snapshot.metaVersion
                // here would make the next read replay already-restored history.
                restoreRowMetaVersion(row, oldVersion);
            }
            cleanupStaleDurableRowMetaAboveVersion(oldVersion);
        } finally {
            endAlterSuppression();
        }
    }

    private void cleanupStaleDurableRowMetaAboveVersion(int oldVersion) {
        if (database == null) {
            return;
        }
        TableAlterHistory history = database.getTableAlterHistory();
        if (history == null || !history.isReady() || history.isHistoryTable(this)) {
            return;
        }
        ArrayList<Long> keys = new ArrayList<>();
        ArrayList<TableAlterHistory.DeferredRowMeta> entries = new ArrayList<>();
        synchronized (durableRowMetaLock) {
            if (durableRowMetaVersions == null || durableRowMetaVersions.isEmpty()) {
                return;
            }
            for (java.util.Map.Entry<Long, TableAlterHistory.DeferredRowMeta> e : durableRowMetaVersions
                    .entrySet()) {
                TableAlterHistory.DeferredRowMeta entry = e.getValue();
                if (entry != null && entry.metaVersion > oldVersion) {
                    keys.add(e.getKey());
                    entries.add(entry);
                }
            }
            for (int i = 0; i < keys.size(); i++) {
                durableRowMetaVersions.remove(keys.get(i));
            }
        }
        if (entries.isEmpty()) {
            return;
        }
        ServerSession cleanup = createLayoutRestoreCleanupSession(database);
        if (cleanup == null) {
            for (int i = 0; i < entries.size(); i++) {
                scheduleDurableRowMetaCorrection(keys.get(i).longValue(), null, entries.get(i));
            }
            return;
        }
        boolean closed = false;
        boolean committed = false;
        try {
            boolean removalsOk = true;
            for (int i = 0; i < entries.size(); i++) {
                if (!history.removeDeferredRowIfPossible(cleanup, getId(),
                        entries.get(i).slot)) {
                    removalsOk = false;
                }
            }
            if (removalsOk) {
                committed = closeLayoutRestoreCleanupSession(cleanup, true);
                closed = true;
            } else {
                closeLayoutRestoreCleanupSession(cleanup, false);
                closed = true;
            }
        } catch (Throwable t) {
            // fall through to retry correction
        } finally {
            if (!closed) {
                closeLayoutRestoreCleanupSession(cleanup, false);
            }
        }
        if (!committed) {
            for (int i = 0; i < entries.size(); i++) {
                scheduleDurableRowMetaCorrection(keys.get(i).longValue(), null, entries.get(i));
            }
        }
    }

    private static Value[] mapSnapshotToColumns(RowSnapshot snapshot, Column[] targetColumns) {
        if (snapshot == null || snapshot.columns == null || targetColumns == null) {
            return null;
        }
        long[] identities = snapshot.columnIdentities;
        if (identities != null && identities.length == snapshot.columns.length) {
            Value[] mapped = new Value[targetColumns.length];
            boolean[] used = new boolean[identities.length];
            for (int i = 0; i < targetColumns.length; i++) {
                Column target = targetColumns[i];
                if (target == null) {
                    return null;
                }
                long targetIdentity = target.getIdentity();
                int found = -1;
                for (int j = 0; j < identities.length; j++) {
                    if (!used[j] && identities[j] == targetIdentity) {
                        found = j;
                        break;
                    }
                }
                if (found < 0) {
                    return null;
                }
                used[found] = true;
                mapped[i] = snapshot.columns[found];
            }
            return mapped;
        }
        if (snapshot.columns.length == targetColumns.length) {
            return snapshot.columns.clone();
        }
        return null;
    }

    private Value mapSnapshotColumnValue(RowSnapshot snapshot, Column[] targetColumns,
            int position) {
        if (snapshot == null) {
            return null;
        }
        if (snapshot.columns == null) {
            throw DbException.getInternalError("Unable to map snapshot column value for table "
                    + getName() + " (id=" + getId() + "): snapshot has no columns");
        }
        if (targetColumns == null || position < 0 || position >= targetColumns.length) {
            throw DbException.getInternalError("Unable to map snapshot column value for table "
                    + getName() + " (id=" + getId() + "): invalid target position=" + position
                    + ", targetColumns=" + (targetColumns == null ? -1 : targetColumns.length));
        }
        long[] identities = snapshot.columnIdentities;
        if (identities != null && identities.length == snapshot.columns.length) {
            Column target = targetColumns[position];
            if (target != null) {
                long targetIdentity = target.getIdentity();
                for (int j = 0; j < identities.length; j++) {
                    if (identities[j] == targetIdentity) {
                        return snapshot.columns[j];
                    }
                }
            }
            // A positional lookup could pick a different column's value; fail
            // loudly when the snapshot layout does not contain this column.
            throw DbException.getInternalError("Unable to map snapshot column value for table "
                    + getName() + " (id=" + getId() + "): column identity "
                    + (target == null ? "null" : String.valueOf(target.getIdentity()))
                    + " not found in snapshot layout, position=" + position + ", snapshotColumns="
                    + snapshot.columns.length + ", targetColumns=" + targetColumns.length);
        }
        if (identities != null) {
            throw DbException.getInternalError("Unable to map snapshot column value for table "
                    + getName() + " (id=" + getId() + "): incomplete column identities, snapshotColumns="
                    + snapshot.columns.length + ", identities=" + identities.length);
        }
        throw DbException.getInternalError("Unable to map snapshot column value for table "
                + getName() + " (id=" + getId() + "): missing column identities, snapshotColumns="
                + snapshot.columns.length + ", targetColumns=" + targetColumns.length);
    }

    /**
     * Revert rows materialized by ALTER TABLE ALTER COLUMN CHANGE TYPE during
     * an explicit transaction rollback. Values already reverted to the old
     * type by transaction undo are left intact; rows still carrying the new
     * physical layout restore the exact pre-ALTER snapshot columns so lossy
     * conversions (for example VARCHAR '01' -> INT 1) remain lossless.
     */
    public void restoreRowsForTypeChangeRollback(ServerSession session, Column[] oldColumns,
            Column[] newColumns, int oldVersion, ArrayList<RowSnapshot> snapshots, long tid,
            int version) {
        checkRestoreAllowed(session, "CHANGE TYPE rollback");
        HashMap<Long, RowSnapshot> byKey = snapshotMap(snapshots);
        HashMap<Long, ArrayList<Value[]>> conversions = conversionValuesByRow(
                getRowConversions(tid, version));
        beginAlterSuppression();
        try {
            for (Row row : getPhysicalRows(session, tid)) {
                RowSnapshot snapshot = byKey.get(row.getKey());
                Value[] current = row.getColumns();
                if (current == null) {
                    if (snapshot != null) {
                        restoreRowMetaVersion(row, snapshot);
                    }
                    continue;
                }
                Value[] restored = current;
                if (current.length == oldColumns.length && newColumns != null
                        && newColumns.length == current.length) {
                    boolean newLayout = false;
                    for (int i = 0; i < current.length; i++) {
                        Column oldCol = oldColumns[i];
                        Column newCol = newColumns[i];
                        if (oldCol == null || newCol == null
                                || oldCol.getType() == newCol.getType()) {
                            continue;
                        }
                        Value v = current[i];
                        if (v == null || v == ValueNull.INSTANCE) {
                            continue;
                        }
                        if (v.getType() == newCol.getType()
                                && oldCol.getType() != newCol.getType()) {
                            newLayout = true;
                            break;
                        }
                    }
                    if (newLayout) {
                        Value[] mappedSnapshot = mapSnapshotToColumns(snapshot, oldColumns);
                        if (mappedSnapshot != null) {
                            // Restore the exact pre-ALTER snapshot for rows that
                            // still carry the new physical layout, mapping values
                            // by stable column identity so snapshots captured
                            // behind a pending DDL (ADD/DROP COLUMN) align with
                            // the column layout being restored. Converting the
                            // new value back with oldCol.convert() is lossy (for
                            // example INT 1 -> VARCHAR '1' loses '01').
                            restored = mappedSnapshot;
                        } else {
                            Value[] converted = null;
                            for (int i = 0; i < current.length; i++) {
                                Column oldCol = oldColumns[i];
                                Column newCol = newColumns[i];
                                if (oldCol == null || newCol == null
                                        || oldCol.getType() == newCol.getType()) {
                                    continue;
                                }
                                Value v = current[i];
                                if (v == null || v == ValueNull.INSTANCE
                                        || v.getType() == oldCol.getType()) {
                                    continue;
                                }
                                if (converted == null) {
                                    converted = current.clone();
                                }
                                converted[i] = oldCol.convert(v);
                            }
                            if (converted != null) {
                                restored = converted;
                            }
                        }
                    }
                }
                ArrayList<Value[]> conversionValues = conversions.get(row.getKey());
                if (restored != current) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, restored,
                            conversionValues, true);
                    row.setColumns(restored);
                    // Reverted rows now match the oldColumns layout at oldVersion.
                    restoreRowMetaVersion(row, oldVersion);
                } else if (conversionValues != null && current != null) {
                    syncSecondaryIndexesForRow(session, row.getKey(), current, current,
                            conversionValues, true);
                    if (snapshot != null) {
                        restoreRowMetaVersion(row, snapshot);
                    } else {
                        restoreRowMetaVersion(row, oldVersion);
                    }
                } else if (snapshot != null) {
                    restoreRowMetaVersion(row, snapshot);
                } else {
                    restoreRowMetaVersion(row, oldVersion);
                }
            }
        } finally {
            endAlterSuppression();
        }
    }

    private static HashMap<Long, RowSnapshot> snapshotMap(ArrayList<RowSnapshot> snapshots) {
        HashMap<Long, RowSnapshot> byKey = new HashMap<>();
        if (snapshots != null) {
            for (RowSnapshot snapshot : snapshots) {
                byKey.put(snapshot.key, snapshot);
            }
        }
        return byKey;
    }

    public static final class RowSnapshot {
        final long key;
        final Value[] columns;
        final int metaVersion;
        final int pageMetaVersion;
        final long[] columnIdentities;

        RowSnapshot(long key, Value[] columns, int metaVersion, int pageMetaVersion) {
            this(key, columns, metaVersion, pageMetaVersion, null);
        }

        RowSnapshot(long key, Value[] columns, int metaVersion, int pageMetaVersion,
                long[] columnIdentities) {
            this.key = key;
            this.columns = columns;
            this.metaVersion = metaVersion;
            this.pageMetaVersion = pageMetaVersion;
            this.columnIdentities = columnIdentities;
        }
    }

    public static final class ConstraintListSnapshot {
        final ArrayList<Constraint> constraints;
        final ArrayList<Constraint> fireConstraints;

        ConstraintListSnapshot(ArrayList<Constraint> constraints,
                ArrayList<Constraint> fireConstraints) {
            this.constraints = constraints;
            this.fireConstraints = fireConstraints;
        }
    }

    public ConstraintListSnapshot snapshotConstraints() {
        return new ConstraintListSnapshot(
                constraints == null ? null : new ArrayList<>(constraints),
                fireConstraints == null ? null : new ArrayList<>(fireConstraints));
    }

    public void restoreConstraints(ConstraintListSnapshot snapshot) {
        constraints = snapshot.constraints == null ? null
                : new ArrayList<>(snapshot.constraints);
        fireConstraints = snapshot.fireConstraints == null ? null
                : new ArrayList<>(snapshot.fireConstraints);
        setModified();
    }

    protected static final class ChildState {
        final ArrayList<TableView> views;
        final ArrayList<TriggerObject> triggers;
        final ArrayList<Sequence> sequences;
        final ArrayList<Constraint> constraints;
        final ArrayList<Constraint> fireConstraints;
        final IdentityHashMap<Column, Column> columnSnapshots;

        ChildState(ArrayList<TableView> views, ArrayList<TriggerObject> triggers,
                ArrayList<Sequence> sequences, ArrayList<Constraint> constraints,
                ArrayList<Constraint> fireConstraints,
                IdentityHashMap<Column, Column> columnSnapshots) {
            this.views = views;
            this.triggers = triggers;
            this.sequences = sequences;
            this.constraints = constraints;
            this.fireConstraints = fireConstraints;
            this.columnSnapshots = columnSnapshots;
        }
    }

    protected ChildState snapshotChildState() {
        ArrayList<TableView> v = views == null ? null : new ArrayList<>(views);
        ArrayList<TriggerObject> t = triggers == null ? null : new ArrayList<>(triggers);
        ArrayList<Sequence> s = sequences == null ? null : new ArrayList<>(sequences);
        ArrayList<Constraint> c = constraints == null ? null : new ArrayList<>(constraints);
        ArrayList<Constraint> f = fireConstraints == null ? null : new ArrayList<>(fireConstraints);
        IdentityHashMap<Column, Column> cols = new IdentityHashMap<>();
        Column[] current = this.columns;
        if (current != null) {
            for (Column col : current) {
                if (col != null) {
                    cols.put(col, col.getClone());
                }
            }
        }
        return new ChildState(v, t, s, c, f, cols);
    }

    protected void restoreChildState(ChildState state) {
        if (state == null) {
            return;
        }
        views = state.views == null ? null : new ArrayList<>(state.views);
        triggers = state.triggers == null ? null : new ArrayList<>(state.triggers);
        sequences = state.sequences == null ? null : new ArrayList<>(state.sequences);
        constraints = state.constraints == null ? null : new ArrayList<>(state.constraints);
        fireConstraints = state.fireConstraints == null ? null
                : new ArrayList<>(state.fireConstraints);
        for (Map.Entry<Column, Column> entry : state.columnSnapshots.entrySet()) {
            entry.getKey().restoreFromSnapshot(entry.getValue());
        }
        setModified();
    }

    /**
     * Whether index removal is being performed as part of a transactional
     * DROP TABLE, where the storage maps must stay alive until the drop has
     * committed and no snapshot references the table anymore.
     */
    public boolean deferIndexDestroyOnDrop() {
        return false;
    }

    public Column findColumnByIdentity(long identity) {
        Column[] cols = getColumns();
        if (cols == null) {
            return null;
        }
        for (Column column : cols) {
            if (column.getIdentity() == identity) {
                return column;
            }
        }
        return null;
    }

    // Hooks overridden by StandardTable to snapshot/detach indexes without
    // destroying their maps or IndexOperators before commit.
    public Object snapshotIndexState() {
        return null;
    }

    public void restoreIndexState(Object state) {
    }

    public void detachIndexForDrop(Index index) {
        removeIndex(index);
    }

    public void finishDroppedIndex(ServerSession session, Index index) {
    }

    /**
     * Commit-time part of dropping an index that must happen synchronously
     * (for example clearing primary-key column flags) before background
     * storage-map cleanup completes.
     */
    public void clearDroppedIndexColumnFlags(Index index) {
    }

    public void discardIndexOnRollback(ServerSession session, Index index) {
        if (getIndexes() != null && getIndexes().contains(index)) {
            removeIndex(index);
        }
    }

    /**
     * Record the pre-transaction snapshot of a column before a SET/DROP
     * EXPRESSION change.
     *
     * @return true if this is the first snapshot recorded for this transaction
     *         (so the caller must install the lock rollback handler)
     */
    public boolean recordColumnRollbackSnapshot(long transactionId, Column column) {
        if (columnRollbackSnapshots == null) {
            columnRollbackSnapshots = new HashMap<>();
        }
        HashMap<Long, Column> snapshots = columnRollbackSnapshots.get(transactionId);
        boolean first = snapshots == null;
        if (first) {
            snapshots = new HashMap<>();
            columnRollbackSnapshots.put(transactionId, snapshots);
        }
        Long identity = column.getIdentity();
        if (!snapshots.containsKey(identity)) {
            snapshots.put(identity, column.getClone());
        }
        return first;
    }

    public boolean addDdlRollbackAction(long transactionId, Runnable action) {
        return addDdlAction0(transactionId, action, null);
    }

    public boolean addDdlCommitAction(long transactionId, Runnable action) {
        return addDdlAction0(transactionId, null, action);
    }

    private boolean addDdlAction0(long transactionId, Runnable rollbackAction,
            Runnable commitAction) {
        boolean hadRollback = ddlRollbackActions != null
                && ddlRollbackActions.containsKey(transactionId);
        boolean hadCommit = ddlCommitActions != null
                && ddlCommitActions.containsKey(transactionId);
        boolean first = !hadRollback && !hadCommit;
        if (rollbackAction != null) {
            if (ddlRollbackActions == null) {
                ddlRollbackActions = new HashMap<>();
            }
            ArrayList<Runnable> actions = ddlRollbackActions.get(transactionId);
            if (actions == null) {
                actions = new ArrayList<>();
                ddlRollbackActions.put(transactionId, actions);
            }
            actions.add(rollbackAction);
        }
        if (commitAction != null) {
            if (ddlCommitActions == null) {
                ddlCommitActions = new HashMap<>();
            }
            ArrayList<Runnable> actions = ddlCommitActions.get(transactionId);
            if (actions == null) {
                actions = new ArrayList<>();
                ddlCommitActions.put(transactionId, actions);
            }
            actions.add(commitAction);
        }
        return first;
    }

    /**
     * Register rollback and/or commit actions for the current transaction and
     * install the lock completion handler. Actions are registered in the
     * database-wide transaction action log with a global sequence so both
     * command-level rollback (failed statement reusing an already held lock)
     * and transaction-level rollback (strict global reverse order across all
     * locks/tables/objects) execute them correctly.
     */
    public void addDdlAction(ServerSession session, DbObjectLock lock, Runnable rollbackAction,
            Runnable commitAction) {
        if (session == null) {
            return;
        }
        Database db = database != null ? database : session.getDatabase();
        final long transactionId;
        try {
            Transaction transaction = session.getTransaction();
            if (transaction == null) {
                return;
            }
            transactionId = transaction.getTransactionId();
        } catch (RuntimeException e) {
            return;
        }
        if (db == null) {
            return;
        }
        beginDdlAction(transactionId);
        Runnable wrappedRollback = () -> {
            try {
                if (rollbackAction != null) {
                    rollbackAction.run();
                }
            } finally {
                finishDdlAction(transactionId, true);
            }
        };
        Runnable wrappedCommit = () -> {
            try {
                if (commitAction != null) {
                    commitAction.run();
                }
            } finally {
                finishDdlAction(transactionId, false);
            }
        };
        db.addTransactionAction(session, lock, wrappedRollback, wrappedCommit);
    }

    public void addDdlRollbackAction(ServerSession session, DbObjectLock lock,
            Runnable rollbackAction) {
        addDdlAction(session, lock, rollbackAction, null);
    }

    public void addDdlCommitAction(ServerSession session, DbObjectLock lock,
            Runnable commitAction) {
        addDdlAction(session, lock, null, commitAction);
    }

    private void beginDdlAction(long transactionId) {
        synchronized (this) {
            if (ddlActionPending == null) {
                ddlActionPending = new HashMap<>();
            }
            Integer count = ddlActionPending.get(transactionId);
            ddlActionPending.put(transactionId, Integer.valueOf(count == null ? 1 : count + 1));
        }
    }

    private void finishDdlAction(long transactionId, boolean rollback) {
        boolean last = false;
        synchronized (this) {
            if (ddlActionPending == null) {
                return;
            }
            Integer count = ddlActionPending.get(transactionId);
            if (count == null) {
                return;
            }
            if (count.intValue() <= 1) {
                ddlActionPending.remove(transactionId);
                last = true;
            } else {
                ddlActionPending.put(transactionId, Integer.valueOf(count.intValue() - 1));
            }
        }
        if (!last) {
            return;
        }
        if (columnRollbackSnapshots != null) {
            columnRollbackSnapshots.remove(transactionId);
        }
        if (rowConversions != null) {
            ArrayList<RowConversion> conversions = rowConversions.remove(transactionId);
            if (rollback && conversions != null) {
                for (RowConversion conversion : conversions) {
                    removeRecordedRowMetaVersion(conversion.rowKey, conversion.version);
                }
            }
        }
        onDdlActionsCompleted(rollback);
    }

    protected void onDdlActionsCompleted(boolean rollback) {
    }

    public void completeDdlRollbacks(long transactionId, boolean rollback) {
        if (!rollback && columnRollbackSnapshots != null) {
            columnRollbackSnapshots.remove(transactionId);
        }
        ArrayList<Runnable> rollbackActions = ddlRollbackActions == null ? null
                : ddlRollbackActions.remove(transactionId);
        ArrayList<Runnable> commitActions = ddlCommitActions == null ? null
                : ddlCommitActions.remove(transactionId);
        RuntimeException firstError = null;
        try {
            if (rollback) {
                if (rollbackActions != null) {
                    for (int i = rollbackActions.size() - 1; i >= 0; i--) {
                        try {
                            rollbackActions.get(i).run();
                        } catch (RuntimeException e) {
                            firstError = recordDdlActionError(firstError, e);
                        }
                    }
                }
            } else if (commitActions != null) {
                for (int i = 0; i < commitActions.size(); i++) {
                    try {
                        commitActions.get(i).run();
                    } catch (RuntimeException e) {
                        firstError = recordDdlActionError(firstError, e);
                    }
                }
            }
        } finally {
            if (rowConversions != null) {
                ArrayList<RowConversion> conversions = rowConversions.remove(transactionId);
                if (rollback && conversions != null) {
                    for (RowConversion conversion : conversions) {
                        removeRecordedRowMetaVersion(conversion.rowKey, conversion.version);
                    }
                }
            }
        }
        if (firstError != null) {
            recordThreadDdlActionError(firstError);
            throw firstError;
        }
    }

    private static RuntimeException recordDdlActionError(RuntimeException first, RuntimeException e) {
        if (first == null) {
            return e;
        }
        first.addSuppressed(e);
        return first;
    }

    private static final ThreadLocal<RuntimeException> THREAD_DDL_ACTION_ERROR = new ThreadLocal<>();

    private static void recordThreadDdlActionError(RuntimeException e) {
        RuntimeException existing = THREAD_DDL_ACTION_ERROR.get();
        if (existing == null) {
            THREAD_DDL_ACTION_ERROR.set(e);
        } else {
            existing.addSuppressed(e);
        }
    }

    public static void recordDdlActionError(RuntimeException e) {
        if (e != null) {
            recordThreadDdlActionError(e);
        }
    }

    /**
     * Take (and clear) the first DDL rollback/commit action failure that
     * happened on this thread while unlocking locks. DbObjectLock handlers
     * catch handler exceptions so the underlying lock release is not
     * interrupted; this channel lets the session surface the failure to the
     * statement instead of silently returning success.
     */
    public static RuntimeException takeThreadDdlActionError() {
        RuntimeException e = THREAD_DDL_ACTION_ERROR.get();
        if (e != null) {
            THREAD_DDL_ACTION_ERROR.remove();
        }
        return e;
    }

    /**
     * Finish the pending SET/DROP EXPRESSION rollbacks for a transaction.
     * On rollback the saved state is copied into the current column object
     * (which may have been replaced by a later ADD/DROP COLUMN in the same
     * transaction), never into a stale captured reference.
     */
    public void completeColumnRollbacks(long transactionId, boolean rollback) {
        if (columnRollbackSnapshots == null) {
            return;
        }
        HashMap<Long, Column> snapshots = columnRollbackSnapshots.remove(transactionId);
        if (snapshots == null) {
            return;
        }
        if (rollback) {
            for (Map.Entry<Long, Column> entry : snapshots.entrySet()) {
                Column current = findColumnByIdentity(entry.getKey());
                if (current != null) {
                    current.restoreFromSnapshot(entry.getValue());
                }
            }
            setModified();
        }
    }

    /**
     * Check that existing rows do not contain duplicate keys for a unique index
     * or constraint. The index rebuild is asynchronous, so this check must run
     * and propagate its failure synchronously before the index is added.
     */
    public static void checkUniqueData(ServerSession session, Table table, IndexColumn[] columns,
            boolean nullsNotDistinct, String description) {
        if (columns == null || columns.length == 0 || session.getDatabase().isStarting()) {
            return;
        }
        String name = description != null ? description : table.getName();
        if (table.isTemporary()) {
            // Local temporary tables are invisible to executeNestedQueryLocal().
            TreeSet<Value[]> keys = newTypeSafeKeySet(table);
            Index scan = table.getScanIndex(session);
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                Value[] key = new Value[columns.length];
                boolean anyNull = false;
                for (int i = 0; i < columns.length; i++) {
                    Value value = row.getValue(columns[i].column.getColumnId());
                    if (value == null || value == ValueNull.INSTANCE) {
                        anyNull = true;
                        value = ValueNull.INSTANCE;
                    }
                    key[i] = value;
                }
                if (anyNull && !nullsNotDistinct) {
                    continue;
                }
                if (!keys.add(key)) {
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            name + " ON " + table.getSQL());
                }
            }
            return;
        }
        StringBuilder sql = new StringBuilder("SELECT 1 FROM ").append(table.getSQL());
        if (!nullsNotDistinct) {
            sql.append(" WHERE ");
            for (int i = 0; i < columns.length; i++) {
                if (i > 0) {
                    sql.append(" AND ");
                }
                sql.append(columns[i].column.getSQL()).append(" IS NOT NULL");
            }
        }
        sql.append(" GROUP BY ");
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(columns[i].column.getSQL());
        }
        sql.append(" HAVING COUNT(*) > 1");
        Result result = session.executeNestedQueryLocal(sql.toString());
        try {
            if (result.next()) {
                StringBuilder key = new StringBuilder();
                for (int i = 0; i < columns.length; i++) {
                    if (i > 0) {
                        key.append(", ");
                    }
                    key.append(columns[i].column.getSQL());
                }
                String keyName = description != null ? description
                        : (table.getName() + "(" + key + ")");
                throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                        keyName + " ON " + table.getSQL() + "(" + key + ")");
            }
        } finally {
            result.close();
        }
    }

    /**
     * Validate that converting existing rows to targetColumns at targetVersion
     * does not violate any unique index or unique/primary constraint. Rows are
     * converted in memory (no row or index mutation) so a conflict fails the
     * DDL before it commits and leaves the table readable/rollbackable.
     */
    public static final class RekeyRow {
        final long rowKey;
        final Value[] oldValues;
        final Value[] newValues;

        RekeyRow(long rowKey, Value[] oldValues, Value[] newValues) {
            this.rowKey = rowKey;
            this.oldValues = oldValues;
            this.newValues = newValues;
        }
    }

    private static final class HashRekeyTask {
        final HashIndex<?> index;
        final IndexBase.RebindState sourceState;
        final IndexBase.RebindState targetState;
        final Column sourceColumn;
        final Column targetColumn;
        final HashMap<Long, Value> visibleKeys;
        final boolean mergeMissingVisibleRows;
        final long ownerTransactionId;
        final boolean rollback;
        final int sourceLayoutVersion;
        Object plan;
        Object undo;

        HashRekeyTask(HashIndex<?> index, IndexBase.RebindState sourceState,
                IndexBase.RebindState targetState, HashMap<Long, Value> visibleKeys,
                boolean mergeMissingVisibleRows, long ownerTransactionId, boolean rollback,
                int sourceLayoutVersion) {
            this.index = index;
            this.sourceState = sourceState;
            this.targetState = targetState;
            this.sourceColumn = sourceState.columns[0];
            this.targetColumn = targetState.columns[0];
            this.visibleKeys = visibleKeys;
            this.mergeMissingVisibleRows = mergeMissingVisibleRows;
            this.ownerTransactionId = ownerTransactionId;
            this.rollback = rollback;
            this.sourceLayoutVersion = sourceLayoutVersion;
        }
    }

    private static Value normalizeHashKey(Column column, Value value) {
        return HashIndex.normalizeHashKey(column, value);
    }

    private void validateHashRekeyRows(Index index, ArrayList<RekeyRow> rows,
            Column[] targetColumns, boolean targetIsNew) {
        if (!index.getIndexType().isUnique() || !(index instanceof IndexBase)) {
            return;
        }
        IndexBase ib = (IndexBase) index;
        IndexBase.RebindState targetState = ib.prepareRebindColumns(targetColumns);
        if (targetState == null || targetState.columns.length != 1) {
            return;
        }
        Column newCol = targetState.columns[0];
        int colId = newCol.getColumnId();
        HashSet<Value> seen = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            RekeyRow rr = rows.get(i);
            Value[] values = targetIsNew ? rr.newValues : rr.oldValues;
            Value key = normalizeHashKey(newCol, colId >= 0 && colId < values.length
                    ? values[colId] : null);
            if (key == ValueNull.INSTANCE && !index.getIndexType().isNullsNotDistinct()) {
                continue;
            }
            if (!seen.add(key)) {
                throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                        index.getName() + " ON " + getSQL());
            }
        }
    }

    private void validateStandardRekeyRows(StandardSecondaryIndex index, ArrayList<RekeyRow> rows,
            Column[] targetColumns, boolean targetIsNew) {
        IndexBase.RebindState targetState = index.prepareRebindColumns(targetColumns);
        if (targetState == null) {
            return;
        }
        TreeSet<Value[]> seen = index.getIndexType().isUnique() ? newTypeSafeKeySet(this) : null;
        for (int i = 0; i < rows.size(); i++) {
            RekeyRow rr = rows.get(i);
            Value[] values = targetIsNew ? rr.newValues : rr.oldValues;
            IndexKey key = index.convertToKey(rr.rowKey, values, targetState.indexColumns);
            if (key == null) {
                throw DbException.getInternalError("Unable to compute change type index key for "
                        + getName() + ", index=" + index.getName() + ", rowKey=" + rr.rowKey);
            }
            if (seen != null) {
                Value[] cols = key.getColumns();
                boolean anyNull = false;
                for (int j = 0; j < cols.length; j++) {
                    if (cols[j] == null || cols[j] == ValueNull.INSTANCE) {
                        anyNull = true;
                        break;
                    }
                }
                if (anyNull && !index.getIndexType().isNullsNotDistinct()) {
                    continue;
                }
                if (!seen.add(cols)) {
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            index.getName() + " ON " + getSQL());
                }
            }
        }
    }

    private ArrayList<HashRekeyTask> prepareHashRekeyTasks(ArrayList<Index> affected,
            ArrayList<RekeyRow> rows, Column[] sourceColumns, Column[] targetColumns,
            boolean targetIsNew, boolean mergeMissingVisibleRows, ServerSession session,
            int sourceLayoutVersion) {
        long ownerTransactionId = session != null && session.peekTransaction() != null
                ? session.peekTransaction().getTransactionId()
                : -1;
        return prepareHashRekeyTasks(affected, rows, sourceColumns, targetColumns, targetIsNew,
                mergeMissingVisibleRows, session, ownerTransactionId, sourceLayoutVersion);
    }

    private ArrayList<HashRekeyTask> prepareHashRekeyTasks(ArrayList<Index> affected,
            ArrayList<RekeyRow> rows, Column[] sourceColumns, Column[] targetColumns,
            boolean targetIsNew, boolean mergeMissingVisibleRows, ServerSession session,
            long ownerTransactionId, int sourceLayoutVersion) {
        ArrayList<HashRekeyTask> tasks = new ArrayList<>();
        for (int i = 0; i < affected.size(); i++) {
            Index index = affected.get(i);
            if (!(index instanceof HashIndex) || !(index instanceof IndexBase)) {
                continue;
            }
            IndexBase ib = (IndexBase) index;
            IndexBase.RebindState sourceState = ib.prepareRebindColumns(sourceColumns);
            IndexBase.RebindState targetState = ib.prepareRebindColumns(targetColumns);
            if (sourceState == null || targetState == null || sourceState.columns.length != 1
                    || targetState.columns.length != 1) {
                continue;
            }
            Column targetCol = targetState.columns[0];
            int colId = targetCol.getColumnId();
            if (targetCol.getTable() == null || colId < 0 || colId >= targetColumns.length) {
                // Cloned column arrays (used by internal rollback/retry paths)
                // do not carry the live columnId; map by the stable identity.
                long identity = targetCol.getIdentity();
                for (int k = 0; k < targetColumns.length; k++) {
                    if (targetColumns[k] != null && targetColumns[k].getIdentity() == identity) {
                        colId = k;
                        break;
                    }
                }
            }
            HashMap<Long, Value> visibleKeys = new HashMap<>();
            for (int j = 0; j < rows.size(); j++) {
                RekeyRow rr = rows.get(j);
                Value[] values = targetIsNew ? rr.newValues : rr.oldValues;
                Value raw = colId >= 0 && colId < values.length ? values[colId] : null;
                visibleKeys.put(Long.valueOf(rr.rowKey), normalizeHashKey(targetCol, raw));
            }
            tasks.add(new HashRekeyTask((HashIndex<?>) index, sourceState, targetState,
                    visibleKeys, mergeMissingVisibleRows, ownerTransactionId, !targetIsNew,
                    sourceLayoutVersion));
        }
        return tasks;
    }

    private void validateHashRekeyTasks(ArrayList<HashRekeyTask> tasks) {
        for (int i = 0; i < tasks.size(); i++) {
            HashRekeyTask task = tasks.get(i);
            task.index.validateRekeyForChangeType(task.sourceColumn, task.targetColumn,
                    task.visibleKeys, task.ownerTransactionId, task.rollback,
                    task.sourceLayoutVersion);
        }
    }

    private void applyHashRekeyTasks(ArrayList<HashRekeyTask> tasks) {
        if (tasks.isEmpty()) {
            return;
        }
        ArrayList<HashRekeyTask> ordered = new ArrayList<>(tasks);
        ordered.sort(Comparator.comparingInt(t -> t.index.getId()));
        for (int i = 0; i < ordered.size(); i++) {
            ordered.get(i).index.lockExclusive();
        }
        try {
            // Prepare every plan before mutating any index so validation
            // failures leave all hash indexes untouched.
            for (int i = 0; i < ordered.size(); i++) {
                HashRekeyTask task = ordered.get(i);
                task.plan = task.index.prepareRekeyLocked(task.sourceColumn, task.targetColumn,
                        task.visibleKeys, task.mergeMissingVisibleRows, task.ownerTransactionId,
                        task.rollback, task.sourceLayoutVersion);
            }
            ArrayList<HashRekeyTask> attempted = new ArrayList<>(ordered.size());
            try {
                for (int i = 0; i < ordered.size(); i++) {
                    HashRekeyTask task = ordered.get(i);
                    // Snapshot each index's mutable state before applying so a
                    // failure partway through the multi-index apply can restore
                    // every index (including a partially mutated current one).
                    task.undo = task.index.captureRekeyUndoLocked();
                    attempted.add(task);
                    task.index.applyRekeyPlanLocked(task.plan);
                    task.index.applyRebindState(task.targetState);
                }
            } catch (RuntimeException e) {
                for (int i = attempted.size() - 1; i >= 0; i--) {
                    HashRekeyTask task = attempted.get(i);
                    try {
                        task.index.restoreRekeyUndoLocked(task.undo);
                        task.index.applyRebindState(task.sourceState);
                    } catch (RuntimeException restoreError) {
                        e.addSuppressed(restoreError);
                    }
                }
                throw e;
            }
        } finally {
            for (int i = ordered.size() - 1; i >= 0; i--) {
                ordered.get(i).index.unlockExclusive();
            }
        }
    }

    /**
     * Rekey every secondary index containing the changed column when ALTER
     * COLUMN CHANGE TYPE publishes a new column type. Index entries are moved
     * from the old-type key representation to the new-type one while the table
     * layout publish critical section is held, so queries/unique checks always
     * observe one consistent key semantics and rows can still be materialized
     * lazily. Runs inside the layout publish critical section after the new
     * columns/version/history were installed; all conversions and unique
     * validations are computed before any map mutation.
     */
    public void rekeyIndexesForChangeType(ServerSession session, Column[] oldColumns,
            Column[] newColumns, int changedPosition, int oldVersion, int newVersion) {
        if (session == null || oldColumns == null || newColumns == null
                || changedPosition < 0 || changedPosition >= oldColumns.length
                || changedPosition >= newColumns.length) {
            return;
        }
        ArrayList<Index> indexes = getIndexes();
        if (indexes == null || indexes.size() <= 1) {
            return;
        }
        long changedIdentity = oldColumns[changedPosition].getIdentity();
        ArrayList<Index> affected = new ArrayList<>();
        for (int i = 0; i < indexes.size(); i++) {
            Index index = indexes.get(i);
            if (index.getIndexType().isDelegate()) {
                continue;
            }
            if (index instanceof IndexBase) {
                IndexBase ib = (IndexBase) index;
                IndexBase.RebindState oldState = ib.prepareRebindColumns(oldColumns);
                IndexBase.RebindState newState = ib.prepareRebindColumns(newColumns);
                if (oldState == null || newState == null) {
                    continue;
                }
                boolean uses = false;
                for (Column c : oldState.columns) {
                    if (c != null && c.getIdentity() == changedIdentity) {
                        uses = true;
                        break;
                    }
                }
                if (uses) {
                    affected.add(index);
                }
            }
        }
        if (affected.isEmpty()) {
            return;
        }
        boolean hasStandardIndex = false;
        for (int i = 0; i < affected.size(); i++) {
            if (affected.get(i) instanceof StandardSecondaryIndex) {
                hasStandardIndex = true;
                break;
            }
        }
        if (hasStandardIndex && hasActiveWriteTransaction(session)) {
            // Standard B-tree secondary indexes have no active-transaction
            // overlay for rekeying. Reject immediately with a real lock error
            // instead of waiting inside the publish gate (which would block
            // the other transaction's commit prepare) or writing old-type keys
            // into the rebound comparator.
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "index of " + getName(),
                    "another transaction has uncommitted changes during CHANGE TYPE rekey");
        }

        // Compute every row's old/new logical values and every index old/new
        // key before mutating any map.
        ArrayList<RekeyRow> rows = new ArrayList<>();
        beginAlterSuppression();
        try {
            HashSet<Long> seenRowKeys = new HashSet<>();
            for (Row row : getVisibleRowsForChangeTypeRollback(session)) {
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                Value[] oldValues = getRowValuesForValidation(session, row, oldVersion,
                        new Column.AlterValidationContext(session));
                if (oldValues == null) {
                    continue;
                }
                Value[] newValues = oldValues.clone();
                Value v = newValues[changedPosition];
                newValues[changedPosition] = v == null ? ValueNull.INSTANCE
                        : newColumns[changedPosition].convert(v);
                rows.add(new RekeyRow(row.getKey(), oldValues, newValues));
            }
        } finally {
            endAlterSuppression();
        }
        // Even when no visible rows exist, standard secondary indexes may
        // contain old-type tombstones or uncommitted entries from other
        // transactions (hash overlays are handled by the hash rekey tasks
        // below). Do not skip standard index rekeying on an empty row list.

        // Validate every affected index (visible-row unique keys and hash base
        // /active-transaction overlay conversions) before mutating any map.
        for (int idx = 0; idx < affected.size(); idx++) {
            Index index = affected.get(idx);
            if (index instanceof StandardSecondaryIndex) {
                validateStandardRekeyRows((StandardSecondaryIndex) index, rows, newColumns, true);
            } else if (index instanceof HashIndex) {
                validateHashRekeyRows(index, rows, newColumns, true);
            }
        }
        ArrayList<HashRekeyTask> hashTasks = prepareHashRekeyTasks(affected, rows, oldColumns,
                newColumns, true, false, session, oldVersion);
        validateHashRekeyTasks(hashTasks);
        ArrayList<StandardSecondaryIndex> appliedStandard = new ArrayList<>();
        try {
            for (int idx = 0; idx < affected.size(); idx++) {
                Index index = affected.get(idx);
                if (index instanceof StandardSecondaryIndex) {
                    StandardSecondaryIndex ssi = (StandardSecondaryIndex) index;
                    rebuildStandardIndex(session, ssi, rows, newColumns, true);
                    appliedStandard.add(ssi);
                }
            }
            applyHashRekeyTasks(hashTasks);
        } catch (RuntimeException e) {
            for (int i = appliedStandard.size() - 1; i >= 0; i--) {
                try {
                    rebuildStandardIndex(session, appliedStandard.get(i), rows, oldColumns, false);
                } catch (RuntimeException ignore) {
                }
            }
            throw e;
        }
    }

    /**
     * Reverse a just-applied CHANGE TYPE index rekey when a later publish step
     * (for example meta update) fails before the DDL completes. Recomputes the
     * old-layout keys from each physical row (preferring the still-old physical
     * value when the row was not materialized) and reverses hash rekey tasks.
     */
    private boolean addRollbackRekeyRow(ServerSession session, Row row, Column[] oldColumns,
            Column[] newColumns, int oldVersion, int newVersion, int changedPosition,
            Column oldCol, Column newCol, boolean hasStandardIndex, ArrayList<RekeyRow> plans) {
        if (row == null || row.getColumns() == null) {
            return false;
        }
        if (isActiveOtherTransactionSnapshotCopy(row, session)) {
            // Another active transaction's uncommitted row: only the committed
            // base value may participate in rollback rekey.
            if (hasStandardIndex || isActiveRowOnNewLayout(row, oldColumns, newColumns,
                    changedPosition, newVersion)) {
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                        "table " + getName() + " (CHANGE TYPE rollback)",
                        "another transaction has uncommitted changes on table " + getName());
            }
        }
        // Rows may still carry an older physical layout than oldColumns
        // (stacked DROP/ADD/DROP that was deferred or not materialized). Replay
        // the alter history to the oldColumns logical layout instead of skipping
        // the row, otherwise the hash rollback loses the exact old-type visible
        // key and falls back to a lossy reverse conversion.
        Column.AlterValidationContext oldContext = new Column.AlterValidationContext(session);
        oldContext.setTargetColumnCount(this, oldColumns.length);
        BitSet deferredSlots = new BitSet();
        Value[] oldTarget = getRowValuesForBuild(session, row, oldVersion, oldContext,
                deferredSlots);
        if (oldTarget == null || oldTarget.length != oldColumns.length) {
            Column.AlterValidationContext retryContext = new Column.AlterValidationContext(
                    session);
            retryContext.setTargetColumnCount(this, oldColumns.length);
            oldTarget = getRowValuesForValidation(session, row, oldVersion, retryContext);
        }
        if (oldTarget == null || oldTarget.length != oldColumns.length) {
            return false;
        }
        Value[] currentLogical = oldTarget.clone();
        Value v = oldTarget[changedPosition];
        currentLogical[changedPosition] = v == null ? ValueNull.INSTANCE : newCol.convert(v);
        plans.add(new RekeyRow(row.getKey(), oldTarget, currentLogical));
        return true;
    }

    public void rollbackChangeTypeRekey(ServerSession session, Column[] oldColumns,
            Column[] newColumns, int changedPosition, int oldVersion, int newVersion) {
        if (oldColumns == null || newColumns == null || changedPosition < 0
                || changedPosition >= oldColumns.length
                || changedPosition >= newColumns.length) {
            return;
        }
        ArrayList<Index> affected = findChangeTypeAffectedIndexes(oldColumns, newColumns,
                changedPosition);
        if (affected.isEmpty()) {
            return;
        }
        Column oldCol = oldColumns[changedPosition];
        Column newCol = newColumns[changedPosition];
        ArrayList<RekeyRow> plans = new ArrayList<>();
        long tid = currentTransactionId(session);
        boolean hasStandardIndex = hasStandardSecondaryIndex(affected);
        if (hasStandardIndex && hasActiveWriteTransaction(session)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "index of " + getName(),
                    "another transaction has uncommitted changes during CHANGE TYPE rollback");
        }
        beginAlterSuppression();
        try {
            HashSet<Long> seenRowKeys = new HashSet<>();
            for (Row row : getVisibleRowsForChangeTypeRollback(session)) {
                if (addRollbackRekeyRow(session, row, oldColumns, newColumns, oldVersion,
                        newVersion, changedPosition, oldCol, newCol, hasStandardIndex, plans)) {
                    seenRowKeys.add(Long.valueOf(row.getKey()));
                }
            }
            // When the DDL session itself has an uncommitted DELETE/UPDATE that
            // hides a committed row from its own visible cursor, the physical row
            // must still participate in the rollback plan so its committed old
            // key is restored in the hash base.
            try {
                for (Row row : getPhysicalRows(session, tid)) {
                    if (row == null || row.getColumns() == null
                            || seenRowKeys.contains(Long.valueOf(row.getKey()))) {
                        continue;
                    }
                    addRollbackRekeyRow(session, row, oldColumns, newColumns, oldVersion,
                            newVersion, changedPosition, oldCol, newCol, hasStandardIndex,
                            plans);
                }
            } catch (RuntimeException e) {
                // Another active writer (hash-only) is coordinated through its
                // overlay/snapshot copy in the visible scan; physical fallback is
                // only needed for rows hidden by the DDL session's own overlay.
                if (!isRetryableLayoutConcurrencyError(e))
                    throw e;
            }
            validateRollbackIndexKeys(affected, plans, oldColumns);
            for (int i = 0; i < affected.size(); i++) {
                Index index = affected.get(i);
                if (index instanceof StandardSecondaryIndex) {
                    validateStandardRekeyRows((StandardSecondaryIndex) index, plans, oldColumns,
                            false);
                } else if (index instanceof HashIndex) {
                    validateHashRekeyRows(index, plans, oldColumns, false);
                }
            }
            ArrayList<HashRekeyTask> hashTasks = prepareHashRekeyTasks(affected, plans, newColumns,
                    oldColumns, false, true, session, tid, oldVersion);
            validateHashRekeyTasks(hashTasks);
            ArrayList<StandardSecondaryIndex> appliedStandard = new ArrayList<>();
            try {
                for (int i = 0; i < affected.size(); i++) {
                    Index index = affected.get(i);
                    if (index instanceof StandardSecondaryIndex) {
                        StandardSecondaryIndex ssi = (StandardSecondaryIndex) index;
                        rebuildStandardIndex(session, ssi, plans, oldColumns, false);
                        appliedStandard.add(ssi);
                    }
                }
                applyHashRekeyTasks(hashTasks);
            } catch (RuntimeException e) {
                for (int i = appliedStandard.size() - 1; i >= 0; i--) {
                    try {
                        rebuildStandardIndex(session, appliedStandard.get(i), plans, newColumns,
                                true);
                    } catch (RuntimeException ignore) {
                    }
                }
                throw e;
            }
        } finally {
            endAlterSuppression();
        }
    }

    /**
     * Rebuild one standard secondary index map so it contains exactly the keys
     * for the given rows in the target layout. All existing map entries
     * (including old-layout tombstones from earlier DML) are removed before
     * the target-layout keys are inserted; the publish gate keeps statements
     * out during the rebuild.
     */
    private void rebuildStandardIndex(ServerSession session, StandardSecondaryIndex index,
            ArrayList<RekeyRow> rows, Column[] targetColumns, boolean targetIsNew) {
        rebuildStandardIndex(session, index, rows, targetColumns, targetIsNew, false);
    }

    private void rebuildStandardIndex(ServerSession session, StandardSecondaryIndex index,
            ArrayList<RekeyRow> rows, Column[] targetColumns, boolean targetIsNew,
            boolean dropUnknownLiveRows) {
        IndexBase.RebindState targetState = index.prepareRebindColumns(targetColumns);
        if (targetState == null) {
            return;
        }
        int size = rows.size();
        IndexKey[] newKeys = new IndexKey[size];
        HashMap<Long, Integer> targetRowIndexes = new HashMap<>(size * 2);
        for (int i = 0; i < size; i++) {
            RekeyRow rr = rows.get(i);
            Value[] values = targetIsNew ? rr.newValues : rr.oldValues;
            newKeys[i] = index.convertToKey(rr.rowKey, values, targetState.indexColumns);
            if (newKeys[i] == null) {
                throw DbException.getInternalError("Unable to compute change type index key for "
                        + getName() + ", index=" + index.getName() + ", rowKey=" + rr.rowKey);
            }
            targetRowIndexes.put(Long.valueOf(rr.rowKey), Integer.valueOf(i));
        }
        StorageMap<IndexKey, IndexKey> raw = index.getStorageMap();
        ArrayList<IndexKey> existingKeys = new ArrayList<>();
        ArrayList<IndexKey> removedKeys = new ArrayList<>();
        ArrayList<IndexKey> preservedKeys = new ArrayList<>();
        StorageMapCursor<IndexKey, IndexKey> mapCursor = raw.cursor();
        while (mapCursor.next()) {
            IndexKey existing = mapCursor.getKey();
            if (existing == null || IndexKey.isBuildMarker(existing)) {
                continue;
            }
            Lock lock = existing.getLock();
            Transaction owner = lock == null ? null : lock.getTransaction();
            if (isOwnerActiveOtherTransaction(owner, session)) {
                // Another active transaction still has an uncommitted index
                // entry. Never delete/overwrite it or use the control-flow
                // LOCKED_EXCEPTION (which callers may swallow and hang): throw
                // a real lock/conflict error so the DDL fails atomically.
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                        "index " + index.getName() + " ON " + getSQL(),
                        "another transaction has uncommitted index changes on " + getName());
            }
            existingKeys.add(existing);
            boolean isTargetRow = targetRowIndexes.containsKey(Long.valueOf(existing.getKey()));
            boolean isTombstone = existing.getLockedValue() == null;
            if (isTargetRow || isTombstone || dropUnknownLiveRows) {
                removedKeys.add(existing);
            } else {
                // Existing live entry for a row not present in the processed
                // row plan (for example a row skipped because of a lock or an
                // unprocessed row): preserve it instead of wiping the whole map
                // and refilling an incomplete set.
                preservedKeys.add(existing);
            }
        }
        // Validate target unique keys against each other and against preserved
        // live entries before mutating the map.
        if (index.getIndexType().isUnique()) {
            TreeSet<Value[]> seen = newTypeSafeKeySet(this);
            for (int i = 0; i < preservedKeys.size(); i++) {
                Value[] key = preservedKeys.get(i).getColumns();
                if (hasAnyNull(key) && !index.getIndexType().isNullsNotDistinct()) {
                    continue;
                }
                if (!seen.add(key)) {
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            index.getName() + " ON " + getSQL());
                }
            }
            for (int i = 0; i < size; i++) {
                Value[] key = newKeys[i].getColumns();
                if (hasAnyNull(key) && !index.getIndexType().isNullsNotDistinct()) {
                    continue;
                }
                if (!seen.add(key)) {
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            index.getName() + " ON " + getSQL());
                }
            }
        }
        ArrayList<IndexKey> addedKeys = new ArrayList<>(size);
        try {
            for (int i = 0; i < removedKeys.size(); i++) {
                raw.remove(removedKeys.get(i));
            }
            for (int i = 0; i < size; i++) {
                IndexKey existing = raw.get(newKeys[i]);
                if (existing != null && existing.getKey() != rows.get(i).rowKey
                        && existing.getLockedValue() != null) {
                    throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                            index.getName() + " ON " + getSQL());
                }
                raw.put(newKeys[i], newKeys[i]);
                addedKeys.add(newKeys[i]);
            }
        } catch (RuntimeException e) {
            try {
                for (int i = 0; i < addedKeys.size(); i++) {
                    raw.remove(addedKeys.get(i));
                }
                for (int i = 0; i < removedKeys.size(); i++) {
                    IndexKey old = removedKeys.get(i);
                    if (old.getLockedValue() == null) {
                        old.setDeleted(true);
                    }
                    raw.put(old, old);
                }
            } catch (RuntimeException ignore) {
            }
            throw e;
        }
    }

    private static boolean hasAnyNull(Value[] key) {
        if (key == null) {
            return true;
        }
        for (int i = 0; i < key.length; i++) {
            if (key[i] == null || key[i] == ValueNull.INSTANCE) {
                return true;
            }
        }
        return false;
    }

    private ArrayList<Index> findChangeTypeAffectedIndexes(Column[] oldColumns,
            Column[] newColumns, int changedPosition) {
        ArrayList<Index> affected = new ArrayList<>();
        ArrayList<Index> indexes = getIndexes();
        if (indexes == null || changedPosition < 0 || changedPosition >= oldColumns.length) {
            return affected;
        }
        long changedIdentity = oldColumns[changedPosition].getIdentity();
        for (int i = 0; i < indexes.size(); i++) {
            Index index = indexes.get(i);
            if (index.getIndexType().isDelegate() || !(index instanceof IndexBase)) {
                continue;
            }
            IndexBase ib = (IndexBase) index;
            IndexBase.RebindState oldState = ib.prepareRebindColumns(oldColumns);
            IndexBase.RebindState newState = ib.prepareRebindColumns(newColumns);
            if (oldState == null || newState == null) {
                continue;
            }
            boolean uses = false;
            for (Column c : oldState.columns) {
                if (c != null && c.getIdentity() == changedIdentity) {
                    uses = true;
                    break;
                }
            }
            if (uses) {
                affected.add(index);
            }
        }
        return affected;
    }

    private void validateRollbackIndexKeys(ArrayList<Index> affected, ArrayList<RekeyRow> plans,
            Column[] oldColumns) {
        for (int idx = 0; idx < affected.size(); idx++) {
            Index index = affected.get(idx);
            if (index instanceof StandardSecondaryIndex) {
                StandardSecondaryIndex ssi = (StandardSecondaryIndex) index;
                IndexBase.RebindState oldState = ssi.prepareRebindColumns(oldColumns);
                if (oldState == null) {
                    continue;
                }
                TreeSet<Value[]> seen = null;
                if (ssi.getIndexType().isUnique()) {
                    seen = newTypeSafeKeySet(this);
                }
                for (int i = 0; i < plans.size(); i++) {
                    RekeyRow rr = plans.get(i);
                    IndexKey key = ssi.convertToKey(rr.rowKey, rr.oldValues,
                            oldState.indexColumns);
                    if (key == null) {
                        throw DbException.getInternalError(
                                "Unable to compute rollback change type index key for " + getName()
                                        + ", index=" + ssi.getName() + ", rowKey=" + rr.rowKey);
                    }
                    if (seen != null) {
                        Value[] cols = key.getColumns();
                        boolean anyNull = false;
                        for (int j = 0; j < cols.length; j++) {
                            if (cols[j] == null || cols[j] == ValueNull.INSTANCE) {
                                anyNull = true;
                                break;
                            }
                        }
                        if (anyNull && !ssi.getIndexType().isNullsNotDistinct()) {
                            continue;
                        }
                        if (!seen.add(cols)) {
                            throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                                    ssi.getName() + " ON " + getSQL());
                        }
                    }
                }
            } else if (index instanceof HashIndex) {
                IndexBase ib = (IndexBase) index;
                IndexBase.RebindState oldState = ib.prepareRebindColumns(oldColumns);
                if (oldState == null || oldState.columns.length != 1) {
                    continue;
                }
                Column col = oldState.columns[0];
                HashSet<Value> seen = index.getIndexType().isUnique() ? new HashSet<>() : null;
                for (int i = 0; i < plans.size(); i++) {
                    RekeyRow rr = plans.get(i);
                    Value key = normalizeHashKey(col, rr.oldValues[col.getColumnId()]);
                    if (seen != null) {
                        if (key == ValueNull.INSTANCE
                                && !index.getIndexType().isNullsNotDistinct()) {
                            continue;
                        }
                        if (!seen.add(key)) {
                            throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                                    index.getName() + " ON " + getSQL());
                        }
                    }
                }
            }
        }
    }

    /**
     * Restore rows, indexes, columns, version and alter-history cache for an
     * explicit ROLLBACK of a CHANGE TYPE DDL atomically under the layout
     * publish critical section. All conversions and unique checks are computed
     * in memory first; if any fails nothing is mutated and the error is thrown
     * so the caller can propagate/mark the table unavailable instead of
     * silently leaving a half-restored layout.
     */
    public void restoreChangeTypeRollbackAtomic(ServerSession session, Column[] oldColumns,
            Column[] newColumns, int changedPosition, int oldVersion, int historyVersion,
            ArrayList<RowSnapshot> snapshots, long tid) {
        if (oldColumns == null || newColumns == null || changedPosition < 0
                || changedPosition >= oldColumns.length
                || changedPosition >= newColumns.length) {
            return;
        }
        ArrayList<Index> affected = findChangeTypeAffectedIndexes(oldColumns, newColumns,
                changedPosition);
        boolean hasStandardIndex = hasStandardSecondaryIndex(affected);
        if (hasStandardIndex && hasActiveWriteTransaction(session)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "index of " + getName(),
                    "another transaction has uncommitted changes during CHANGE TYPE rollback");
        }
        int newVersion = getVersion();
        if (newVersion < historyVersion) {
            newVersion = historyVersion;
        }
        HashMap<Long, RowSnapshot> byKey = snapshotMap(snapshots);
        ArrayList<Row> planRows = new ArrayList<>();
        ArrayList<RekeyRow> plans = new ArrayList<>();
        ServerSession readSession = session;
        ServerSession readCleanup = null;
        if (readSession == null || readSession.peekTransaction() == null) {
            // The user transaction is already closed in an explicit ROLLBACK DDL
            // action. Use a temporary read transaction for MVCC visibility instead
            // of lazily creating a transaction on the user session (which used to
            // leak an open transaction).
            readCleanup = createLayoutRestoreCleanupSession(database);
            if (readCleanup != null)
                readSession = readCleanup;
        }
        beginAlterSuppression();
        try {
            try {
            HashSet<Long> seenRowKeys = new HashSet<>();
            for (Row row : getVisibleRowsForChangeTypeRollback(readSession)) {
                Value[] physical = row.getColumns();
                if (physical == null) {
                    continue;
                }
                if (oldVersion > 0 && isRekeyDroppedRow(affected, row.getKey(), oldVersion)) {
                    // A row dropped from the committed base by an earlier
                    // stacked CHANGE TYPE must stay dropped at this intermediate
                    // layout and be restored by the outermost rollback.
                    continue;
                }
                boolean preserveOlderLayout = oldVersion > 0
                        && changedPosition < physical.length && physical[changedPosition] != null
                        && physical[changedPosition].getType() != oldColumns[changedPosition]
                                .getType()
                        && physical[changedPosition].getType() != newColumns[changedPosition]
                                .getType();
                boolean snapshotCopy = isActiveOtherTransactionSnapshotCopy(row, readSession);
                if (snapshotCopy) {
                    // Another active transaction's uncommitted row keeps its
                    // own old-layout physical state; only its committed base
                    // value participates in the rollback rekey plan.
                    if (hasStandardIndex || isActiveRowOnNewLayout(row, oldColumns, newColumns,
                            changedPosition, newVersion)) {
                        throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                                "table " + getName() + " (CHANGE TYPE rollback)",
                                "another transaction has uncommitted changes on table "
                                        + getName());
                    }
                }
                RowSnapshot snapshot = byKey.get(row.getKey());
                Value[] restoredOldEarly = null;
                try {
                    Column.AlterValidationContext oldContext = new Column.AlterValidationContext(
                            readSession);
                    oldContext.setTargetColumnCount(this, oldColumns.length);
                    restoredOldEarly = getRowValuesForValidation(readSession, row, oldVersion,
                            oldContext);
                } catch (RuntimeException ignore) {
                    restoredOldEarly = null;
                }
                Value[] currentLogical = null;
                try {
                    currentLogical = getRowValuesForValidation(readSession, row, newVersion,
                            new Column.AlterValidationContext(readSession));
                } catch (RuntimeException conversionError) {
                    if (restoredOldEarly != null
                            && restoredOldEarly.length == oldColumns.length) {
                        // The row has already been restored to the pre-change
                        // physical layout by transaction undo. An unconvertible
                        // old value must not turn rollback into a permanent
                        // layoutUnavailable failure.
                        currentLogical = restoredOldEarly.clone();
                    } else {
                        throw conversionError;
                    }
                }
                if (currentLogical == null) {
                    if (restoredOldEarly != null
                            && restoredOldEarly.length == oldColumns.length) {
                        currentLogical = restoredOldEarly.clone();
                    } else {
                        continue;
                    }
                }
                Value[] snapshotOld = mapSnapshotToColumns(snapshot, oldColumns);
                Value[] expectedNew = null;
                if (snapshotOld != null) {
                    try {
                        expectedNew = snapshotOld.clone();
                        Value v = expectedNew[changedPosition];
                        expectedNew[changedPosition] = v == null ? ValueNull.INSTANCE
                                : newColumns[changedPosition].convert(v);
                    } catch (RuntimeException e) {
                        expectedNew = null;
                    }
                }
                Value[] oldTarget = null;
                // Transaction undo runs before DDL rollback actions. If it
                // already restored this row to the old physical layout (for
                // example an UPDATE executed before ALTER COLUMN was undone),
                // that restored value is the authoritative old-type key and
                // must not be passed through the lossy new-type conversion
                // path below.
                try {
                    Value[] restoredOld = restoredOldEarly;
                    if (restoredOld != null && restoredOld.length == oldColumns.length
                            && oldColumns[changedPosition].getType() != newColumns[changedPosition]
                                    .getType()) {
                        Value oldValue = restoredOld[changedPosition];
                        Value newValue = currentLogical != null
                                && changedPosition < currentLogical.length
                                        ? currentLogical[changedPosition]
                                        : null;
                        if (oldValue != null && oldValue != ValueNull.INSTANCE
                                && oldValue.getType() == oldColumns[changedPosition].getType()
                                && (newValue == null || newValue == ValueNull.INSTANCE
                                        || newValue.getType() != oldValue.getType())) {
                            oldTarget = restoredOld.clone();
                        }
                    }
                } catch (RuntimeException ignore) {
                    // fall back to snapshot/current-value based restoration
                }
                if (oldTarget == null && snapshotOld != null && expectedNew != null
                        && sameValues(currentLogical, expectedNew)) {
                    oldTarget = snapshotOld.clone();
                } else if (oldTarget == null) {
                    oldTarget = currentLogical.clone();
                    Value v = oldTarget[changedPosition];
                    oldTarget[changedPosition] = v == null ? ValueNull.INSTANCE
                            : oldColumns[changedPosition].convert(v);
                }
                Row physicalRow = row;
                if (!snapshotCopy && isCommittedSnapshotCopy(row)) {
                    // A copy left by this transaction's already rolled-back
                    // lock: mutate the live physical row behind it.
                    Row relocated = relocateRow(row);
                    if (relocated != null && relocated.getColumns() != null) {
                        physicalRow = relocated;
                    }
                }
                planRows.add((snapshotCopy || preserveOlderLayout) ? null : physicalRow);
                plans.add(new RekeyRow(row.getKey(), oldTarget, currentLogical));
                seenRowKeys.add(Long.valueOf(row.getKey()));
            }
            // Owner uncommitted DELETE/UPDATE can hide a committed row from the
            // DDL session's visible cursor. Standard secondary indexes rebuilt
            // from an incomplete plan would lose that row permanently; include
            // the hidden physical row using its pre-change layout.
            try {
                for (Row row : getPhysicalRows(readSession, tid, true)) {
                    if (row == null
                            || seenRowKeys.contains(Long.valueOf(row.getKey()))
                            || (oldVersion > 0
                                    && isRekeyDroppedRow(affected, row.getKey(), oldVersion))
                            || (isActiveOtherTransactionSnapshotCopy(row, readSession)
                                    && !isRowLockedByTransaction(row, tid))) {
                        continue;
                    }
                    Row valueRow = row;
                    boolean tombstone = row.getColumns() == null;
                    if (row.getColumns() == null) {
                        // A row deleted by this transaction has its physical
                        // columns cleared to a tombstone; the pre-delete value
                        // is still retained by the row lock owner.
                        Value[] lockedOld = null;
                        Lock rowLock = row.getLock();
                        if (rowLock != null && rowLock.getLockOwner() != null) {
                            Object old = rowLock.getLockOwner().getOldValue();
                            if (old instanceof Value[])
                                lockedOld = (Value[]) old;
                            else if (old instanceof Row)
                                lockedOld = ((Row) old).getColumns();
                        }
                        if (lockedOld == null
                                || lockedOld.length != oldColumns.length) {
                            continue;
                        }
                        valueRow = new Row(row.getKey(), lockedOld);
                    }
                    Column.AlterValidationContext oldContext = new Column.AlterValidationContext(
                            readSession);
                    oldContext.setTargetColumnCount(this, oldColumns.length);
                    BitSet deferredSlots = new BitSet();
                    Value[] oldTarget = getRowValuesForBuild(readSession, valueRow, oldVersion,
                            oldContext, deferredSlots);
                    if (oldTarget == null || oldTarget.length != oldColumns.length) {
                        Column.AlterValidationContext retryContext = new Column.AlterValidationContext(
                                readSession);
                        retryContext.setTargetColumnCount(this, oldColumns.length);
                        oldTarget = getRowValuesForValidation(readSession, valueRow, oldVersion,
                                retryContext);
                    }
                    if (oldTarget == null || oldTarget.length != oldColumns.length) {
                        continue;
                    }
                    Value[] currentLogical = oldTarget.clone();
                    try {
                        Value v = oldTarget[changedPosition];
                        currentLogical[changedPosition] = v == null ? ValueNull.INSTANCE
                                : newColumns[changedPosition].convert(v);
                    } catch (RuntimeException ignore) {
                        currentLogical = oldTarget.clone();
                    }
                    Row physicalRow = row;
                    if (isCommittedSnapshotCopy(row)) {
                        Row relocated = relocateRow(row);
                        if (relocated != null && relocated.getColumns() != null) {
                            physicalRow = relocated;
                        }
                    }
                    // Never rewrite the physical columns of a row deleted by
                    // this transaction: that would resurrect the tombstone.
                    planRows.add(tombstone ? null : physicalRow);
                    plans.add(new RekeyRow(row.getKey(), oldTarget, currentLogical));
                    seenRowKeys.add(Long.valueOf(row.getKey()));
                }
            } catch (RuntimeException e) {
                if (!isRetryableLayoutConcurrencyError(e))
                    throw e;
            }
            } finally {
                if (readCleanup != null) {
                    closeLayoutRestoreCleanupSession(readCleanup, false);
                    readCleanup = null;
                }
            }
            validateRollbackIndexKeys(affected, plans, oldColumns);
            for (int i = 0; i < affected.size(); i++) {
                Index index = affected.get(i);
                if (index instanceof StandardSecondaryIndex) {
                    validateStandardRekeyRows((StandardSecondaryIndex) index, plans, oldColumns,
                            false);
                } else if (index instanceof HashIndex) {
                    validateHashRekeyRows(index, plans, oldColumns, false);
                }
            }
            ArrayList<HashRekeyTask> hashTasks = prepareHashRekeyTasks(affected, plans, newColumns,
                    oldColumns, false, true, session, tid, oldVersion);
            validateHashRekeyTasks(hashTasks);
            ArrayList<StandardSecondaryIndex> appliedStandard = new ArrayList<>();
            try {
                if (!plans.isEmpty()) {
                    for (int i = 0; i < affected.size(); i++) {
                        Index index = affected.get(i);
                        if (index instanceof StandardSecondaryIndex) {
                            StandardSecondaryIndex ssi = (StandardSecondaryIndex) index;
                            rebuildStandardIndex(session, ssi, plans, oldColumns, false);
                            appliedStandard.add(ssi);
                        }
                    }
                }
                applyHashRekeyTasks(hashTasks);
            } catch (RuntimeException e) {
                // Best effort: restore index maps to the pre-rollback (new
                // layout) consistent state before propagating the failure.
                for (int i = appliedStandard.size() - 1; i >= 0; i--) {
                    try {
                        rebuildStandardIndex(session, appliedStandard.get(i), plans, newColumns,
                                true);
                    } catch (RuntimeException ignore) {
                    }
                }
                throw e;
            }
            for (int i = 0; i < planRows.size(); i++) {
                Row row = planRows.get(i);
                if (row == null) {
                    continue;
                }
                row.setColumns(plans.get(i).oldValues.clone());
                disarmRowMetaVersionUndos(row.getKey());
                restoreRowMetaVersion(row, oldVersion);
            }
            // Restoring the physical row layout must also update (or remove)
            // the durable TABLE_ALTER_HISTORY deferred evidence; otherwise a
            // rolled-back version leaves stale negative-version evidence that
            // is reloaded after LRU eviction/restart.
            if (!plans.isEmpty()) {
                long[] restoredKeys = new long[plans.size()];
                int restoredCount = 0;
                for (int i = 0; i < planRows.size(); i++) {
                    if (planRows.get(i) != null) {
                        restoredKeys[restoredCount++] = plans.get(i).rowKey;
                    }
                }
                if (restoredCount > 0) {
                    long[] keys = restoredCount == restoredKeys.length ? restoredKeys
                            : java.util.Arrays.copyOf(restoredKeys, restoredCount);
                    // Durable row-meta evidence cleanup is a non-transactional
                    // consequence of layout restore; never attach it to an
                    // observer/user transaction whose rollback would resurrect
                    // stale deferred evidence.
                    ServerSession durableCleanup = createLayoutRestoreCleanupSession(database);
                    ServerSession durableSession = durableCleanup != null ? durableCleanup : session;
                    boolean durableOk = false;
                    try {
                        if (durableSession != null) {
                            recordRowMetaVersions(durableSession, keys, oldVersion,
                                    oldVersion > 0);
                            durableOk = true;
                        }
                    } finally {
                        if (durableCleanup != null)
                            closeLayoutRestoreCleanupSession(durableCleanup, durableOk);
                    }
                }
            }
        } finally {
            endAlterSuppression();
        }
        restoreColumns(session, oldColumns);
        setVersion(oldVersion);
        uncacheAlterHistoryRecord(historyVersion);
        if (hasStandardIndex && database != null && session != null
                && session.peekTransaction() != null) {
            // The statement-failure restore ran inside an uncommitted
            // transaction: its standard-index rebuild is transactional and can
            // miss rows restored/hidden by the transaction's own undo. Repair
            // the standard indexes once the transaction reaches its final
            // committed or rolled-back row state.
            final Column[] repairOldColumns = oldColumns;
            final Column[] repairNewColumns = newColumns;
            final int repairChangedPosition = changedPosition;
            Runnable repair = () -> {
                boolean outer = !Boolean.TRUE.equals(PENDING_STD_REPAIR_EXECUTING.get());
                if (outer) {
                    PENDING_STD_REPAIR_EXECUTING.set(Boolean.TRUE);
                }
                try {
                    if (!repairStandardIndexesAfterChangeTypeRollback(repairOldColumns,
                            repairNewColumns, repairChangedPosition)) {
                        schedulePendingStandardIndexRepair(repairOldColumns, repairNewColumns,
                                repairChangedPosition);
                    }
                } finally {
                    if (outer) {
                        PENDING_STD_REPAIR_EXECUTING.set(Boolean.FALSE);
                    }
                }
            };
            database.addTransactionActionDeferred(session, repair, repair);
        }
    }

    private void schedulePendingStandardIndexRepair(Column[] oldColumns,
            Column[] newColumns, int changedPosition) {
        synchronized (pendingStandardIndexRepairLock) {
            boolean exists = false;
            for (int i = 0; i < pendingStandardIndexRepairs.size(); i++) {
                PendingStandardIndexRepair p = pendingStandardIndexRepairs.get(i);
                if (p.oldColumns == oldColumns && p.newColumns == newColumns
                        && p.changedPosition == changedPosition) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                pendingStandardIndexRepairs.add(new PendingStandardIndexRepair(oldColumns,
                        newColumns, changedPosition));
            }
        }
        scheduleDeferredCleanup(() -> {
            retryPendingStandardIndexRepair();
            synchronized (pendingStandardIndexRepairLock) {
                return pendingStandardIndexRepairs.isEmpty();
            }
        });
    }

    private void retryPendingStandardIndexRepair() {
        if (Boolean.TRUE.equals(PENDING_STD_REPAIR_EXECUTING.get())) {
            return;
        }
        synchronized (pendingStandardIndexRepairLock) {
            if (pendingStandardIndexRepairs.isEmpty()) {
                return;
            }
        }
        PENDING_STD_REPAIR_EXECUTING.set(Boolean.TRUE);
        try {
            while (true) {
                PendingStandardIndexRepair task;
                synchronized (pendingStandardIndexRepairLock) {
                    if (pendingStandardIndexRepairs.isEmpty()) {
                        return;
                    }
                    task = pendingStandardIndexRepairs.get(0);
                }
                if (!repairStandardIndexesAfterChangeTypeRollback(task.oldColumns,
                        task.newColumns, task.changedPosition)) {
                    return;
                }
                synchronized (pendingStandardIndexRepairLock) {
                    pendingStandardIndexRepairs.remove(task);
                }
            }
        } finally {
            PENDING_STD_REPAIR_EXECUTING.set(Boolean.FALSE);
        }
    }

    protected void retryPendingStandardIndexRepairIfAny() {
        synchronized (pendingStandardIndexRepairLock) {
            if (pendingStandardIndexRepairs.isEmpty()) {
                return;
            }
        }
        retryPendingStandardIndexRepair();
    }

    private boolean repairStandardIndexesAfterChangeTypeRollback(Column[] oldColumns,
            Column[] newColumns, int changedPosition) {
        ArrayList<Index> affected = findChangeTypeAffectedIndexes(oldColumns, newColumns,
                changedPosition);
        if (!hasStandardSecondaryIndex(affected)) {
            return true;
        }
        if (hasPendingLayoutRestore()) {
            return false;
        }
        ServerSession cleanup = createLayoutRestoreCleanupSession(database);
        if (cleanup == null) {
            return false;
        }
        boolean publishLocked = false;
        boolean ok = false;
        try {
            if (!tryLockLayoutPublishNoWait(cleanup)) {
                return false;
            }
            publishLocked = true;
            int version = getVersion();
            ArrayList<RekeyRow> plans = new ArrayList<>();
            boolean complete = true;
            for (Row row : getVisibleRowsForChangeTypeRollback(cleanup)) {
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                Column.AlterValidationContext context = new Column.AlterValidationContext(
                        cleanup);
                BitSet deferredColumns = new BitSet();
                Value[] values = getRowValuesForBuild(cleanup, row, version, context,
                        deferredColumns);
                if (standardIndexUsesDeferredColumn(affected, deferredColumns)) {
                    if (!materializeRowForBuild(cleanup, row.getKey())) {
                        complete = false;
                        continue;
                    }
                    Row refreshed = getRow(cleanup, row.getKey());
                    if (refreshed != null) {
                        row = refreshed;
                    }
                    context = new Column.AlterValidationContext(cleanup);
                    deferredColumns = new BitSet();
                    values = getRowValuesForBuild(cleanup, row, version, context,
                            deferredColumns);
                }
                if (values == null || values.length != getColumns().length
                        || standardIndexUsesDeferredColumn(affected, deferredColumns)) {
                    complete = false;
                    continue;
                }
                plans.add(new RekeyRow(row.getKey(), values, values));
            }
            if (!complete) {
                return false;
            }
            Column[] targetColumns = getColumns();
            if (getVersion() != version || getColumns() != targetColumns) {
                return false;
            }
            for (int i = 0; i < affected.size(); i++) {
                if (affected.get(i) instanceof StandardSecondaryIndex) {
                    rebuildStandardIndex(cleanup, (StandardSecondaryIndex) affected.get(i),
                            plans, targetColumns, false, true);
                }
            }
            cleanup.commit();
            ok = true;
            return true;
        } catch (RuntimeException e) {
            if (isRetryableLayoutConcurrencyError(e)) {
                return false;
            }
            markLayoutUnavailable(e);
            return true;
        } finally {
            if (publishLocked) {
                unlockLayoutPublish();
            }
            closeLayoutRestoreCleanupSession(cleanup, ok);
        }
    }

    private static boolean standardIndexUsesDeferredColumn(ArrayList<Index> affected,
            BitSet deferredColumns) {
        if (deferredColumns == null || deferredColumns.isEmpty()) {
            return false;
        }
        for (int i = 0; i < affected.size(); i++) {
            Index index = affected.get(i);
            if (!(index instanceof StandardSecondaryIndex)) {
                continue;
            }
            int[] ids = index.getColumnIds();
            if (ids == null) {
                return true;
            }
            for (int j = 0; j < ids.length; j++) {
                if (ids[j] >= 0 && deferredColumns.get(ids[j])) {
                    return true;
                }
            }
        }
        return false;
    }

    public void validateUniqueAfterChangeType(ServerSession session, Column[] targetColumns,
            int targetVersion) {
        if (targetColumns == null || session == null || session.getDatabase().isStarting()) {
            return;
        }
        ArrayList<Index> indexes = getIndexes();
        if (indexes == null || indexes.size() <= 1) {
            return;
        }
        ArrayList<Index> checkIndexes = new ArrayList<>();
        ArrayList<int[]> checkIds = new ArrayList<>();
        for (int i = 0; i < indexes.size(); i++) {
            Index index = indexes.get(i);
            if (!index.getIndexType().isUnique()) {
                continue;
            }
            int[] ids = index.getColumnIds();
            if (ids == null || ids.length == 0) {
                continue;
            }
            boolean valid = true;
            for (int id : ids) {
                if (id < 0 || id >= targetColumns.length) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                continue;
            }
            checkIndexes.add(index);
            checkIds.add(ids);
        }
        if (checkIndexes.isEmpty()) {
            return;
        }
        Object[] keySets = new Object[checkIndexes.size()];
        for (int i = 0; i < checkIndexes.size(); i++) {
            Index index = checkIndexes.get(i);
            int[] ids = checkIds.get(i);
            if (index.getIndexType().isHash() && ids.length == 1) {
                keySets[i] = new HashSet<Value>();
            } else {
                keySets[i] = newTypeSafeKeySet(this);
            }
        }
        Index scan = getScanIndex(session);
        if (scan == null) {
            return;
        }
        beginAlterSuppression();
        try {
            Cursor cursor = scan.find(session, null, null);
            while (cursor.next()) {
                Row row = cursor.get();
                if (row == null || row.getColumns() == null) {
                    continue;
                }
                Value[] converted = getRowValuesForValidation(session, row, targetVersion,
                        new Column.AlterValidationContext(session));
                if (converted == null) {
                    continue;
                }
                if (converted.length != targetColumns.length) {
                    throw DbException.getInternalError(
                            "Converted row length mismatch for table " + getName() + " (id="
                                    + getId() + "): converted=" + converted.length
                                    + ", targetColumns=" + targetColumns.length
                                    + ", targetVersion=" + targetVersion);
                }
                for (int i = 0; i < checkIndexes.size(); i++) {
                    Index index = checkIndexes.get(i);
                    int[] ids = checkIds.get(i);
                    Value[] key = new Value[ids.length];
                    boolean anyNull = false;
                    for (int j = 0; j < ids.length; j++) {
                        Value v = converted[ids[j]];
                        if (v == null || v == ValueNull.INSTANCE) {
                            key[j] = ValueNull.INSTANCE;
                            anyNull = true;
                        } else {
                            Column column = targetColumns[ids[j]];
                            if (column != null) {
                                Value cv = column.convert(v);
                                if (cv != null) {
                                    v = cv;
                                }
                            }
                            key[j] = v;
                        }
                    }
                    boolean nullsNotDistinct = index.getIndexType().isNullsNotDistinct();
                    if (anyNull && !nullsNotDistinct) {
                        continue;
                    }
                    boolean duplicate;
                    if (keySets[i] instanceof HashSet) {
                        @SuppressWarnings("unchecked")
                        HashSet<Value> set = (HashSet<Value>) keySets[i];
                        duplicate = !set.add(key[0]);
                    } else {
                        @SuppressWarnings("unchecked")
                        TreeSet<Value[]> set = (TreeSet<Value[]>) keySets[i];
                        duplicate = !set.add(key);
                    }
                    if (duplicate) {
                        throw DbException.get(ErrorCode.DUPLICATE_KEY_1,
                                index.getName() + " ON " + getSQL());
                    }
                }
            }
        } finally {
            endAlterSuppression();
        }
    }

    /**
     * Build a canonical key string for a composite value array using the
     * table's value comparison semantics. Prefer {@link #newTypeSafeKeySet(Table)}
     * for validation because comparator-based sets are exact for CompareMode
     * collation and cross-type conversions.
     */
    public static String canonicalKey(Table table, Value[] values) {
        StringBuilder buff = new StringBuilder();
        for (Value value : values) {
            if (value == null || value == ValueNull.INSTANCE) {
                buff.append("N;");
                continue;
            }
            Value v = value;
            int type = v.getType();
            String s;
            switch (type) {
            case Value.BOOLEAN:
                s = v.getBoolean() ? "1" : "0";
                buff.append("D:").append(s.length()).append(':').append(s).append(';');
                continue;
            case Value.BYTE:
            case Value.SHORT:
            case Value.INT:
            case Value.LONG:
            case Value.DECIMAL:
                s = v.getBigDecimal().stripTrailingZeros().toPlainString();
                if ("-0".equals(s)) {
                    s = "0";
                }
                buff.append("D:").append(s.length()).append(':').append(s).append(';');
                continue;
            case Value.FLOAT:
            case Value.DOUBLE: {
                double d = v.getDouble();
                if (Double.isNaN(d)) {
                    s = "NaN";
                } else if (Double.isInfinite(d)) {
                    s = d > 0 ? "Infinity" : "-Infinity";
                } else {
                    s = java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                    if ("-0".equals(s)) {
                        s = "0";
                    }
                }
                buff.append("D:").append(s.length()).append(':').append(s).append(';');
                continue;
            }
            case Value.STRING:
            case Value.STRING_FIXED:
                s = canonicalString(table, v.getString(), false);
                buff.append("S:").append(s.length()).append(':').append(s).append(';');
                continue;
            case Value.STRING_IGNORECASE:
                s = canonicalString(table, v.getString(), true);
                buff.append("I:").append(s.length()).append(':').append(s).append(';');
                continue;
            case Value.BYTES:
            case Value.BLOB:
            case Value.UUID:
                s = formatHex(v.getBytesNoCopy());
                buff.append("B:").append(s.length()).append(':').append(s).append(';');
                continue;
            default:
                s = v.getSQL();
                buff.append(type).append(':').append(s.length()).append(':').append(s).append(';');
            }
        }
        return buff.toString();
    }

    private static String canonicalString(Table table, String s, boolean ignoreCase) {
        CompareMode mode = table.getCompareMode();
        String name = mode.getName();
        if (name != null && !CompareMode.OFF.equals(name)) {
            Collator collator = CompareMode.getCollator(name);
            if (collator != null) {
                collator.setStrength(mode.getStrength());
                String keyInput = ignoreCase ? s.toUpperCase() : s;
                CollationKey key = collator.getCollationKey(keyInput);
                return formatHex(key.toByteArray());
            }
        }
        return ignoreCase ? s.toUpperCase() : s;
    }

    private static String formatHex(byte[] bytes) {
        if (bytes == null) {
            return "";
        }
        StringBuilder buff = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            buff.append(Character.forDigit((b >> 4) & 0xF, 16));
            buff.append(Character.forDigit(b & 0xF, 16));
        }
        return buff.toString();
    }

    /**
     * Comparator-based key set whose equality follows Table.compareTypeSafe
     * exactly, including CompareMode collation, DECIMAL scale differences,
     * case-insensitive strings and cross-type conversion.
     */
    public static TreeSet<Value[]> newTypeSafeKeySet(Table table) {
        return new TreeSet<>(new Comparator<Value[]>() {
            @Override
            public int compare(Value[] a, Value[] b) {
                return compareKeysTypeSafe(table, a, b);
            }
        });
    }

    public static int compareKeysTypeSafe(Table table, Value[] a, Value[] b) {
        if (a == b) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int c = compareValueTypeSafe(table, a[i], b[i]);
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    private static int compareValueTypeSafe(Table table, Value a, Value b) {
        boolean an = a == null || a == ValueNull.INSTANCE;
        boolean bn = b == null || b == ValueNull.INSTANCE;
        if (an || bn) {
            if (an && bn) {
                return 0;
            }
            return an ? -1 : 1;
        }
        return table.compareTypeSafe(a, b);
    }

    /**
     * Rename a column of this table.
     *
     * @param column the column to rename
     * @param newName the new column name
     */
    public void renameColumn(Column column, String newName) {
        layoutLock.writeLock().lock();
        try {
            for (Column c : columns) {
                if (c == column) {
                    continue;
                }
                if (database.equalsIdentifiers(c.getName(), newName)) {
                    throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, newName);
                }
            }
            HashMap<String, Column> newMap = database.newStringMap();
            newMap.putAll(columnMap);
            newMap.remove(column.getName());
            column.rename(newName);
            newMap.put(newName, column);
            columnMap = newMap;
            renameIndexColumnReferences(column, newName);
        } finally {
            layoutLock.writeLock().unlock();
        }
    }

    private void renameIndexColumnReferences(Column column, String newName) {
        long identity = column.getIdentity();
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            for (int i = 0; i < indexes.size(); i++) {
                Index index = indexes.get(i);
                if (index instanceof IndexBase) {
                    renameIndexColumns(((IndexBase) index).getIndexColumns(), column, identity,
                            newName);
                }
            }
        }
        if (constraints != null) {
            for (int i = 0; i < constraints.size(); i++) {
                Constraint c = constraints.get(i);
                if (c instanceof ConstraintUnique) {
                    renameIndexColumns(((ConstraintUnique) c).getColumns(), column, identity,
                            newName);
                } else if (c instanceof ConstraintReferential) {
                    ConstraintReferential ref = (ConstraintReferential) c;
                    if (ref.getTable() == this) {
                        renameIndexColumns(ref.getColumns(), column, identity, newName);
                    }
                    if (ref.getRefTable() == this) {
                        renameIndexColumns(ref.getRefColumns(), column, identity, newName);
                    }
                }
            }
        }
        Schema schema = getSchema();
        if (schema != null) {
            ArrayList<Table> tables = schema.getAllTablesAndViewsForDdl(null);
            if (tables != null) {
                for (int i = 0; i < tables.size(); i++) {
                    Table t = tables.get(i);
                    if (t == null || t == this || t.getConstraints() == null) {
                        continue;
                    }
                    ArrayList<Constraint> cs = t.getConstraints();
                    for (int j = 0; j < cs.size(); j++) {
                        Constraint c = cs.get(j);
                        if (c instanceof ConstraintReferential) {
                            ConstraintReferential ref = (ConstraintReferential) c;
                            if (ref.getRefTable() == this) {
                                renameIndexColumns(ref.getRefColumns(), column, identity, newName);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void renameIndexColumns(IndexColumn[] indexColumns, Column column,
            long identity, String newName) {
        if (indexColumns == null) {
            return;
        }
        for (int i = 0; i < indexColumns.length; i++) {
            IndexColumn ic = indexColumns[i];
            if (ic == null) {
                continue;
            }
            if (ic.column == column || (ic.column != null && ic.column.getIdentity() == identity)) {
                ic.columnName = newName;
            }
        }
    }

    public ArrayList<TableView> getViews() {
        return views;
    }

    /**
     * All tables whose layout/storage maps may be touched when this table is
     * dropped (itself plus constraint parent/child tables whose owned indexes
     * may be dropped while removing constraints).
     */
    public Table[] getDropRelatedTables(ServerSession session) {
        ArrayList<Table> related = new ArrayList<>();
        related.add(this);
        if (constraints != null) {
            for (int i = 0; i < constraints.size(); i++) {
                Constraint c = constraints.get(i);
                if (c == null) {
                    continue;
                }
                Table ct = c.getTable();
                if (ct != null && !related.contains(ct)) {
                    related.add(ct);
                }
                if (c instanceof ConstraintReferential) {
                    Table rt = c.getRefTable();
                    if (rt != null && !related.contains(rt)) {
                        related.add(rt);
                    }
                }
            }
        }
        return related.toArray(new Table[0]);
    }

    @Override
    public void removeChildrenAndResources(ServerSession session, DbObjectLock lock) {
        while (views != null && views.size() > 0) {
            TableView view = views.get(0);
            views.remove(0);
            schema.remove(session, view, lock);
        }
        while (true) {
            TriggerObject trigger;
            synchronized (this) {
                if (triggers == null || triggers.isEmpty()) {
                    break;
                }
                trigger = triggers.remove(0);
            }
            schema.remove(session, trigger, lock);
        }
        while (constraints != null && constraints.size() > 0) {
            Constraint constraint = constraints.get(0);
            constraints.remove(0);
            schema.remove(session, constraint, lock);
        }
        if (fireConstraints != null) {
            fireConstraints = null;
        }
        // Always use the DDL-aware view so uncommitted grants revoked/changed
        // in the same transaction are also cleaned up consistently.
        boolean localTempCleanup = isTemporary() && lock == null;
        ArrayList<Right> rights = database.getAllRightsForDdl(
                localTempCleanup ? null : session);
        for (Right right : rights) {
            if (right != null && !right.isInvalid() && right.getGrantedObject() == this) {
                database.removeDatabaseObject(localTempCleanup ? null : session, right, lock);
            }
        }
        // must delete sequences later (in case there is a power failure
        // before removing the table object)
        while (sequences != null && sequences.size() > 0) {
            Sequence sequence = sequences.remove(0);
            // Defensively drop duplicate entries for the same logical sequence
            // (two columns of the same table may reference the same sequence).
            for (int i = sequences.size() - 1; i >= 0; i--) {
                if (sameSequence(sequences.get(i), sequence)) {
                    sequences.remove(i);
                }
            }
            // 清除字段对Sequence的引用，否则Sequence是无法删除的
            for (Column c : getColumns()) {
                if (sameSequence(c.getSequence(), sequence)) {
                    c.setSequence(null);
                    c.setDefaultExpression(session, null);
                }
            }
            if (!isTemporary()) {
                // only remove if no other table depends on this sequence
                // this is possible when calling ALTER TABLE ALTER COLUMN
                if (database.getDependentTable(session, sequence, this) == null) {
                    schema.remove(session, sequence, lock);
                }
            } else if (sequence.isTemporary()) {
                final Sequence tempSequence = sequence;
                final int sequenceId = tempSequence.getId();
                final long sequenceToken = sequenceId > 0 && database != null
                        ? database.getObjectIdToken(sequenceId)
                        : 0L;
                Runnable cleanup = () -> {
                    tempSequence.invalidate();
                    if (sequenceId > 0 && database != null) {
                        try {
                            database.clearObjectId(sequenceId, tempSequence, sequenceToken);
                        } catch (Throwable ignore) {
                        }
                    }
                };
                if (isGlobalTemporary() && session != null && lock != null) {
                    // Deferred DROP TABLE can roll back; invalidate only after
                    // the drop commits so rollback keeps a usable sequence.
                    addDdlCommitAction(session, lock, cleanup);
                } else {
                    cleanup.run();
                }
            }
        }
    }

    /**
     * Check that this column is not referenced by a multi-column constraint or
     * multi-column index. If it is, an exception is thrown. Single-column
     * references and indexes are dropped.
     *
     * @param session the session
     * @param col the column
     * @throws DbException if the column is referenced by multi-column
     *             constraints or indexes
     */
    public void dropSingleColumnConstraintsAndIndexes(ServerSession session, Column col,
            DbObjectLock lock) {
        ArrayList<Constraint> constraintsToDrop = Utils.newSmallArrayList();
        if (constraints != null) {
            for (int i = 0, size = constraints.size(); i < size; i++) {
                Constraint constraint = constraints.get(i);
                HashSet<Column> columns = constraint.getReferencedColumns(this);
                if (!columns.contains(col)) {
                    continue;
                }
                if (columns.size() == 1) {
                    constraintsToDrop.add(constraint);
                } else {
                    throw DbException.get(ErrorCode.COLUMN_IS_REFERENCED_1, constraint.getSQL());
                }
            }
        }
        ArrayList<Index> indexesToDrop = Utils.newSmallArrayList();
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            for (int i = 0, size = indexes.size(); i < size; i++) {
                Index index = indexes.get(i);
                if (index.getCreateSQL() == null) {
                    continue;
                }
                if (index.getColumnIndex(col) < 0) {
                    continue;
                }
                if (index.getColumns().length == 1) {
                    indexesToDrop.add(index);
                } else {
                    throw DbException.get(ErrorCode.COLUMN_IS_REFERENCED_1, index.getSQL());
                }
            }
        }
        HashMap<Table, ConstraintListSnapshot> constraintSnapshots = new HashMap<>();
        for (Constraint c : constraintsToDrop) {
            snapshotConstraintLists(constraintSnapshots, c.getTable());
            snapshotConstraintLists(constraintSnapshots, c.getRefTable());
        }
        for (Constraint c : constraintsToDrop) {
            dropConstraintTransactionally(session, c, lock);
        }
        for (Index i : indexesToDrop) {
            // the index may already have been dropped when dropping the constraint
            if (getIndexes().contains(i)) {
                dropIndexTransactionally(session, i, lock);
            }
        }
        if (!constraintSnapshots.isEmpty()) {
            addDdlAction(session, lock, () -> {
                for (Map.Entry<Table, ConstraintListSnapshot> entry : constraintSnapshots
                        .entrySet()) {
                    entry.getKey().restoreConstraints(entry.getValue());
                }
            }, null);
        }
    }

    private void snapshotConstraintLists(HashMap<Table, ConstraintListSnapshot> snapshots,
            Table table) {
        if (table != null && !snapshots.containsKey(table)) {
            snapshots.put(table, table.snapshotConstraints());
        }
    }

    protected static void snapshotConstraintOwnership(HashMap<Constraint, Object> states,
            Table table) {
        if (table == null) {
            return;
        }
        ArrayList<Constraint> list = table.constraints;
        if (list != null) {
            for (Constraint c : list) {
                if (!states.containsKey(c)) {
                    states.put(c, c.snapshotIndexOwnership());
                }
            }
        }
    }

    /**
     * Logically drop an index in the current transaction. The table lists,
     * schema map and metadata are updated transactionally, while the
     * destructive storage-map delete, IndexOperator close and invalidation are
     * deferred until commit. Rollback only restores the table index lists.
     */
    public void dropIndexTransactionally(ServerSession session, Index index, DbObjectLock lock) {
        if (index == null) {
            return;
        }
        if (isTemporary() && !isGlobalTemporary()) {
            schema.remove(session, index, lock);
            return;
        }
        boolean publishLocked = false;
        Transaction dropOwner = null;
        try {
            // Serialize index detach against active statements and other DDL:
            // active layout leases drain first, new statements are blocked by
            // the publish gate, and uncommitted writers are rejected before the
            // index is detached from the table lists.
            acquireLayoutPublishForDdl(session, "DROP INDEX");
            publishLocked = true;
            Object indexState = snapshotIndexState();
            Schema indexSchema = index.getSchema();
            TransactionalDbObjects dbObjects = indexSchema
                    .getTransactionalDbObjectsArray()[DbObjectType.INDEX.value];
            String indexName = index.getName();
            final int indexId = index.getId();
            final String indexSql = index.getCreateSQL();
            final long snapshotVersion = session.getTransaction().getTransactionId();
            final Transaction snapshotOwner = session.getTransaction();
            dropOwner = snapshotOwner;
            captureDroppedIndexToken(index);
            markDropInProgress(snapshotOwner);
            dbObjects.copyOnRemove(session, indexName);
            // A metadata row locked by another active transaction must not fail
            // the DROP INDEX; defer its removal (with ownership verification)
            // until the locking transaction finishes, and only then release the
            // index's resources/id.
            final boolean metaRemoved = database.tryRemoveMetaChecked(session, index, lock);
            detachIndexForDrop(index);
            setModified();
            Runnable deferredCommit = () -> {
                // Do not close the index map or invalidate the index while an
                // RR snapshot, active transaction or active statement lease can
                // still reference it. The TDO deferred-invalidation queue and
                // background cleanup retry queue take the layout publish gate
                // and wait for active statement leases (and any remaining
                // writer) before closing the map; the caller path (TDO
                // Actions/prepare/writer) is never blocked on that gate.
                clearDroppedIndexColumnFlags(index);
                Runnable runCleanup = () -> cleanupDroppedIndex(null, index);
                if (metaRemoved || indexId <= 0) {
                    dbObjects.scheduleInvalidation(snapshotOwner, index, runCleanup);
                } else {
                    database.scheduleOrphanMetaRowRemoval(indexId, DbObjectType.INDEX, indexSql,
                            false, index, () -> dbObjects.scheduleInvalidation(
                                    database.getTransactionEngine(), index, runCleanup));
                }
                setModified();
            };
            Runnable deferredRollback = () -> {
                restoreIndexState(indexState);
                clearDropInProgress(snapshotOwner);
                database.getNextModificationMetaId();
                setModified();
            };
            addDdlAction(session, lock, () -> {
                RuntimeException failure = null;
                try {
                    restoreIndexState(indexState);
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    try {
                        clearDropInProgress(snapshotOwner);
                    } catch (RuntimeException e) {
                        if (failure == null) {
                            failure = e;
                        } else {
                            failure.addSuppressed(e);
                        }
                    }
                    // TDO map rollback is handled by command/transaction undo
                    // (rollbackSince/TDO settle); do not settle the whole
                    // transaction snapshot from a per-action rollback.
                    database.getNextModificationMetaId();
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            }, () -> {
                RuntimeException failure = null;
                try {
                    clearDropInProgress(snapshotOwner);
                    if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                        deferredCommit.run();
                    } else {
                        dbObjects.addDeferredActions(snapshotVersion, snapshotOwner,
                                deferredCommit, deferredRollback);
                    }
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            });
        } catch (RuntimeException e) {
            if (publishLocked && dropOwner != null) {
                clearDropInProgress(dropOwner);
            }
            throw e;
        } finally {
            if (publishLocked) {
                unlockLayoutPublish();
            }
        }
    }

    /**
     * Destroy a dropped index's storage map/operator only after the table
     * layout publish gate is held, active statement leases drained, and no
     * active writer remains.
     */
    public void cleanupDroppedIndex(ServerSession session, Index index) {
        if (index == null) {
            return;
        }
        if (tryCleanupDroppedIndexNow(session, index)) {
            return;
        }
        scheduleDeferredCleanup(() -> tryCleanupDroppedIndexNow(session, index));
    }

    private boolean tryCleanupDroppedIndexNow(ServerSession session, Index index) {
        boolean publishLocked = false;
        try {
            // Non-blocking quiescent fast path (never waits inside TDO
            // Actions.run/prepare context); busy gates/writers fall back to
            // the background retry queue.
            if (!tryLockLayoutPublishNoWait(session)) {
                return false;
            }
            publishLocked = true;
            if (hasActiveWriteTransaction(session)) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        } finally {
            if (publishLocked) {
                try {
                    unlockLayoutPublish();
                } catch (RuntimeException ignore) {
                }
            }
        }
        // Perform resource/operator/session cleanup after releasing the layout
        // publish gate: IndexOperator.close() closes its session and takes the
        // Database monitor, while a concurrent session creation holds the
        // Database monitor and waits for pendingLayoutPublishes/prepare gate
        // (ABBA deadlock if the gate were held here).
        try {
            finishDroppedIndex(session, index);
            finalizeDroppedIndex(index);
        } catch (Throwable t) {
            return false;
        }
        return true;
    }

    protected interface DeferredCleanupAction {
        boolean run();
    }

    private static final ScheduledExecutorService DEFERRED_CLEANUP_EXECUTOR = Executors
            .newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "Lealone-DeferredCleanup");
                t.setDaemon(true);
                return t;
            });

    private static void scheduleDeferredCleanupTask(Runnable task, long delayMs) {
        try {
            DEFERRED_CLEANUP_EXECUTOR.schedule(task, Math.max(0L, delayMs),
                    TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignore) {
            // executor rejected during JVM shutdown; best effort
        }
    }

    protected static void scheduleDeferredCleanup(DeferredCleanupAction action) {
        if (action == null) {
            return;
        }
        new DeferredCleanupRetry(action).schedule(10L);
    }

    private static final class DeferredCleanupRetry implements Runnable {
        private final DeferredCleanupAction action;
        private int attempts;

        DeferredCleanupRetry(DeferredCleanupAction action) {
            this.action = action;
        }

        void schedule(long delayMs) {
            scheduleDeferredCleanupTask(this, delayMs);
        }

        @Override
        public void run() {
            boolean done = false;
            try {
                done = action.run();
            } catch (Throwable ignore) {
                done = false;
            }
            if (!done) {
                attempts++;
                int shift = Math.min(attempts, 6);
                schedule(Math.min(1000L, 10L << shift));
            }
        }
    }

    protected void finalizeDroppedIndex(Index index) {
        if (index == null) {
            return;
        }
        Database db = database;
        if (db == null && index.getSchema() != null) {
            db = index.getSchema().getDatabase();
        }
        int id = index.getId();
        long token = takeDroppedIndexToken(index);
        Schema indexSchema = index.getSchema();
        String indexName = index.getName();
        if (!index.isInvalid()) {
            index.invalidate();
        }
        if (id > 0 && db != null) {
            db.clearObjectId(id, index, token);
        }
        if (indexSchema != null && indexName != null) {
            indexSchema.freeUniqueName(indexName);
        }
        // Background cleanup must not bump the database modification meta id:
        // the DROP INDEX DDL commit already did so, and an asynchronous bump
        // would spuriously invalidate unrelated prepared statements/results.
    }

    private void captureDroppedIndexToken(Index index) {
        if (index == null) {
            return;
        }
        int id = index.getId();
        long token = id > 0 && database != null ? database.getObjectIdToken(id) : 0L;
        droppedIndexTokens.put(index, Long.valueOf(token));
    }

    private long takeDroppedIndexToken(Index index) {
        Long token = index == null ? null : droppedIndexTokens.remove(index);
        if (token != null) {
            return token.longValue();
        }
        Database db = database;
        if (db == null && index != null && index.getSchema() != null) {
            db = index.getSchema().getDatabase();
        }
        int id = index == null ? -1 : index.getId();
        return id > 0 && db != null ? db.getObjectIdToken(id) : 0L;
    }

    /**
     * Drop a constraint transactionally without losing table constraint lists
     * or destroying owned index maps before commit.
     */
    public void dropConstraintTransactionally(ServerSession session, Constraint constraint,
            DbObjectLock lock) {
        if (constraint == null) {
            return;
        }
        if (isTemporary() && !isGlobalTemporary()) {
            schema.remove(session, constraint, lock);
            return;
        }
        Table ct = constraint.getTable();
        Table rt = constraint.getRefTable();
        ArrayList<Table> gateTables = new ArrayList<>(2);
        if (ct != null) {
            gateTables.add(ct);
        }
        if (rt != null && rt != ct) {
            gateTables.add(rt);
        }
        acquireLayoutPublishForDdl(session, "DROP CONSTRAINT", ct, rt);
        final Transaction snapshotOwner = session.getTransaction();
        try {
            HashMap<Table, ConstraintListSnapshot> snapshots = new HashMap<>();
            snapshotConstraintLists(snapshots, ct);
            snapshotConstraintLists(snapshots, rt);
            HashMap<Constraint, Object> ownershipStates = new HashMap<>();
            snapshotConstraintOwnership(ownershipStates, ct);
            snapshotConstraintOwnership(ownershipStates, rt);
            // Gate other sessions' statements on the constraint's table(s)
            // until this transaction commits or rolls back: constraint lists
            // are shared in-memory state removed immediately by
            // schema.remove(), so without this gate another session could
            // insert a row that violates the still-uncommitted drop and keep
            // it after rollback.
            for (int i = 0; i < gateTables.size(); i++) {
                gateTables.get(i).markDropInProgressForWritesOnly(snapshotOwner);
            }
            schema.remove(session, constraint, lock);
            addDdlAction(session, lock, () -> {
                RuntimeException failure = null;
                try {
                    for (Map.Entry<Table, ConstraintListSnapshot> entry : snapshots
                            .entrySet()) {
                        entry.getKey().restoreConstraints(entry.getValue());
                    }
                    for (Map.Entry<Constraint, Object> entry : ownershipStates.entrySet()) {
                        entry.getKey().restoreIndexOwnership(entry.getValue());
                    }
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    for (int i = 0; i < gateTables.size(); i++) {
                        try {
                            gateTables.get(i).clearDropInProgress(snapshotOwner);
                        } catch (RuntimeException e) {
                            if (failure == null) {
                                failure = e;
                            } else {
                                failure.addSuppressed(e);
                            }
                        }
                    }
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            }, () -> {
                RuntimeException failure = null;
                try {
                    for (int i = 0; i < gateTables.size(); i++) {
                        gateTables.get(i).clearDropInProgress(snapshotOwner);
                    }
                } catch (RuntimeException e) {
                    failure = e;
                } finally {
                    setModified();
                }
                if (failure != null) {
                    throw failure;
                }
            });
        } catch (RuntimeException e) {
            for (int i = 0; i < gateTables.size(); i++) {
                gateTables.get(i).clearDropInProgress(snapshotOwner);
            }
            throw e;
        } finally {
            unlockLayoutPublish(ct, rt);
        }
    }

    public Row getTemplateRow() {
        Column[] cols = getColumns();
        return new Row(new Value[cols.length]);
    }

    public synchronized Row getNullRow() {
        Column[] cols = getColumns();
        if (nullRow == null) {
            nullRow = new Row(new Value[cols.length]);
            for (int i = 0; i < cols.length; i++) {
                nullRow.setValue(i, ValueNull.INSTANCE);
            }
        } else if (nullRow.getColumns().length != cols.length) {
            nullRow = new Row(new Value[cols.length]);
            for (int i = 0; i < cols.length; i++) {
                nullRow.setValue(i, ValueNull.INSTANCE);
            }
        }
        return nullRow;
    }

    public Column[] getColumns() {
        layoutLock.readLock().lock();
        try {
            return columns;
        } finally {
            layoutLock.readLock().unlock();
        }
    }

    /**
     * Get the column at the given index.
     *
     * @param index the column index (0, 1,...)
     * @return the column
     */
    public Column getColumn(int index) {
        layoutLock.readLock().lock();
        try {
            return columns[index];
        } finally {
            layoutLock.readLock().unlock();
        }
    }

    /**
     * Get the column with the given name.
     *
     * @param columnName the column name
     * @return the column
     * @throws DbException if the column was not found
     */
    public Column getColumn(String columnName) {
        Column column = getColumnMap().get(columnName);
        if (column == null) {
            if (database.equalsIdentifiers(Column.ROWID, columnName)) {
                return getRowIdColumn();
            }
            throw DbException.get(ErrorCode.COLUMN_NOT_FOUND_1, columnName);
        }
        return column;
    }

    // 不会抛异常
    public Column findColumn(String columnName) {
        Column column = getColumnMap().get(columnName);
        if (column == null) {
            if (database.equalsIdentifiers(Column.ROWID, columnName)) {
                return getRowIdColumn();
            }
        }
        return column;
    }

    /**
     * Does the column with the given name exist?
     *
     * @param columnName the column name
     * @return true if the column exists
     */
    public boolean doesColumnExist(String columnName) {
        return getColumnMap().containsKey(columnName);
    }

    private HashMap<String, Column> getColumnMap() {
        layoutLock.readLock().lock();
        try {
            return columnMap;
        } finally {
            layoutLock.readLock().unlock();
        }
    }

    /**
     * Get the primary key index if there is one, or null if there is none.
     *
     * @return the primary key index or null
     */
    public Index findPrimaryKey() {
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            for (int i = 0, size = indexes.size(); i < size; i++) {
                Index idx = indexes.get(i);
                if (idx.getIndexType().isPrimaryKey()) {
                    return idx;
                }
            }
        }
        return null;
    }

    public Index getPrimaryKey() {
        Index index = findPrimaryKey();
        if (index != null) {
            return index;
        }
        throw DbException.get(ErrorCode.INDEX_NOT_FOUND_1, Constants.PREFIX_PRIMARY_KEY);
    }

    /**
     * Validate all values in this row, convert the values if required, and
     * update the sequence values if required. This call will also set the
     * default values if required and set the computed column if there are any.
     *
     * @param session the session
     * @param row the row
     */
    public void validateConvertUpdateSequence(ServerSession session, Row row) {
        for (int i = 0; i < columns.length; i++) {
            Column column = columns[i];
            boolean computed = column.isComputed();
            Value value;
            if (computed) {
                // force updating the value
                value = column.computeValue(session, row);
                if (value == null) {
                    value = ValueNull.INSTANCE;
                }
            } else {
                value = row.getValue(i);
            }
            Value v2 = column.validateConvertUpdateSequence(session, value);
            if (computed || v2 != value) {
                row.setValue(i, v2);
            }
        }
    }

    private static void remove(ArrayList<? extends DbObject> list, DbObject obj) {
        if (list != null) {
            int i = list.indexOf(obj);
            if (i >= 0) {
                list.remove(i);
            }
        }
    }

    /**
     * Remove the given index from the list.
     *
     * @param index the index to remove
     */
    public void removeIndex(Index index) {
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            remove(indexes, index);
            if (index.getIndexType().isPrimaryKey()) {
                Index livePrimaryKey = findPrimaryKey();
                for (Column col : index.getColumns()) {
                    if (!indexContainsColumn(livePrimaryKey, col)) {
                        col.setPrimaryKey(false);
                    }
                }
            }
        }
    }

    protected static boolean indexContainsColumn(Index index, Column column) {
        if (index == null || column == null) {
            return false;
        }
        for (Column c : index.getColumns()) {
            if (c == column) {
                return true;
            }
            long identity = column.getIdentity();
            if (identity != 0 && identity == c.getIdentity()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remove the given view from the list.
     *
     * @param view the view to remove
     */
    public void removeView(TableView view) {
        remove(views, view);
    }

    /**
     * Remove the given constraint from the list.
     *
     * @param constraint the constraint to remove
     */
    public void removeConstraint(Constraint constraint) {
        remove(constraints, constraint);
        if (!(constraint instanceof ConstraintUnique)) {
            remove(fireConstraints, constraint);
        }
    }

    /**
     * Remove a sequence from the table. Sequences are used as identity columns.
     *
     * @param session the session
     * @param sequence the sequence to remove
     */
    public void removeSequence(Sequence sequence) {
        if (sequences == null || sequence == null) {
            return;
        }
        // Remove all entries so a duplicate registration (for example two
        // columns referencing the same Sequence) can never leave a stale
        // reference behind.
        for (int i = sequences.size() - 1; i >= 0; i--) {
            if (sameSequence(sequences.get(i), sequence)) {
                sequences.remove(i);
            }
        }
    }

    /**
     * Remove the given trigger from the list.
     *
     * @param trigger the trigger to remove
     */
    public synchronized void removeTrigger(TriggerObject trigger) {
        remove(triggers, trigger);
    }

    private ArrayList<TriggerObject> snapshotTriggers() {
        synchronized (this) {
            ArrayList<TriggerObject> current = triggers;
            return current == null ? null : new ArrayList<>(current);
        }
    }

    /**
     * Add a view to this table.
     *
     * @param view the view to add
     */
    public void addView(TableView view) {
        views = add(views, view);
    }

    /**
     * Add a constraint to the table.
     *
     * @param constraint the constraint to add
     */
    public void addConstraint(Constraint constraint) {
        if (constraints == null || constraints.indexOf(constraint) < 0) {
            constraints = add(constraints, constraint);
        }
        if (!(constraint instanceof ConstraintUnique)) {
            if (fireConstraints == null || fireConstraints.indexOf(constraint) < 0) {
                fireConstraints = add(fireConstraints, constraint);
            }
        }
    }

    public ArrayList<Constraint> getConstraints() {
        return constraints;
    }

    public ArrayList<ConstraintReferential> getReferentialConstraints() {
        ArrayList<ConstraintReferential> refConstraints = new ArrayList<>();
        if (constraints != null) {
            for (Constraint constraint : constraints) {
                if (constraint instanceof ConstraintReferential) {
                    ConstraintReferential ref = (ConstraintReferential) constraint;
                    refConstraints.add(ref);
                }
            }
        }
        return refConstraints;
    }

    /**
     * Add a sequence to this table.
     *
     * @param sequence the sequence to add
     */
    public void addSequence(Sequence sequence) {
        if (sequence == null) {
            return;
        }
        if (sequences == null) {
            sequences = new ArrayList<>(1);
        }
        for (Sequence s : sequences) {
            if (sameSequence(s, sequence)) {
                return;
            }
        }
        sequences.add(sequence);
    }

    private static boolean sameSequence(Sequence a, Sequence b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        long idA = a.getId();
        long idB = b.getId();
        return idA > 0 && idA == idB;
    }

    /**
     * Add a trigger to this table.
     *
     * @param trigger the trigger to add
     */
    public synchronized void addTrigger(TriggerObject trigger) {
        if (trigger == null || trigger.isInvalid() || trigger.getTable() != this) {
            return;
        }
        triggers = add(triggers, trigger);
    }

    private static <T> ArrayList<T> add(ArrayList<T> list, T obj) {
        if (list == null) {
            list = new ArrayList<>(1);
        }
        // self constraints are two entries in the list
        list.add(obj);
        return list;
    }

    /**
     * Fire the triggers for this table.
     *
     * @param session the session
     * @param type the trigger type
     * @param beforeAction whether 'before' triggers should be called
     */
    public void fire(ServerSession session, int type, boolean beforeAction) {
        ArrayList<TriggerObject> snapshot = snapshotTriggers();
        if (snapshot != null) {
            for (TriggerObject trigger : snapshot) {
                trigger.fire(session, type, beforeAction);
            }
        }
    }

    /**
     * Check whether this table has a select trigger.
     *
     * @return true if it has
     */
    public boolean hasSelectTrigger() {
        ArrayList<TriggerObject> snapshot = snapshotTriggers();
        if (snapshot != null) {
            for (TriggerObject trigger : snapshot) {
                if (trigger.isSelectTrigger()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Check if row based triggers or constraints are defined.
     * In this case the fire after and before row methods need to be called.
     *
     *  @return if there are any triggers or rows defined
     */
    public boolean fireRow() {
        return (triggers != null && !triggers.isEmpty())
                || (fireConstraints != null && !fireConstraints.isEmpty());
    }

    /**
     * Fire all triggers that need to be called before a row is updated.
     *
     * @param session the session
     * @param oldRow the old data or null for an insert
     * @param newRow the new data or null for a delete
     * @return true if no further action is required (for 'instead of' triggers)
     */
    public boolean fireBeforeRow(ServerSession session, Row oldRow, Row newRow) {
        boolean done = fireRow(session, oldRow, newRow, true, false);
        fireConstraints(session, oldRow, newRow, true);
        return done;
    }

    private void fireConstraints(ServerSession session, Row oldRow, Row newRow, boolean before) {
        if (fireConstraints != null) {
            // don't use enhanced for loop to avoid creating objects
            for (int i = 0, size = fireConstraints.size(); i < size; i++) {
                Constraint constraint = fireConstraints.get(i);
                if (constraint.isBefore() == before) {
                    constraint.checkRow(session, this, oldRow, newRow);
                }
            }
        }
    }

    /**
     * Fire all triggers that need to be called after a row is updated.
     *
     *  @param session the session
     *  @param oldRow the old data or null for an insert
     *  @param newRow the new data or null for a delete
     *  @param rollback when the operation occurred within a rollback
     */
    public void fireAfterRow(ServerSession session, Row oldRow, Row newRow, boolean rollback) {
        fireRow(session, oldRow, newRow, false, rollback);
        if (!rollback) {
            fireConstraints(session, oldRow, newRow, false);
        }
    }

    private boolean fireRow(ServerSession session, Row oldRow, Row newRow, boolean beforeAction,
            boolean rollback) {
        ArrayList<TriggerObject> snapshot = snapshotTriggers();
        if (snapshot != null) {
            for (TriggerObject trigger : snapshot) {
                boolean done = trigger.fireRow(session, oldRow, newRow, beforeAction, rollback);
                if (done) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean isGlobalTemporary() {
        return false;
    }

    /**
     * Check if this table can be truncated.
     *
     * @return true if it can
     */
    public boolean canTruncate() {
        return false;
    }

    /**
     * Enable or disable foreign key constraint checking for this table.
     *
     * @param session the session
     * @param enabled true if checking should be enabled
     * @param checkExisting true if existing rows must be checked during this call
     */
    public void setCheckForeignKeyConstraints(ServerSession session, boolean enabled,
            boolean checkExisting) {
        if (enabled && checkExisting) {
            if (constraints != null) {
                for (Constraint c : constraints) {
                    c.checkExistingData(session);
                }
            }
        }
        checkForeignKeyConstraints = enabled;
    }

    public boolean getCheckForeignKeyConstraints() {
        return checkForeignKeyConstraints;
    }

    /**
     * Get the index that has the given column as the first element.
     * This method returns null if no matching index is found.
     *
     * @param first if the min value should be returned
     * @return the index or null
     */
    public Index getIndexForColumn(Column column) {
        ArrayList<Index> indexes = getIndexes();
        if (indexes != null) {
            for (int i = 1, size = indexes.size(); i < size; i++) {
                Index index = indexes.get(i);
                if (!index.isBuilding() && index.canGetFirstOrLast()) {
                    int idx = index.getColumnIndex(column);
                    if (idx == 0) {
                        return index;
                    }
                }
            }
        }
        return null;
    }

    public boolean getOnCommitDrop() {
        return onCommitDrop;
    }

    public void setOnCommitDrop(boolean onCommitDrop) {
        this.onCommitDrop = onCommitDrop;
    }

    public boolean getOnCommitTruncate() {
        return onCommitTruncate;
    }

    public void setOnCommitTruncate(boolean onCommitTruncate) {
        this.onCommitTruncate = onCommitTruncate;
    }

    /**
     * If the index is still required by a constraint, transfer the ownership to
     * it. Otherwise, the index is removed.
     *
     * @param session the session
     * @param index the index that is no longer required
     */
    public void removeIndexOrTransferOwnership(ServerSession session, Index index, DbObjectLock lock) {
        boolean stillNeeded = false;
        if (constraints != null) {
            for (Constraint cons : constraints) {
                if (cons.usesIndex(index)) {
                    cons.setIndexOwner(index);
                    database.updateMeta(session, cons);
                    stillNeeded = true;
                }
            }
        }
        if (!stillNeeded) {
            dropIndexTransactionally(session, index, lock);
        }
    }

    public boolean isPersistIndexes() {
        return persistIndexes;
    }

    /**
     * 把异步执行的索引操作尽量执行完，执行checkpoint或关闭数据库前调用。
     *
     * @return 还没执行完的索引操作所属事务的最小事务id，没有就返回Long.MAX_VALUE
     */
    public long flushIndexOperations() {
        return Long.MAX_VALUE;
    }

    /**
     * Drain pending asynchronous index operations before a layout change.
     * StandardTable overrides this to flush/drain all per-index operators.
     */
    public void drainIndexOperatorsForLayoutChange(ServerSession session) {
    }

    public void drainIndexOperatorsForLayoutChange(ServerSession session,
            boolean allowUncommittedPending) {
    }

    /**
     * After a failed/restarted statement rolls back its command on a table
     * whose layout changed while it was waiting, make sure no physical row
     * was left with an old-layout Value[] while marked as new layout (or with
     * a length that does not match the current schema). Subclasses with lazy
     * alter-history replay materialize such rows safely.
     */
    public void repairRowLayoutsAfterCommandRollback(ServerSession session) {
    }

    public void closeIndexOperators() {
    }

    public boolean isPersistData() {
        return persistData;
    }

    /**
     * Compare two values with the current comparison mode. The values may be of
     * different type.
     *
     * @param a the first value
     * @param b the second value
     * @return 0 if both values are equal, -1 if the first value is smaller, and
     *         1 otherwise
     */
    public int compareTypeSafe(Value a, Value b) {
        if (a == b) {
            return 0;
        }
        int dataType = Value.getHigherOrder(a.getType(), b.getType());
        a = a.convertTo(dataType);
        b = b.convertTo(dataType);
        return a.compareTypeSafe(b, compareMode);
    }

    public CompareMode getCompareMode() {
        return compareMode;
    }

    /**
     * Tests if the table can be written. Usually, this depends on the
     * database.checkWritingAllowed method, but some tables (eg. TableLink)
     * overwrite this default behaviour.
     */
    public void checkWritingAllowed() {
        database.checkWritingAllowed();
    }

    /**
     * Get or generate a default value for the given column.
     *
     * @param session the session
     * @param column the column
     * @return the value
     */
    public Value getDefaultValue(ServerSession session, Column column) {
        IExpression defaultExpr = column.getDefaultExpression();
        Value v;
        if (defaultExpr == null) {
            v = column.validateConvertUpdateSequence(session, null);
        } else {
            v = defaultExpr.getValue(session);
        }
        return column.convert(v);
    }

    @Override
    public boolean isHidden() {
        return isHidden;
    }

    public void setHidden(boolean hidden) {
        this.isHidden = hidden;
    }

    public String getPackageName() {
        return packageName;
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public String getCodePath() {
        return codePath;
    }

    public void setCodePath(String codePath) {
        this.codePath = codePath;
    }

    public boolean containsLargeObject() {
        return false;
    }

    public boolean containsIndex() {
        return false;
    }

    public Row getRow(ServerSession session, long key) {
        return null;
    }

    public Row getRow(Row oldRow) {
        return oldRow;
    }

    public Map<String, String> getParameters() {
        return null;
    }

    public String getParameter(String name) {
        return null;
    }

    public DataHandler getDataHandler() {
        return database;
    }

    public String getCode() {
        return null;
    }

    public void setCode(String code) {
    }
}
