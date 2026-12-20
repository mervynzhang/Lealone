/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.common.util.ShutdownHookUtils;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.plugin.PluginManager;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.transaction.TransactionEngine;

/**
 * 最顶层的数据库，用于管理所有应用创建的数据库
 *
 * @author zhh
 */
public class LealoneDatabase extends Database
        implements com.lealone.transaction.TransactionEngine.GcTask {

    // ID固定为0
    public static final int ID = 0;
    public static final String NAME = Constants.PROJECT_NAME;

    // 仅用于支持qinsql项目
    private static final CaseInsensitiveMap<String> UNSUPPORTED_SCHEMA_MAP = new CaseInsensitiveMap<>();
    private static final CaseInsensitiveMap<Object[]> CLOSED_DATABASES = new CaseInsensitiveMap<>();
    private static LealoneDatabase INSTANCE = new LealoneDatabase();
    // shutdown hook关闭的数据库在事务引擎最终checkpoint完成前仍要参与flushIndexOperations，
    // 但已经从正常数据库注册表移除(避免被当成打开中的数据库返回)
    private final CaseInsensitiveMap<Database> closingDatabases = new CaseInsensitiveMap<>();

    public static LealoneDatabase getInstance() {
        return INSTANCE;
    }

    public static void addUnsupportedSchema(String schemaName) {
        UNSUPPORTED_SCHEMA_MAP.put(schemaName, schemaName);
    }

    public static boolean isUnsupportedSchema(String schemaName) {
        return UNSUPPORTED_SCHEMA_MAP.containsKey(schemaName);
    }

    public static boolean isMe(String dbName) {
        return LealoneDatabase.NAME.equalsIgnoreCase(dbName);
    }

    private static void setGlobalShutdownHook() {
        ShutdownHookUtils.setGlobalShutdownHook(1, LealoneDatabase.class, () -> {
            LealoneDatabase db = LealoneDatabase.getInstance();
            db.closeAllDatabases(true);
            // TransactionEngine内部会关闭Scheduler，并触发最终checkpoint
            try {
                for (TransactionEngine te : PluginManager.getPlugins(TransactionEngine.class)) {
                    te.close();
                }
            } finally {
                // 最终checkpoint完成后才能清理正在关闭的数据库
                db.clearClosingDatabases();
            }
        });
    }

    private LealoneDatabase() {
        super(ID, NAME, null);
        setGlobalShutdownHook();

        // init执行过程中会触发getInstance()，此时INSTANCE为null，会导致NPE
        INSTANCE = this;
        // 把自己也加进去，这样通过lealone这个名字能找到自己
        addDatabaseObject(null, this, null);

        init();
        createRootUserIfNotExists();
        // checkpoint保存存储引擎的map前，先执行完所有数据库中还没执行的异步索引操作
        getTransactionEngine().setBeforeCheckpointHandler(this::flushIndexOperations);
        getTransactionEngine().addGcTask(this);
    }

    /**
     * 执行完所有数据库中还没执行的异步索引操作。
     * 非唯一索引的写操作是异步批量执行的，checkpoint保存索引map前必须先执行完，
     * 否则重启后索引会丢失记录。
     *
     * @return 还没执行完的索引操作所属事务的最小事务id，没有就返回Long.MAX_VALUE
     */
    public long flushIndexOperations() {
        long minTid = super.flushIndexOperations();
        for (Database db : getDatabases()) {
            // getDatabases()包含自己，不能递归调用自己；
            // 正在关闭的数据库也要参与(它的closingPendingIndexTransactionId要限制beforeClose的lastTransactionId)
            if (db != this && (db.isInitialized() || db.isClosing())) {
                long tid = db.flushIndexOperations();
                if (tid < minTid)
                    minTid = tid;
            }
        }
        List<Database> closing;
        synchronized (CLOSED_DATABASES) {
            closing = new ArrayList<>(closingDatabases.values());
        }
        for (Database db : closing) {
            if (db != this) {
                long tid = db.flushIndexOperations();
                if (tid < minTid)
                    minTid = tid;
            }
        }
        return minTid;
    }

    public synchronized Database createEmbeddedDatabase(String name, ConnectionInfo ci) {
        Database db = findDatabase(name);
        if (db != null)
            return db;

        CaseInsensitiveMap<String> parameters = new CaseInsensitiveMap<>();
        for (Entry<Object, Object> e : ci.getProperties().entrySet()) {
            parameters.put(e.getKey().toString(), e.getValue().toString());
        }
        // 删除连接专有的参数
        for (ConnectionSetting s : ConnectionSetting.values()) {
            parameters.remove(s.name());
        }

        int id = ci.getDatabaseId() < 0 ? INSTANCE.allocateObjectId() : ci.getDatabaseId();
        db = new Database(id, name, parameters);
        db.setRunMode(RunMode.EMBEDDED);
        db.init();
        String userName = ci.getUserName();
        byte[] userPasswordHash = ci.getUserPasswordHash();
        db.createAdminUser(userName, userPasswordHash);
        // 新建session，避免使用system session
        try (ServerSession session = createSession(getSystemUser())) {
            DbObjectLock lock = tryExclusiveDatabaseLock(session);
            addDatabaseObject(session, db, lock);
            session.commit();
        }
        return db;
    }

    void closeDatabase(String dbName) {
        Database db = findDatabase(dbName);
        if (db != null) {
            synchronized (CLOSED_DATABASES) {
                getDatabasesMap().remove(dbName); // 要放到同步块中
                CLOSED_DATABASES.put(dbName, new Object[] { db.getCreateSQL(), db.getId() });
            }
        }
    }

    // shutdown hook路径: 从正常注册表移除，但保留到最终checkpoint完成后再清理
    void closeDatabaseForShutdown(Database db) {
        if (db == null)
            return;
        String dbName = db.getName();
        synchronized (CLOSED_DATABASES) {
            getDatabasesMap().remove(dbName);
            CLOSED_DATABASES.put(dbName, new Object[] { db.getCreateSQL(), db.getId() });
            closingDatabases.put(dbName, db);
        }
    }

    void clearClosingDatabases() {
        synchronized (CLOSED_DATABASES) {
            closingDatabases.clear();
        }
    }

    void removeClosedDatabase(String dbName) {
        synchronized (CLOSED_DATABASES) {
            CLOSED_DATABASES.remove(dbName);
        }
    }

    Map<String, Database> getDatabasesMap() {
        return getDbObjects(DbObjectType.DATABASE);
    }

    public List<Database> getDatabases() {
        synchronized (CLOSED_DATABASES) {
            return new ArrayList<>(getDatabasesMap().values());
        }
    }

    public Database findDatabase(String dbName) {
        return find(DbObjectType.DATABASE, null, dbName);
    }

    /**
     * Get database with the given name.
     * This method throws an exception if the database does not exist.
     *
     * @param name the database name
     * @return the database
     * @throws DbException if the database does not exist
     */
    public Database getDatabase(String dbName) {
        Database db = findDatabase(dbName);
        if (db == null) {
            synchronized (CLOSED_DATABASES) {
                Object[] a = CLOSED_DATABASES.remove(dbName);
                if (a != null) {
                    MetaRecord.execute(this, getSystemSession(), getEventListener(), (String) a[0],
                            (int) a[1]);
                    db = findDatabase(dbName);
                }
            }
        }
        if (db == null) {
            throw DbException.get(ErrorCode.DATABASE_NOT_FOUND_1, dbName);
        }
        return db;
    }

    public boolean isClosed(String dbName) {
        synchronized (CLOSED_DATABASES) {
            return CLOSED_DATABASES.containsKey(dbName);
        }
    }

    public synchronized void closeAllDatabases(boolean fromShutdownHook) {
        for (Database db : getDatabases()) {
            if (db.isInitialized())
                db.close(fromShutdownHook);
        }
    }

    @Override
    public synchronized Database copy() {
        INSTANCE = new LealoneDatabase();
        getTransactionEngine().removeGcTask(this);
        return INSTANCE;
    }

    // 只有用管理员连接到LealoneDatabase才能执行某些语句，比如CREATE/ALTER/DROP DATABASE
    public static void checkAdminRight(ServerSession session, String stmt) {
        if (!isSuperAdmin(session))
            throw DbException.get(ErrorCode.LEALONE_DATABASE_ADMIN_RIGHT_1, stmt);
    }

    public static boolean isSuperAdmin(ServerSession session) {
        Database db = session.getDatabase();
        // 在MySQL兼容模式下只需要当前用户是管理员即可
        if (db.getMode().isMySQL())
            return session.getUser().isAdmin();
        else
            return LealoneDatabase.getInstance() == db && session.getUser().isAdmin();
    }

    @Override
    public void gc(TransactionEngine te) {
        Right.cleanupFinishedTransactions();
        // getDatabases()会copy一份，因为closeIfNeeded()可能会关闭数据库，避免ConcurrentModificationException
        for (Database db : getDatabases()) {
            long metaId = db.getModificationMetaId();
            boolean metaChanged = metaId != db.getLastGcMetaId();
            boolean hasDetached = db.hasDetachedSchemas();
            boolean hasPendingOrphan = db.hasPendingOrphanMetaRows();
            if (!metaChanged && !hasDetached && !hasPendingOrphan) {
                if (!db.isInitialized() || !db.hasGcWork())
                    continue;
            }
            if (!metaChanged && !db.isInitialized())
                continue;
            if (metaChanged)
                db.setLastGcMetaId(metaId);

            // 数据库没有进行初始化时不进行GC
            if (!db.isInitialized())
                continue;
            if (db.hasPendingOrphanMetaRows())
                db.flushOrphanMetaRows();
            // 已删除schema的TDO不再能通过getAllSchemas()访问，必须在数据库级可达gc中推进，
            // 否则等待RR快照结束的pending invalidation/id/storage清理永远不会执行。
            db.gcDetachedSchemas(te);
            if (db.getSessionCount() == 0 && db.closeIfNeeded())
                continue;
            // meta id未变化时普通schema的TDO仍可能有等待RR结束的pending
            // invalidation/history(例如DROP TABLE删除meta行不会推进meta id)，
            // 必须纳入GC循环定期推进。
            if (metaChanged || db.hasGcWork()) {
                for (TransactionalDbObjects tObjects : db.getTransactionalDbObjectsArray()) {
                    if (tObjects != null)
                        tObjects.gc(te);
                }
                for (Schema schema : db.getAllSchemas()) {
                    for (TransactionalDbObjects tObjects : schema.getTransactionalDbObjectsArray()) {
                        if (tObjects != null)
                            tObjects.gc(te);
                    }
                }
            }
        }
    }

    public synchronized static Database getOrCreateEmbeddedDatabase(String dbName) {
        Database db = getInstance().findDatabase(dbName);
        if (db == null) {
            db = getInstance().createEmbeddedDatabase(dbName,
                    new ConnectionInfo(Constants.getEmbedUrl(dbName)));
        }
        if (!db.isInitialized())
            db.init();
        return db;
    }
}
