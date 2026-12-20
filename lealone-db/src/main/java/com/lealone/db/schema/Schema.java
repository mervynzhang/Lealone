/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectBase;
import com.lealone.db.DbObjectType;
import com.lealone.db.SysProperties;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.User;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.index.Index;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.plugin.PluggableEngine;
import com.lealone.db.row.Row;
import com.lealone.db.service.Service;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.CreateTableData;
import com.lealone.db.table.StandardTable;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableFactory;
import com.lealone.db.table.TableView;
import com.lealone.storage.StorageEngine;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;

/**
 * A schema as created by the SQL statement
 * CREATE SCHEMA
 *
 * @author H2 Group
 * @author zhh
 */
public class Schema extends DbObjectBase {

    /**
     * The set of returned unique names that are not yet stored. It is used to
     * avoid returning the same unique name twice when multiple threads
     * concurrently create objects.
     */
    private final HashSet<String> temporaryUniqueNames = new HashSet<>();

    private final TransactionalDbObjects[] dbObjectsArray = //
            new TransactionalDbObjects[DbObjectType.TYPES.length];
    private final DbObjectLock[] locks = new DbObjectLock[DbObjectType.TYPES.length];

    private final User owner;
    private final boolean system;
    // 正在删除本schema的事务：用于拒绝并发DDL继续向被删除的schema添加对象，
    // 并在DROP SCHEMA回滚后自动恢复可写(事务已结束且schema仍在committed map中)。
    private volatile Transaction dropTransaction;
    // DROP SCHEMA时因其它活动事务持有类型DDL锁而跳过的对象类型。
    private volatile boolean[] dropSkippedTypes;

    /**
     * Create a new schema object.
     *
     * @param database the database
     * @param id the object id
     * @param schemaName the schema name
     * @param owner the owner of the schema
     * @param system if this is a system schema (such a schema can not be dropped)
     */
    public Schema(Database database, int id, String schemaName, User owner, boolean system) {
        super(database, id, schemaName);
        for (DbObjectType type : DbObjectType.TYPES) {
            if (type.isSchemaObject) {
                dbObjectsArray[type.value] = new TransactionalDbObjects();
                locks[type.value] = new DbObjectLock(type);
            }
        }
        this.owner = owner;
        this.system = system;
    }

    @Override
    public DbObjectType getType() {
        return DbObjectType.SCHEMA;
    }

    /**
     * Get the owner of this schema.
     *
     * @return the owner
     */
    public User getOwner() {
        return owner;
    }

    /**
     * Check if this schema can be dropped. System schemas can not be dropped.
     *
     * @return true if it can be dropped
     */
    public boolean canDrop() {
        return !system;
    }

    @Override
    public String getCreateSQL() {
        if (system || database == null || getName() == null) {
            return null;
        }
        if (owner == null || owner.isInvalid() || owner.getDatabase() == null) {
            return null;
        }
        StatementBuilder sql = new StatementBuilder();
        sql.append("CREATE SCHEMA IF NOT EXISTS ").append(getSQL()).append(" AUTHORIZATION ")
                .append(owner.getSQL());
        return sql.toString();
    }

    public boolean isOwnerValidForCommit() {
        if (owner == null || owner.isInvalid() || owner.getDatabase() != database) {
            return false;
        }
        try {
            return database.findUser(null, owner.getName()) == owner;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean isCommittedObject(DbObject obj) {
        if (obj == null) {
            return false;
        }
        TransactionalDbObjects tdo = dbObjectsArray[obj.getType().value];
        return tdo != null && tdo.containsCommittedIdentity(obj);
    }

    public boolean isVisibleForDdl(ServerSession session, DbObject obj) {
        if (obj == null) {
            return false;
        }
        TransactionalDbObjects tdo = dbObjectsArray[obj.getType().value];
        if (tdo == null) {
            return false;
        }
        HashMap<String, DbObject> map;
        if (session == null) {
            map = tdo.getDbObjects();
        } else {
            map = tdo.getDbObjectsForDdl(session);
        }
        for (DbObject value : map.values()) {
            if (value == obj) {
                return true;
            }
        }
        return false;
    }

    public void finishRemovedObject(SchemaObject obj, int capturedId) {
        if (obj == null) {
            if (capturedId > 0 && database != null) {
                database.clearObjectId(capturedId);
            }
            return;
        }
        Database db = database != null ? database : obj.getDatabase();
        if (!obj.isInvalid()) {
            removeInternal(obj, db);
        } else if (capturedId > 0 && db != null) {
            db.clearObjectId(capturedId, obj, 0L);
        }
    }

    public void setDropSkippedTypes(boolean[] skipped) {
        this.dropSkippedTypes = skipped;
    }

    public void clearDropSkippedTypes() {
        this.dropSkippedTypes = null;
    }

    private boolean isDropTypeSkipped(DbObjectType type) {
        boolean[] skipped = dropSkippedTypes;
        return skipped != null && type.value < skipped.length && skipped[type.value];
    }

    @Override
    public List<? extends DbObject> getChildren() {
        return getAll();
    }

    public List<? extends DbObject> getChildren(ServerSession session) {
        return getAllForDdl(session);
    }

    public boolean hasGcWork() {
        for (TransactionalDbObjects tdo : dbObjectsArray) {
            if (tdo != null && tdo.hasGcWork()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void removeChildrenAndResources(ServerSession session, DbObjectLock lock) {
        Transaction dropTx = session != null ? session.getTransaction() : null;
        dropTransaction = dropTx;
        try {
            removeChildrenAndResourcesInternal(session, lock);
        } catch (RuntimeException e) {
            if (dropTransaction == dropTx) {
                dropTransaction = null;
            }
            throw e;
        }
    }

    private void removeChildrenAndResourcesInternal(ServerSession session, DbObjectLock lock) {
        // 删除顺序不能乱，因为可能有依赖
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.TRIGGER);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.CONSTRAINT);

        // There can be dependencies between tables e.g. using computed columns,
        // so we might need to loop over them multiple times.
        boolean runLoopAgain = false;
        int noProgressLoops = 0;
        if (isDropTypeSkipped(DbObjectType.TABLE_OR_VIEW)) {
            deferSchemaObjectsOfType(session, lock, DbObjectType.TABLE_OR_VIEW);
        } else do {
            runLoopAgain = false;
            HashMap<String, DbObject> tablesAndViews = getDbObjectsForDdl(session,
                    DbObjectType.TABLE_OR_VIEW);
            if (tablesAndViews != null) {
                // Loop over a copy because the map is modified underneath us.
                boolean progress = false;
                for (DbObject obj : new ArrayList<>(tablesAndViews.values())) {
                    if (!(obj instanceof Table)) {
                        continue;
                    }
                    Table table = (Table) obj;
                    String tableName = table.getName();
                    // Check for null because multiple tables might be deleted
                    // in one go underneath us.
                    if (tableName == null || table.isInvalid()) {
                        TransactionalDbObjects tdo = dbObjectsArray[table.getType().value];
                        tdo.copyOnRemove(session, tableName);
                        removeInternal(table);
                        progress = true;
                        continue;
                    }
                    if (database.getDependentTable(session, table, table) == null) {
                        table.getSchema().remove(session, table, lock);
                        HashMap<String, DbObject> after = getDbObjectsForDdl(session,
                                DbObjectType.TABLE_OR_VIEW);
                        if (after != null && after.get(tableName) == table) {
                            // 没有进展(对象对当前session不可见/已失效)：直接移除避免死循环
                            TransactionalDbObjects tdo = dbObjectsArray[table.getType().value];
                            tdo.copyOnRemove(session, tableName);
                            removeInternal(table);
                            after = getDbObjectsForDdl(session, DbObjectType.TABLE_OR_VIEW);
                            if (after != null && after.get(tableName) == table) {
                                tdo.remove(tableName);
                                removeInternal(table);
                            }
                        }
                        progress = true;
                    } else {
                        runLoopAgain = true;
                    }
                }
                if (runLoopAgain && !progress) {
                    if (++noProgressLoops > 1000) {
                        DbException.throwInternalError(
                                "cannot drop schema table dependency loop: " + getName());
                    }
                } else {
                    noProgressLoops = 0;
                }
            }
        } while (runLoopAgain);

        removeSchemaObjectsOrDefer(session, lock, DbObjectType.INDEX);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.SEQUENCE);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.CONSTANT);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.FUNCTION_ALIAS);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.AGGREGATE);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.USER_DATATYPE);
        removeSchemaObjectsOrDefer(session, lock, DbObjectType.SERVICE);
        // 删除grantedObject为当前schema或schema内对象的Right，以及对应的Comment。
        if (database != null) {
            database.removeDatabaseObjectsAttachedToDroppedSchema(session, this, lock);
        }
        super.removeChildrenAndResources(session, lock);
    }

    private void removeSchemaObjectsOrDefer(ServerSession session, DbObjectLock lock,
            DbObjectType type) {
        if (isDropTypeSkipped(type)) {
            deferSchemaObjectsOfType(session, lock, type);
        } else {
            removeSchemaObjects(session, lock, type);
        }
    }

    /**
     * Objects of a type whose DDL lock is still held by another active
     * transaction are not modified/invalidated during DROP SCHEMA. Once the
     * DROP commits and the holder finishes, the pending cleanup removes their
     * meta rows and then detaches/invalidates them.
     */
    private void deferSchemaObjectsOfType(ServerSession session, DbObjectLock lock,
            DbObjectType type) {
        TransactionalDbObjects tdo = dbObjectsArray[type.value];
        if (tdo == null) {
            return;
        }
        HashMap<String, DbObject> map = getDbObjectsForDdl(session, type);
        if (map == null || map.isEmpty()) {
            return;
        }
        ArrayList<SchemaObject> deferred = new ArrayList<>();
        for (DbObject obj : map.values()) {
            if (obj instanceof SchemaObject && !obj.isInvalid()) {
                deferred.add((SchemaObject) obj);
            }
        }
        if (deferred.isEmpty()) {
            return;
        }
        final Schema schema = this;
        final Database db = database;
        Transaction holder = locks[type.value].getTransaction();
        if (holder == null || holder.isClosed()) {
            boolean[] skipped = dropSkippedTypes;
            if (skipped != null) {
                for (DbObjectType t : DbObjectType.TYPES) {
                    if (t.value < skipped.length && skipped[t.value] && locks[t.value] != null) {
                        Transaction owner = locks[t.value].getTransaction();
                        if (owner != null && !owner.isClosed()) {
                            holder = owner;
                            break;
                        }
                    }
                }
            }
        }
        final Transaction dropHolder = holder;
        final ArrayList<String> sqls = new ArrayList<>(deferred.size());
        for (SchemaObject obj : deferred) {
            sqls.add(safeCreateSQL(obj));
        }
        if (lock != null) {
            final long handlerCommandSerial = session == null ? 0L
                    : session.getCurrentCommandSerial();
            final Transaction handlerOwner = session == null ? null : session.getTransaction();
            lock.addHandler(ar -> {
                if (session != null && !session.isCommandValid(handlerCommandSerial)) {
                    return;
                }
                if (Database.isHandlerCommitted(session, handlerOwner, ar)) {
                    for (int i = 0; i < deferred.size(); i++) {
                        SchemaObject obj = deferred.get(i);
                        if (obj == null || obj.isInvalid()) {
                            continue;
                        }
                        db.scheduleDeferredDroppedSchemaObject(schema, obj, tdo, sqls.get(i),
                                dropHolder);
                    }
                }
            });
        }
    }

    private void removeSchemaObjects(ServerSession session, DbObjectLock lock, DbObjectType type) {
        TransactionalDbObjects tdo = dbObjectsArray[type.value];
        for (int i = 0; i < 100000; i++) {
            // 破坏性DDL必须使用最新committed + 本事务修改视图：RR快照可能漏掉
            // 快照后并发提交的对象，留下孤儿meta；其它事务未提交的不可见对象不能
            // 阻塞DROP SCHEMA，也不能被本事务删除。
            HashMap<String, DbObject> dbObjects = getDbObjectsForDdl(session, type);
            if (dbObjects == null || dbObjects.isEmpty()) {
                return;
            }
            DbObject candidate = null;
            for (DbObject obj : dbObjects.values()) {
                if (obj instanceof SchemaObject && !obj.isInvalid()) {
                    candidate = obj;
                    break;
                }
            }
            if (candidate == null) {
                // 全部已失效或类型异常：清理当前session视图中的残留项以保证进展
                for (DbObject obj : new ArrayList<>(dbObjects.values())) {
                    String objName = obj == null ? null : obj.getName();
                    tdo.copyOnRemove(session, objName);
                    if (obj instanceof SchemaObject) {
                        removeInternal((SchemaObject) obj);
                    }
                    if (session == null || tdo.getDbObjectsForDdl(session).containsKey(objName)) {
                        tdo.remove(objName);
                    }
                }
                if (getDbObjectsForDdl(session, type).isEmpty()) {
                    return;
                }
                continue;
            }
            SchemaObject obj = (SchemaObject) candidate;
            String objName = obj.getName();
            remove(session, obj, lock);
            // 重新获取，因为调用remove方法会重新copy一份再删除
            HashMap<String, DbObject> after = tdo.getDbObjectsForDdl(session);
            if (after != null && after.get(objName) == obj) {
                // 对象仍可见但没有被删除(例如session没有活跃事务或对象被并发回滚)：
                // 直接在当前session快照中移除，保证循环有进展而不是busy死循环。
                tdo.copyOnRemove(session, objName);
                removeInternal(obj);
                after = tdo.getDbObjectsForDdl(session);
                if (after != null && after.get(objName) == obj) {
                    tdo.remove(objName);
                    removeInternal(obj);
                    after = tdo.getDbObjectsForDdl(session);
                    if (after != null && after.get(objName) == obj) {
                        DbException.throwInternalError("cannot remove schema object: " + objName);
                    }
                }
            }
        }
        DbException.throwInternalError("remove schema objects loop limit exceeded: " + type);
    }

    @SuppressWarnings("unchecked")
    private <T> HashMap<String, T> getDbObjects(DbObjectType type) {
        return (HashMap<String, T>) dbObjectsArray[type.value].getDbObjects();
    }

    @SuppressWarnings("unchecked")
    private <T> HashMap<String, T> getDbObjects(ServerSession session, DbObjectType type) {
        return (HashMap<String, T>) dbObjectsArray[type.value].getDbObjects(session);
    }

    @SuppressWarnings("unchecked")
    private <T> HashMap<String, T> getDbObjectsForDdl(ServerSession session, DbObjectType type) {
        TransactionalDbObjects tdo = dbObjectsArray[type.value];
        if (session == null) {
            return (HashMap<String, T>) tdo.getDbObjects();
        }
        return (HashMap<String, T>) tdo.getDbObjectsForDdl(session);
    }

    public DbObjectLock tryExclusiveLock(DbObjectType type, ServerSession session) {
        checkNotDroppingByOther(session);
        DbObjectLock lock = locks[type.value];
        if (lock.tryExclusiveLock(session)) {
            return lock;
        } else {
            return null;
        }
    }

    public DbObjectLock getLock(DbObjectType type) {
        if (type == null || type.value < 0 || type.value >= locks.length) {
            return null;
        }
        return locks[type.value];
    }

    /**
     * Acquire exclusive DDL locks for every schema object type. Used by
     * schema-wide destructive DDL so concurrent CREATE/ALTER of any object
     * type cannot commit between the enumeration and the schema removal.
     */
    public boolean tryExclusiveLockForAll(ServerSession session) {
        if (session == null) {
            return true;
        }
        checkNotDroppingByOther(session);
        for (DbObjectType type : DbObjectType.TYPES) {
            if (!type.isSchemaObject) {
                continue;
            }
            DbObjectLock lock = locks[type.value];
            if (lock != null && !lock.tryExclusiveLock(session)) {
                return false;
            }
        }
        return true;
    }

    public static final int LOCK_ALL = 0;
    public static final int LOCK_PARTIAL = 1;
    public static final int LOCK_WAIT = -1;

    /**
     * Best-effort all-type lock acquisition for DROP SCHEMA. Locks already held
     * by another active transaction (a DDL that started before DROP) are skipped
     * and resolved at commit time through reconciliation; if another transaction
     * races us for a released lock we report LOCK_WAIT so the caller yields.
     */
    public int tryExclusiveLockForAllForDrop(ServerSession session) {
        return tryExclusiveLockForAllForDrop(session, null);
    }

    public int tryExclusiveLockForAllForDrop(ServerSession session, boolean[] skippedTypes) {
        if (session == null) {
            return LOCK_ALL;
        }
        checkNotDroppingByOther(session);
        int result = LOCK_ALL;
        for (DbObjectType type : DbObjectType.TYPES) {
            if (!type.isSchemaObject) {
                continue;
            }
            DbObjectLock lock = locks[type.value];
            if (lock == null) {
                continue;
            }
            Transaction owner = lock.getTransaction();
            Transaction current = session.peekTransaction();
            if (owner != null && owner != current && !owner.isClosed()) {
                result = LOCK_PARTIAL;
                if (skippedTypes != null) {
                    skippedTypes[type.value] = true;
                }
                continue;
            }
            if (!lock.tryExclusiveLock(session)) {
                return LOCK_WAIT;
            }
        }
        return result;
    }

    public boolean isDropping() {
        Transaction dropTx = dropTransaction;
        return dropTx != null && !dropTx.isClosed();
    }

    public boolean isDroppingByOther(ServerSession session) {
        Transaction dropTx = dropTransaction;
        if (dropTx == null || dropTx.isClosed()) {
            return false;
        }
        Transaction current = session == null ? null : session.peekTransaction();
        return current != dropTx;
    }

    public Transaction beginDrop(ServerSession session) {
        Transaction tx = session == null ? null : session.peekTransaction();
        if (tx == null && session != null) {
            tx = session.getTransaction();
        }
        dropTransaction = tx;
        return tx;
    }

    public void clearDropTransaction(Transaction tx) {
        if (dropTransaction == tx) {
            dropTransaction = null;
        }
    }

    private void checkNotDroppingByOther(ServerSession session) {
        if (session == null || (database != null && database.isStarting())) {
            return;
        }
        if (isDroppingByOther(session)) {
            throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1,
                    getName() == null ? "" : getName());
        }
    }

    public Row tryLockSchemaObject(ServerSession session, SchemaObject obj, int errorCode) {
        return database.tryLockDbObject(session, obj, errorCode);
    }

    /**
     * Add an object to this schema.
     *
     * @param obj the object to add
     */
    // 执行DDL语句时session不为null，需要在meta表中增加一条对应的记录
    public void add(ServerSession session, SchemaObject obj, DbObjectLock lock) {
        SystemOutline.createNode(SystemOutlineNode.addSchemaObject);
        checkNotDropped(session);
        TransactionalDbObjects dbObjects = dbObjectsArray[obj.getType().value];
        int id = obj.getId();

        if (SysProperties.CHECK) {
            if (obj.getSchema() != this) {
                DbException.throwInternalError("wrong schema");
            }
            if (session != null) {
                if (id < 0) {
                    DbException.throwInternalError("object id<0" + id);
                }
                if (!database.isObjectIdEnabled(id)) {
                    DbException.throwInternalError("object id is not enabled: " + id);
                }
            }
            if (dbObjects.containsKeyForDdl(session, obj.getName()))
                DbException.throwInternalError("object already exists: " + obj.getName());
        }

        // id为0的对象是系统内置的；
        // session如果为null表示只是单纯的想增加一个SchemaObject；
        // 如果数据库正在启动阶段(执行meta表中的create语句的阶段)，
        // 因为此时是单线程运行的，所以也只需简单增加一个SchemaObject即可
        if (id <= 0 || session == null || database.isStarting()) {
            if (database != null) {
                database.registerObjectIdOwner(obj);
            }
            dbObjects.add(obj);
            return;
        }

        // 先执行addMeta再执行put，因为addMeta可能会失败
        final DbObjectType objType = obj.getType();
        final String objSql = safeCreateSQL(obj);
        final long objToken = database.getObjectIdToken(id);
        try {
            database.tryAddMeta(session, obj);
        } catch (RuntimeException e) {
            database.cleanupFailedAddedObject(obj, id, objToken);
            throw e;
        }
        dbObjects.copyOnAdd(session, obj);

        if (lock != null) {
            final long snapshotVersion = session.getTransaction().getTransactionId();
            final Transaction snapshotOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            final String objName = obj.getName();
            final int objId = obj.getId();
            final Database db = this.database;
            lock.addHandler(ar -> {
                if (!session.isCommandValid(handlerCommandSerial)) {
                    return;
                }
                if (Database.isHandlerCommitted(session, snapshotOwner, ar)) {
                    if (isGoneForCommit(session)) {
                        // DROP SCHEMA(并发事务)已删除本schema：不能再把对象发布到
                        // schema map；清理资源/storage/LOB并按归属校验删除孤儿meta，
                        // 孤儿行未删除前id保持reserved。
                        cleanupGoneObject(obj, objName, objId, objType, objSql, dbObjects,
                                snapshotVersion, snapshotOwner, db);
                        freeUniqueName(objName);
                    } else if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                        if (isGoneForCommit(session)) {
                            // DROP SCHEMA may commit between the pre-check and commitWithResult.
                            if (objName != null) {
                                dbObjects.remove(objName);
                            }
                            cleanupAbandonedObject(obj, objName, objId, objType,
                                    safeCreateSQL(obj) != null ? safeCreateSQL(obj) : objSql, db);
                            freeUniqueName(objName);
                            db.getNextModificationMetaId();
                        } else {
                            freeUniqueName(objName);
                        }
                    } else {
                        dbObjects.addDeferredActions(snapshotVersion, snapshotOwner,
                                () -> freeUniqueName(objName), () -> {
                                    cleanupRolledBackObject(obj, db);
                                    db.getNextModificationMetaId();
                                    freeUniqueName(objName);
                                });
                    }
                } else {
                    cleanupRolledBackObject(obj, db);
                    rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                    freeUniqueName(objName);
                }
            });
        }
    }

    public boolean isGoneForCommit() {
        return isGoneForCommit(null);
    }

    public boolean isGoneForCommit(ServerSession session) {
        if (database == null || getName() == null) {
            return true;
        }
        Transaction dropTx = dropTransaction;
        try {
            Schema committed = database.findSchema(null, getName());
            if (committed == this) {
                // schema仍在committed map中(包括DROP尚未提交/已回滚)：允许正常提交。
                // 仅在drop事务已经结束时清掉遗留标记。
                if (dropTx != null && dropTx.isClosed() && dropTransaction == dropTx) {
                    dropTransaction = null;
                }
                return false;
            }
            if (committed != null) {
                // 已提交的删除/重命名：schema不再映射到当前对象。
                return true;
            }
            if (session != null) {
                // 当前事务新建但尚未发布的 schema 在 committed map 中还不存在；
                // 只要本事务的 DDL 视图仍能解析到它且没有其他事务正在 DROP，
                // 它就是合法的新 schema，不能按“已删除”处理。
                try {
                    if (!isDroppingByOther(session)
                            && database.findSchemaForDdl(session, getName()) == this) {
                        if (dropTx != null && dropTx.isClosed() && dropTransaction == dropTx) {
                            dropTransaction = null;
                        }
                        return false;
                    }
                } catch (RuntimeException ignore) {
                }
            }
        } catch (RuntimeException e) {
            return true;
        }
        return true;
    }

    private static String safeCreateSQL(DbObject obj) {
        try {
            return obj.getCreateSQL();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ArrayList<SchemaObject> collectChildSchemaObjects(SchemaObject obj) {
        ArrayList<SchemaObject> children = new ArrayList<>();
        try {
            List<? extends DbObject> list = obj.getChildren();
            if (list != null) {
                for (DbObject child : list) {
                    if (child instanceof SchemaObject && !child.isInvalid()) {
                        children.add((SchemaObject) child);
                    }
                }
            }
        } catch (RuntimeException e) {
            // best effort
        }
        return children;
    }

    private void cleanupGoneObject(SchemaObject obj, String objName, int objId, DbObjectType objType,
            String objSql, TransactionalDbObjects dbObjects, long snapshotVersion,
            Transaction snapshotOwner, Database db) {
        cleanupAbandonedObject(obj, objName, objId, objType, objSql, db);
        rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
    }

    private void cleanupAbandonedObject(SchemaObject obj, String objName, int objId,
            DbObjectType objType, String objSql, Database db) {
        final long objToken = objId > 0 ? db.getObjectIdToken(objId) : 0;
        String currentSql = safeCreateSQL(obj);
        if (currentSql != null) {
            objSql = currentSql;
        }
        if (objId > 0) {
            db.scheduleOrphanMetaRowRemoval(objId, objType, objSql, false, obj, null);
        }
        ArrayList<SchemaObject> children = collectChildSchemaObjects(obj);
        ArrayList<DbObject> attachedTargets = new ArrayList<>(children.size() + 1);
        attachedTargets.add(obj);
        int[] childIds = new int[children.size()];
        long[] childTokens = new long[children.size()];
        for (int i = 0; i < children.size(); i++) {
            SchemaObject child = children.get(i);
            attachedTargets.add(child);
            int childId = child.getId();
            childIds[i] = childId;
            childTokens[i] = childId > 0 ? db.getObjectIdToken(childId) : 0;
            if (childId > 0) {
                db.scheduleOrphanMetaRowRemoval(childId, child.getType(), safeCreateSQL(child),
                        false, child, null);
            }
        }
        db.cleanupDroppedAttachedObjects(attachedTargets);
        cleanupObjectResources(obj, db);
        for (int i = 0; i < children.size(); i++) {
            SchemaObject child = children.get(i);
            if (!child.isInvalid()) {
                removeInternal(child, db);
            }
        }
        if (obj.isInvalid() && objId > 0) {
            db.clearObjectId(objId, obj, objToken);
        }
        for (int i = 0; i < children.size(); i++) {
            if (children.get(i).isInvalid() && childIds[i] > 0) {
                db.clearObjectId(childIds[i], children.get(i), childTokens[i]);
            }
        }
    }

    private void cleanupRolledBackObject(SchemaObject obj, Database db) {
        cleanupObjectResources(obj, db);
    }

    private void cleanupObjectResources(SchemaObject obj, Database db) {
        if (obj == null) {
            return;
        }
        if (!obj.isInvalid()) {
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException e) {
                // best effort; still invalidate/release object below
            }
        }
        removeInternal(obj, db);
    }

    public void update(ServerSession session, SchemaObject obj, Row oldRow, DbObjectLock lock) {
        checkNotDropped(session);
        TransactionalDbObjects dbObjects = dbObjectsArray[obj.getType().value];
        int id = obj.getId();

        if (SysProperties.CHECK) {
            if (obj.getSchema() != this) {
                DbException.throwInternalError("wrong schema");
            }
            if (session == null) {
                DbException.throwInternalError("session is null");
            }
            if (id < 0) {
                DbException.throwInternalError("object id<0" + id);
            }
            if (!database.isObjectIdEnabled(id)) {
                DbException.throwInternalError("object id is not enabled: " + id);
            }
        }

        database.updateMeta(session, obj, oldRow);
        dbObjects.copyOnAdd(session, obj);

        if (lock != null) {
            final long snapshotVersion = session.getTransaction().getTransactionId();
            final Transaction snapshotOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            final Database db = this.database;
            final ArrayList<MetaRowInfo> metaRows = new ArrayList<>(1);
            captureMetaRowInfo(metaRows, obj);
            lock.addHandler(ar -> {
                if (!session.isCommandValid(handlerCommandSerial)) {
                    return;
                }
                if (Database.isHandlerCommitted(session, snapshotOwner, ar)) {
                    if (isGoneForCommit(session)) {
                        rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                        if (!obj.isInvalid() && obj.getName() != null) {
                            dbObjects.remove(obj.getName());
                        }
                        scheduleOrphanMetaRows(db, metaRows);
                        scheduleLateObjectCleanup(obj, dbObjects, db);
                        db.getNextModificationMetaId();
                    } else if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                        if (isGoneForCommit(session)) {
                            if (!obj.isInvalid()) {
                                dbObjects.remove(obj.getName());
                            }
                            scheduleOrphanMetaRows(db, metaRows);
                            scheduleLateObjectCleanup(obj, dbObjects, db);
                            db.getNextModificationMetaId();
                        } else {
                            obj.onUpdateComplete();
                        }
                    } else {
                        dbObjects.addDeferredActions(snapshotVersion, snapshotOwner,
                                obj::onUpdateComplete, () -> db.getNextModificationMetaId());
                    }
                } else {
                    rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                    if (isGoneForCommit(session)) {
                        scheduleOrphanMetaRows(db, metaRows);
                        scheduleLateObjectCleanup(obj, dbObjects, db);
                        db.getNextModificationMetaId();
                    }
                }
            });
        }
    }

    private static final class MetaRowInfo {
        final int id;
        final DbObjectType type;
        final String sql;
        final DbObject object;
        final long token;

        MetaRowInfo(int id, DbObjectType type, String sql, DbObject object, long token) {
            this.id = id;
            this.type = type;
            this.sql = sql;
            this.object = object;
            this.token = token;
        }
    }

    private void captureMetaRowInfo(ArrayList<MetaRowInfo> rows, DbObject obj) {
        if (obj == null || obj.isInvalid()) {
            return;
        }
        int id = obj.getId();
        if (id > 0) {
            long token = database != null ? database.getObjectIdToken(id) : 0;
            rows.add(new MetaRowInfo(id, obj.getType(), safeCreateSQL(obj), obj, token));
        }
    }

    private void scheduleOrphanMetaRows(Database db, ArrayList<MetaRowInfo> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            MetaRowInfo row = rows.get(i);
            db.scheduleOrphanMetaRowRemoval(row.id, row.type, row.sql, false, row.object, null);
        }
        for (int i = 0; i < rows.size(); i++) {
            MetaRowInfo row = rows.get(i);
            // 只在对象真正invalid后携带身份/分配代请求释放id；仍存活(例如被RR
            // 快照引用而延迟失效)的对象绝不能因meta行删除而提前释放id。
            if (row.object != null && row.object.isInvalid()) {
                db.clearObjectId(row.id, row.object, row.token);
            }
        }
    }

    private void scheduleLateObjectCleanup(SchemaObject obj, TransactionalDbObjects dbObjects,
            Database db) {
        if (obj == null || obj.isInvalid()) {
            return;
        }
        TransactionEngine te = db.getTransactionEngine();
        dbObjects.scheduleInvalidation(te, obj, () -> cleanupObjectResources(obj, db));
    }

    /**
     * Remove an object from this schema.
     *
     * @param obj the object to remove
     */
    public void remove(ServerSession session, SchemaObject obj, DbObjectLock lock) {
        if (obj == null || obj.isInvalid())
            return;
        String objName = obj.getName();
        DbObjectType type = obj.getType();
        if (session != null && removeLocalTempSchemaObject(session, obj)) {
            int id = obj.getId();
            long token = id > 0 && database != null ? database.getObjectIdToken(id) : 0L;
            freeUniqueName(objName);
            obj.invalidate();
            if (id > 0 && database != null) {
                try {
                    database.clearObjectId(id, obj, token);
                } catch (Throwable ignore) {
                }
            }
        } else {
            TransactionalDbObjects dbObjects = dbObjectsArray[type.value];
            SchemaObject removeObj = obj;
            if (session != null) {
                DbObject current = objName == null ? null : dbObjects.findForDdl(session, objName);
                if (!(current instanceof SchemaObject)) {
                    // 其它事务尚未提交的rename会原地修改共享对象的名字，committed map的key
                    // 仍是旧名。按对象identity在ForDdl视图中回查真实key，不能按新名判空
                    // 而静默跳过删除(否则对象/meta留在已删除schema的TDO中)。
                    current = null;
                    HashMap<String, DbObject> visible = dbObjects.getDbObjectsForDdl(session);
                    for (HashMap.Entry<String, DbObject> entry : visible.entrySet()) {
                        if (entry.getValue() == obj) {
                            objName = entry.getKey();
                            current = obj;
                            break;
                        }
                    }
                }
                if (current instanceof SchemaObject) {
                    // 调用方可能持有ALTER SEQUENCE之前缓存的旧对象(比如表的隐藏序列列表)，
                    // 删除时必须操作session当前看到的live对象，否则会清理错id/元数据。
                    if (current != removeObj) {
                        removeObj = (SchemaObject) current;
                    }
                } else if (current == null) {
                    // 同一对象可能被重复remove(例如同一张表的多个列引用同一个Sequence)，
                    // 或者调用方持有的是已经删除/失效的旧引用。必须幂等返回，
                    // 否则会注册重复的remove handler，提交/回滚解锁时二次clearObjectId(-1)。
                    return;
                }
            }

            if (session == null) {
                dbObjects.remove(objName);
                final SchemaObject target = removeObj;
                final int targetId = target.getId();
                final String targetSql = safeCreateSQL(target);
                final String targetName = objName;
                database.removeRightsAndCommentsForDroppedObject(target);
                try {
                    if (!target.isInvalid()) {
                        target.removeChildrenAndResources(null, null);
                    }
                } catch (RuntimeException ignore) {
                }
                boolean metaRemoved = database.removeMetaRowStandaloneForCleanup(targetId);
                if (metaRemoved) {
                    finishRemovedObject(target, targetId);
                    freeUniqueName(targetName);
                } else if (targetId > 0) {
                    database.scheduleOrphanMetaRowRemoval(targetId, type, targetSql, false, target,
                            () -> {
                                finishRemovedObject(target, targetId);
                                freeUniqueName(targetName);
                            });
                } else {
                    finishRemovedObject(target, targetId);
                    freeUniqueName(targetName);
                }
                return;
            }

            final SchemaObject target = removeObj;
            final int targetId = target.getId();
            final String targetSql = safeCreateSQL(target);
            target.removeChildrenAndResources(session, lock);
            final boolean metaRemoved = database.tryRemoveMetaChecked(session, target, lock);
            dbObjects.copyOnRemove(session, objName);
            final long snapshotVersion = session.getTransaction().getTransactionId();
            final Transaction snapshotOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            final Database db = this.database;

            if (lock != null) {
                lock.addHandler(ar -> {
                    if (!session.isCommandValid(handlerCommandSerial)) {
                        return;
                    }
                    if (Database.isHandlerCommitted(session, snapshotOwner, ar)) {
                        if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                            // 提交删除后不能立即invalidate/清id：可能还有RR快照或
                            // 尚未物化的活跃RR需要从历史链读取该对象。
                            if (metaRemoved) {
                                dbObjects.scheduleInvalidation(snapshotOwner, target,
                                        () -> finishRemovedObject(target, targetId));
                            } else {
                                db.scheduleDeferredSchemaObjectRemoval(target, dbObjects,
                                        targetId, targetSql,
                                        () -> finishRemovedObject(target, targetId));
                            }
                        } else {
                            Runnable deferred = () -> {
                                if (metaRemoved) {
                                    dbObjects.scheduleInvalidation(snapshotOwner, target,
                                            () -> finishRemovedObject(target, targetId));
                                } else {
                                    db.scheduleDeferredSchemaObjectRemoval(target, dbObjects,
                                            targetId, targetSql,
                                            () -> finishRemovedObject(target, targetId));
                                }
                            };
                            dbObjects.addDeferredActions(snapshotVersion, snapshotOwner,
                                    deferred,
                                    () -> db.getNextModificationMetaId());
                        }
                    } else {
                        rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                    }
                });
            }
        }
    }

    // DDL回滚之后元数据又变回去了，要让缓存中的prepared statement重新编译
    private void rollbackDbObjects(TransactionalDbObjects dbObjects) {
        dbObjects.rollback();
        if (database != null) {
            database.getNextModificationMetaId();
        }
    }

    private void rollbackDbObjects(TransactionalDbObjects dbObjects, long snapshotVersion,
            Transaction snapshotOwner) {
        rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, database);
    }

    private void rollbackDbObjects(TransactionalDbObjects dbObjects, long snapshotVersion,
            Transaction snapshotOwner, Database db) {
        dbObjects.rollbackSnapshot(snapshotVersion, snapshotOwner);
        if (db != null) {
            db.getNextModificationMetaId();
        }
    }

    private void removeInternal(SchemaObject obj) {
        removeInternal(obj, this.database);
    }

    private void removeInternal(SchemaObject obj, Database db) {
        if (obj == null)
            return;
        synchronized (obj) {
            if (obj.isInvalid())
                return;
            String name = obj.getName();
            int id = obj.getId();
            long token = id > 0 && db != null ? db.getObjectIdToken(id) : 0;
            freeUniqueName(name);
            // 先invalidate(占位)，再带对象身份/分配代释放id。
            obj.invalidate();
            if (id > 0 && db != null) {
                db.clearObjectId(id, obj, token);
            }
        }
    }

    private boolean removeLocalTempSchemaObject(ServerSession session, SchemaObject obj) {
        DbObjectType type = obj.getType();
        if (type == DbObjectType.TABLE_OR_VIEW) {
            Table table = (Table) obj;
            if (table.isTemporary() && !table.isGlobalTemporary()) {
                session.removeLocalTempTable(table);
                return true;
            }
        } else if (type == DbObjectType.INDEX) {
            Index index = (Index) obj;
            Table table = index.getTable();
            if (table.isTemporary() && !table.isGlobalTemporary()) {
                session.removeLocalTempTableIndex(index);
                return true;
            }
        } else if (type == DbObjectType.CONSTRAINT) {
            Constraint constraint = (Constraint) obj;
            Table table = constraint.getTable();
            if (table.isTemporary() && !table.isGlobalTemporary()) {
                session.removeLocalTempTableConstraint(constraint);
                return true;
            }
        } else if (type == DbObjectType.TRIGGER) {
            TriggerObject trigger = (TriggerObject) obj;
            Table table = trigger.getTable();
            if (table != null && table.isTemporary() && !table.isGlobalTemporary()) {
                // Local temporary triggers are removed synchronously without a
                // transaction rollback path.
                String triggerName = trigger.getName();
                int triggerId = trigger.getId();
                long token = triggerId > 0 && database != null
                        ? database.getObjectIdToken(triggerId)
                        : 0L;
                TransactionalDbObjects triggerObjects = dbObjectsArray[DbObjectType.TRIGGER.value];
                if (triggerName != null) {
                    triggerObjects.removeLocalTempObject(session, trigger);
                }
                session.removeLocalTempTrigger(trigger);
                trigger.invalidate();
                if (triggerId > 0 && database != null) {
                    try {
                        database.clearObjectId(triggerId, trigger, token);
                    } catch (Throwable ignore) {
                    }
                }
                return true;
            }
        }
        return false;
    }

    public void removeTriggersForLocalTempTable(ServerSession session, Table table) {
        if (session == null || table == null) {
            return;
        }
        TransactionalDbObjects triggerObjects = dbObjectsArray[DbObjectType.TRIGGER.value];
        HashMap<String, DbObject> triggerMap = triggerObjects.getDbObjectsForDdl(session);
        ArrayList<TriggerObject> toRemove = new ArrayList<>();
        for (DbObject obj : triggerMap.values()) {
            if (obj instanceof TriggerObject) {
                TriggerObject trigger = (TriggerObject) obj;
                if (trigger.getTable() == table) {
                    toRemove.add(trigger);
                }
            }
        }
        for (int i = 0; i < toRemove.size(); i++) {
            TriggerObject trigger = toRemove.get(i);
            String triggerName = trigger.getName();
            int triggerId = trigger.getId();
            long token = triggerId > 0 && database != null
                    ? database.getObjectIdToken(triggerId)
                    : 0L;
            if (triggerName != null) {
                triggerObjects.removeLocalTempObject(session, trigger);
            }
            trigger.invalidate();
            if (triggerId > 0 && database != null) {
                try {
                    database.clearObjectId(triggerId, trigger, token);
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private void checkNotDropped(ServerSession session) {
        if (session == null) {
            return;
        }
        if (database != null && database.isStarting()) {
            return;
        }
        if (database == null || getName() == null || isDroppingByOther(session)
                || isGoneForCommit(session)) {
            String schemaName = getName();
            throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1,
                    schemaName == null ? "" : schemaName);
        }
    }

    /**
     * Rename a schema object.
     *
     * @param session the session
     * @param obj the object to rename
     * @param newName the new name
     */
    public void rename(ServerSession session, SchemaObject obj, String newName, DbObjectLock lock) {
        checkNotDropped(session);
        TransactionalDbObjects dbObjects = dbObjectsArray[obj.getType().value];
        String oldName = obj.getName();
        if (SysProperties.CHECK) {
            if (session != null ? !dbObjects.containsKeyForDdl(session, oldName)
                    : !dbObjects.containsKey(session, oldName)) {
                DbException.throwInternalError("not found: " + oldName);
            }
            if (oldName.equals(newName) || (session != null
                    ? dbObjects.containsKeyForDdl(session, newName)
                    : dbObjects.containsKey(session, newName))) {
                DbException.throwInternalError("object already exists: " + newName);
            }
        }

        obj.checkRename();
        final long handlerCommandSerial = session == null ? 0L
                : session.getCurrentCommandSerial();
        final Transaction handlerOwner = session == null ? null : session.getTransaction();
        if (session != null && database != null) {
            database.addTransactionAction(session, null, () -> {
                if (!oldName.equals(obj.getName())) {
                    obj.rename(oldName);
                }
                database.getNextModificationMetaId();
            }, null, false);
        }
        dbObjects.copyOnRemove(session, oldName);
        obj.rename(newName);
        dbObjects.add(session, obj);
        final long snapshotVersion = session.getTransaction().getTransactionId();
        final Transaction snapshotOwner = session.getTransaction();
        final Database db = this.database;
        final ArrayList<MetaRowInfo> metaRows = new ArrayList<>(4);

        lock.addHandler(ar -> {
            if (session != null && !session.isCommandValid(handlerCommandSerial)) {
                return;
            }
            if (Database.isHandlerCommitted(session, handlerOwner != null ? handlerOwner : snapshotOwner,
                    ar)) {
                if (isGoneForCommit(session)) {
                    if (!obj.isInvalid()) {
                        obj.rename(oldName);
                    }
                    scheduleOrphanMetaRows(db, metaRows);
                    rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                    freeUniqueName(oldName);
                    freeUniqueName(newName);
                } else if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                    if (isGoneForCommit(session)) {
                        if (!obj.isInvalid()) {
                            obj.rename(oldName);
                        }
                        if (oldName != null) {
                            dbObjects.remove(oldName);
                        }
                        if (newName != null) {
                            dbObjects.remove(newName);
                        }
                        scheduleOrphanMetaRows(db, metaRows);
                        scheduleLateObjectCleanup(obj, dbObjects, db);
                        db.getNextModificationMetaId();
                    }
                    freeUniqueName(oldName);
                    freeUniqueName(newName);
                } else {
                    dbObjects.addDeferredActions(snapshotVersion, snapshotOwner, () -> {
                        freeUniqueName(oldName);
                        freeUniqueName(newName);
                    }, () -> {
                        obj.rename(oldName);
                        db.getNextModificationMetaId();
                        freeUniqueName(oldName);
                        freeUniqueName(newName);
                    });
                }
            } else {
                if (!oldName.equals(obj.getName())) {
                    obj.rename(oldName);
                }
                rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner, db);
                freeUniqueName(oldName);
                freeUniqueName(newName);
            }
        });

        if (session != null) {
            database.updateMetaAndFirstLevelChildren(session, obj);
            captureMetaRowInfo(metaRows, obj);
            ArrayList<SchemaObject> children = collectChildSchemaObjects(obj);
            for (int i = 0; i < children.size(); i++) {
                captureMetaRowInfo(metaRows, children.get(i));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T find(DbObjectType type, ServerSession session, String name) {
        return (T) dbObjectsArray[type.value].find(session, name);
    }

    @SuppressWarnings("unchecked")
    private <T> T findForDdl(DbObjectType type, ServerSession session, String name) {
        if (session == null) {
            return (T) dbObjectsArray[type.value].find(null, name);
        }
        return (T) dbObjectsArray[type.value].findForDdl(session, name);
    }

    /**
     * Try to find a table or view with this name. This method returns null if
     * no object with this name exists. Local temporary tables are also returned.
     *
     * @param session the session
     * @param name the object name
     * @return the object or null
     */
    public Table findTableOrView(ServerSession session, String name) {
        Table table = find(DbObjectType.TABLE_OR_VIEW, session, name);
        if (table == null && session != null) {
            table = session.findLocalTempTable(name);
        }
        return table;
    }

    public Table findTableOrViewForDdl(ServerSession session, String name) {
        Table table = findForDdl(DbObjectType.TABLE_OR_VIEW, session, name);
        if (table == null && session != null) {
            table = session.findLocalTempTable(name);
        }
        return table;
    }

    /**
     * Try to find an index with this name. This method returns null if
     * no object with this name exists.
     *
     * @param session the session
     * @param name the object name
     * @return the object or null
     */
    public Index findIndex(ServerSession session, String name) {
        Index index = find(DbObjectType.INDEX, session, name);
        if (index == null && session != null) {
            index = session.findLocalTempTableIndex(name);
        }
        return index;
    }

    public Index findIndexForDdl(ServerSession session, String name) {
        Index index = findForDdl(DbObjectType.INDEX, session, name);
        if (index == null && session != null) {
            index = session.findLocalTempTableIndex(name);
        }
        return index;
    }

    /**
     * Try to find a trigger with this name. This method returns null if
     * no object with this name exists.
     *
     * @param name the object name
     * @return the object or null
     */
    public TriggerObject findTrigger(ServerSession session, String name) {
        TriggerObject local = session == null ? null : session.findLocalTempTrigger(name);
        return local != null ? local : find(DbObjectType.TRIGGER, session, name);
    }

    public TriggerObject findTriggerForDdl(ServerSession session, String name) {
        TriggerObject local = session == null ? null : session.findLocalTempTrigger(name);
        return local != null ? local : findForDdl(DbObjectType.TRIGGER, session, name);
    }

    /**
     * Try to find a sequence with this name. This method returns null if
     * no object with this name exists.
     *
     * @param sequenceName the object name
     * @return the object or null
     */
    public Sequence findSequence(ServerSession session, String sequenceName) {
        return find(DbObjectType.SEQUENCE, session, sequenceName);
    }

    public Sequence findSequenceForDdl(ServerSession session, String sequenceName) {
        return findForDdl(DbObjectType.SEQUENCE, session, sequenceName);
    }

    /**
     * Try to find a constraint with this name. This method returns null if no
     * object with this name exists.
     *
     * @param session the session
     * @param name the object name
     * @return the object or null
     */
    public Constraint findConstraint(ServerSession session, String name) {
        Constraint constraint = find(DbObjectType.CONSTRAINT, session, name);
        if (constraint == null && session != null) {
            constraint = session.findLocalTempTableConstraint(name);
        }
        return constraint;
    }

    public Constraint findConstraintForDdl(ServerSession session, String name) {
        Constraint constraint = findForDdl(DbObjectType.CONSTRAINT, session, name);
        if (constraint == null && session != null) {
            constraint = session.findLocalTempTableConstraint(name);
        }
        return constraint;
    }

    /**
     * Try to find a user defined constant with this name. This method returns
     * null if no object with this name exists.
     *
     * @param constantName the object name
     * @return the object or null
     */
    public Constant findConstant(ServerSession session, String constantName) {
        return find(DbObjectType.CONSTANT, session, constantName);
    }

    public Constant findConstantForDdl(ServerSession session, String constantName) {
        return findForDdl(DbObjectType.CONSTANT, session, constantName);
    }

    /**
     * Try to find a user defined function with this name. This method returns
     * null if no object with this name exists.
     *
     * @param functionAlias the object name
     * @return the object or null
     */
    public FunctionAlias findFunction(ServerSession session, String functionAlias) {
        return find(DbObjectType.FUNCTION_ALIAS, session, functionAlias);
    }

    public FunctionAlias findFunctionForDdl(ServerSession session, String functionAlias) {
        return findForDdl(DbObjectType.FUNCTION_ALIAS, session, functionAlias);
    }

    /**
     * Get the user defined aggregate function if it exists, or null if not.
     *
     * @param name the name of the user defined aggregate function
     * @return the aggregate function or null
     */
    public UserAggregate findAggregate(ServerSession session, String name) {
        return find(DbObjectType.AGGREGATE, session, name);
    }

    public UserAggregate findAggregateForDdl(ServerSession session, String name) {
        return findForDdl(DbObjectType.AGGREGATE, session, name);
    }

    /**
     * Get the user defined data type if it exists, or null if not.
     *
     * @param name the name of the user defined data type
     * @return the user defined data type or null
     */
    public UserDataType findUserDataType(ServerSession session, String name) {
        return find(DbObjectType.USER_DATATYPE, session, name);
    }

    public UserDataType findUserDataTypeForDdl(ServerSession session, String name) {
        return findForDdl(DbObjectType.USER_DATATYPE, session, name);
    }

    public Service findService(ServerSession session, String name) {
        return find(DbObjectType.SERVICE, session, name);
    }

    public Service findServiceForDdl(ServerSession session, String name) {
        return findForDdl(DbObjectType.SERVICE, session, name);
    }

    public TableView findViewForDdl(ServerSession session, String name) {
        Table table = findTableOrViewForDdl(session, name);
        return table instanceof TableView ? (TableView) table : null;
    }

    public Service getService(ServerSession session, String name) {
        Service service = findService(session, name);
        if (service == null) {
            throw DbException.get(ErrorCode.SERVICE_NOT_FOUND_1, name);
        }
        return service;
    }

    public Table getTableOrViewForDdl(ServerSession session, String name) {
        Table table = findTableOrViewForDdl(session, name);
        if (table == null) {
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, name);
        }
        return table;
    }

    public Index getIndexForDdl(ServerSession session, String name) {
        Index index = findIndexForDdl(session, name);
        if (index == null) {
            throw DbException.get(ErrorCode.INDEX_NOT_FOUND_1, name);
        }
        return index;
    }

    public Constraint getConstraintForDdl(ServerSession session, String name) {
        Constraint constraint = findConstraintForDdl(session, name);
        if (constraint == null) {
            throw DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, name);
        }
        return constraint;
    }

    public Constant getConstantForDdl(ServerSession session, String constantName) {
        Constant constant = findConstantForDdl(session, constantName);
        if (constant == null) {
            throw DbException.get(ErrorCode.CONSTANT_NOT_FOUND_1, constantName);
        }
        return constant;
    }

    public Sequence getSequenceForDdl(ServerSession session, String sequenceName) {
        Sequence sequence = findSequenceForDdl(session, sequenceName);
        if (sequence == null) {
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, sequenceName);
        }
        return sequence;
    }

    public TriggerObject getTriggerForDdl(ServerSession session, String name) {
        TriggerObject triggerObject = findTriggerForDdl(session, name);
        if (triggerObject == null) {
            throw DbException.get(ErrorCode.TRIGGER_NOT_FOUND_1, name);
        }
        return triggerObject;
    }

    public FunctionAlias getFunctionForDdl(ServerSession session, String name) {
        FunctionAlias functionAlias = findFunctionForDdl(session, name);
        if (functionAlias == null) {
            throw DbException.get(ErrorCode.FUNCTION_ALIAS_NOT_FOUND_1, name);
        }
        return functionAlias;
    }

    public UserDataType getUserDataTypeForDdl(ServerSession session, String name) {
        UserDataType userDataType = findUserDataTypeForDdl(session, name);
        if (userDataType == null) {
            throw DbException.get(ErrorCode.USER_DATA_TYPE_NOT_FOUND_1, name);
        }
        return userDataType;
    }

    /**
     * Release a unique object name.
     *
     * @param name the object name
     */
    public void freeUniqueName(String name) {
        if (name != null) {
            synchronized (temporaryUniqueNames) {
                temporaryUniqueNames.remove(name);
            }
        }
    }

    private String getUniqueName(DbObject obj, HashMap<String, ? extends DbObject> map, String prefix) {
        String hash = Integer.toHexString(obj.getName().hashCode()).toUpperCase();
        String name = null;
        synchronized (temporaryUniqueNames) {
            for (int i = 1, len = hash.length(); i < len; i++) {
                name = prefix + hash.substring(0, i);
                if (!map.containsKey(name) && !temporaryUniqueNames.contains(name)) {
                    break;
                }
                name = null;
            }
            if (name == null) {
                prefix = prefix + hash + "_";
                for (int i = 0;; i++) {
                    name = prefix + i;
                    if (!map.containsKey(name) && !temporaryUniqueNames.contains(name)) {
                        break;
                    }
                }
            }
            temporaryUniqueNames.add(name);
        }
        return name;
    }

    /**
     * Create a unique constraint name.
     *
     * @param session the session
     * @param table the constraint table
     * @return the unique name
     */
    public String getUniqueConstraintName(ServerSession session, Table table) {
        HashMap<String, ? extends DbObject> tableConstraints;
        if (table.isTemporary() && !table.isGlobalTemporary()) {
            tableConstraints = session.getLocalTempTableConstraints();
        } else {
            tableConstraints = getDbObjectsForDdl(session, DbObjectType.CONSTRAINT);
        }
        return getUniqueName(table, tableConstraints, "CONSTRAINT_");
    }

    /**
     * Create a unique index name.
     *
     * @param session the session
     * @param table the indexed table
     * @param prefix the index name prefix
     * @return the unique name
     */
    public String getUniqueIndexName(ServerSession session, Table table, String prefix) {
        HashMap<String, ? extends DbObject> tableIndexes;
        if (table.isTemporary() && !table.isGlobalTemporary()) {
            tableIndexes = session.getLocalTempTableIndexes();
        } else {
            tableIndexes = getDbObjectsForDdl(session, DbObjectType.INDEX);
        }
        return getUniqueName(table, tableIndexes, prefix);
    }

    /**
     * Get the table or view with the given name.
     * Local temporary tables are also returned.
     *
     * @param session the session
     * @param name the table or view name
     * @return the table or view
     * @throws DbException if no such object exists
     */
    public Table getTableOrView(ServerSession session, String name) {
        Table table = findTableOrView(session, name);
        if (table == null) {
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, name);
        }
        return table;
    }

    /**
     * Get the index with the given name.
     *
     * @param name the index name
     * @return the index
     * @throws DbException if no such object exists
     */
    public Index getIndex(ServerSession session, String name) {
        Index index = findIndex(session, name);
        if (index == null) {
            throw DbException.get(ErrorCode.INDEX_NOT_FOUND_1, name);
        }
        return index;
    }

    /**
     * Get the constraint with the given name.
     *
     * @param name the constraint name
     * @return the constraint
     * @throws DbException if no such object exists
     */
    public Constraint getConstraint(ServerSession session, String name) {
        Constraint constraint = findConstraint(session, name);
        if (constraint == null) {
            throw DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, name);
        }
        return constraint;
    }

    /**
     * Get the user defined constant with the given name.
     *
     * @param constantName the constant name
     * @return the constant
     * @throws DbException if no such object exists
     */
    public Constant getConstant(ServerSession session, String constantName) {
        Constant constant = findConstant(session, constantName);
        if (constant == null) {
            throw DbException.get(ErrorCode.CONSTANT_NOT_FOUND_1, constantName);
        }
        return constant;
    }

    /**
     * Get the sequence with the given name.
     *
     * @param sequenceName the sequence name
     * @return the sequence
     * @throws DbException if no such object exists
     */
    public Sequence getSequence(ServerSession session, String sequenceName) {
        Sequence sequence = findSequence(session, sequenceName);
        if (sequence == null) {
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, sequenceName);
        }
        return sequence;
    }

    public TriggerObject getTrigger(ServerSession session, String name) {
        TriggerObject triggerObject = findTrigger(session, name);
        if (triggerObject == null) {
            throw DbException.get(ErrorCode.TRIGGER_NOT_FOUND_1, name);
        }
        return triggerObject;
    }

    public FunctionAlias getFunction(ServerSession session, String name) {
        FunctionAlias functionAlias = findFunction(session, name);
        if (functionAlias == null) {
            throw DbException.get(ErrorCode.FUNCTION_ALIAS_NOT_FOUND_1, name);
        }
        return functionAlias;
    }

    public UserDataType getUserDataType(ServerSession session, String name) {
        UserDataType userDataType = findUserDataType(session, name);
        if (userDataType == null) {
            throw DbException.get(ErrorCode.USER_DATA_TYPE_NOT_FOUND_1, name);
        }
        return userDataType;
    }

    /**
     * Get all objects.
     *
     * @return a (possible empty) list of all objects
     */
    public ArrayList<SchemaObject> getAll() {
        ArrayList<SchemaObject> all = new ArrayList<>();
        for (DbObjectType type : DbObjectType.TYPES) {
            if (type.isSchemaObject) {
                HashMap<String, SchemaObject> map = getDbObjects(type);
                all.addAll(map.values());
            }
        }
        return all;
    }

    public ArrayList<SchemaObject> getAll(ServerSession session) {
        if (session == null) {
            return getAll();
        }
        ArrayList<SchemaObject> all = new ArrayList<>();
        for (DbObjectType type : DbObjectType.TYPES) {
            if (type.isSchemaObject) {
                HashMap<String, SchemaObject> map = getDbObjects(session, type);
                all.addAll(map.values());
            }
        }
        return all;
    }

    public ArrayList<SchemaObject> getAllForDdl(ServerSession session) {
        if (session == null) {
            return getAll();
        }
        ArrayList<SchemaObject> all = new ArrayList<>();
        for (DbObjectType type : DbObjectType.TYPES) {
            if (type.isSchemaObject) {
                HashMap<String, SchemaObject> map = getDbObjectsForDdl(session, type);
                all.addAll(map.values());
            }
        }
        return all;
    }

    /**
     * Get all objects of the given type.
     *
     * @param type the object type
     * @return a (possible empty) list of all objects
     */
    public ArrayList<SchemaObject> getAll(DbObjectType type) {
        HashMap<String, SchemaObject> map = getDbObjects(type);
        return new ArrayList<>(map.values());
    }

    public ArrayList<SchemaObject> getAll(ServerSession session, DbObjectType type) {
        if (session == null) {
            return getAll(type);
        }
        HashMap<String, SchemaObject> map = getDbObjects(session, type);
        return new ArrayList<>(map.values());
    }

    public ArrayList<SchemaObject> getAllForDdl(ServerSession session, DbObjectType type) {
        if (session == null) {
            return getAll(type);
        }
        HashMap<String, SchemaObject> map = getDbObjectsForDdl(session, type);
        return new ArrayList<>(map.values());
    }

    /**
     * Get all tables and views.
     *
     * @return a (possible empty) list of all objects
     */
    public ArrayList<Table> getAllTablesAndViews() {
        HashMap<String, Table> tables = getDbObjects(DbObjectType.TABLE_OR_VIEW);
        return new ArrayList<>(tables.values());
    }

    public ArrayList<Table> getAllTablesAndViews(ServerSession session) {
        if (session == null) {
            return getAllTablesAndViews();
        }
        HashMap<String, Table> tables = getDbObjects(session, DbObjectType.TABLE_OR_VIEW);
        return new ArrayList<>(tables.values());
    }

    public ArrayList<Table> getAllTablesAndViewsForDdl(ServerSession session) {
        if (session == null) {
            return getAllTablesAndViews();
        }
        HashMap<String, Table> tables = getDbObjectsForDdl(session, DbObjectType.TABLE_OR_VIEW);
        return new ArrayList<>(tables.values());
    }

    public ArrayList<Service> getAllServices() {
        HashMap<String, Service> services = getDbObjects(DbObjectType.SERVICE);
        return new ArrayList<>(services.values());
    }

    public ArrayList<Service> getAllServices(ServerSession session) {
        if (session == null) {
            return getAllServices();
        }
        HashMap<String, Service> services = getDbObjects(session, DbObjectType.SERVICE);
        return new ArrayList<>(services.values());
    }

    /**
     * Add a table to the schema.
     *
     * @param data the create table information
     * @return the created {@link Table} object
     */
    public Table createTable(CreateTableData data) {
        data.schema = this;
        // 用默认的数据库参数
        if (data.storageEngineName == null) {
            data.storageEngineName = database.getDefaultStorageEngineName();
        }
        if (data.storageEngineName != null) {
            StorageEngine engine = PluggableEngine.getEngine(StorageEngine.class,
                    data.storageEngineName);
            if (engine instanceof TableFactory) {
                return ((TableFactory) engine).createTable(data);
            }
            return new StandardTable(data, engine);
        }
        throw DbException.convert(new NullPointerException("table engine is null"));
    }

    public TransactionalDbObjects[] getTransactionalDbObjectsArray() {
        return dbObjectsArray;
    }
}
