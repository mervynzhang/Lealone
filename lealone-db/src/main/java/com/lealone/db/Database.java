/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipOutputStream;

import com.lealone.agent.CodeAgent;
import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.trace.Trace;
import com.lealone.common.trace.TraceModuleType;
import com.lealone.common.trace.TraceSystem;
import com.lealone.common.util.BitField;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.common.util.MapUtils;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.StringUtils;
import com.lealone.common.util.TempFileDeleter;
import com.lealone.common.util.Utils;
import com.lealone.db.api.DatabaseEventListener;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncResultHandler;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.index.IndexType;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.plugin.PluggableEngine;
import com.lealone.db.plugin.PluginObject;
import com.lealone.db.row.Row;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.SchedulerLock;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.SchemaObject;
import com.lealone.db.schema.Sequence;
import com.lealone.db.schema.TriggerObject;
import com.lealone.db.service.ExternalService;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.Session;
import com.lealone.db.stats.QueryStatisticsData;
import com.lealone.db.table.Column;
import com.lealone.db.table.CreateTableData;
import com.lealone.db.table.InfoMetaTable;
import com.lealone.db.table.PerfMetaTable;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableAlterHistory;
import com.lealone.db.table.TableView;
import com.lealone.db.util.SourceCompiler;
import com.lealone.db.value.CompareMode;
import com.lealone.db.value.Value;
import com.lealone.net.NetNode;
import com.lealone.sql.SQLEngine;
import com.lealone.sql.SQLParser;
import com.lealone.storage.BackupContext;
import com.lealone.storage.BackupManifest;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageBase;
import com.lealone.storage.StorageBuilder;
import com.lealone.storage.StorageEngine;
import com.lealone.storage.StorageSetting;
import com.lealone.storage.fs.FileStorage;
import com.lealone.storage.fs.FileUtils;
import com.lealone.storage.lob.LobLocalStorage;
import com.lealone.storage.lob.LobStorage;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;
import com.lealone.transaction.TransactionEngine.GcTask;

/**
 * There is one database object per open database.
 *
 * @author H2 Group
 * @author zhh
 */
public class Database extends DbObjectBase implements DataHandler {

    private static final Logger logger = LoggerFactory.getLogger(Database.class);

    /**
     * The default name of the system user. This name is only used as long as
     * there is no administrator user registered.
     */
    private static final String SYSTEM_USER_NAME = "DBA";

    private static enum State {
        CONSTRUCTOR_CALLED, // 刚调用完构造函数阶段，也是默认阶段
        OPENED,
        STARTING,
        STARTED,
        CLOSING,
        CLOSED,
        POWER_OFF
    }

    private volatile State state = State.CONSTRUCTOR_CALLED;

    private final TransactionalDbObjects[] dbObjectsArray //
            = new TransactionalDbObjects[DbObjectType.TYPES.length];

    // 与users、roles和rights相关的操作都用这个对象进行同步
    private final DbObjectLock authLock = new DbObjectLock(DbObjectType.USER);
    private final DbObjectLock schemasLock = new DbObjectLock(DbObjectType.SCHEMA);
    private final DbObjectLock commentsLock = new DbObjectLock(DbObjectType.COMMENT);
    private final DbObjectLock databasesLock = new DbObjectLock(DbObjectType.DATABASE);
    private final DbObjectLock pluginsLock = new DbObjectLock(DbObjectType.PLUGIN);

    public DbObjectLock tryExclusiveAuthLock(ServerSession session) {
        return tryExclusiveLock(session, authLock);
    }

    public DbObjectLock tryExclusiveSchemaLock(ServerSession session) {
        return tryExclusiveLock(session, schemasLock);
    }

    public DbObjectLock tryExclusiveCommentLock(ServerSession session) {
        return tryExclusiveLock(session, commentsLock);
    }

    public DbObjectLock tryExclusiveDatabaseLock(ServerSession session) {
        return tryExclusiveLock(session, databasesLock);
    }

    public DbObjectLock tryExclusivePluginLock(ServerSession session) {
        return tryExclusiveLock(session, pluginsLock);
    }

    private DbObjectLock tryExclusiveLock(ServerSession session, DbObjectLock lock) {
        return lock.tryExclusiveLock(session) ? lock : null;
    }

    private final SchedulerLock schedulerLock = new SchedulerLock();

    public SchedulerLock getSchedulerLock() {
        return schedulerLock;
    }

    private final Set<ServerSession> userSessions = Collections.synchronizedSet(new HashSet<>());
    private ServerSession systemSession;
    private User systemUser;
    private Role publicRole;
    private Schema mainSchema;
    private Schema infoSchema;
    private Schema perfSchema;
    private volatile boolean infoSchemaMetaTablesInitialized;

    private int nextSessionId;

    // 统一保护objectIds、pendingOrphanMetaRows和objectIdTokens，避免
    // finish移除pending与schedule重新占位之间发生TOCTOU(id被复用/误清)。
    private final Object objectIdLock = new Object();
    private final BitField objectIds = new BitField();
    // 并发DROP SCHEMA与CREATE交错时，CREATE提交后需要清理的孤儿meta row id。
    // RowLock在session审计锁列表中可能晚于DDL锁释放，因此延迟到锁释放后/下次
    // meta访问或关闭数据库前用独立短事务清理。
    // 待清理期间object id保持reserved(不clear)，清理前校验meta行归属，
    // 避免id被新对象复用后误删新对象meta。
    private final LinkedHashMap<Integer, PendingOrphanMetaRow> pendingOrphanMetaRows = //
            new LinkedHashMap<>();
    // 每次allocateObjectId分配一个新token，用于判断id是否已被重新分配给新对象。
    private final HashMap<Integer, Long> objectIdTokens = new HashMap<>();
    // id当前归属的live对象(用于在pending缺少显式expectedObject时避免误删活对象meta)。
    private final HashMap<Integer, DbObject> objectIdOwners = new HashMap<>();
    private long nextObjectIdToken = 1;
    private final ThreadLocal<Boolean> flushingOrphanMetaRows = new ThreadLocal<>();
    private final ReentrantLock orphanFlushLock = new ReentrantLock();
    // 按事务记录命令/事务级的内存回滚/提交动作(in-place字段快照、表DDL、
    // Right授权状态等)。所有记录共享同一全局递增序号：
    // - 语句失败时由ServerSession按命令起点逆序回滚/丢弃本命令新增的记录；
    // - 事务提交/回滚时在解锁锁之前按全局序号顺序(提交正序/回滚逆序)执行，
    //   避免按锁遍历顺序执行跨锁快照时互相覆盖；
    // - 提前释放单个锁时只结算该锁上的记录。
    private final Object txActionLock = new Object();
    private final IdentityHashMap<Transaction, ArrayList<TxActionRecord>> txActions = //
            new IdentityHashMap<>();
    private long nextTxActionSequence = 1;

    // 已提交DROP SCHEMA但仍有RR快照/延迟失效未结算的schema TDO。
    // schema被移出committed map后不再被getAllSchemas遍历，必须由数据库级gc继续推进。
    private final ArrayList<Schema> detachedSchemas = new ArrayList<>();

    private static final class PendingOrphanMetaRow {
        final int id;
        DbObjectType type;
        String sql;
        boolean autoRelease;
        boolean rowRemoved;
        boolean releaseRequested;
        // 孤儿行所属对象(身份)以及持有对象锁/行锁的事务。
        DbObject expectedObject;
        Transaction holderTransaction;
        long ownerToken;
        // meta行真正删除后需要执行的后续清理(资源释放/延迟失效等)。
        Runnable afterRowRemoved;
        boolean warned;
        boolean needsResourceCleanup;

        PendingOrphanMetaRow(int id, DbObjectType type, String sql, boolean autoRelease) {
            this.id = id;
            this.type = type;
            this.sql = sql;
            this.autoRelease = autoRelease;
        }
    }

    private static final class TxActionRecord {
        final Transaction owner;
        final long sequence;
        final DbObjectLock lock;
        final DbObject object;
        final boolean inPlace;
        final Runnable rollbackAction;
        final Runnable commitAction;

        TxActionRecord(Transaction owner, long sequence, DbObjectLock lock, DbObject object,
                boolean inPlace, Runnable rollbackAction, Runnable commitAction) {
            this.owner = owner;
            this.sequence = sequence;
            this.lock = lock;
            this.object = object;
            this.inPlace = inPlace;
            this.rollbackAction = rollbackAction;
            this.commitAction = commitAction;
        }
    }

    private static final class MetaOpResult implements AsyncResultHandler<Integer> {
        Integer result;
        Throwable error;
        boolean called;

        @Override
        public void handle(AsyncResult<Integer> ar) {
            called = true;
            if (ar.isSucceeded()) {
                result = ar.getResult();
            } else {
                error = ar.getCause();
            }
        }
    }

    private final AtomicLong modificationDataId = new AtomicLong();
    private final AtomicLong modificationMetaId = new AtomicLong();

    private Table meta;
    private String metaStorageEngineName;
    private Index metaIdIndex;

    private TraceSystem traceSystem;
    private Trace trace;

    private boolean readOnly;

    private int closeDelay;
    private long lastSessionRemovedAt = -1;

    private final TempFileDeleter tempFileDeleter = TempFileDeleter.getInstance();
    private Mode mode = Mode.getDefaultMode();
    private CompareMode compareMode;

    private SourceCompiler compiler;
    private DatabaseEventListener eventListener;
    private QueryStatisticsData queryStatisticsData;

    private final boolean persistent;
    private final Map<String, String> parameters;
    private volatile DbSettings dbSettings;

    // 每个数据库只有一个SQL引擎和一个事务引擎
    private final SQLEngine sqlEngine;
    private final TransactionEngine transactionEngine;

    private final ConcurrentHashMap<String, Storage> storages = new ConcurrentHashMap<>();
    private final String storagePath; // 不使用原始的名称，而是用id替换数据库名
    private LobStorage lobStorage;

    private RunMode runMode = RunMode.CLIENT_SERVER;
    private ConnectionInfo lastConnectionInfo;
    // 关闭时最后一次flush索引操作仍未完成的事务id，storage beforeClose阶段要据此限制lastTransactionId
    private volatile long closingPendingIndexTransactionId = Long.MAX_VALUE;

    private final ExternalService externalService = new ExternalService();
    private final TableAlterHistory tableAlterHistory = new TableAlterHistory();
    private final ConcurrentHashMap<Integer, DataHandler> dataHandlers = new ConcurrentHashMap<>();

    public Database(int id, String name, Map<String, String> parameters) {
        super(id, name);
        storagePath = getStoragePath();
        if (parameters != null) {
            dbSettings = DbSettings.getInstance(parameters);
            this.parameters = parameters;
        } else {
            dbSettings = DbSettings.getDefaultSettings();
            this.parameters = new CaseInsensitiveMap<>();
        }
        persistent = dbSettings.persistent;
        if (!persistent) {
            // 内存库没有持久化的LobStorage，Lob以内存内联的方式创建(见getMaxLengthInplaceLob)
            lobStorage = new LobLocalStorage(this, null);
        }
        closeDelay = dbSettings.dbCloseDelay; // 默认是-1不关闭
        compareMode = CompareMode.getInstance(null, 0, false);
        if (dbSettings.mode != null) {
            mode = Mode.getInstance(dbSettings.mode);
        }

        sqlEngine = PluggableEngine.getEngine(SQLEngine.class, dbSettings.defaultSQLEngine);
        transactionEngine = PluggableEngine.getEngine(TransactionEngine.class,
                dbSettings.defaultTransactionEngine);

        for (DbObjectType type : DbObjectType.TYPES) {
            if (!type.isSchemaObject) {
                dbObjectsArray[type.value] = new TransactionalDbObjects();
            }
        }
        setDatabase(this);
    }

    // ----------- 以下是 DbObjectBase API 实现 -----------

    @Override
    public DbObjectType getType() {
        return DbObjectType.DATABASE;
    }

    @Override
    public List<? extends DbObject> getChildren() {
        return getAllSchemaObjects();
    }

    @Override
    public String getCreateSQL() {
        return getCreateSQL(true);
    }

    public String getCreateSQL(boolean ifNotExists) {
        return getCreateSQL(quoteIdentifier(name), parameters, runMode, ifNotExists);
    }

    @Override
    public boolean isTemporary() {
        return !persistent || super.isTemporary();
    }

    // ----------- 以下是 DataHandler API 实现 -----------

    @Override
    public String getDatabasePath() {
        return persistent ? getStoragePath() : null;
    }

    @Override
    public FileStorage openFile(String name, String openMode, boolean mustExist) {
        if (mustExist && !FileUtils.exists(name)) {
            throw DbException.get(ErrorCode.FILE_NOT_FOUND_1, name);
        }
        return FileStorage.open(this, name, openMode, dbSettings.cipher, dbSettings.filePasswordHash);
    }

    @Override
    public TempFileDeleter getTempFileDeleter() {
        return tempFileDeleter;
    }

    @Override
    public void checkPowerOff() {
        if (state == State.POWER_OFF)
            throw DbException.get(ErrorCode.DATABASE_IS_CLOSED);
    }

    public boolean isPowerOff() {
        return state == State.POWER_OFF;
    }

    @Override
    public void checkWritingAllowed() {
        if (readOnly) {
            throw DbException.get(ErrorCode.DATABASE_IS_READ_ONLY);
        }
    }

    @Override
    public int getMaxLengthInplaceLob() {
        return persistent ? dbSettings.maxLengthInplaceLob : Integer.MAX_VALUE;
    }

    @Override
    public String getLobCompressionAlgorithm(int type) {
        return dbSettings.lobCompressionAlgorithm;
    }

    @Override
    public LobStorage getLobStorage() {
        return lobStorage;
    }

    public void setLobStorage(LobStorage lobStorage) {
        if (lobStorage != null) {
            this.lobStorage = lobStorage;
        }
    }

    // ----------- END -----------

    public String getShortName() {
        return getName();
    }

    public DbSettings getSettings() {
        return dbSettings;
    }

    public boolean setDbSetting(ServerSession session, DbSetting key, String value) {
        Map<String, String> newSettings = new CaseInsensitiveMap<>(1);
        newSettings.put(key.getName(), value);
        return updateDbSettings(session, newSettings);
    }

    public boolean updateDbSettings(ServerSession session, Map<String, String> newSettings) {
        boolean changed = false;
        Map<String, String> oldSettings = new CaseInsensitiveMap<>(dbSettings.getSettings());
        for (Map.Entry<String, String> e : newSettings.entrySet()) {
            String key = e.getKey();
            String newValue = e.getValue();
            String oldValue = oldSettings.get(key);
            if (oldValue == null || !oldValue.equals(newValue)) {
                changed = true;
                oldSettings.put(key, newValue);
            }
        }
        if (changed) {
            dbSettings = DbSettings.getInstance(oldSettings);
            parameters.putAll(newSettings);
            LealoneDatabase.getInstance().updateMeta(session, this);
        }
        return changed;
    }

    public void updateDbSettings(Map<String, String> newSettings) {
        parameters.putAll(newSettings);
        dbSettings = DbSettings.getInstance(parameters);
        resetLLMParameters();
    }

    public boolean isPersistent() {
        return persistent;
    }

    public SQLEngine getSQLEngine() {
        return sqlEngine;
    }

    public TransactionEngine getTransactionEngine() {
        return transactionEngine;
    }

    public SQLParser createParser(Session session) {
        return sqlEngine.createParser(session);
    }

    public String quoteIdentifier(String identifier) {
        return sqlEngine.quoteIdentifier(identifier);
    }

    public String getDefaultStorageEngineName() {
        return dbSettings.defaultStorageEngine;
    }

    public Map<String, String> getParameters() {
        return parameters;
    }

    public void setRunMode(RunMode runMode) {
        if (runMode != null) {
            this.runMode = runMode;
        }
    }

    public RunMode getRunMode() {
        return runMode;
    }

    public synchronized Database copy() {
        return copy(true);
    }

    public synchronized Database copy(boolean init) {
        Database db = new Database(id, name, parameters);
        // 因为每个存储只能打开一次，所以要复用原有存储
        db.storages.putAll(storages);
        db.runMode = runMode;
        db.lastConnectionInfo = lastConnectionInfo;
        if (init) {
            db.init();
            LealoneDatabase.getInstance().getDatabasesMap().put(name, db);
            for (ServerSession s : userSessions) {
                db.userSessions.add(s);
                s.setDatabase(db);
            }
        }
        return db;
    }

    public boolean isInitialized() {
        return state == State.OPENED;
    }

    public synchronized void init() {
        if (state == State.OPENED)
            return;

        String listener = dbSettings.eventListener;
        if (listener != null) {
            listener = StringUtils.trim(listener, true, true, "'");
            setEventListenerClass(listener);
        }

        initTraceSystem();
        openDatabase();
        externalService.init(database);
        // 表结构变动之后redo log的记录可能需要转换，所以先恢复它
        Table historyTable = TableAlterHistory.findTable(this);
        if (historyTable != null)
            historyTable.recover();
        initTableAlterHistory();
        recover(historyTable);

        if (eventListener != null) {
            eventListener.opened();
        }
        state = State.OPENED;

        // 数据库之前关闭了，现在重新打开
        if (LealoneDatabase.getInstance().isClosed(name))
            LealoneDatabase.getInstance().removeClosedDatabase(name);
    }

    private void initTraceSystem() {
        if (persistent) {
            traceSystem = new TraceSystem(getStoragePath() + Constants.SUFFIX_TRACE_FILE);
            traceSystem.setLevelFile(dbSettings.traceLevelFile);
        } else {
            // 内存数据库不需要写跟踪文件，但是可以输出到控制台
            traceSystem = new TraceSystem();
        }
        traceSystem.setLevelSystemOut(dbSettings.traceLevelSystemOut);
        trace = traceSystem.getTrace(TraceModuleType.DATABASE);
        trace.info("opening {0} (build {1}) (persistent: {2})", name, Constants.BUILD_ID, persistent);
    }

    private void initTableAlterHistory() {
        // 用户也可以在LealoneDatabase的public模式中建表修改表结构
        tableAlterHistory.init(this);
        // 提前初始化表的版本号，避免在执行insert/update时用同步的方式加载
        for (Schema s : getAllSchemas(false)) {
            if (s != infoSchema && s != perfSchema) {
                for (Table t : s.getAllTablesAndViews()) {
                    if (t.isPersistIndexes()) {
                        int v = tableAlterHistory.getVersion(systemSession, t.getId());
                        t.setVersion(v);
                    }
                }
            }
        }
    }

    private void recover(Table exclude) {
        for (Table table : getAllTablesAndViews(false)) {
            if (table != meta && table != exclude)
                table.recover();
        }
    }

    private void openDatabase() {
        try {
            // 初始化traceSystem后才能做下面这些
            systemUser = new User(this, 0, SYSTEM_USER_NAME, true);
            systemUser.setAdmin(true);

            publicRole = new Role(this, 0, Constants.PUBLIC_ROLE_NAME, true);
            addDatabaseObject(null, publicRole, null);

            mainSchema = new Schema(this, 0, Constants.SCHEMA_MAIN, systemUser, true);
            infoSchema = new Schema(this, -1, "INFORMATION_SCHEMA", systemUser, true);
            perfSchema = new Schema(this, -2, "PERFORMANCE_SCHEMA", systemUser, true);
            addDatabaseObject(null, mainSchema, null);
            addDatabaseObject(null, infoSchema, null);
            addDatabaseObject(null, perfSchema, null);

            systemSession = new ServerSession(this, systemUser, ++nextSessionId);
            setSessionScheduler(systemSession, null);

            resetLLMParameters();

            // 在一个新事务中打开sys(meta)表
            systemSession.setAutoCommit(false);
            systemSession.getTransaction();
            openMetaTable();
            systemSession.commit();
            systemSession.setAutoCommit(true);
            trace.info("opened {0}", name);
        } catch (Throwable e) {
            if (e instanceof OutOfMemoryError) {
                e.fillInStackTrace();
            }
            if (traceSystem != null) {
                trace.error(e, "opening {0}", name);
                traceSystem.close();
            }
            closeSystemSession();
            throw DbException.convert(e);
        }
    }

    private void openMetaTable() {
        // sys(meta)表的id固定是0，其他数据库对象的id从1开始
        int sysTableId = 0;
        CreateTableData data = new CreateTableData();
        ArrayList<Column> cols = data.columns;
        Column columnId = new Column("ID", Value.INT);
        columnId.setNullable(false);
        cols.add(columnId);
        cols.add(new Column("TYPE", Value.INT));
        cols.add(new Column("SQL", Value.STRING));
        data.tableName = Constants.META_TABLE_NAME;
        data.id = sysTableId;
        data.persistData = persistent;
        data.persistIndexes = persistent;
        data.create = true;
        data.isHidden = true;
        data.session = systemSession;
        data.storageEngineName = metaStorageEngineName = getDefaultStorageEngineName();
        data.storageEngineParams = new CaseInsensitiveMap<>(1);
        data.storageEngineParams.put(StorageSetting.RUN_MODE.name(), RunMode.CLIENT_SERVER.name());
        meta = infoSchema.createTable(data);
        objectIds.set(sysTableId); // 此时正处于初始化阶段，只有一个线程在访问，所以不需要同步
        currentObjectIdTokenLocked(sysTableId);

        // 先恢复SYS表，这样才能找到其他普通表
        meta.recover();

        // 创建Delegate索引， 委派给原有的primary index(也就是ScanIndex)
        // Delegate索引不需要生成create语句保存到sys(meta)表的，这里只是把它加到schema和table的相应字段中
        // 这里也没有直接使用sys表的ScanIndex，因为id字段是主键
        IndexColumn[] pkCols = IndexColumn.wrap(new Column[] { columnId });
        IndexType indexType = IndexType.createDelegate();
        metaIdIndex = meta.addIndex(systemSession, "SYS_ID", sysTableId, pkCols, indexType, true, null,
                null);

        // 把sys(meta)表所有的create语句取出来，然后执行它们，在内存中构建出完整的数据库对象
        ArrayList<MetaRecord> records = new ArrayList<>();
        Cursor cursor = metaIdIndex.find(systemSession, null, null);
        while (cursor.next()) {
            MetaRecord rec = new MetaRecord(cursor.get());
            synchronized (objectIdLock) {
                objectIds.set(rec.getId());
                // 从SYS表恢复的对象id也必须拥有明确的分配代token，
                // 否则重启后deferred/history清理无法识别id复用。
                currentObjectIdTokenLocked(rec.getId());
            }
            records.add(rec);
        }

        state = State.STARTING;

        // 会按DbObjectType的创建顺序排序
        Collections.sort(records);
        for (MetaRecord rec : records) {
            rec.execute(this, systemSession, eventListener);
        }

        recompileInvalidViews();
        state = State.STARTED;
    }

    private void recompileInvalidViews() {
        boolean recompileSuccessful;
        do {
            recompileSuccessful = false;
            for (Table obj : getAllTablesAndViews(false)) {
                if (obj instanceof TableView) {
                    TableView view = (TableView) obj;
                    if (view.isInvalid()) { // 这里是无效的要recompile
                        view.recompile(systemSession, true);
                        if (!view.isInvalid()) {
                            recompileSuccessful = true;
                        }
                    }
                }
            }
        } while (recompileSuccessful);
        // when opening a database, views are initialized before indexes,
        // so they may not have the optimal plan yet
        // this is not a problem, it is just nice to see the newest plan
        for (Table obj : getAllTablesAndViews(false)) {
            if (obj instanceof TableView) {
                TableView view = (TableView) obj;
                if (!view.isInvalid()) { // 这里是有效的要recompile
                    view.recompile(systemSession, true);
                }
            }
        }
    }

    /**
     * Check if two values are equal with the current comparison mode.
     *
     * @param a the first value
     * @param b the second value
     * @return true if both objects are equal
     */
    public boolean areEqual(Value a, Value b) {
        // can not use equals because ValueDecimal 0.0 is not equal to 0.00.
        return a.compareTo(b, compareMode) == 0;
    }

    /**
     * Compare two values with the current comparison mode. The values may not be of the same type.
     *
     * @param a the first value
     * @param b the second value
     * @return 0 if both values are equal, -1 if the first value is smaller, and 1 otherwise
     */
    public int compare(Value a, Value b) {
        return a.compareTo(b, compareMode);
    }

    /**
     * Compare two values with the current comparison mode. The values must be of the same type.
     *
     * @param a the first value
     * @param b the second value
     * @return 0 if both values are equal, -1 if the first value is smaller, and 1 otherwise
     */
    public int compareTypeSafe(Value a, Value b) {
        return a.compareTypeSafe(b, compareMode);
    }

    public long getModificationDataId() {
        return modificationDataId.get();
    }

    public long getNextModificationDataId() {
        return modificationDataId.incrementAndGet();
    }

    public long getModificationMetaId() {
        return modificationMetaId.get();
    }

    public long getNextModificationMetaId() {
        // if the meta data has been modified, the data is modified as well
        // (because MetaTable returns modificationDataId)
        modificationDataId.incrementAndGet();
        return modificationMetaId.getAndIncrement();
    }

    /**
     * Get the trace object for the given module type.
     *
     * @param traceModuleType the module type
     * @return the trace object
     */
    public Trace getTrace(TraceModuleType traceModuleType) {
        return traceSystem.getTrace(traceModuleType);
    }

    /**
     * Check if the file password hash is correct.
     *
     * @param testCipher the cipher algorithm
     * @param testHash the hash code
     * @return true if the cipher algorithm and the password match
     */
    public boolean validateFilePasswordHash(String testCipher, byte[] testHash) {
        if (!StringUtils.equals(testCipher, dbSettings.cipher)) {
            return false;
        }
        return Utils.compareSecure(testHash, dbSettings.filePasswordHash);
    }

    private void initInfoSchemaMetaTables() {
        if (infoSchemaMetaTablesInitialized) {
            return;
        }
        synchronized (infoSchema) {
            if (!infoSchemaMetaTablesInitialized) {
                for (int type = 0, count = InfoMetaTable.getMetaTableTypeCount(); type < count; type++) {
                    InfoMetaTable m = new InfoMetaTable(infoSchema, -1 - type, type);
                    infoSchema.add(null, m, null);
                }
                for (int type = 0, count = PerfMetaTable.getMetaTableTypeCount(); type < count; type++) {
                    PerfMetaTable m = new PerfMetaTable(perfSchema, -1 - type, type);
                    perfSchema.add(null, m, null);
                }
                infoSchemaMetaTablesInitialized = true;
            }
        }
    }

    /**
     * Allocate a new object id.
     *
     * @return the id
     */
    public int allocateObjectId() {
        synchronized (objectIdLock) {
            int i = objectIds.nextClearBit(0);
            // 孤儿meta清理pending期间id始终保持reserved；即使历史异常导致bit被清，
            // 也绝不把仍有pending的id分配出去。
            while (pendingOrphanMetaRows.containsKey(i)) {
                objectIds.set(i);
                i = objectIds.nextClearBit(0);
            }
            objectIds.set(i);
            objectIdTokens.put(i, Long.valueOf(nextObjectIdToken++));
            // 新分配代表一个全新的分配代：清掉旧对象残留的owner映射，避免新对象
            // 被旧liveOwner误判(新对象会在tryAddMeta后重新注册)。
            objectIdOwners.remove(i);
            return i;
        }
    }

    public void clearObjectId(int id) {
        clearObjectId(id, null, 0L);
    }

    /**
     * Clear an object id after verifying that the caller is cleaning up the
     * object that currently owns the id (or the pending orphan row for that
     * same allocation generation). A stale cleanup from an old object must not
     * release an id/meta row that has already been reused by a new object.
     */
    public void clearObjectId(int id, DbObject expectedObject, long expectedToken) {
        // 重复清理/已失效对象的id可能是-1，BitField.clear不能接收负数
        if (id < 0)
            return;
        synchronized (objectIdLock) {
            Long currentTokenObj = objectIdTokens.get(id);
            long currentToken = currentTokenObj == null ? 0L : currentTokenObj.longValue();
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            if (expectedToken != 0 && currentToken != 0 && expectedToken != currentToken) {
                // 调用方属于旧分配代：只清理与它匹配的陈旧pending，不能释放新对象id。
                if (pending != null && pending.ownerToken == expectedToken
                        && pending.expectedObject == expectedObject) {
                    pendingOrphanMetaRows.remove(id);
                    cleanupObjectIdOwnerLocked(id, expectedObject, pending.expectedObject);
                }
                return;
            }
            if (pending != null) {
                if (pending.ownerToken != 0 && currentToken != 0
                        && pending.ownerToken != currentToken) {
                    // pending属于旧分配代，丢弃即可；当前bit/token属于新对象。
                    pendingOrphanMetaRows.remove(id);
                    cleanupObjectIdOwnerLocked(id, pending.expectedObject, null);
                    return;
                }
                DbObject liveOwner = objectIdOwners.get(id);
                if (!isPendingOwnerCompatibleLocked(pending, expectedObject, liveOwner)) {
                    return;
                }
                if (!pending.rowRemoved) {
                    // 孤儿meta行尚未真正删除：只记录释放请求，不提前释放id。
                    // 释放由finishOrphanMetaRowRemoved在确认对象已真正失效后完成。
                    pending.releaseRequested = true;
                    if (expectedObject != null && expectedObject.isInvalid()) {
                        cleanupObjectIdOwnerLocked(id, expectedObject, pending.expectedObject);
                    }
                    return;
                }
                if (expectedObject != null && !expectedObject.isInvalid()) {
                    // 对象还没有真正失效(例如StandardTable延迟释放资源)：不能在这里
                    // 提前释放id，等待延迟失效路径显式完成释放。
                    pending.releaseRequested = true;
                    return;
                }
                releasePendingOrphanIdLocked(pending);
                return;
            }
            DbObject liveOwner = objectIdOwners.get(id);
            if (liveOwner != null) {
                if (expectedObject != null) {
                    if (liveOwner != expectedObject && !liveOwner.isInvalid()) {
                        // id已经由另一个活对象持有：不能清掉它的id。
                        return;
                    }
                    if (liveOwner == expectedObject && !expectedObject.isInvalid()) {
                        // 对象还没有真正失效：不能释放仍被它占用的id。
                        return;
                    }
                } else if (!liveOwner.isInvalid() && !isObjectGoneForCommit(liveOwner)) {
                    // 无身份信息的legacy clear：若id仍由live对象持有则忽略，避免
                    // 并发误清活对象id后使后续orphan清理误删其meta。
                    return;
                }
            }
            objectIds.clear(id);
            // 无pending时真正释放id：owner映射此时不再有效，直接清理避免长期强引用
            // 已失效/已DROP对象。
            if (liveOwner != null && (liveOwner.isInvalid()
                    || (expectedObject != null && liveOwner == expectedObject)
                    || (expectedObject == null && isObjectGoneForCommit(liveOwner)))) {
                objectIdOwners.remove(id);
            }
        }
    }

    private boolean isPendingOwnerCompatibleLocked(PendingOrphanMetaRow pending,
            DbObject expectedObject, DbObject liveOwner) {
        if (expectedObject != null) {
            if (pending.expectedObject != null && pending.expectedObject != expectedObject) {
                return false;
            }
            if (liveOwner != null && liveOwner != expectedObject && !liveOwner.isInvalid()) {
                return false;
            }
            if (pending.expectedObject != null && liveOwner != null
                    && liveOwner != pending.expectedObject && !liveOwner.isInvalid()) {
                return false;
            }
            return true;
        }
        if (pending.expectedObject != null && liveOwner != null
                && liveOwner != pending.expectedObject && !liveOwner.isInvalid()) {
            return false;
        }
        return true;
    }

    private boolean isSafeToReleaseOrphanIdLocked(PendingOrphanMetaRow pending) {
        DbObject owner = objectIdOwners.get(pending.id);
        if (pending.expectedObject != null) {
            // 只有对象真正invalidate/removeInternal完成后才允许释放id；schema dropped
            // 但RR快照仍在引用时isInvalid()仍为false，必须继续保留id reservation。
            if (!pending.expectedObject.isInvalid()) {
                return false;
            }
            if (owner != null && owner != pending.expectedObject && !owner.isInvalid()) {
                return false;
            }
            return true;
        }
        return owner == null || owner.isInvalid();
    }

    private void releasePendingOrphanIdLocked(PendingOrphanMetaRow pending) {
        Long current = objectIdTokens.get(pending.id);
        boolean tokenOk = pending.ownerToken == 0 || current == null
                || current.longValue() == pending.ownerToken;
        if (pendingOrphanMetaRows.get(pending.id) == pending) {
            pendingOrphanMetaRows.remove(pending.id);
        }
        if (tokenOk) {
            objectIds.clear(pending.id);
        }
        cleanupObjectIdOwnerLocked(pending.id, pending.expectedObject, null);
    }

    private void cleanupObjectIdOwnerLocked(int id, DbObject expectedObject,
            DbObject pendingExpected) {
        DbObject owner = objectIdOwners.get(id);
        if (owner == null) {
            return;
        }
        if (owner.isInvalid() || owner == expectedObject || owner == pendingExpected) {
            objectIdOwners.remove(id);
        }
    }

    private boolean isObjectIdCompatibleForCleanup(int id, DbObject obj, long expectedToken) {
        synchronized (objectIdLock) {
            Long current = objectIdTokens.get(id);
            if (expectedToken != 0 && current != null
                    && current.longValue() != expectedToken) {
                return false;
            }
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            if (pending != null) {
                if (pending.ownerToken != 0 && expectedToken != 0
                        && pending.ownerToken != expectedToken) {
                    return false;
                }
                if (pending.expectedObject != null && pending.expectedObject != obj) {
                    return false;
                }
            }
            DbObject owner = objectIdOwners.get(id);
            if (owner != null && owner != obj && !owner.isInvalid()) {
                return false;
            }
            return true;
        }
    }

    public boolean isObjectIdEnabled(int id) {
        if (id < 0) {
            return false;
        }
        synchronized (objectIdLock) {
            return objectIds.get(id);
        }
    }

    public long getObjectIdToken(int id) {
        if (id < 0) {
            return 0;
        }
        synchronized (objectIdLock) {
            Long token = objectIdTokens.get(id);
            return token == null ? 0 : token.longValue();
        }
    }

    /**
     * Whether the id is still allocated to the same allocation generation.
     * Used by deferred cleanup handlers so an id reused by a new table can
     * never have its new alter-history evidence deleted by the old cleanup.
     */
    public boolean isObjectIdGenerationCurrent(int id, long expectedToken) {
        if (id < 0) {
            return false;
        }
        synchronized (objectIdLock) {
            if (!objectIds.get(id)) {
                return false;
            }
            if (expectedToken == 0) {
                // 没有代际token无法证明对象仍是同一代，拒绝destructive cleanup。
                return false;
            }
            Long token = objectIdTokens.get(id);
            return token != null && token.longValue() == expectedToken;
        }
    }

    public boolean isObjectIdTokenUnchanged(int id, long expectedToken) {
        if (id < 0) {
            return false;
        }
        synchronized (objectIdLock) {
            if (expectedToken == 0) {
                // 没有代际token无法证明id未被复用，拒绝destructive cleanup。
                return false;
            }
            Long token = objectIdTokens.get(id);
            return token != null && token.longValue() == expectedToken;
        }
    }

    private long currentObjectIdTokenLocked(int id) {
        Long token = objectIdTokens.get(id);
        if (token == null) {
            token = Long.valueOf(nextObjectIdToken++);
            objectIdTokens.put(id, token);
        }
        return token.longValue();
    }

    public void registerObjectIdOwner(DbObject obj) {
        if (obj == null || obj.getId() <= 0) {
            return;
        }
        synchronized (objectIdLock) {
            // 恢复/注册对象时补齐分配代token(与openMetaTable/allocateObjectId一致)。
            currentObjectIdTokenLocked(obj.getId());
            DbObject current = objectIdOwners.get(obj.getId());
            if (current == null || current.isInvalid() || current == obj) {
                objectIdOwners.put(obj.getId(), obj);
            }
        }
    }

    public DbObject getObjectIdOwner(int id) {
        if (id <= 0) {
            return null;
        }
        synchronized (objectIdLock) {
            return objectIdOwners.get(id);
        }
    }

    public boolean hasPendingOrphanMetaRow(int id) {
        synchronized (objectIdLock) {
            return pendingOrphanMetaRows.containsKey(id);
        }
    }

    public boolean hasPendingOrphanMetaRows() {
        synchronized (objectIdLock) {
            return !pendingOrphanMetaRows.isEmpty();
        }
    }

    private boolean isPendingOrphanMetaRowRemoved(int id) {
        synchronized (objectIdLock) {
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            return pending != null && pending.rowRemoved;
        }
    }

    private boolean pendingNeedsResourceCleanup(int id) {
        synchronized (objectIdLock) {
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            return pending != null && pending.needsResourceCleanup;
        }
    }

    private void clearPendingNeedsResourceCleanup(int id) {
        synchronized (objectIdLock) {
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            if (pending != null) {
                pending.needsResourceCleanup = false;
            }
        }
    }

    private boolean isPendingHolderActive(int id) {
        synchronized (objectIdLock) {
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            return pending != null && pending.holderTransaction != null
                    && !pending.holderTransaction.isClosed();
        }
    }

    private void releaseOrphanHolderGuard(int id, Transaction holder) {
        if (holder == null) {
            return;
        }
        synchronized (objectIdLock) {
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            if (pending != null && pending.holderTransaction == holder) {
                pending.holderTransaction = null;
            }
        }
    }

    private static void clearDeferredWaitInfo(ServerSession session) {
        if (session == null) {
            return;
        }
        try {
            // addWaitingTransaction会设置lockWaitInfo；这里只是探测行锁并决定
            // 延迟清理，不能让会话残留一个指向已结束事务的等待信息。
            session.setLockedBy(session.getStatus(), null, null);
        } catch (RuntimeException ignore) {
        }
    }

    private static RuntimeException convertMetaOpError(Throwable t) {
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        return DbException.convert(t);
    }

    private boolean isFlushingOrphanMetaRows() {
        return Boolean.TRUE.equals(flushingOrphanMetaRows.get());
    }

    public Cursor getMetaCursor(ServerSession session) {
        flushOrphanMetaRows();
        return metaIdIndex.find(session, null, null);
    }

    public Row findMeta(ServerSession session, int id) {
        if (!isFlushingOrphanMetaRows()) {
            flushOrphanMetaRows();
        }
        return metaIdIndex.getRow(session, id);
    }

    public Row tryLockDbObject(ServerSession session, DbObject obj, int errorCode) {
        int id = obj.getId();
        Row row = findMeta(session, id);
        if (row == null)
            throw DbException.get(errorCode, obj.getName());
        int ret = meta.tryLockRow(session, row);
        if (ret > 0)
            return row;
        else if (ret == -2) // 记录已经过期
            // 新值被临时放到lock中存放
            return (Row) row.getLock().getLockable();
        else
            return null;
    }

    public void tryAddMeta(ServerSession session, DbObject obj) {
        int id = obj.getId();
        if (id > 0 && isMetaReady() && !obj.isTemporary()) {
            checkWritingAllowed();
            Row r = MetaRecord.getRow(meta, obj);
            MetaOpResult res = new MetaOpResult();
            meta.addRow(session, r, res);
            if (res.error != null) {
                clearDeferredWaitInfo(session);
                throw convertMetaOpError(res.error);
            }
            if (!res.called || res.result == null
                    || res.result.intValue() != Transaction.OPERATION_COMPLETE) {
                clearDeferredWaitInfo(session);
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                        "metadata row for " + obj.getName() + " is locked");
            }
            registerObjectIdOwner(obj);
        }
    }

    /**
     * Remove the metadata row of a schema object.
     *
     * @return true if the row was removed (or did not exist); false if the row
     *         is still present (for example locked by another active transaction)
     *         and the caller must defer the object cleanup instead of
     *         invalidating/clearing its id.
     */
    public void tryRemoveMeta(ServerSession session, SchemaObject obj, DbObjectLock lock) {
        if (!tryRemoveMetaChecked(session, obj, lock)) {
            throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                    "metadata row for " + obj.getName() + " is locked");
        }
    }

    public boolean tryRemoveMetaChecked(ServerSession session, SchemaObject obj,
            DbObjectLock lock) {
        if (isMetaReady()) {
            Table t = getDependentTable(session, obj, null);
            if (t != null && t != obj) {
                throw DbException.get(ErrorCode.CANNOT_DROP_2, obj.getSQL(), t.getSQL());
            }
        }
        boolean removed = removeMetaRowChecked(session, obj.getId());
        Comment comment = findCommentForDdl(session, obj);
        if (comment != null) {
            removeDatabaseObject(session, comment, lock);
        }
        return removed;
    }

    /**
     * Schedule removal of a metadata row whose owning DDL committed after its
     * schema was dropped by another transaction.
     */
    public void scheduleOrphanMetaRowRemoval(int id) {
        scheduleOrphanMetaRowRemoval(id, null, null, true);
    }

    /**
     * Schedule removal of an orphan metadata row with ownership verification
     * and an explicit object id reservation. While the row is pending the id
     * stays allocated (tombstone); after the row is removed the id is either
     * released automatically (autoRelease) or when the caller explicitly
     * requests clearObjectId(id).
     */
    public void scheduleOrphanMetaRowRemoval(int id, DbObjectType type, String sql,
            boolean autoRelease) {
        scheduleOrphanMetaRowRemoval(id, type, sql, autoRelease, null, null, null);
    }

    public void scheduleOrphanMetaRowRemoval(int id, DbObjectType type, String sql,
            boolean autoRelease, DbObject expectedObject, Runnable afterRowRemoved) {
        scheduleOrphanMetaRowRemoval(id, type, sql, autoRelease, expectedObject, afterRowRemoved,
                null, false);
    }

    public void scheduleOrphanMetaRowRemoval(int id, DbObjectType type, String sql,
            boolean autoRelease, DbObject expectedObject, Runnable afterRowRemoved,
            Transaction holderTransaction) {
        scheduleOrphanMetaRowRemoval(id, type, sql, autoRelease, expectedObject, afterRowRemoved,
                holderTransaction, false);
    }

    public void scheduleOrphanMetaRowRemoval(int id, DbObjectType type, String sql,
            boolean autoRelease, DbObject expectedObject, Runnable afterRowRemoved,
            Transaction holderTransaction, boolean needsResourceCleanup) {
        if (id <= 0) {
            return;
        }
        Runnable lateAfter = null;
        synchronized (objectIdLock) {
            long token = currentObjectIdTokenLocked(id);
            PendingOrphanMetaRow pending = pendingOrphanMetaRows.get(id);
            DbObject liveOwner = objectIdOwners.get(id);
            if (pending == null) {
                if (liveOwner != null && !liveOwner.isInvalid() && expectedObject != null
                        && liveOwner != expectedObject) {
                    if (expectedObject.isInvalid() || expectedObject.getId() != id) {
                        // 晚到的旧对象清理：id当前属于另一个活对象，跳过且不占用/改写
                        // 它的ownerToken与id bit，避免误删新对象meta。
                        return;
                    }
                    // 同一id的in-place副本(例如ALTER SEQUENCE newSequence)与已提交live
                    // 对象共享分配代：pending归属保留为live对象身份。
                    expectedObject = liveOwner;
                }
                if (expectedObject != null && expectedObject.isInvalid()
                        && (liveOwner == null || liveOwner != expectedObject)
                        && objectIds.get(id)) {
                    // 对象已失效但id bit仍占用且不存在pending：可能已被新对象分配，
                    // 不能把旧对象重新占位到新分配代上。
                    return;
                }
                PendingOrphanMetaRow p = new PendingOrphanMetaRow(id, type, sql, autoRelease);
                p.ownerToken = token;
                p.expectedObject = expectedObject;
                p.afterRowRemoved = afterRowRemoved;
                p.holderTransaction = holderTransaction;
                p.needsResourceCleanup = needsResourceCleanup;
                pendingOrphanMetaRows.put(id, p);
            } else {
                if (pending.ownerToken != 0 && pending.ownerToken != token) {
                    // id已被重新分配给新一代对象：旧pending必须丢弃，不能改写
                    // 新对象的ownerToken/bit/meta。
                    pendingOrphanMetaRows.remove(id);
                    cleanupObjectIdOwnerLocked(id, pending.expectedObject, null);
                    return;
                }
                if (pending.expectedObject != null && liveOwner != null
                        && !liveOwner.isInvalid() && liveOwner != pending.expectedObject) {
                    // 原pending记录的对象已不是当前id的live owner：丢弃旧pending并跳过。
                    pendingOrphanMetaRows.remove(id);
                    cleanupObjectIdOwnerLocked(id, pending.expectedObject, null);
                    return;
                }
                // 保留原调度的ownerToken与对象身份；只在pending没有身份时补全。
                if (pending.expectedObject == null && expectedObject != null
                        && (liveOwner == null || liveOwner == expectedObject
                                || liveOwner.isInvalid())) {
                    pending.expectedObject = expectedObject;
                }
                // 同一id重复调度取更保守的释放策略，并刷新SQL/类型以便连续ALTER
                // 后按最新行内容校验；但绝不重置rowRemoved，也不改写ownerToken。
                pending.autoRelease = pending.autoRelease && autoRelease;
                if (type != null) {
                    pending.type = type;
                }
                if (sql != null) {
                    pending.sql = sql;
                }
                if (afterRowRemoved != null) {
                    if (pending.rowRemoved) {
                        // 行已经删除，新到的后续清理动作直接执行(不再重删行)。
                        lateAfter = afterRowRemoved;
                    } else if (pending.afterRowRemoved == null) {
                        pending.afterRowRemoved = afterRowRemoved;
                    } else {
                        pending.afterRowRemoved = composeRunnables(pending.afterRowRemoved,
                                afterRowRemoved);
                    }
                }
                if (holderTransaction != null) {
                    pending.holderTransaction = holderTransaction;
                }
                pending.needsResourceCleanup = pending.needsResourceCleanup
                        || needsResourceCleanup;
            }
            // 同一分配代的孤儿清理pending保持id reservation，直到meta行删除且对象
            // 真正失效后才由clearObjectId原子释放。
            objectIds.set(id);
        }
        if (lateAfter != null) {
            try {
                lateAfter.run();
            } catch (RuntimeException e) {
                logger.warn("late orphan meta cleanup action failed", e);
            }
        }
    }

    private static Runnable composeRunnables(Runnable first, Runnable second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return () -> {
            RuntimeException error = null;
            try {
                first.run();
            } catch (RuntimeException e) {
                error = e;
            }
            try {
                second.run();
            } catch (RuntimeException e) {
                if (error == null) {
                    error = e;
                } else {
                    error.addSuppressed(e);
                }
            }
            if (error != null) {
                throw error;
            }
        };
    }

    public void flushOrphanMetaRows() {
        if (isFlushingOrphanMetaRows()) {
            return;
        }
        orphanFlushLock.lock();
        try {
            if (isFlushingOrphanMetaRows()) {
                return;
            }
            flushingOrphanMetaRows.set(Boolean.TRUE);
            for (int round = 0; round < 64; round++) {
                ArrayList<PendingOrphanMetaRow> pendingRows;
                synchronized (objectIdLock) {
                    if (pendingOrphanMetaRows.isEmpty()) {
                        return;
                    }
                    pendingRows = new ArrayList<>(pendingOrphanMetaRows.values());
                }
                boolean progress = false;
                for (PendingOrphanMetaRow pending : pendingRows) {
                    PendingOrphanMetaRow current;
                    synchronized (objectIdLock) {
                        current = pendingOrphanMetaRows.get(pending.id);
                    }
                    if (current != pending) {
                        continue;
                    }
                    // 清理失败时保留pending(以及id reservation)，等待下次重试。
                    if (removeOrphanMetaRowNow(pending)) {
                        progress = true;
                    }
                }
                if (!progress) {
                    return;
                }
            }
        } finally {
            flushingOrphanMetaRows.remove();
            orphanFlushLock.unlock();
        }
    }

    private boolean removeOrphanMetaRowNow(PendingOrphanMetaRow pending) {
        int id = pending.id;
        if (!isMetaReady() || id <= 0) {
            return false;
        }
        ServerSession cleanup = null;
        try {
            cleanup = new ServerSession(this, systemUser, -1);
            if (systemSession != null) {
                cleanup.setScheduler(systemSession.getScheduler());
            }
            cleanup.setAutoCommit(false);
            cleanup.getTransaction();
            Row row = metaIdIndex.getRow(cleanup, id);
            if (row == null) {
                cleanup.rollback();
                boolean release = false;
                synchronized (objectIdLock) {
                    if (pendingOrphanMetaRows.get(id) != pending) {
                        return false;
                    }
                    if (pending.rowRemoved) {
                        if (pending.afterRowRemoved == null
                                && (pending.releaseRequested || pending.autoRelease)
                                && isSafeToReleaseOrphanIdLocked(pending)) {
                            releasePendingOrphanIdLocked(pending);
                            release = true;
                        } else {
                            return false;
                        }
                    }
                }
                if (!release) {
                    finishOrphanMetaRowRemoved(pending);
                }
                return true;
            }
            DbObjectType rowType = DbObjectType.TYPES[row.getValue(1).getInt()];
            String rowSql = row.getValue(2).getString();
            boolean tokenMismatch;
            DbObject expected;
            DbObject liveOwner;
            Transaction holder;
            synchronized (objectIdLock) {
                if (pendingOrphanMetaRows.get(id) != pending) {
                    cleanup.rollback();
                    return false;
                }
                Long token = objectIdTokens.get(id);
                tokenMismatch = pending.ownerToken != 0 && token != null
                        && token.longValue() != pending.ownerToken;
                expected = pending.expectedObject;
                liveOwner = objectIdOwners.get(id);
                holder = pending.holderTransaction;
            }
            if (tokenMismatch) {
                // 该id已经被重新分配给新对象(绕过reservation的历史异常路径)：
                // 绝不能删除新对象的meta行，也不能清除新对象的id。
                warnPendingOnce(pending, "orphan meta cleanup skipped: object id {} was reallocated",
                        id);
                synchronized (objectIdLock) {
                    if (pendingOrphanMetaRows.get(id) == pending) {
                        pendingOrphanMetaRows.remove(id);
                        cleanupObjectIdOwnerLocked(id, pending.expectedObject, null);
                    }
                }
                cleanup.rollback();
                return true;
            }
            if (holder != null && !holder.isClosed()) {
                // 持有对象锁的事务仍在进行：等它结束前不能失效对象/清id。
                cleanup.rollback();
                return false;
            }
            boolean liveOwnerIsLive = liveOwner != null && !liveOwner.isInvalid()
                    && !isObjectGoneForCommit(liveOwner);
            if (expected != null && liveOwner != null && liveOwner != expected
                    && liveOwnerIsLive) {
                // id当前由另一个活对象持有：丢弃旧pending并跳过，绝不改写token或
                // 删除新对象的meta行。
                warnPendingOnce(pending,
                        "orphan meta cleanup skipped: object id {} is owned by a live object",
                        id);
                synchronized (objectIdLock) {
                    if (pendingOrphanMetaRows.get(id) == pending) {
                        pendingOrphanMetaRows.remove(id);
                        cleanupObjectIdOwnerLocked(id, expected, null);
                    }
                }
                cleanup.rollback();
                return true;
            }
            boolean matches = (pending.type == null || pending.type == rowType)
                    && (pending.sql == null || pending.sql.equals(rowSql));
            boolean objectGone = expected != null && isObjectGoneForCommit(expected);
            if (!matches) {
                boolean mismatchStillLive = expected == null ? liveOwnerIsLive : !objectGone;
                if (mismatchStillLive) {
                    // 归属信息与当前行不一致且无法确认对象已删除：保留pending继续重试，
                    // 不能静默放弃(否则id reservation会永久泄漏)也不能误删活对象的行。
                    warnPendingOnce(pending,
                            "orphan meta cleanup deferred: id={} expected type/sql mismatch", id);
                    cleanup.rollback();
                    return false;
                }
                // 同一id分配代(owner token一致)，但晚提交的事务把孤儿行更新成了
                // 新的SQL：从当前行刷新pending信息后删除。
                synchronized (objectIdLock) {
                    if (pendingOrphanMetaRows.get(id) == pending) {
                        pending.type = rowType;
                        pending.sql = rowSql;
                    }
                }
            } else {
                boolean stillLive = expected != null ? !objectGone : liveOwnerIsLive;
                if (stillLive) {
                    // 行匹配但对象仍然是committed/live的：不能误删活对象的meta行。
                    warnPendingOnce(pending,
                            "orphan meta cleanup deferred: object for id={} is still live", id);
                    cleanup.rollback();
                    return false;
                }
            }
            boolean removed = removeMetaRowChecked(cleanup, id);
            if (!removed) {
                cleanup.rollback();
                return false;
            }
            // 删除后验证：行锁仍被其它事务持有时removeRow不会真正删除。
            if (metaIdIndex.getRow(cleanup, id) != null) {
                cleanup.rollback();
                return false;
            }
            cleanup.commit();
            getNextModificationMetaId();
            finishOrphanMetaRowRemoved(pending);
            return true;
        } catch (Throwable t) {
            if (cleanup != null) {
                try {
                    cleanup.rollback();
                } catch (Throwable ignore) {
                }
            }
            return false;
        } finally {
            if (cleanup != null) {
                try {
                    cleanup.setAutoCommit(true);
                    cleanup.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private void finishOrphanMetaRowRemoved(PendingOrphanMetaRow pending) {
        Runnable after = null;
        synchronized (objectIdLock) {
            PendingOrphanMetaRow current = pendingOrphanMetaRows.get(pending.id);
            if (current != pending) {
                return;
            }
            pending.rowRemoved = true;
            if (pending.afterRowRemoved != null) {
                // 先执行后续清理(资源释放/失效/延迟失效登记)，由清理动作最终
                // 调用clearObjectId完成pending移除与id释放的原子清理。
                after = pending.afterRowRemoved;
                pending.afterRowRemoved = null;
            } else if ((pending.releaseRequested || pending.autoRelease)
                    && isSafeToReleaseOrphanIdLocked(pending)) {
                releasePendingOrphanIdLocked(pending);
            }
        }
        if (after != null) {
            try {
                after.run();
            } catch (RuntimeException e) {
                logger.warn("orphan meta row cleanup action failed", e);
            }
            // 只有对象真正失效(例如延迟失效动作已经执行完)后才释放id；
            // 若失效仍被RR快照/TDO引用延迟，必须保留pending(rowRemoved=true)
            // 和id reservation，等待延迟失效动作调用clearObjectId。
            synchronized (objectIdLock) {
                if (pendingOrphanMetaRows.get(pending.id) == pending && pending.rowRemoved
                        && pending.afterRowRemoved == null
                        && (pending.releaseRequested || pending.autoRelease)
                        && isSafeToReleaseOrphanIdLocked(pending)) {
                    releasePendingOrphanIdLocked(pending);
                }
            }
        }
    }

    private void warnPendingOnce(PendingOrphanMetaRow pending, String msg, int id) {
        boolean log = false;
        synchronized (objectIdLock) {
            if (!pending.warned) {
                pending.warned = true;
                log = true;
            }
        }
        if (log) {
            logger.warn(msg, id);
        }
    }

    public boolean isObjectGoneForCommit(DbObject obj) {
        return isObjectGoneForCommit(obj, null);
    }

    private boolean isObjectGoneForCommit(DbObject obj, ServerSession session) {
        if (obj == null || obj.isInvalid()) {
            return true;
        }
        try {
            if (obj.isTemporary()) {
                return false;
            }
            if (obj instanceof SchemaObject) {
                Schema s = ((SchemaObject) obj).getSchema();
                if (s == null || s.getDatabase() == null) {
                    return true;
                }
                if (s.isGoneForCommit(session)) {
                    return true;
                }
                return !s.isCommittedObject(obj);
            }
            DbObjectType type = obj.getType();
            TransactionalDbObjects tdo = dbObjectsArray[type.value];
            if (tdo == null) {
                return true;
            }
            return !tdo.containsCommittedIdentity(obj);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Whether the object is an object added by the current transaction and not
     * yet committed. Such an object is not in the committed TDO map yet, so it
     * can be a legitimate live owner whose metadata row must be recreated.
     */
    private boolean isObjectOwnUncommittedForMeta(ServerSession session, DbObject obj) {
        if (session == null || obj == null || obj.isInvalid() || obj.isTemporary()) {
            return false;
        }
        try {
            if (obj instanceof SchemaObject) {
                Schema s = ((SchemaObject) obj).getSchema();
                if (s == null || s.getDatabase() == null || s.isGoneForCommit(session)
                        || s.isDroppingByOther(session)) {
                    return false;
                }
                if (s.isCommittedObject(obj)) {
                    return false;
                }
                return s.isVisibleForDdl(session, obj);
            }
            DbObjectType type = obj.getType();
            TransactionalDbObjects tdo = dbObjectsArray[type.value];
            String name = obj.getName();
            if (tdo == null || name == null) {
                return false;
            }
            if (tdo.containsCommittedIdentity(obj)) {
                return false;
            }
            return tdo.findForDdl(session, name) == obj;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isLockHeldBy(DbObjectLock lock, Transaction transaction) {
        return lock != null && transaction != null && lock.getTransaction() == transaction;
    }

    /**
     * Whether the session currently holds an explicit DDL lock that serializes
     * the object's metadata updates. Missing-metadata recovery is only allowed
     * under such a lock; background paths such as TableAnalyzer must never
     * resurrect a dropped object's metadata row.
     */
    private boolean holdsExplicitDdlLock(ServerSession session, DbObject obj) {
        if (session == null || obj == null) {
            return false;
        }
        Transaction t;
        try {
            t = session.peekTransaction();
        } catch (RuntimeException e) {
            return false;
        }
        if (t == null) {
            return false;
        }
        if (obj instanceof SchemaObject) {
            Schema s = ((SchemaObject) obj).getSchema();
            if (s == null) {
                return false;
            }
            if (isLockHeldBy(s.getLock(obj.getType()), t)) {
                return true;
            }
            if (obj instanceof Table && isLockHeldBy(((Table) obj).getDdlLock(), t)) {
                return true;
            }
            if (obj instanceof Index) {
                Table table = ((Index) obj).getTable();
                if (table != null && isLockHeldBy(table.getDdlLock(), t)) {
                    return true;
                }
            }
            if (obj instanceof TriggerObject) {
                Table table = ((TriggerObject) obj).getTable();
                if (table != null && isLockHeldBy(table.getDdlLock(), t)) {
                    return true;
                }
            }
            // Table-level DDL also holds the TABLE_OR_VIEW schema lock while
            // updating owned children (indexes/constraints/triggers).
            if (isLockHeldBy(s.getLock(DbObjectType.TABLE_OR_VIEW), t)) {
                return true;
            }
            return false;
        }
        switch (obj.getType()) {
        case USER:
        case ROLE:
        case RIGHT:
            return isLockHeldBy(authLock, t);
        case SCHEMA:
            return isLockHeldBy(schemasLock, t);
        case COMMENT:
            return isLockHeldBy(commentsLock, t);
        case DATABASE:
            return isLockHeldBy(databasesLock, t);
        case PLUGIN:
            return isLockHeldBy(pluginsLock, t);
        default:
            return false;
        }
    }

    /**
     * Check in the session's DDL view (latest committed + own changes) that
     * the object/schema still exists. Used by in-place DDL before mutating the
     * object or its meta row.
     */
    public void checkObjectLiveForDdl(ServerSession session, DbObject obj) {
        if (obj == null) {
            return;
        }
        if (obj.isTemporary()) {
            return;
        }
        if (obj.isInvalid()) {
            throw objectGoneException(session, obj);
        }
        if (obj instanceof SchemaObject) {
            Schema s = ((SchemaObject) obj).getSchema();
            if (s == null || s.getDatabase() == null || s.isGoneForCommit(session)
                    || (session != null && s.isDroppingByOther(session))) {
                throw objectGoneException(session, obj);
            }
            if (!s.isVisibleForDdl(session, obj)) {
                throw objectGoneException(session, obj);
            }
        } else {
            DbObjectType type = obj.getType();
            TransactionalDbObjects tdo = dbObjectsArray[type.value];
            String name = obj.getName();
            if (tdo == null || name == null) {
                throw objectGoneException(session, obj);
            }
            DbObject current = session == null ? tdo.findCurrent(name)
                    : tdo.findForDdl(session, name);
            if (current != obj) {
                throw objectGoneException(session, obj);
            }
        }
    }

    private DbException objectGoneException(ServerSession session, DbObject obj) {
        if (obj instanceof SchemaObject) {
            Schema s = ((SchemaObject) obj).getSchema();
            String schemaName = s == null || s.getName() == null ? "" : s.getName();
            if (s == null || s.getDatabase() == null || s.isGoneForCommit(session)) {
                return DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
            }
        }
        String name = obj.getName();
        switch (obj.getType()) {
        case TABLE_OR_VIEW:
            return DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1,
                    name == null ? "" : name);
        case INDEX:
            return DbException.get(ErrorCode.INDEX_NOT_FOUND_1, name == null ? "" : name);
        case SEQUENCE:
            return DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, name == null ? "" : name);
        case CONSTANT:
            return DbException.get(ErrorCode.CONSTANT_NOT_FOUND_1, name == null ? "" : name);
        case CONSTRAINT:
            return DbException.get(ErrorCode.CONSTRAINT_NOT_FOUND_1, name == null ? "" : name);
        case SCHEMA:
            return DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, name == null ? "" : name);
        case USER:
            return DbException.get(ErrorCode.USER_NOT_FOUND_1, name == null ? "" : name);
        case ROLE:
            return DbException.get(ErrorCode.ROLE_NOT_FOUND_1, name == null ? "" : name);
        case SERVICE:
            return DbException.get(ErrorCode.SERVICE_NOT_FOUND_1, name == null ? "" : name);
        case FUNCTION_ALIAS:
            return DbException.get(ErrorCode.FUNCTION_ALIAS_NOT_FOUND_1,
                    name == null ? "" : name);
        case USER_DATATYPE:
            return DbException.get(ErrorCode.USER_DATA_TYPE_NOT_FOUND_1,
                    name == null ? "" : name);
        default:
            return DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "object not found: " + (name == null ? "" : name));
        }
    }

    /**
     * Update an object's metadata row and verify that the update really took
     * effect. Lock conflicts and duplicate-key failures are propagated instead
     * of being silently swallowed by an empty async handler.
     */
    private boolean updateMetaRowChecked(ServerSession session, Row oldRow, DbObject obj,
            boolean isLockedBySelf) {
        Row newRow = MetaRecord.getRow(meta, obj);
        newRow.setKey(oldRow.getKey());
        Column sqlColumn = meta.getColumn(2);
        MetaOpResult res = new MetaOpResult();
        meta.updateRow(session, oldRow, newRow, new int[] { sqlColumn.getColumnId() },
                isLockedBySelf, res);
        if (res.error != null) {
            clearDeferredWaitInfo(session);
            throw convertMetaOpError(res.error);
        }
        if (!res.called || res.result == null
                || res.result.intValue() != Transaction.OPERATION_COMPLETE) {
            clearDeferredWaitInfo(session);
            return false;
        }
        return true;
    }

    /**
     * Remove the metadata row with the given id and verify that the row is
     * really gone in the current transaction.
     *
     * @param session the session
     * @param id the id of the object to remove
     * @return true if the row was removed or did not exist, false if it is
     *         still present (locked by another transaction / wait state)
     */
    private boolean removeMetaRowChecked(ServerSession session, int id) {
        if (id <= 0 || !isMetaReady()) {
            return true;
        }
        checkWritingAllowed();
        Row row = metaIdIndex.getRow(session, id);
        if (row == null) {
            return true;
        }
        MetaOpResult res = new MetaOpResult();
        meta.removeRow(session, row, false, res);
        if (res.error != null) {
            clearDeferredWaitInfo(session);
            throw convertMetaOpError(res.error);
        }
        if (!res.called || res.result == null
                || res.result.intValue() != Transaction.OPERATION_COMPLETE) {
            clearDeferredWaitInfo(session);
            return false;
        }
        // 删除后验证：行锁仍被其它事务持有时removeRow不会真正删除。
        return metaIdIndex.getRow(session, id) == null;
    }

    /**
     * Remove a metadata row using a short standalone cleanup transaction.
     * Used by null-session cleanup paths that have no caller transaction.
     */
    private boolean removeMetaRowStandalone(int id) {
        if (id <= 0 || !isMetaReady()) {
            return true;
        }
        ServerSession cleanup = null;
        try {
            cleanup = new ServerSession(this, systemUser, -1);
            if (systemSession != null) {
                cleanup.setScheduler(systemSession.getScheduler());
            }
            cleanup.setAutoCommit(false);
            cleanup.getTransaction();
            Row row = metaIdIndex.getRow(cleanup, id);
            if (row == null) {
                cleanup.rollback();
                return true;
            }
            if (!removeMetaRowChecked(cleanup, id)) {
                cleanup.rollback();
                return false;
            }
            if (metaIdIndex.getRow(cleanup, id) != null) {
                cleanup.rollback();
                return false;
            }
            cleanup.commit();
            getNextModificationMetaId();
            return true;
        } catch (Throwable t) {
            if (cleanup != null) {
                try {
                    cleanup.rollback();
                } catch (Throwable ignore) {
                }
            }
            return false;
        } finally {
            if (cleanup != null) {
                try {
                    cleanup.setAutoCommit(true);
                    cleanup.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * Update an object in the system table.
     *
     * @param session the session
     * @param obj the database object
     */
    public void updateMeta(ServerSession session, DbObject obj) {
        updateMeta(session, obj, null);
    }

    private boolean isCurrentLiveOwner(DbObject obj) {
        if (obj == null || obj.isInvalid())
            return false;
        int id = obj.getId();
        if (id <= 0)
            return false;
        synchronized (objectIdLock) {
            return objectIds.get(id) && objectIdOwners.get(id) == obj;
        }
    }

    public void updateMeta(ServerSession session, DbObject obj, Row oldRow) {
        // oldRow != null表示调用方(如Schema.update)已经把待写入的新对象和已锁定的
        // meta row显式传入，此时obj就是权威的新版本(ALTER SEQUENCE的未提交副本尚未
        // 注册到session快照，不能再用schema.findSequence解析回旧对象)。
        if (obj instanceof Sequence && oldRow == null) {
            // Table等对象的children里可能保存ALTER SEQUENCE提交前的旧引用；
            // 同一事务内未提交的ALTER副本也只在session快照里可见。写SYS元数据前
            // 必须解析到当前session看到的live sequence，避免旧引用覆盖新配置。
            Sequence live = resolveLiveSequenceForMeta(session, (Sequence) obj);
            if (live != obj) {
                obj = live;
            }
        }
        int id = obj.getId();
        if ((id > 0 || obj == LealoneDatabase.getInstance()) && isMetaReady()) {
            checkWritingAllowed();
            boolean isLockedBySelf;
            if (oldRow != null) {
                isLockedBySelf = true;
            } else {
                isLockedBySelf = false;
                oldRow = findMeta(session, id);
            }
            if (oldRow != null) {
                if (!updateMetaRowChecked(session, oldRow, obj, isLockedBySelf)) {
                    clearDeferredWaitInfo(session);
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "metadata row for " + obj.getName() + " is locked");
                }
                getNextModificationMetaId();
            } else if (obj == LealoneDatabase.getInstance()) {
                tryAddMeta(session, obj);
            } else if (!obj.isTemporary()) {
                // 缺失meta行时必须fail-closed：只有对象仍处于committed TDO
                // (或当前事务自己新增未提交)、且当前显式DDL锁仍被持有时才允许
                // 恢复；已DROP/仅被RR快照引用的旧对象绝不能复活meta行。
                if (isCurrentLiveOwner(obj)
                        && (!isObjectGoneForCommit(obj)
                                || isObjectOwnUncommittedForMeta(session, obj))
                        && holdsExplicitDdlLock(session, obj)) {
                    tryAddMeta(session, obj);
                    getNextModificationMetaId();
                } else {
                    throw objectGoneException(session, obj);
                }
            }
        }
    }

    private static Sequence resolveLiveSequenceForMeta(ServerSession session, Sequence sequence) {
        if (sequence.isInvalid()) {
            return sequence;
        }
        if (session == null) {
            return sequence.getLiveAlias();
        }
        try {
            return sequence.resolveLiveSequence(session);
        } catch (DbException e) {
            // 序列已经不存在时返回其live alias(通常已invalid，id<0会被updateMeta跳过)
            return sequence.getLiveAlias();
        }
    }

    public void updateMetaAndFirstLevelChildren(ServerSession session, DbObject obj) {
        checkWritingAllowed();
        List<? extends DbObject> list;
        if (obj instanceof Schema) {
            list = ((Schema) obj).getAllForDdl(session);
        } else if (obj == this) {
            list = getAllSchemaObjectsForDdl(session);
        } else if (obj instanceof User) {
            list = ((User) obj).getChildren(session);
        } else if (obj instanceof Table) {
            list = ((Table) obj).getChildren(session);
        } else {
            list = obj.getChildren();
        }
        Comment comment = findCommentForDdl(session, obj);
        if (comment != null) {
            DbException.throwInternalError();
        }
        updateMeta(session, obj);
        // remember that this scans only one level deep!
        if (list != null) {
            for (DbObject o : list) {
                if (o.getCreateSQL() != null) {
                    updateMeta(session, o);
                }
            }
        }
    }

    /**
     * Add an object to the database.
     *
     * @param session the session
     * @param obj the object to add
     */
    public void addDatabaseObject(ServerSession session, DbObject obj, DbObjectLock lock) {
        SystemOutline.createNode(SystemOutlineNode.addDatabaseObject);
        TransactionalDbObjects dbObjects = dbObjectsArray[obj.getType().value];

        if (SysProperties.CHECK && (session != null
                ? dbObjects.containsKeyForDdl(session, obj.getName())
                : dbObjects.containsKey(null, obj.getName()))) {
            DbException.throwInternalError("object already exists");
        }

        if (obj.getId() <= 0 || session == null || isStarting()) {
            registerObjectIdOwner(obj);
            dbObjects.add(obj);
            return;
        }

        final int addedId = obj.getId();
        final long addedToken = getObjectIdToken(addedId);
        try {
            tryAddMeta(session, obj);
        } catch (RuntimeException e) {
            // 创建失败后对象不再使用：先失效再按身份释放id/owner，
            // 避免clearObjectId因对象仍为live而变成空操作导致id泄漏。
            finishOrphanRemovedInvalidation(obj, addedId, addedToken);
            throw e;
        }
        registerObjectIdOwner(obj);
        dbObjects.copyOnAdd(session, obj);

        if (lock != null) {
            final long snapshotVersion = session.getTransaction().getTransactionId();
            final Transaction snapshotOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            final int objId = obj.getId();
            final long objToken = addedToken;
            final String objName = obj.getName();
            final DbObjectType objType = obj.getType();
            final String objSql = safeCreateSql(obj);
            lock.addHandler(ar -> {
                if (!session.isCommandValid(handlerCommandSerial)) {
                    return;
                }
                if (isHandlerCommitted(session, snapshotOwner, ar)) {
                    if (isAddedObjectGoneForCommit(obj, session)) {
                        cleanupGoneAddedObject(dbObjects, obj, objId, objType, objSql,
                                snapshotVersion, snapshotOwner);
                        return;
                    }
                    if (!dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                        dbObjects.addDeferredActions(snapshotVersion, snapshotOwner, null,
                                () -> clearObjectId(objId, obj, objToken));
                    } else if (isAddedObjectGoneForCommit(obj, session)) {
                        cleanupGoneAddedObjectCommitted(dbObjects, obj, objName, objId, objType,
                                objSql);
                    }
                } else {
                    rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner);
                    // 先让TDO回滚并失效新增对象，再按身份释放id与owner映射；
                    // 若顺序反过来，clearObjectId会因liveOwner==obj且对象未失效
                    // 直接返回，导致回滚后object id/owner永久泄漏。
                    finishOrphanRemovedInvalidation(obj, objId, objToken);
                }
            });
        }
    }

    private boolean isDatabaseObjectCommitted(DbObject obj) {
        if (obj == null || obj.isInvalid()) {
            return false;
        }
        TransactionalDbObjects tdo = dbObjectsArray[obj.getType().value];
        return tdo != null && tdo.containsCommittedIdentity(obj);
    }

    private boolean isAddedObjectGoneForCommit(DbObject obj, ServerSession session) {
        if (obj == null || obj.isInvalid()) {
            return true;
        }
        if (obj instanceof Right) {
            Right right = (Right) obj;
            DbObject granted = right.getGrantedObject();
            if (granted != null && isObjectGoneForCommit(granted, session)) {
                return true;
            }
            Role grantedRole = right.getGrantedRole();
            if (grantedRole != null && !isDatabaseObjectCommitted(grantedRole)) {
                return true;
            }
            DbObject grantee = right.getGrantee();
            if (grantee != null
                    && (grantee.isInvalid() || !isDatabaseObjectCommitted(grantee))) {
                return true;
            }
            return false;
        }
        if (obj instanceof Comment) {
            DbObject target = ((Comment) obj).getTargetObject();
            if (target == null) {
                return false;
            }
            if (isObjectGoneForCommit(target, session)) {
                return true;
            }
            try {
                return !Comment.getKey(target).equals(obj.getName());
            } catch (RuntimeException e) {
                return true;
            }
        }
        if (obj instanceof Schema) {
            return !((Schema) obj).isOwnerValidForCommit();
        }
        return false;
    }

    private void cleanupGoneAddedObject(TransactionalDbObjects dbObjects, DbObject obj, int objId,
            DbObjectType objType, String objSql, long snapshotVersion, Transaction snapshotOwner) {
        // 先撤销内存中的成员关系(Right)，再回滚会话快照，避免TDO延迟失效先把对象清掉。
        if (obj instanceof Right) {
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException ignore) {
            }
        }
        dbObjects.rollbackSnapshot(snapshotVersion, snapshotOwner);
        cleanupUnpublishedAddedObject(obj, objId, objType, objSql);
    }

    private void cleanupGoneAddedObjectCommitted(TransactionalDbObjects dbObjects, DbObject obj,
            String objName, int objId, DbObjectType objType, String objSql) {
        if (obj instanceof Right) {
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException ignore) {
            }
        }
        if (objName != null) {
            dbObjects.remove(objName);
        }
        cleanupUnpublishedAddedObject(obj, objId, objType, objSql);
    }

    private void cleanupUnpublishedAddedObject(DbObject obj, int objId, DbObjectType objType,
            String objSql) {
        long objToken = objId > 0 ? getObjectIdToken(objId) : 0;
        if (objId <= 0) {
            finishOrphanRemovedInvalidation(obj, objId);
            return;
        }
        boolean removed = removeMetaRowStandalone(objId);
        if (removed) {
            finishOrphanRemovedInvalidation(obj, objId, objToken);
        } else {
            scheduleOrphanMetaRowRemoval(objId, objType, objSql, false, obj,
                    () -> finishOrphanRemovedInvalidation(obj, objId, objToken));
            // meta行暂未删除(行锁尚未释放)时也立刻失效对象，clearObjectId会
            // 因为pending未删除而行保留id reservation，等flush删行后原子释放。
            finishOrphanRemovedInvalidation(obj, objId, objToken);
        }
        getNextModificationMetaId();
    }

    /**
     * Remove the object from the database.
     *
     * @param session the session
     * @param obj the object to remove
     */
    public void removeDatabaseObject(ServerSession session, DbObject obj, DbObjectLock lock) {
        checkWritingAllowed();
        String objName = obj.getName();
        DbObjectType type = obj.getType();
        TransactionalDbObjects dbObjects = dbObjectsArray[type.value];
        if (SysProperties.CHECK && (session != null
                ? !dbObjects.containsKeyForDdl(session, objName)
                : !dbObjects.containsKey(null, objName))) {
            DbException.throwInternalError("not found: " + objName);
        }
        if (session == null) {
            removeDatabaseObjectWithoutSession(obj, dbObjects, objName, type);
            return;
        }
        Comment comment = findCommentForDdl(session, obj);
        if (comment != null) {
            removeDatabaseObject(session, comment, lock);
        }
        int id = obj.getId();
        final int dropId = id;
        final long dropToken = dropId > 0 ? getObjectIdToken(dropId) : 0;
        final String dropSql = safeCreateSql(obj);
        obj.removeChildrenAndResources(session, lock);
        final boolean metaRemoved = removeMetaRowChecked(session, dropId);
        dbObjects.copyOnRemove(session, objName);
        final long snapshotVersion = session.getTransaction().getTransactionId();
        final Transaction snapshotOwner = session.getTransaction();

        if (lock != null) {
            final Transaction handlerOwner = session.getTransaction();
            final long handlerCommandSerial = session.getCurrentCommandSerial();
            lock.addHandler(ar -> {
                if (!session.isCommandValid(handlerCommandSerial)) {
                    return;
                }
                if (isHandlerCommitted(session, handlerOwner, ar)) {
                    if (dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                        onDatabaseObjectRemoved(obj);
                        if (metaRemoved) {
                            dbObjects.scheduleInvalidation(snapshotOwner, obj,
                                    () -> removeInternal(obj, dropId, dropToken));
                        } else {
                            scheduleDeferredDroppedObject(obj, dropId, dropSql, dbObjects,
                                    () -> removeInternal(obj, dropId, dropToken));
                        }
                    } else {
                        dbObjects.addDeferredActions(snapshotVersion, snapshotOwner,
                                () -> {
                                    onDatabaseObjectRemoved(obj);
                                    if (metaRemoved) {
                                        dbObjects.scheduleInvalidation(snapshotOwner, obj,
                                                () -> removeInternal(obj, dropId, dropToken));
                                    } else {
                                        scheduleDeferredDroppedObject(obj, dropId, dropSql,
                                                dbObjects,
                                                () -> removeInternal(obj, dropId, dropToken));
                                    }
                                },
                                () -> getNextModificationMetaId());
                    }
                } else {
                    rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner);
                }
            });
        }
    }

    private void removeDatabaseObjectWithoutSession(DbObject obj, TransactionalDbObjects dbObjects,
            String objName, DbObjectType type) {
        int id = obj.getId();
        long token = id > 0 ? getObjectIdToken(id) : 0;
        String sql = safeCreateSql(obj);
        Comment comment = null;
        try {
            comment = findCommentForDdl(null, obj);
        } catch (RuntimeException ignore) {
        }
        if (comment != null) {
            removeDatabaseObject(null, comment, null);
        }
        removeRightsForObjectForCleanup(obj);
        try {
            if (!obj.isInvalid()) {
                obj.removeChildrenAndResources(null, null);
            }
        } catch (RuntimeException ignore) {
        }
        boolean removed = removeMetaRowStandalone(id);
        if (objName != null) {
            dbObjects.remove(objName);
        }
        if (removed) {
            finishOrphanRemovedInvalidation(obj, id, token);
        } else {
            scheduleOrphanMetaRowRemoval(id, type, sql, false, obj,
                    () -> finishOrphanRemovedInvalidation(obj, id, token));
        }
        getNextModificationMetaId();
    }

    /**
     * Remove Rights/Comments attached to a schema or any object inside it.
     * Used at the end of DROP SCHEMA and covers schema-level grants
     * (grantedObject == schema) that are not SchemaObjects in any schema TDO.
     */
    public void removeDatabaseObjectsAttachedToDroppedSchema(ServerSession session, Schema schema,
            DbObjectLock lock) {
        if (schema == null) {
            return;
        }
        String schemaSql = null;
        try {
            schemaSql = schema.getSQL();
        } catch (RuntimeException ignore) {
        }
        ArrayList<Right> rights = new ArrayList<>();
        for (Right right : getAllRightsForDdl(session)) {
            if (right == null || right.isInvalid()) {
                continue;
            }
            DbObject granted = right.getGrantedObject();
            if (granted == schema || (granted instanceof SchemaObject
                    && ((SchemaObject) granted).getSchema() == schema)) {
                rights.add(right);
            }
        }
        for (Right right : rights) {
            if (!right.isInvalid()) {
                removeDatabaseObject(session, right, lock);
            }
        }
        ArrayList<Comment> comments = new ArrayList<>();
        for (Comment comment : getAllCommentsForDdl(session)) {
            if (comment == null || comment.isInvalid()) {
                continue;
            }
            DbObject target = comment.getTargetObject();
            boolean match = target == schema || (target instanceof SchemaObject
                    && ((SchemaObject) target).getSchema() == schema);
            if (!match && schemaSql != null) {
                String objectName = comment.getObjectName();
                if (objectName != null && objectName.startsWith(schemaSql + ".")) {
                    match = true;
                } else if (comment.getObjectType() == DbObjectType.SCHEMA && objectName != null
                        && objectName.equals(schemaSql)) {
                    match = true;
                }
            }
            if (match) {
                comments.add(comment);
            }
        }
        for (Comment comment : comments) {
            if (!comment.isInvalid()) {
                removeDatabaseObject(session, comment, lock);
            }
        }
    }

    /**
     * Clean up Rights/Comments attached to objects that were abandoned by a
     * concurrently committed DDL after their schema was dropped.
     */
    public void cleanupDroppedAttachedObjects(ArrayList<DbObject> targets) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        HashSet<DbObject> targetSet = new HashSet<>(targets);
        ArrayList<Right> rights = new ArrayList<>();
        for (Right right : getAllRights()) {
            if (right != null && !right.isInvalid()
                    && targetSet.contains(right.getGrantedObject())) {
                rights.add(right);
            }
        }
        for (Right right : rights) {
            cleanupOrphanedAttachedObject(right);
        }
        ArrayList<Comment> comments = new ArrayList<>();
        for (Comment comment : getAllComments()) {
            if (comment != null && !comment.isInvalid()
                    && targetSet.contains(comment.getTargetObject())) {
                comments.add(comment);
            }
        }
        for (Comment comment : comments) {
            cleanupOrphanedAttachedObject(comment);
        }
    }

    public void cleanupOrphanedAttachedObject(DbObject obj) {
        if (obj == null || obj.isInvalid()) {
            return;
        }
        DbObjectType type = obj.getType();
        TransactionalDbObjects tdo = dbObjectsArray[type.value];
        String name = obj.getName();
        if (tdo != null && name != null) {
            tdo.remove(name);
        }
        if (obj instanceof Right) {
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException ignore) {
            }
        }
        cleanupDroppedObject(obj);
    }

    /**
     * DROP USER commit arbitration: if a schema authorized to the dropped user
     * was committed concurrently after checkOwnsNoSchemas ran, drop that
     * schema so it cannot survive with an invalidated owner.
     */
    public void cleanupSchemasOwnedByDroppedUser(User user) {
        if (user == null) {
            return;
        }
        ArrayList<Schema> owned = new ArrayList<>();
        try {
            for (Schema schema : getAllSchemas()) {
                if (schema != null && schema.getOwner() == user && !schema.isInvalid()) {
                    owned.add(schema);
                }
            }
        } catch (RuntimeException e) {
            return;
        }
        for (Schema schema : owned) {
            String name = schema.getName();
            if (name == null) {
                continue;
            }
            ServerSession cleanup = null;
            try {
                cleanup = new ServerSession(this, systemUser, -1);
                if (systemSession != null) {
                    cleanup.setScheduler(systemSession.getScheduler());
                }
                cleanup.setAutoCommit(true);
                cleanup.executeUpdateLocal("DROP SCHEMA " + quoteIdentifier(name));
            } catch (Throwable t) {
                logger.warn("failed to drop schema owned by dropped user: " + name, t);
            } finally {
                if (cleanup != null) {
                    try {
                        cleanup.setAutoCommit(true);
                        cleanup.close();
                    } catch (Throwable ignore) {
                    }
                }
            }
        }
    }

    public void removeRightsAndCommentsForDroppedObject(DbObject obj) {
        removeRightsForObjectForCleanup(obj);
        removeCommentsTargetingObject(obj);
    }

    public boolean removeMetaRowStandaloneForCleanup(int id) {
        return removeMetaRowStandalone(id);
    }

    public void scheduleDeferredSchemaObjectRemoval(SchemaObject obj, TransactionalDbObjects tdo,
            int id, String sql, Runnable invalidationAction) {
        scheduleDeferredDroppedObject(obj, id, sql, tdo, invalidationAction);
    }

    private void scheduleDeferredDroppedObject(DbObject obj, int dropId, String sql,
            TransactionalDbObjects tdo, Runnable invalidationAction) {
        if (obj == null || dropId <= 0) {
            if (invalidationAction != null) {
                invalidationAction.run();
            }
            return;
        }
        final String dropSql = sql != null ? sql : safeCreateSql(obj);
        final TransactionEngine te = getTransactionEngine();
        Runnable after = () -> {
            if (tdo != null) {
                tdo.scheduleInvalidation(te, obj, invalidationAction);
            } else if (invalidationAction != null) {
                invalidationAction.run();
            }
        };
        scheduleOrphanMetaRowRemoval(dropId, obj.getType(), dropSql, false, obj, after);
    }

    /**
     * Schedule deferred cleanup for a schema object whose type DDL lock was
     * held by another active transaction during DROP SCHEMA. The object is
     * left untouched until the holder finishes and the meta row is removed.
     */
    public void scheduleDeferredDroppedSchemaObject(Schema schema, SchemaObject obj,
            TransactionalDbObjects tdo, String sql, Transaction holder) {
        if (schema == null || obj == null || obj.isInvalid()) {
            return;
        }
        int id = obj.getId();
        if (id <= 0 || tdo == null) {
            return;
        }
        final String name = obj.getName();
        final String dropSql = sql != null ? sql : safeCreateSql(obj);
        Runnable after = () -> {
            if (name != null) {
                tdo.remove(name);
            }
            TransactionEngine te = getTransactionEngine();
            tdo.scheduleInvalidation(te, obj, () -> cleanupDroppedObject(obj));
        };
        scheduleOrphanMetaRowRemoval(id, obj.getType(), dropSql, false, obj, after, holder,
                true);
    }

    /**
     * Register a transaction-end hook for an in-place DDL/COMMENT meta update.
     * If the target object or its schema was dropped concurrently, the hook
     * refreshes the pending orphan meta cleanup with the latest SQL and
     * triggers cleanup as soon as the transaction finishes.
     */
    public void trackInPlaceObjectUpdate(ServerSession session, DbObject obj, DbObjectLock lock) {
        trackInPlaceObjectUpdate(session, obj, lock, null, null);
    }

    /**
     * Same as {@link #trackInPlaceObjectUpdate(ServerSession, DbObject, DbObjectLock)} but
     * registers explicit in-memory rollback/commit actions for the fields mutated by an
     * in-place DDL/COMMENT statement. On rollback the callbacks run in reverse order so
     * multiple statements on the same object in one transaction restore the original
     * state; on commit SchemaObject.onUpdateComplete is invoked and the tracking guard
     * is cleared.
     */
    public void trackInPlaceObjectUpdate(ServerSession session, DbObject obj, DbObjectLock lock,
            Runnable rollbackAction, Runnable commitAction) {
        if (session == null || obj == null || lock == null) {
            return;
        }
        final Transaction trackOwner;
        try {
            trackOwner = session.peekTransaction();
        } catch (RuntimeException e) {
            return;
        }
        if (trackOwner == null) {
            return;
        }
        final DbObjectLock trackLock = lock;
        addTxActionRecord(trackOwner, trackLock, obj, true, rollbackAction, commitAction);
        final int trackId = obj.getId();
        final DbObjectType trackType = obj.getType();
        final long trackToken = getObjectIdToken(trackId);
        final long handlerCommandSerial = session.getCurrentCommandSerial();
        lock.addHandler(ar -> {
            // 已回滚失败语句遗留的handler不能再按当前事务结果执行。
            if (!session.isCommandValid(handlerCommandSerial)) {
                return;
            }
            boolean committed = isHandlerCommitted(session, trackOwner, ar);
            // 先完成in-place字段快照的提交/回滚处理(与并发DROP后的orphan清理独立)，
            // 保证回滚后内存字段立即恢复、提交时执行onUpdateComplete并清掉guard记录。
            completeTransactionActionsForLock(trackOwner, trackLock, committed);
            if (obj.isInvalid()) {
                return;
            }
            if (!isObjectGoneForCommit(obj)) {
                return;
            }
            int id = obj.getId();
            if (id <= 0) {
                return;
            }
            long currentToken = getObjectIdToken(id);
            if (trackToken != 0 && currentToken != 0 && currentToken != trackToken) {
                return;
            }
            if (!committed) {
                // 回滚后行恢复到旧SQL；保留已有pending并释放holder guard，
                // 由后续flush/gc在事务结束且对象回滚动作完成后清理。
                releaseOrphanHolderGuard(id, trackOwner);
                return;
            }
            String sql = safeCreateSql(obj);
            boolean needResourceCleanup = false;
            if (hasPendingOrphanMetaRow(id)) {
                scheduleOrphanMetaRowRemoval(id, trackType, sql, false, obj, null);
                needResourceCleanup = pendingNeedsResourceCleanup(id);
            } else {
                TransactionalDbObjects pendingTdo = getObjectTdo(obj, trackType);
                needResourceCleanup = pendingTdo != null
                        && pendingTdo.containsCommittedIdentity(obj);
                Runnable action = buildLateDroppedObjectAction(obj, trackType, id, trackToken);
                scheduleOrphanMetaRowRemoval(id, trackType, sql, false, obj, action, null,
                        needResourceCleanup);
            }
            releaseOrphanHolderGuard(id, trackOwner);
            // 行锁可能在当前事务unlockAll释放RowLock之前仍标记为已关闭事务持有，
            // 因此不在这里强制同步删除meta行(由后续flush/gc在锁完整释放后完成)；
            // 但对象本身的失效/幂等清理可以按TDO引用规则立即推进(有RR引用时延迟)。
            TransactionalDbObjects tdo = getObjectTdo(obj, trackType);
            if (needResourceCleanup) {
                Runnable cleanup = () -> deferredCleanupResourcesAndInvalidate(obj, id,
                        trackType, trackToken);
                if (tdo != null) {
                    tdo.scheduleInvalidation(getTransactionEngine(), obj, cleanup);
                } else {
                    cleanup.run();
                }
            } else if (tdo != null) {
                tdo.scheduleInvalidation(getTransactionEngine(), obj,
                        () -> finishOrphanRemovedInvalidation(obj, id, trackToken));
            } else {
                finishOrphanRemovedInvalidation(obj, id, trackToken);
            }
            // 同一schema内其它被延迟的对象(未被本事务持有行锁)可立即清理；
            // 仍被本事务行锁占用的行会保留pending等待后续flush/gc。
            flushOrphanMetaRows();
        });
    }

    /**
     * Monotonic marker used by a session command to delimit the in-place
     * update records created after the command started.
     */
    public long getInPlaceUpdateSequence() {
        synchronized (txActionLock) {
            return nextTxActionSequence;
        }
    }

    public long getTransactionActionSequence() {
        return getInPlaceUpdateSequence();
    }

    public long addTransactionAction(ServerSession session, DbObjectLock lock,
            Runnable rollbackAction, Runnable commitAction) {
        return addTransactionAction(session, lock, rollbackAction, commitAction, true);
    }

    /**
     * Register a command/transaction scoped in-memory rollback/commit action.
     * The action receives a global sequence shared with in-place object updates
     * so a transaction rollback executes all snapshots in strict reverse
     * creation order, independent of lock unlock order.
     */
    public long addTransactionAction(ServerSession session, DbObjectLock lock,
            Runnable rollbackAction, Runnable commitAction, boolean installLockHandler) {
        if (session == null) {
            return 0;
        }
        Transaction owner;
        try {
            owner = session.getTransaction();
        } catch (RuntimeException e) {
            return 0;
        }
        if (owner == null) {
            return 0;
        }
        long sequence = addTxActionRecord(owner, lock, null, false, rollbackAction, commitAction);
        if (installLockHandler && lock != null) {
            installLockActionHandler(session, owner, lock);
        }
        return sequence;
    }

    /**
     * Register a transaction-level action that must survive the current
     * statement's command rollback (sequence placed at the current command
     * boundary) and run only when the whole transaction commits or rolls back.
     */
    public long addTransactionActionDeferred(ServerSession session, Runnable rollbackAction,
            Runnable commitAction) {
        if (session == null) {
            return 0;
        }
        Transaction owner;
        try {
            owner = session.getTransaction();
        } catch (RuntimeException e) {
            return 0;
        }
        if (owner == null) {
            return 0;
        }
        long sequence = session.getCurrentCommandInPlaceSequence();
        synchronized (txActionLock) {
            ArrayList<TxActionRecord> records = txActions.get(owner);
            if (records == null) {
                records = new ArrayList<>(4);
                txActions.put(owner, records);
            }
            records.add(new TxActionRecord(owner, sequence, null, null, false, rollbackAction,
                    commitAction));
        }
        return sequence;
    }

    private long addTxActionRecord(Transaction owner, DbObjectLock lock, DbObject object,
            boolean inPlace, Runnable rollbackAction, Runnable commitAction) {
        synchronized (txActionLock) {
            long sequence = ++nextTxActionSequence;
            ArrayList<TxActionRecord> records = txActions.get(owner);
            if (records == null) {
                records = new ArrayList<>(4);
                txActions.put(owner, records);
            }
            records.add(new TxActionRecord(owner, sequence, lock, object, inPlace,
                    rollbackAction, commitAction));
            return sequence;
        }
    }

    private void installLockActionHandler(ServerSession session, Transaction owner,
            DbObjectLock lock) {
        final long handlerCommandSerial = session == null ? 0L
                : session.getCurrentCommandSerial();
        lock.addHandler(ar -> {
            if (session != null && !session.isCommandValid(handlerCommandSerial)) {
                return;
            }
            boolean committed = isHandlerCommitted(session, owner, ar);
            completeTransactionActionsForLock(owner, lock, committed);
        });
    }

    /**
     * Resolve whether a lock completion handler really represents a committed
     * transaction. A lock can be shared with a parent/host transaction while a
     * nested child transaction was rolled back or a late handler runs after the
     * owning transaction already finished; in those cases the raw lock result
     * must not turn the rollback into a commit.
     */
    public static boolean isHandlerCommitted(Transaction owner, AsyncResult<Boolean> ar) {
        return isHandlerCommitted(null, owner, ar);
    }

    public static boolean isHandlerCommitted(ServerSession session, Transaction owner,
            AsyncResult<Boolean> ar) {
        if (ar == null || !ar.isSucceeded() || !Boolean.TRUE.equals(ar.getResult())) {
            return false;
        }
        if (owner == null) {
            return true;
        }
        if (session != null && session.isTransactionRolledBack(owner)) {
            return false;
        }
        try {
            if (owner.isClosed() && owner.getStatus(-1) < 0) {
                return false;
            }
        } catch (RuntimeException e) {
            return true;
        }
        return true;
    }

    /**
     * Roll back and discard in-place update records of the given transaction
     * that were added after the command marker. Used when a statement fails
     * inside an explicit transaction and reuses a lock held by an earlier
     * successful statement, so no lock handler runs for that lock on command
     * rollback.
     */
    public void rollbackInPlaceUpdatesSince(Transaction owner, long marker) {
        rollbackTransactionActionsSince(owner, marker);
    }

    public void rollbackTransactionActionsSince(Transaction owner, long marker) {
        if (owner == null) {
            return;
        }
        ArrayList<TxActionRecord> toRollback = null;
        synchronized (txActionLock) {
            ArrayList<TxActionRecord> records = txActions.get(owner);
            if (records == null || records.isEmpty()) {
                return;
            }
            ArrayList<TxActionRecord> kept = null;
            for (int i = 0; i < records.size(); i++) {
                TxActionRecord record = records.get(i);
                if (record.sequence > marker) {
                    if (toRollback == null) {
                        toRollback = new ArrayList<>(2);
                    }
                    toRollback.add(record);
                } else {
                    if (kept == null) {
                        kept = new ArrayList<>(records.size());
                    }
                    kept.add(record);
                }
            }
            if (toRollback == null) {
                return;
            }
            if (kept == null || kept.isEmpty()) {
                txActions.remove(owner);
            } else {
                txActions.put(owner, kept);
            }
        }
        executeActionRecords(toRollback, false);
    }

    /**
     * Execute all actions recorded on a specific lock (used by lock handlers
     * when one lock is released early or individually).
     */
    public void completeTransactionActionsForLock(Transaction owner, DbObjectLock lock,
            boolean committed) {
        if (owner == null || lock == null) {
            return;
        }
        ArrayList<TxActionRecord> records = null;
        synchronized (txActionLock) {
            ArrayList<TxActionRecord> all = txActions.get(owner);
            if (all == null || all.isEmpty()) {
                return;
            }
            ArrayList<TxActionRecord> kept = null;
            for (int i = 0; i < all.size(); i++) {
                TxActionRecord record = all.get(i);
                if (record.lock == lock) {
                    if (records == null) {
                        records = new ArrayList<>(2);
                    }
                    records.add(record);
                } else {
                    if (kept == null) {
                        kept = new ArrayList<>(all.size());
                    }
                    kept.add(record);
                }
            }
            if (records == null) {
                return;
            }
            if (kept == null || kept.isEmpty()) {
                txActions.remove(owner);
            } else {
                txActions.put(owner, kept);
            }
        }
        executeActionRecords(records, committed);
    }

    /**
     * Complete every remaining action for a transaction (transaction commit or
     * rollback). Called by the session before unlocking any lock so that
     * rollback actions run in strict global reverse sequence order.
     */
    public void completeTransactionActions(Transaction owner, boolean committed) {
        if (owner == null) {
            return;
        }
        ArrayList<TxActionRecord> records;
        synchronized (txActionLock) {
            records = txActions.remove(owner);
        }
        if (records == null || records.isEmpty()) {
            return;
        }
        executeActionRecords(records, committed);
    }

    private void executeActionRecords(ArrayList<TxActionRecord> records, boolean committed) {
        if (records == null || records.isEmpty()) {
            return;
        }
        records.sort((a, b) -> Long.compare(a.sequence, b.sequence));
        RuntimeException firstError = null;
        if (committed) {
            for (int i = 0; i < records.size(); i++) {
                TxActionRecord record = records.get(i);
                if (record.commitAction == null) {
                    continue;
                }
                try {
                    record.commitAction.run();
                } catch (RuntimeException e) {
                    if (record.inPlace) {
                        logger.warn("in-place commit action failed", e);
                    } else if (firstError == null) {
                        firstError = e;
                    } else {
                        firstError.addSuppressed(e);
                    }
                }
            }
            IdentityHashMap<DbObject, Boolean> completedObjects = new IdentityHashMap<>();
            for (int i = 0; i < records.size(); i++) {
                TxActionRecord record = records.get(i);
                if (!record.inPlace || record.object == null || record.object.isInvalid()
                        || !(record.object instanceof SchemaObject)) {
                    continue;
                }
                if (completedObjects.put(record.object, Boolean.TRUE) != null) {
                    continue;
                }
                try {
                    ((SchemaObject) record.object).onUpdateComplete();
                } catch (RuntimeException e) {
                    logger.warn("in-place onUpdateComplete failed", e);
                }
            }
        } else {
            for (int i = records.size() - 1; i >= 0; i--) {
                TxActionRecord record = records.get(i);
                if (record.rollbackAction == null) {
                    continue;
                }
                if (record.inPlace && (record.object == null || record.object.isInvalid())) {
                    continue;
                }
                try {
                    record.rollbackAction.run();
                } catch (RuntimeException e) {
                    if (record.inPlace) {
                        logger.warn("in-place rollback action failed", e);
                    } else if (firstError == null) {
                        firstError = e;
                    } else {
                        firstError.addSuppressed(e);
                    }
                }
            }
        }
        if (firstError != null) {
            Table.recordDdlActionError(firstError);
        }
    }

    private ArrayList<TransactionalDbObjects> collectAllTransactionalDbObjects() {
        IdentityHashMap<TransactionalDbObjects, Boolean> seen = new IdentityHashMap<>();
        ArrayList<TransactionalDbObjects> list = new ArrayList<>();
        for (int i = 0; i < dbObjectsArray.length; i++) {
            TransactionalDbObjects tdo = dbObjectsArray[i];
            if (tdo != null && seen.put(tdo, Boolean.TRUE) == null) {
                list.add(tdo);
            }
        }
        ArrayList<Schema> schemas = getAllSchemas(false);
        if (schemas != null) {
            for (int i = 0; i < schemas.size(); i++) {
                Schema schema = schemas.get(i);
                if (schema == null) {
                    continue;
                }
                TransactionalDbObjects[] tdos = schema.getTransactionalDbObjectsArray();
                if (tdos == null) {
                    continue;
                }
                for (int j = 0; j < tdos.length; j++) {
                    TransactionalDbObjects tdo = tdos[j];
                    if (tdo != null && seen.put(tdo, Boolean.TRUE) == null) {
                        list.add(tdo);
                    }
                }
            }
        }
        synchronized (detachedSchemas) {
            for (int i = 0; i < detachedSchemas.size(); i++) {
                Schema schema = detachedSchemas.get(i);
                if (schema == null) {
                    continue;
                }
                TransactionalDbObjects[] tdos = schema.getTransactionalDbObjectsArray();
                if (tdos == null) {
                    continue;
                }
                for (int j = 0; j < tdos.length; j++) {
                    TransactionalDbObjects tdo = tdos[j];
                    if (tdo != null && seen.put(tdo, Boolean.TRUE) == null) {
                        list.add(tdo);
                    }
                }
            }
        }
        return list;
    }

    /**
     * Roll back TDO object-map changes made by a failed command, and clean up
     * objects newly added by that command (invalidate + release id/owner).
     */
    public void rollbackTdoChangesSince(ServerSession session, Transaction owner, long marker) {
        if (owner == null) {
            return;
        }
        ArrayList<DbObject> failedAdded = rollbackTdoMapsSince(owner, marker);
        cleanupFailedAddedObjects(failedAdded);
    }

    /**
     * Undo TDO object-map changes without performing object resource cleanup.
     * Must be called while the owning transaction is still active (before
     * transaction.rollback()) so TDO reconcile does not settle the snapshot
     * and invalidate added objects before their ids/resources are released.
     */
    public ArrayList<DbObject> rollbackTdoMapsSince(Transaction owner, long marker) {
        ArrayList<DbObject> failedAdded = new ArrayList<>();
        if (owner == null) {
            return failedAdded;
        }
        ArrayList<TransactionalDbObjects> tdos = collectAllTransactionalDbObjects();
        IdentityHashMap<DbObject, Boolean> seen = new IdentityHashMap<>();
        for (int i = 0; i < tdos.size(); i++) {
            try {
                ArrayList<DbObject> added = tdos.get(i).rollbackSince(owner, marker);
                if (added != null) {
                    for (int j = 0; j < added.size(); j++) {
                        DbObject obj = added.get(j);
                        if (obj != null && seen.put(obj, Boolean.TRUE) == null) {
                            failedAdded.add(obj);
                        }
                    }
                }
            } catch (RuntimeException e) {
                logger.warn("TDO command rollback failed", e);
            }
        }
        return failedAdded;
    }

    public void cleanupFailedAddedObjects(ArrayList<DbObject> failedAdded) {
        if (failedAdded != null && !failedAdded.isEmpty()) {
            for (int i = 0; i < failedAdded.size(); i++) {
                DbObject obj = failedAdded.get(i);
                cleanupFailedAddedObject(obj);
            }
            getNextModificationMetaId();
        }
    }

    public void cleanupFailedAddedObject(DbObject obj) {
        if (obj == null) {
            return;
        }
        int capturedId = obj.getId();
        long capturedToken = capturedId > 0 ? getObjectIdToken(capturedId) : 0;
        cleanupFailedAddedObject(obj, capturedId, capturedToken);
    }

    public void cleanupFailedAddedObject(DbObject obj, int capturedId, long capturedToken) {
        if (obj == null && capturedId <= 0) {
            return;
        }
        if (obj instanceof SchemaObject) {
            try {
                Schema schema = ((SchemaObject) obj).getSchema();
                if (schema != null) {
                    schema.freeUniqueName(obj.getName());
                }
            } catch (RuntimeException ignore) {
            }
        }
        if (obj != null && !obj.isInvalid()) {
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException e) {
                // best effort; still invalidate/release below
            }
        }
        finishOrphanRemovedInvalidation(obj, capturedId, capturedToken);
    }

    /**
     * Settle TDO snapshots of a transaction at transaction end even when the
     * lock handler belonging to that transaction never ran (for example a
     * nested child transaction whose statements reused a parent-held lock).
     */
    public void finishTdoTransaction(Transaction owner, boolean commit) {
        if (owner == null) {
            return;
        }
        long transactionId = owner.getTransactionId();
        ArrayList<TransactionalDbObjects> tdos = collectAllTransactionalDbObjects();
        for (int i = 0; i < tdos.size(); i++) {
            try {
                tdos.get(i).finishTransaction(transactionId, commit);
            } catch (RuntimeException e) {
                logger.warn("TDO transaction finish failed", e);
            }
        }
    }

    private void deferredCleanupResourcesAndInvalidate(DbObject obj, int capturedId,
            DbObjectType type, long expectedToken) {
        if (obj == null) {
            return;
        }
        TransactionalDbObjects tdo = getObjectTdo(obj, type);
        if (tdo != null && tdo.containsCommittedIdentity(obj)) {
            String name = obj.getName();
            if (name != null) {
                tdo.remove(name);
            }
        }
        String sql = safeCreateSql(obj);
        if (!obj.isInvalid()) {
            removeRightsForObjectForCleanup(obj);
            removeCommentsTargetingObject(obj);
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException ignore) {
            }
        }
        if (capturedId > 0) {
            scheduleOrphanMetaRowRemoval(capturedId, type, sql, false, obj,
                    () -> finishOrphanRemovedInvalidation(obj, capturedId, expectedToken), null,
                    false);
            clearPendingNeedsResourceCleanup(capturedId);
        }
        finishOrphanRemovedInvalidation(obj, capturedId, expectedToken);
    }

    private TransactionalDbObjects getObjectTdo(DbObject obj, DbObjectType type) {
        if (obj instanceof SchemaObject) {
            Schema s = ((SchemaObject) obj).getSchema();
            if (s != null && s.getTransactionalDbObjectsArray().length > type.value) {
                return s.getTransactionalDbObjectsArray()[type.value];
            }
        }
        return dbObjectsArray[type.value];
    }

    private Runnable buildLateDroppedObjectAction(DbObject obj, DbObjectType type,
            int capturedId, long expectedToken) {
        if (obj instanceof SchemaObject) {
            Schema s = ((SchemaObject) obj).getSchema();
            if (s != null) {
                TransactionalDbObjects tdo = s.getTransactionalDbObjectsArray()[type.value];
                if (tdo != null) {
                    final boolean present = tdo.containsCommittedIdentity(obj);
                    final String name = obj.getName();
                    final TransactionEngine te = getTransactionEngine();
                    return () -> {
                        if (present) {
                            if (name != null) {
                                tdo.remove(name);
                            }
                            tdo.scheduleInvalidation(te, obj, () -> cleanupDroppedObject(obj));
                        } else {
                            tdo.scheduleInvalidation(te, obj,
                                    () -> finishOrphanRemovedInvalidation(obj, capturedId,
                                            expectedToken));
                        }
                    };
                }
            }
        } else {
            TransactionalDbObjects tdo = dbObjectsArray[type.value];
            if (tdo != null) {
                final boolean present = tdo.containsCommittedIdentity(obj);
                final String name = obj.getName();
                final TransactionEngine te = getTransactionEngine();
                return () -> {
                    if (present) {
                        if (name != null) {
                            tdo.remove(name);
                        }
                        tdo.scheduleInvalidation(te, obj, () -> cleanupDroppedObject(obj));
                    } else {
                        tdo.scheduleInvalidation(te, obj,
                                () -> finishOrphanRemovedInvalidation(obj, capturedId,
                                        expectedToken));
                    }
                };
            }
        }
        return () -> finishOrphanRemovedInvalidation(obj, capturedId, expectedToken);
    }

    private void finishOrphanRemovedInvalidation(DbObject obj, int capturedId) {
        finishOrphanRemovedInvalidation(obj, capturedId, 0L);
    }

    private void finishOrphanRemovedInvalidation(DbObject obj, int capturedId,
            long expectedToken) {
        if (obj != null && !obj.isInvalid()) {
            removeInternal(obj, capturedId, expectedToken);
        } else if (capturedId > 0) {
            clearObjectId(capturedId, obj, expectedToken);
        }
    }

    private void onDatabaseObjectRemoved(DbObject obj) {
        if (obj instanceof Schema) {
            Schema schema = (Schema) obj;
            registerDetachedSchema(schema);
            reconcileDroppedSchemaObjects(schema);
        }
    }

    private void registerDetachedSchema(Schema schema) {
        synchronized (detachedSchemas) {
            for (int i = 0; i < detachedSchemas.size(); i++) {
                if (detachedSchemas.get(i) == schema) {
                    return;
                }
            }
            detachedSchemas.add(schema);
        }
    }

    public boolean hasDetachedSchemas() {
        synchronized (detachedSchemas) {
            return !detachedSchemas.isEmpty();
        }
    }

    /**
     * GC dropped-schema TDOs that are no longer reachable through the committed
     * schema map but may still hold history / deferred invalidations for active
     * RR snapshots or objects committed concurrently with DROP SCHEMA.
     */
    public void gcDetachedSchemas(TransactionEngine te) {
        ArrayList<Schema> schemas;
        synchronized (detachedSchemas) {
            if (detachedSchemas.isEmpty()) {
                return;
            }
            schemas = new ArrayList<>(detachedSchemas);
        }
        for (Schema schema : schemas) {
            TransactionalDbObjects[] tdos = schema.getTransactionalDbObjectsArray();
            for (TransactionalDbObjects tdo : tdos) {
                if (tdo != null) {
                    tdo.gc(te);
                }
            }
        }
        synchronized (detachedSchemas) {
            for (int i = detachedSchemas.size() - 1; i >= 0; i--) {
                Schema schema = detachedSchemas.get(i);
                if (!schema.hasGcWork()) {
                    detachedSchemas.remove(i);
                }
            }
        }
    }

    /**
     * Objects committed into a schema between the start of DROP SCHEMA and its
     * commit are still present in the schema's committed object maps. They must
     * be detached, their meta rows removed and storage/LOB released after RR
     * snapshots no longer reference them.
     */
    private void reconcileDroppedSchemaObjects(Schema schema) {
        if (schema == null) {
            return;
        }
        TransactionalDbObjects[] tdos = schema.getTransactionalDbObjectsArray();
        ArrayList<SchemaObject> residualObjects = new ArrayList<>();
        ArrayList<String> residualObjectKeys = new ArrayList<>();
        for (TransactionalDbObjects tdo : tdos) {
            if (tdo == null) {
                continue;
            }
            HashMap<String, DbObject> map = tdo.getDbObjects();
            for (Map.Entry<String, DbObject> entry : map.entrySet()) {
                DbObject obj = entry.getValue();
                if (obj instanceof SchemaObject) {
                    residualObjects.add((SchemaObject) obj);
                    residualObjectKeys.add(entry.getKey());
                }
            }
        }
        HashSet<DbObject> residualSet = new HashSet<>(residualObjects);
        String schemaSql = null;
        try {
            schemaSql = schema.getSQL();
        } catch (RuntimeException ignore) {
        }
        // Rights granted on the schema itself or any object in it must also be
        // removed (including rights committed concurrently with DROP SCHEMA).
        HashSet<Right> residualRightSet = new HashSet<>();
        ArrayList<Right> residualRights = new ArrayList<>();
        for (Right right : getAllRights()) {
            if (right == null || right.isInvalid()) {
                continue;
            }
            DbObject grantedObject = right.getGrantedObject();
            boolean match = grantedObject == schema || residualSet.contains(grantedObject)
                    || (grantedObject instanceof SchemaObject
                            && ((SchemaObject) grantedObject).getSchema() == schema);
            if (match && residualRightSet.add(right)) {
                residualRights.add(right);
            }
        }
        // Comments live in the database-level COMMENT TDO, not in the schema TDO.
        ArrayList<Comment> residualComments = new ArrayList<>();
        HashSet<Comment> residualCommentSet = new HashSet<>();
        for (Comment comment : getAllComments()) {
            if (comment == null || comment.isInvalid()) {
                continue;
            }
            DbObject target = comment.getTargetObject();
            boolean match = target == schema || residualSet.contains(target)
                    || (target instanceof SchemaObject
                            && ((SchemaObject) target).getSchema() == schema);
            if (!match && schemaSql != null) {
                String objectName = comment.getObjectName();
                if (objectName != null && objectName.startsWith(schemaSql + ".")) {
                    match = true;
                } else if (comment.getObjectType() == DbObjectType.SCHEMA && objectName != null
                        && objectName.equals(schemaSql)) {
                    match = true;
                }
            }
            if (match && residualCommentSet.add(comment)) {
                residualComments.add(comment);
            }
        }
        if (residualObjects.isEmpty() && residualRights.isEmpty() && residualComments.isEmpty()) {
            return;
        }
        TransactionEngine te = getTransactionEngine();
        ArrayList<DbObject> toCleanup = new ArrayList<>();
        ArrayList<TransactionalDbObjects> cleanupTdos = new ArrayList<>();
        // 第一阶段：先为所有残留对象登记孤儿meta清理(保留id)并从committed map摘除，
        // 必须在任何清理动作(会clear id/移除rights)之前完成。
        for (int index = 0; index < residualObjects.size(); index++) {
            SchemaObject obj = residualObjects.get(index);
            if (obj == null || obj.isInvalid()) {
                continue;
            }
            DbObjectType type = obj.getType();
            TransactionalDbObjects tdo = tdos[type.value];
            if (tdo == null) {
                continue;
            }
            int id = obj.getId();
            String name = residualObjectKeys.get(index);
            String sql = safeCreateSql(obj);
            if (id > 0) {
                scheduleOrphanMetaRowRemoval(id, type, sql, false, obj, null, null, true);
            }
            if (name != null) {
                tdo.remove(name);
            }
            toCleanup.add(obj);
            cleanupTdos.add(tdo);
        }
        TransactionalDbObjects rightsTdo = dbObjectsArray[DbObjectType.RIGHT.value];
        for (Right right : residualRights) {
            if (right == null || right.isInvalid() || rightsTdo == null) {
                continue;
            }
            int id = right.getId();
            String name = right.getName();
            String sql = safeCreateSql(right);
            if (id > 0) {
                scheduleOrphanMetaRowRemoval(id, right.getType(), sql, false, right, null, null,
                        true);
            }
            if (name != null) {
                rightsTdo.remove(name);
            }
            toCleanup.add(right);
            cleanupTdos.add(rightsTdo);
        }
        TransactionalDbObjects commentsTdo = dbObjectsArray[DbObjectType.COMMENT.value];
        for (Comment comment : residualComments) {
            if (comment == null || comment.isInvalid() || commentsTdo == null) {
                continue;
            }
            int id = comment.getId();
            String name = comment.getName();
            String sql = safeCreateSql(comment);
            if (id > 0) {
                scheduleOrphanMetaRowRemoval(id, comment.getType(), sql, false, comment, null,
                        null, true);
            }
            if (name != null) {
                commentsTdo.remove(name);
            }
            toCleanup.add(comment);
            cleanupTdos.add(commentsTdo);
        }
        // 第二阶段：在无RR引用时执行资源清理并invalidate。
        for (int i = 0; i < toCleanup.size(); i++) {
            final DbObject obj = toCleanup.get(i);
            cleanupTdos.get(i).scheduleInvalidation(te, obj, () -> cleanupDroppedObject(obj));
        }
    }

    private static String safeCreateSql(DbObject obj) {
        try {
            return obj.getCreateSQL();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void cleanupDroppedObject(DbObject obj) {
        if (obj == null) {
            return;
        }
        int capturedId = obj.getId();
        long capturedToken = capturedId > 0 ? getObjectIdToken(capturedId) : 0;
        if (capturedId > 0
                && !isObjectIdCompatibleForCleanup(capturedId, obj, capturedToken)) {
            // id已被新对象复用：只失效旧对象，绝不删除新对象meta或清除新对象id。
            synchronized (obj) {
                if (!obj.isInvalid()) {
                    obj.invalidate();
                }
            }
            return;
        }
        String sql = safeCreateSql(obj);
        if (capturedId > 0 && isPendingHolderActive(capturedId)) {
            // 对象类型DDL锁/元数据仍被其它活动事务持有：资源和失效都要等
            // 持有者结束(由其事务结束hook或后续flush触发)后再做。
            final DbObjectType type = obj.getType();
            final TransactionalDbObjects tdo = getObjectTdo(obj, type);
            final TransactionEngine te = getTransactionEngine();
            Runnable after = tdo != null
                    ? () -> tdo.scheduleInvalidation(te, obj, () -> cleanupDroppedObject(obj))
                    : () -> cleanupDroppedObject(obj);
            scheduleOrphanMetaRowRemoval(capturedId, obj.getType(), sql, false, obj,
                    after, null, true);
            return;
        }
        if (!obj.isInvalid()) {
            removeRightsForObjectForCleanup(obj);
            removeCommentsTargetingObject(obj);
            try {
                obj.removeChildrenAndResources(null, null);
            } catch (RuntimeException e) {
                // best effort; still invalidate/release below
            }
        }
        if (capturedId <= 0) {
            finishOrphanRemovedInvalidation(obj, capturedId);
            return;
        }
        if (isPendingOrphanMetaRowRemoved(capturedId)) {
            finishOrphanRemovedInvalidation(obj, capturedId, capturedToken);
            return;
        }
        if (!hasPendingOrphanMetaRow(capturedId) && removeMetaRowStandalone(capturedId)) {
            finishOrphanRemovedInvalidation(obj, capturedId, capturedToken);
            return;
        }
        scheduleOrphanMetaRowRemoval(capturedId, obj.getType(), sql, false, obj,
                () -> finishOrphanRemovedInvalidation(obj, capturedId, capturedToken));
        clearPendingNeedsResourceCleanup(capturedId);
        // 资源已经清理完毕；即使meta行仍被行锁延迟删除，也可以先失效对象
        // (id由pending保留，等行真正删除后再由releaseRequested释放)。
        finishOrphanRemovedInvalidation(obj, capturedId, capturedToken);
    }

    private void removeRightsForObjectForCleanup(DbObject obj) {
        if (obj == null) {
            return;
        }
        ArrayList<Right> rights = new ArrayList<>();
        for (Right right : getAllRights()) {
            if (right != null && !right.isInvalid() && right.getGrantedObject() == obj) {
                rights.add(right);
            }
        }
        for (Right right : rights) {
            if (!right.isInvalid()) {
                removeDatabaseObject(null, right, null);
            }
        }
    }

    private void removeCommentsTargetingObject(DbObject obj) {
        if (obj == null) {
            return;
        }
        ArrayList<Comment> comments = new ArrayList<>();
        for (Comment comment : getAllComments()) {
            if (comment != null && !comment.isInvalid()
                    && comment.getTargetObject() == obj) {
                comments.add(comment);
            }
        }
        for (Comment comment : comments) {
            removeDatabaseObject(null, comment, null);
        }
    }

    private void removeInternal(DbObject obj) {
        removeInternal(obj, obj == null ? -1 : obj.getId());
    }

    private void removeInternal(DbObject obj, int capturedId) {
        removeInternal(obj, capturedId, 0L);
    }

    private void removeInternal(DbObject obj, int capturedId, long expectedToken) {
        if (obj == null) {
            if (capturedId > 0) {
                clearObjectId(capturedId, null, expectedToken);
            }
            return;
        }
        synchronized (obj) {
            if (obj.isInvalid()) {
                if (capturedId > 0) {
                    clearObjectId(capturedId, obj, expectedToken);
                }
                return;
            }
            int currentId = obj.getId();
            int id = currentId > 0 ? currentId : capturedId;
            long token = expectedToken != 0 ? expectedToken
                    : (id > 0 ? getObjectIdToken(id) : 0);
            // 先invalidate(占位，id置为-1)再按身份释放id；clear之前id bit保持
            // reserved，防止并发CREATE在失效/清理完成前复用同一id。
            obj.invalidate();
            if (id > 0) {
                clearObjectId(id, obj, token);
            }
        }
    }

    /**
     * Whether this database still has TDO history/pending invalidations or
     * orphan meta rows that require a future gc/flush pass even when the
     * modification meta id did not change.
     */
    public boolean hasGcWork() {
        if (hasPendingOrphanMetaRows()) {
            return true;
        }
        for (TransactionalDbObjects tdo : dbObjectsArray) {
            if (tdo != null && tdo.hasGcWork()) {
                return true;
            }
        }
        for (Schema schema : getAllSchemas()) {
            if (schema != null && schema.hasGcWork()) {
                return true;
            }
        }
        return false;
    }

    // DDL回滚之后元数据又变回去了，要让缓存中的prepared statement重新编译
    private void rollbackDbObjects(TransactionalDbObjects dbObjects) {
        dbObjects.rollback();
        getNextModificationMetaId();
    }

    private void rollbackDbObjects(TransactionalDbObjects dbObjects, long snapshotVersion,
            Transaction snapshotOwner) {
        dbObjects.rollbackSnapshot(snapshotVersion, snapshotOwner);
        getNextModificationMetaId();
    }

    /**
     * Rename a database object.
     *
     * @param session the session
     * @param obj the object
     * @param newName the new name
     */
    public void renameDatabaseObject(ServerSession session, DbObject obj, String newName,
            DbObjectLock lock) {
        checkWritingAllowed();
        DbObjectType type = obj.getType();
        TransactionalDbObjects dbObjects = dbObjectsArray[type.value];
        String oldName = obj.getName();
        if (SysProperties.CHECK) {
            if (session != null ? !dbObjects.containsKeyForDdl(session, oldName)
                    : !dbObjects.containsKey(null, oldName)) {
                DbException.throwInternalError("not found: " + oldName);
            }
            if (oldName.equals(newName) || (session != null
                    ? dbObjects.containsKeyForDdl(session, newName)
                    : dbObjects.containsKey(null, newName))) {
                DbException.throwInternalError("object already exists: " + newName);
            }
        }

        final ArrayList<CommentRenameState> commentStates = new ArrayList<>();
        final HashSet<Right> renameRights = new HashSet<>();
        if (session != null) {
            collectRenameCascade(session, obj, commentStates, renameRights);
        }
        obj.checkRename();
        final long handlerCommandSerial = session.getCurrentCommandSerial();
        final Transaction handlerOwner = session.getTransaction();
        // Register the in-memory rename restore BEFORE mutating the object so
        // a later meta-row failure (or transaction rollback) restores the name
        // and comment keys even when this statement reuses an already held lock.
        addTransactionAction(session, null, () -> {
            if (!oldName.equals(obj.getName())) {
                obj.rename(oldName);
            }
            restoreCommentRenameStates(commentStates);
            getNextModificationMetaId();
        }, null, false);
        dbObjects.copyOnRemove(session, oldName);
        obj.rename(newName);
        dbObjects.add(session, obj);
        final long snapshotVersion = session.getTransaction().getTransactionId();
        final Transaction snapshotOwner = session.getTransaction();

        lock.addHandler(ar -> {
            if (!session.isCommandValid(handlerCommandSerial)) {
                return;
            }
            if (isHandlerCommitted(session,
                    handlerOwner != null ? handlerOwner : snapshotOwner, ar)) {
                if (!dbObjects.commitWithResult(snapshotVersion, snapshotOwner)) {
                    dbObjects.addDeferredActions(snapshotVersion, snapshotOwner, null, () -> {
                        obj.rename(oldName);
                        restoreCommentRenameStates(commentStates);
                        getNextModificationMetaId();
                    });
                }
            } else {
                if (!oldName.equals(obj.getName())) {
                    obj.rename(oldName);
                }
                restoreCommentRenameStates(commentStates);
                rollbackDbObjects(dbObjects, snapshotVersion, snapshotOwner);
            }
        });

        updateMetaAndFirstLevelChildren(session, obj);
        // 改名后Right的SQL和Comment的key/objectName都依赖新名字，必须更新
        // 元数据并重建Comment的TDO map key，避免旧key查找失败/回放旧名。
        for (Right right : renameRights) {
            if (right != null && !right.isInvalid()) {
                try {
                    updateMeta(session, right);
                } catch (RuntimeException e) {
                    if (!isObjectGoneForCommit(right)) {
                        throw e;
                    }
                }
            }
        }
        if (!commentStates.isEmpty()) {
            TransactionalDbObjects commentsTdo = dbObjectsArray[DbObjectType.COMMENT.value];
            ArrayList<Comment> renameComments = new ArrayList<>(commentStates.size());
            ArrayList<String> oldKeys = new ArrayList<>(commentStates.size());
            // 先完成所有Comment meta row更新；任一行锁超时/失败时commentsTdo与
            // map key都保持原状，不会在失败语句的回滚后残留半成品rename快照。
            try {
                for (CommentRenameState state : commentStates) {
                    Comment comment = state.comment;
                    if (comment == null || comment.isInvalid()) {
                        continue;
                    }
                    String oldKey = comment.getName();
                    comment.updateForRename(state.target);
                    String newKey = comment.getName();
                    if (!oldKey.equals(newKey)) {
                        updateMeta(session, comment);
                        renameComments.add(comment);
                        oldKeys.add(oldKey);
                    }
                }
            } catch (RuntimeException e) {
                restoreCommentRenameStates(commentStates);
                throw e;
            }
            if (commentsTdo != null && !renameComments.isEmpty()) {
                try {
                    for (int i = 0; i < renameComments.size(); i++) {
                        commentsTdo.rename(session, oldKeys.get(i), renameComments.get(i));
                    }
                } catch (RuntimeException e) {
                    restoreCommentRenameStates(commentStates);
                    commentsTdo.rollbackSnapshot(snapshotVersion, snapshotOwner);
                    throw e;
                }
            }
        }
    }

    private static final class CommentRenameState {
        final Comment comment;
        final DbObject target;
        final String oldName;
        final String oldObjectName;

        CommentRenameState(Comment comment, DbObject target) {
            this.comment = comment;
            this.target = target;
            this.oldName = comment.getName();
            this.oldObjectName = comment.getObjectName();
        }
    }

    private void collectRenameCascade(ServerSession session, DbObject obj,
            ArrayList<CommentRenameState> commentStates, HashSet<Right> renameRights) {
        HashSet<Comment> seenComments = new HashSet<>();
        if (obj instanceof Schema) {
            Schema schema = (Schema) obj;
            collectCommentRenameState(session, schema, commentStates, seenComments);
            try {
                for (SchemaObject so : schema.getAllForDdl(session)) {
                    collectCommentRenameState(session, so, commentStates, seenComments);
                }
            } catch (RuntimeException ignore) {
            }
        } else {
            collectCommentRenameState(session, obj, commentStates, seenComments);
        }
        try {
            for (Right right : getAllRightsForDdl(session)) {
                if (right == null || right.isInvalid()) {
                    continue;
                }
                boolean match;
                if (obj instanceof Schema) {
                    DbObject granted = right.getGrantedObject();
                    match = granted == obj || (granted instanceof SchemaObject
                            && ((SchemaObject) granted).getSchema() == obj);
                } else if (obj instanceof Role) {
                    match = right.getGrantee() == obj || right.getGrantedRole() == obj;
                } else if (obj instanceof User) {
                    match = right.getGrantee() == obj;
                } else {
                    match = false;
                }
                if (match) {
                    renameRights.add(right);
                }
            }
        } catch (RuntimeException ignore) {
        }
    }

    private void collectCommentRenameState(ServerSession session, DbObject target,
            ArrayList<CommentRenameState> commentStates, HashSet<Comment> seenComments) {
        if (target == null || target.getType() == DbObjectType.COMMENT) {
            return;
        }
        try {
            Comment comment = findCommentForDdl(session, target);
            if (comment != null && !comment.isInvalid() && seenComments.add(comment)) {
                commentStates.add(new CommentRenameState(comment, target));
            }
        } catch (RuntimeException ignore) {
        }
    }

    private static void restoreCommentRenameStates(ArrayList<CommentRenameState> states) {
        if (states == null || states.isEmpty()) {
            return;
        }
        for (CommentRenameState state : states) {
            if (state.comment != null && !state.comment.isInvalid()) {
                state.comment.restoreKeyAndObjectName(state.oldName, state.oldObjectName);
            }
        }
    }

    /**
     * Get the comment for the given database object if one exists, or null if not.
     *
     * @param object the database object
     * @return the comment or null
     */
    public Comment findComment(ServerSession session, DbObject object) {
        if (object.getType() == DbObjectType.COMMENT) {
            return null;
        }
        String key = Comment.getKey(object);
        return find(DbObjectType.COMMENT, session, key);
    }

    public Comment findCommentForDdl(ServerSession session, DbObject object) {
        if (object.getType() == DbObjectType.COMMENT) {
            return null;
        }
        String key = Comment.getKey(object);
        if (session == null) {
            return find(DbObjectType.COMMENT, null, key);
        }
        return (Comment) dbObjectsArray[DbObjectType.COMMENT.value].findForDdl(session, key);
    }

    @SuppressWarnings("unchecked")
    protected <T> HashMap<String, T> getDbObjects(DbObjectType type) {
        if (type == DbObjectType.DATABASE) {
            // LealoneDatabase treats the database registry map as a mutable live
            // registry (closeDatabase calls getDatabasesMap().remove(name)).
            // Return a synchronized facade instead of exposing the internal map.
            return (HashMap<String, T>) new DbObjectRegistryMap(dbObjectsArray[type.value]);
        }
        return (HashMap<String, T>) dbObjectsArray[type.value].getDbObjects();
    }

    @SuppressWarnings("unchecked")
    protected <T> HashMap<String, T> getDbObjects(ServerSession session, DbObjectType type) {
        return (HashMap<String, T>) dbObjectsArray[type.value].getDbObjects(session);
    }

    @SuppressWarnings("unchecked")
    protected <T> HashMap<String, T> getDbObjectsForDdl(ServerSession session, DbObjectType type) {
        if (session == null) {
            return (HashMap<String, T>) getDbObjects(type);
        }
        return (HashMap<String, T>) dbObjectsArray[type.value].getDbObjectsForDdl(session);
    }

    // 仅用于LealoneDatabase的DATABASE注册表(map会被remove)；所有操作都转成对
    // TransactionalDbObjects的加锁committed读写，不泄露内部可变map。
    // 完整委托Map接口，不能依赖HashMap内部空表实现的方法。
    private static final class DbObjectRegistryMap extends HashMap<String, DbObject> {
        private static final long serialVersionUID = 1L;
        private final TransactionalDbObjects tdo;

        DbObjectRegistryMap(TransactionalDbObjects tdo) {
            this.tdo = tdo;
        }

        @Override
        public DbObject get(Object key) {
            return key instanceof String ? tdo.find(null, (String) key) : null;
        }

        @Override
        public DbObject getOrDefault(Object key, DbObject defaultValue) {
            DbObject value = get(key);
            return value != null || containsKey(key) ? value : defaultValue;
        }

        @Override
        public boolean containsKey(Object key) {
            return get(key) != null;
        }

        @Override
        public boolean containsValue(Object value) {
            if (!(value instanceof DbObject)) {
                return false;
            }
            return tdo.getDbObjects().containsValue(value);
        }

        @Override
        public DbObject remove(Object key) {
            if (!(key instanceof String)) {
                return null;
            }
            String name = (String) key;
            DbObject old = tdo.find(null, name);
            tdo.remove(name);
            return old;
        }

        @Override
        public boolean remove(Object key, Object value) {
            if (!(key instanceof String)) {
                return false;
            }
            DbObject old = tdo.find(null, (String) key);
            if (old == null || old != value) {
                return false;
            }
            tdo.remove((String) key);
            return true;
        }

        @Override
        public DbObject put(String key, DbObject value) {
            DbObject old = tdo.find(null, key);
            if (value == null) {
                tdo.remove(key);
            } else {
                tdo.add(value);
            }
            return old;
        }

        @Override
        public DbObject putIfAbsent(String key, DbObject value) {
            DbObject old = tdo.find(null, key);
            if (old == null) {
                put(key, value);
            }
            return old;
        }

        @Override
        public DbObject replace(String key, DbObject value) {
            DbObject old = tdo.find(null, key);
            if (old != null) {
                put(key, value);
            }
            return old;
        }

        @Override
        public boolean replace(String key, DbObject oldValue, DbObject newValue) {
            DbObject old = tdo.find(null, key);
            if (old == null || old != oldValue) {
                return false;
            }
            put(key, newValue);
            return true;
        }

        @Override
        public void putAll(Map<? extends String, ? extends DbObject> map) {
            for (Entry<? extends String, ? extends DbObject> e : map.entrySet()) {
                put(e.getKey(), e.getValue());
            }
        }

        @Override
        public void clear() {
            for (String name : new ArrayList<>(tdo.getDbObjects().keySet())) {
                tdo.remove(name);
            }
        }

        @Override
        public int size() {
            return tdo.getDbObjects().size();
        }

        @Override
        public boolean isEmpty() {
            return tdo.getDbObjects().isEmpty();
        }

        @Override
        public Collection<DbObject> values() {
            return new ArrayList<>(tdo.getDbObjects().values());
        }

        @Override
        public Set<String> keySet() {
            return new HashSet<>(tdo.getDbObjects().keySet());
        }

        @Override
        public Set<Entry<String, DbObject>> entrySet() {
            return new HashSet<>(tdo.getDbObjects().entrySet());
        }

        @Override
        public void forEach(java.util.function.BiConsumer<? super String, ? super DbObject> action) {
            for (Entry<String, DbObject> e : entrySet()) {
                action.accept(e.getKey(), e.getValue());
            }
        }

        @Override
        public void replaceAll(
                java.util.function.BiFunction<? super String, ? super DbObject, ? extends DbObject> function) {
            for (Entry<String, DbObject> e : entrySet()) {
                put(e.getKey(), function.apply(e.getKey(), e.getValue()));
            }
        }

        @Override
        public DbObject computeIfAbsent(String key,
                java.util.function.Function<? super String, ? extends DbObject> mappingFunction) {
            DbObject old = tdo.find(null, key);
            if (old != null) {
                return old;
            }
            DbObject value = mappingFunction.apply(key);
            if (value != null) {
                put(key, value);
            }
            return value;
        }

        @Override
        public DbObject computeIfPresent(String key,
                java.util.function.BiFunction<? super String, ? super DbObject, ? extends DbObject> remappingFunction) {
            DbObject old = tdo.find(null, key);
            if (old == null) {
                return null;
            }
            DbObject value = remappingFunction.apply(key, old);
            if (value == null) {
                tdo.remove(key);
            } else {
                put(key, value);
            }
            return value;
        }

        @Override
        public DbObject compute(String key,
                java.util.function.BiFunction<? super String, ? super DbObject, ? extends DbObject> remappingFunction) {
            DbObject old = tdo.find(null, key);
            DbObject value = remappingFunction.apply(key, old);
            if (value == null) {
                if (old != null) {
                    tdo.remove(key);
                }
            } else {
                put(key, value);
            }
            return value;
        }

        @Override
        public DbObject merge(String key, DbObject value,
                java.util.function.BiFunction<? super DbObject, ? super DbObject, ? extends DbObject> remappingFunction) {
            DbObject old = tdo.find(null, key);
            DbObject newValue = old == null ? value
                    : remappingFunction.apply(old, value);
            if (newValue == null) {
                if (old != null) {
                    tdo.remove(key);
                }
            } else {
                put(key, newValue);
            }
            return newValue;
        }

        @Override
        public boolean equals(Object o) {
            if (o == this) {
                return true;
            }
            if (!(o instanceof Map)) {
                return false;
            }
            return entrySet().equals(((Map<?, ?>) o).entrySet());
        }

        @Override
        public int hashCode() {
            return entrySet().hashCode();
        }

        @Override
        public String toString() {
            return entrySet().toString();
        }
    }

    @SuppressWarnings("unchecked")
    protected <T> T find(DbObjectType type, ServerSession session, String name) {
        return (T) dbObjectsArray[type.value].find(session, name);
    }

    @SuppressWarnings("unchecked")
    protected <T> T findForDdl(DbObjectType type, ServerSession session, String name) {
        if (session == null) {
            return find(type, null, name);
        }
        return (T) dbObjectsArray[type.value].findForDdl(session, name);
    }

    /**
     * Get the role if it exists, or null if not.
     *
     * @param roleName the name of the role
     * @return the role or null
     */
    public Role findRole(ServerSession session, String roleName) {
        return find(DbObjectType.ROLE, session, roleName);
    }

    public Role findRoleForDdl(ServerSession session, String roleName) {
        return findForDdl(DbObjectType.ROLE, session, roleName);
    }

    /**
     * Get the schema if it exists, or null if not.
     *
     * @param schemaName the name of the schema
     * @return the schema or null
     */
    public Schema findSchema(ServerSession session, String schemaName) {
        Schema schema = find(DbObjectType.SCHEMA, session, schemaName);
        if (isSystemSchema(schema)) {
            initInfoSchemaMetaTables();
        }
        return schema;
    }

    public Schema findSchemaForDdl(ServerSession session, String schemaName) {
        Schema schema = findForDdl(DbObjectType.SCHEMA, session, schemaName);
        if (isSystemSchema(schema)) {
            initInfoSchemaMetaTables();
        }
        return schema;
    }

    public boolean isSystemSchema(Schema schema) {
        return schema == infoSchema || schema == perfSchema;
    }

    /**
     * Get the user if it exists, or null if not.
     *
     * @param name the name of the user
     * @return the user or null
     */
    public User findUser(ServerSession session, String name) {
        return find(DbObjectType.USER, session, name);
    }

    public User findUserForDdl(ServerSession session, String name) {
        return findForDdl(DbObjectType.USER, session, name);
    }

    /**
     * Get user with the given name. This method throws an exception if the user does not exist.
     *
     * @param name the user name
     * @return the user
     * @throws DbException if the user does not exist
     */
    public User getUser(ServerSession session, String name) {
        User user = findUser(session, name);
        if (user == null) {
            throw DbException.get(ErrorCode.USER_NOT_FOUND_1, name);
        }
        return user;
    }

    public User getUserForDdl(ServerSession session, String name) {
        User user = findUserForDdl(session, name);
        if (user == null) {
            throw DbException.get(ErrorCode.USER_NOT_FOUND_1, name);
        }
        return user;
    }

    public Role getRole(ServerSession session, String name) {
        Role role = findRole(session, name);
        if (role == null) {
            throw DbException.get(ErrorCode.ROLE_NOT_FOUND_1, name);
        }
        return role;
    }

    public Role getRoleForDdl(ServerSession session, String name) {
        Role role = findRoleForDdl(session, name);
        if (role == null) {
            throw DbException.get(ErrorCode.ROLE_NOT_FOUND_1, name);
        }
        return role;
    }

    private void setSessionScheduler(ServerSession session, InternalScheduler scheduler) {
        ConnectionInfo ci = session.getConnectionInfo();
        if (scheduler == null) {
            if (ci != null)
                scheduler = (InternalScheduler) ci.getScheduler();
            if (scheduler == null)
                scheduler = (InternalScheduler) SchedulerThread.currentScheduler();
            if (scheduler == null)
                DbException.throwInternalError();
        }
        session.setScheduler(scheduler);
        if (ci == null || ci.isEmbedded())
            scheduler.addSession(session);
    }

    /**
     * Create a session for the given user.
     *
     * @param user the user
     * @return the session
     * @throws DbException if the database is in exclusive mode
     */
    public ServerSession createSession(User user) {
        return createSession(user, null, null);
    }

    public synchronized ServerSession createSession(User user, ConnectionInfo ci) {
        return createSession(user, ci, null);
    }

    public ServerSession createSession(User user, InternalScheduler scheduler) {
        return createSession(user, null, scheduler);
    }

    // 创建session是低频且不耗时的操作，所以直接用synchronized即可，不必搞成异步增加复杂性
    public synchronized ServerSession createSession(User user, ConnectionInfo ci,
            InternalScheduler scheduler) {
        // systemUser不存在，执行CreateSchema会出错
        if (user == systemUser) {
            for (User u : getAllUsers()) {
                if (u.isAdmin()) {
                    user = u;
                    break;
                }
            }
        }
        ServerSession session = new ServerSession(this, user, ++nextSessionId);
        session.setConnectionInfo(ci);
        userSessions.add(session);
        session.getTrace().setType(TraceModuleType.DATABASE).info("connected session #{0} to {1}",
                session.getId(), name);
        lastSessionRemovedAt = -1;
        setSessionScheduler(session, scheduler);
        return session;
    }

    /**
     * Remove a session. This method is called after the user has disconnected.
     *
     * @param session the session
     */
    public synchronized void removeSession(ServerSession session) {
        if (session != null) {
            userSessions.remove(session);
            if (session != systemSession && session.getTrace().isInfoEnabled()) {
                session.getTrace().setType(TraceModuleType.DATABASE).info("disconnected session #{0}",
                        session.getId());
            }
        }

        // 和 closeIfNeeded() 一样, 只数真正的用户连接: 引擎内部session(表分析、异步索引)
        // 还挂在这个库上时, 最后一个用户连接断开也必须能触发自动关闭, 否则库永远不关
        if (getUserSessionCount() == 0 && session != systemSession) {
            if (closeDelay == 0) {
                close(false);
            } else if (closeDelay < 0) {
                return;
            } else {
                lastSessionRemovedAt = System.currentTimeMillis();
            }
        }
    }

    private synchronized void closeAllSessionsException(ServerSession except) {
        ServerSession[] all = new ServerSession[userSessions.size()];
        userSessions.toArray(all);
        for (ServerSession s : all) {
            if (s != except) {
                try {
                    // must roll back, otherwise the session is removed and
                    // the transaction log that contains its uncommitted operations as well
                    s.rollback();
                } catch (Throwable e) {
                    if (trace != null) {
                        trace.error(e, "rolling back session #{0} before disconnect", s.getId());
                    }
                }
                try {
                    s.close();
                } catch (Throwable e) {
                    if (trace != null) {
                        trace.error(e, "disconnecting session #{0}", s.getId());
                    }
                }
            }
        }
    }

    public synchronized boolean closeIfNeeded() {
        // 只看真正的用户连接: 引擎自己的内部session(表分析、异步索引操作)不算,
        // 否则只要后台干过活, 这个库就再也不会因为"没有用户连接了"而自动关闭,
        // 存储一直开着、文件一直占着(和 close() 当年被内部session挡住是同一类问题)
        if (closeDelay < 0 || getUserSessionCount() > 0)
            return false;
        if (closeDelay == 0 || lastSessionRemovedAt > 0
                && System.currentTimeMillis() - lastSessionRemovedAt > closeDelay) {
            close(false);
            return true;
        }
        return false;
    }

    /**
     * Close the database.
     *
     * @param fromShutdownHook true if this method is called from the shutdown hook
     */
    public synchronized void close(boolean fromShutdownHook) {
        if (state == State.CLOSING || state == State.CLOSED) {
            return;
        }
        if (getUserSessionCount() > 0) {
            if (!fromShutdownHook) {
                return;
            }
            state = State.CLOSING;
            trace.info("closing {0} from shutdown hook", name);
            closeAllSessionsException(null);
        } else {
            state = State.CLOSING;
        }
        flushOrphanMetaRows();
        try {
            if (isInitialized()) {
                gcDetachedSchemas(getTransactionEngine());
            }
        } catch (Throwable ignore) {
            // best effort: detached schema cleanup must not prevent closing
        }
        // 关闭存储引擎前把异步索引操作执行完，否则索引map会丢失还没执行的索引记录。
        // 此时表还没关闭、调度器还在运行；随后的checkpoint会把完整的索引map保存下来。
        flushIndexOperations();
        trace.info("closing {0}", name);
        if (eventListener != null) {
            // allow the event listener to connect to the database
            state = State.OPENED;
            DatabaseEventListener e = eventListener;
            // set it to null, to make sure it's called only once
            eventListener = null;
            e.closingDatabase();
            if (getUserSessionCount() > 0) {
                // if a connection was opened, we can't close the database
                return;
            }
            state = State.CLOSING;
        }
        // 再flush一次并记录结果(可能因超时/未提交事务仍留下pending)，
        // 后面beforeClose的flushIndexOperations会继续返回这个id，避免把redo log截断到pending操作之前
        closingPendingIndexTransactionId = flushIndexOperations();
        for (Table table : getAllTablesAndViews(false)) {
            table.closeIndexOperators();
        }
        closeRemainingInternalSessions();
        // remove all session variables
        if (persistent) {
            if (lobStorage != null) {
                boolean containsLargeObject = false;
                for (Schema schema : getAllSchemas()) {
                    for (Table table : schema.getAllTablesAndViews()) {
                        if (table.containsLargeObject() && !table.getDataHandler().isTableLobStorage()) {
                            containsLargeObject = true;
                            break;
                        }
                    }
                }
                // 避免在没有lob字段时在关闭数据库的最后反而去生成lob相关的文件
                if (containsLargeObject) {
                    try {
                        lobStorage.removeAllForTable(LobStorage.TABLE_ID_SESSION_VARIABLE);
                    } catch (DbException e) {
                        trace.error(e, "close");
                    }
                }
            }
        }
        try {
            if (systemSession != null) {
                for (Table table : getAllTablesAndViews(false)) {
                    if (table.isGlobalTemporary()) {
                        table.removeChildrenAndResources(systemSession, null);
                    } else {
                        if (!fromShutdownHook)
                            table.close(systemSession);
                    }
                }
                for (SchemaObject obj : getAllSchemaObjects(DbObjectType.SEQUENCE)) {
                    Sequence sequence = (Sequence) obj;
                    sequence.close();
                }
                for (SchemaObject obj : getAllSchemaObjects(DbObjectType.TRIGGER)) {
                    TriggerObject trigger = (TriggerObject) obj;
                    try {
                        trigger.close();
                    } catch (SQLException e) {
                        trace.error(e, "close");
                    }
                }
                if (meta != null && !fromShutdownHook)
                    meta.close(systemSession);
                systemSession.commit();
            }
        } catch (DbException e) {
            trace.error(e, "close");
        }
        tempFileDeleter.deleteAll();
        closeSystemSession();
        trace.info("closed");
        traceSystem.close();
        try {
            // 如果是ShutdownHook不需要在关闭数据库时关闭存储，关闭事务引擎时会强制保存所有map
            if (!fromShutdownHook) {
                for (Storage s : getStorages()) {
                    s.close();
                }
            }
        } finally {
            // 必须在storage.close()(触发beforeClose->flushIndexOperations)之后才从LealoneDatabase注销，
            // 否则beforeClose时看不到这个正在关闭数据库的closingPendingIndexTransactionId；
            // shutdown hook路径不关闭storage，事务引擎的最终checkpoint在之后执行，所以数据库要
            // 继续对flushIndexOperations可见直到引擎关闭完成
            if (fromShutdownHook) {
                LealoneDatabase.getInstance().closeDatabaseForShutdown(this);
            } else {
                LealoneDatabase.getInstance().closeDatabase(name);
            }
            state = State.CLOSED;
        }
    }

    // 内部session不阻止数据库关闭，但关闭存储前仍要回滚并关闭它们，
    // 否则它们会继续留在userSessions和调度器里，调度任务可能访问已经关闭的存储。
    private void closeRemainingInternalSessions() {
        ServerSession[] all;
        synchronized (userSessions) {
            all = userSessions.toArray(new ServerSession[userSessions.size()]);
        }
        for (ServerSession s : all) {
            if (s == systemSession || s.getConnectionInfo() != null) {
                continue;
            }
            try {
                s.rollback();
            } catch (Throwable t) {
                if (trace != null) {
                    trace.error(t, "rollback internal session #{0}", s.getId());
                }
            }
            try {
                s.close();
            } catch (Throwable t) {
                if (trace != null) {
                    trace.error(t, "close internal session #{0}", s.getId());
                }
            }
        }
    }

    // 只有从连接创建出来的session才算用户连接, 这种session会带上ConnectionInfo。
    // 引擎内部任务(后台分析表、异步构建索引等)创建的session没有连接信息, 不算用户连接,
    // 否则Database.close会因为"还有session"而静默返回: 关闭时的刷脏页和写redo都不会执行,
    // 调用方以为数据库已经干净关闭, 重启后却丢掉最后提交的更新。
    private int getUserSessionCount() {
        int count = 0;
        synchronized (userSessions) {
            for (ServerSession s : userSessions) {
                if (s.getConnectionInfo() != null)
                    count++;
            }
        }
        return count;
    }

    private synchronized void closeSystemSession() {
        if (systemSession != null) {
            try {
                systemSession.close();
            } catch (DbException e) {
                trace.error(e, "close system session");
            }
            systemSession = null;
        }
    }

    /**
     * Immediately close the database.
     */
    public synchronized void shutdownImmediately() {
        try {
            userSessions.clear();
            LealoneDatabase.getInstance().closeDatabase(name);
            for (Storage s : getStorages()) {
                s.closeImmediately();
            }
            if (traceSystem != null) {
                traceSystem.close();
            }
        } catch (DbException e) {
            DbException.traceThrowable(e);
        } finally {
            state = State.POWER_OFF;
        }
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public ArrayList<Comment> getAllComments() {
        HashMap<String, Comment> map = getDbObjects(DbObjectType.COMMENT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Comment> getAllComments(ServerSession session) {
        if (session == null) {
            return getAllComments();
        }
        HashMap<String, Comment> map = getDbObjects(session, DbObjectType.COMMENT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Comment> getAllCommentsForDdl(ServerSession session) {
        HashMap<String, Comment> map = getDbObjectsForDdl(session, DbObjectType.COMMENT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Right> getAllRights() {
        HashMap<String, Right> map = getDbObjects(DbObjectType.RIGHT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Right> getAllRights(ServerSession session) {
        if (session == null) {
            return getAllRights();
        }
        HashMap<String, Right> map = getDbObjects(session, DbObjectType.RIGHT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Right> getAllRightsForDdl(ServerSession session) {
        HashMap<String, Right> map = getDbObjectsForDdl(session, DbObjectType.RIGHT);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Role> getAllRoles() {
        HashMap<String, Role> map = getDbObjects(DbObjectType.ROLE);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Role> getAllRoles(ServerSession session) {
        if (session == null) {
            return getAllRoles();
        }
        HashMap<String, Role> map = getDbObjects(session, DbObjectType.ROLE);
        return new ArrayList<>(map.values());
    }

    public ArrayList<Role> getAllRolesForDdl(ServerSession session) {
        HashMap<String, Role> map = getDbObjectsForDdl(session, DbObjectType.ROLE);
        return new ArrayList<>(map.values());
    }

    /**
     * Get all schema objects.
     *
     * @return all objects of all types
     */
    public ArrayList<SchemaObject> getAllSchemaObjects() {
        initInfoSchemaMetaTables();
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemas()) {
            list.addAll(schema.getAll());
        }
        return list;
    }

    public ArrayList<SchemaObject> getAllSchemaObjects(ServerSession session) {
        if (session == null) {
            return getAllSchemaObjects();
        }
        initInfoSchemaMetaTables();
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemas(session)) {
            list.addAll(schema.getAll(session));
        }
        return list;
    }

    public ArrayList<SchemaObject> getAllSchemaObjectsForDdl(ServerSession session) {
        if (session == null) {
            return getAllSchemaObjects();
        }
        initInfoSchemaMetaTables();
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemasForDdl(session)) {
            list.addAll(schema.getAllForDdl(session));
        }
        return list;
    }

    /**
     * Get all schema objects of the given type.
     *
     * @param type the object type
     * @return all objects of that type
     */
    public ArrayList<SchemaObject> getAllSchemaObjects(DbObjectType type) {
        if (type == DbObjectType.TABLE_OR_VIEW) {
            initInfoSchemaMetaTables();
        }
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemas()) {
            list.addAll(schema.getAll(type));
        }
        return list;
    }

    public ArrayList<SchemaObject> getAllSchemaObjects(ServerSession session, DbObjectType type) {
        if (session == null) {
            return getAllSchemaObjects(type);
        }
        if (type == DbObjectType.TABLE_OR_VIEW) {
            initInfoSchemaMetaTables();
        }
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemas(session)) {
            list.addAll(schema.getAll(session, type));
        }
        return list;
    }

    public ArrayList<SchemaObject> getAllSchemaObjectsForDdl(ServerSession session,
            DbObjectType type) {
        if (session == null) {
            return getAllSchemaObjects(type);
        }
        if (type == DbObjectType.TABLE_OR_VIEW) {
            initInfoSchemaMetaTables();
        }
        ArrayList<SchemaObject> list = new ArrayList<>();
        for (Schema schema : getAllSchemasForDdl(session)) {
            list.addAll(schema.getAllForDdl(session, type));
        }
        return list;
    }

    /**
     * Get all tables and views.
     *
     * @param includeMeta whether to force including the meta data tables (if
     *            true, metadata tables are always included; if false, metadata
     *            tables are only included if they are already initialized)
     * @return all objects of that type
     */
    public ArrayList<Table> getAllTablesAndViews(boolean includeMeta) {
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        ArrayList<Table> list = new ArrayList<>();
        for (Schema schema : getAllSchemas(includeMeta)) {
            list.addAll(schema.getAllTablesAndViews());
        }
        return list;
    }

    public ArrayList<Table> getAllTablesAndViews(ServerSession session, boolean includeMeta) {
        if (session == null) {
            return getAllTablesAndViews(includeMeta);
        }
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        ArrayList<Table> list = new ArrayList<>();
        for (Schema schema : getAllSchemas(session, includeMeta)) {
            list.addAll(schema.getAllTablesAndViews(session));
        }
        return list;
    }

    public ArrayList<Table> getAllTablesAndViewsForDdl(ServerSession session, boolean includeMeta) {
        if (session == null) {
            return getAllTablesAndViews(includeMeta);
        }
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        ArrayList<Table> list = new ArrayList<>();
        for (Schema schema : getAllSchemasForDdl(session, includeMeta)) {
            list.addAll(schema.getAllTablesAndViewsForDdl(session));
        }
        return list;
    }

    public ArrayList<Schema> getAllSchemas() {
        return getAllSchemas(true);
    }

    public ArrayList<Schema> getAllSchemas(ServerSession session) {
        if (session == null) {
            return getAllSchemas();
        }
        return getAllSchemas(session, true);
    }

    public ArrayList<Schema> getAllSchemasForDdl(ServerSession session) {
        return getAllSchemasForDdl(session, true);
    }

    private ArrayList<Schema> getAllSchemasForDdl(ServerSession session, boolean includeMeta) {
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        HashMap<String, Schema> map = getDbObjectsForDdl(session, DbObjectType.SCHEMA);
        return new ArrayList<>(map.values());
    }

    private ArrayList<Schema> getAllSchemas(ServerSession session, boolean includeMeta) {
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        HashMap<String, Schema> map = getDbObjects(session, DbObjectType.SCHEMA);
        return new ArrayList<>(map.values());
    }

    private ArrayList<Schema> getAllSchemas(boolean includeMeta) {
        if (includeMeta) {
            initInfoSchemaMetaTables();
        }
        HashMap<String, Schema> map = getDbObjects(DbObjectType.SCHEMA);
        return new ArrayList<>(map.values());
    }

    public ArrayList<User> getAllUsers() {
        HashMap<String, User> map = getDbObjects(DbObjectType.USER);
        return new ArrayList<>(map.values());
    }

    public ArrayList<User> getAllUsers(ServerSession session) {
        if (session == null) {
            return getAllUsers();
        }
        HashMap<String, User> map = getDbObjects(session, DbObjectType.USER);
        return new ArrayList<>(map.values());
    }

    public ArrayList<User> getAllUsersForDdl(ServerSession session) {
        HashMap<String, User> map = getDbObjectsForDdl(session, DbObjectType.USER);
        return new ArrayList<>(map.values());
    }

    public CompareMode getCompareMode() {
        return compareMode;
    }

    /**
     * Get all sessions that are currently connected to the database.
     *
     * @param includingSystemSession if the system session should also be included
     * @return the list of sessions
     */
    public ServerSession[] getSessions(boolean includingSystemSession) {
        ArrayList<ServerSession> list;
        // need to synchronized on userSession, otherwise the list
        // may contain null elements
        synchronized (userSessions) {
            list = new ArrayList<>(userSessions);
        }
        // copy, to ensure the reference is stable
        ServerSession sys = systemSession;
        if (includingSystemSession && sys != null) {
            list.add(sys);
        }
        ServerSession[] array = new ServerSession[list.size()];
        list.toArray(array);
        return array;
    }

    /**
     * Get the schema. If the schema does not exist, an exception is thrown.
     *
     * @param schemaName the name of the schema
     * @return the schema
     * @throws DbException no schema with that name exists
     */
    public Schema getSchema(ServerSession session, String schemaName) {
        Schema schema = findSchema(session, schemaName);
        if (schema == null) {
            throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
        }
        return schema;
    }

    public Schema getSchemaForDdl(ServerSession session, String schemaName) {
        Schema schema = findSchemaForDdl(session, schemaName);
        if (schema == null) {
            throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
        }
        return schema;
    }

    /**
     * Get the first table that depends on this object.
     *
     * @param obj the object to find
     * @param except the table to exclude (or null)
     * @return the first dependent table, or null
     */
    public Table getDependentTable(SchemaObject obj, Table except) {
        return getDependentTable(null, obj, except);
    }

    /**
     * DDL dependency check using latest committed + own transaction changes
     * (never an RR read snapshot, so concurrently committed objects are seen).
     */
    public Table getDependentTable(ServerSession session, SchemaObject obj, Table except) {
        switch (obj.getType()) {
        case COMMENT:
        case CONSTRAINT:
        case INDEX:
        case RIGHT:
        case TRIGGER:
        case USER:
            return null;
        default:
        }
        Sequence targetSequence = obj instanceof Sequence ? (Sequence) obj : null;
        HashSet<DbObject> set = new HashSet<>();
        ArrayList<Table> tables = session == null ? getAllTablesAndViews(false)
                : getAllTablesAndViewsForDdl(session, false);
        for (Table t : tables) {
            if (except == t) {
                continue;
            }
            set.clear();
            t.addDependencies(set);
            if (set.contains(obj)) {
                return t;
            }
            if (targetSequence != null) {
                for (DbObject dep : set) {
                    if (dep instanceof Sequence
                            && isSameSequenceAlias((Sequence) dep, targetSequence)) {
                        return t;
                    }
                }
            }
        }
        return null;
    }

    // ALTER SEQUENCE提交/未提交时旧Sequence引用和live对象共享同一逻辑序列，
    // 依赖检查必须把replacement链上的对象(以及同schema同名sequence)视为同一个对象，
    // 否则旧引用会绕过DROP SEQUENCE的保护或导致共享序列被误删。
    private static boolean isSameSequenceAlias(Sequence a, Sequence b) {
        if (a == b) {
            return true;
        }
        Sequence liveA = a.getLiveAlias();
        Sequence liveB = b.getLiveAlias();
        if (liveA == liveB) {
            return true;
        }
        // live alias已经失效时(比如旧alias指向已DROP的序列，而另一方是同名新建的
        // 序列)，不能用旧alias残留的name判同，否则会误保护DROP或误判共享。
        // 只有两个live对象都有效(例如同一事务内尚未提交ALTER的副本与旧对象)时
        // 才允许按schema+name回退比较。
        if (liveA.isInvalid() || liveB.isInvalid()) {
            return false;
        }
        String nameA = liveA.getName();
        String nameB = liveB.getName();
        return nameA != null && nameB != null && nameA.equals(nameB)
                && a.getSchema() == b.getSchema();
    }

    /**
     * Start collecting statistics.
     */
    public void statisticsStart() {
    }

    public HashMap<String, Integer> statisticsEnd() {
        return null;
    }

    public TraceSystem getTraceSystem() {
        return traceSystem;
    }

    public int getCacheSize() {
        return dbSettings.cacheSize;
    }

    public int getPageSize() {
        return dbSettings.pageSize;
    }

    public byte[] getFileEncryptionKey() {
        return dbSettings.fileEncryptionKey;
    }

    public Role getPublicRole() {
        return publicRole;
    }

    public void setCompareMode(CompareMode compareMode) {
        this.compareMode = compareMode;
    }

    public DatabaseEventListener getEventListener() {
        return eventListener;
    }

    public void setEventListenerClass(String className) {
        if (className == null || className.length() == 0) {
            eventListener = null;
        } else {
            try {
                eventListener = Utils.newInstance(className);
                eventListener.init(name);
            } catch (Throwable e) {
                throw DbException.get(ErrorCode.ERROR_SETTING_DATABASE_EVENT_LISTENER_2, e, className,
                        e.toString());
            }
        }
    }

    /**
     * Set the progress of a long running operation.
     * This method calls the {@link DatabaseEventListener} if one is registered.
     *
     * @param state the {@link DatabaseEventListener} state
     * @param name the object name
     * @param x the current position
     * @param max the highest value
     */
    public void setProgress(int state, String name, int x, int max) {
        if (eventListener != null) {
            try {
                eventListener.setProgress(state, name, x, max);
            } catch (Exception e2) {
                // ignore this (user made) exception
            }
        }
    }

    /**
     * This method is called after an exception occurred, to inform the database
     * event listener (if one is set).
     *
     * @param e the exception
     * @param sql the SQL statement
     */
    public void exceptionThrown(SQLException e, String sql) {
        if (eventListener != null) {
            try {
                eventListener.exceptionThrown(e, sql);
            } catch (Exception e2) {
                // ignore this (user made) exception
            }
        }
    }

    public int getAllowLiterals() {
        if (isStarting()) {
            return Constants.ALLOW_LITERALS_ALL;
        }
        return dbSettings.allowLiterals;
    }

    public int getMaxMemoryRows() {
        return dbSettings.maxMemoryRows;
    }

    public int getMaxMemoryUndo() {
        return dbSettings.maxMemoryUndo;
    }

    public int getMaxOperationMemory() {
        return dbSettings.maxOperationMemory;
    }

    public synchronized void setCloseDelay(int value) {
        this.closeDelay = value;
    }

    public ServerSession getSystemSession() {
        return systemSession;
    }

    public boolean getIgnoreCase() {
        if (isStarting()) {
            // tables created at startup must not be converted to ignorecase
            return false;
        }
        return dbSettings.ignoreCase;
    }

    public boolean getOptimizeReuseResults() {
        return dbSettings.optimizeReuseResults;
    }

    public boolean getReferentialIntegrity() {
        return dbSettings.referentialIntegrity;
    }

    public synchronized int getSessionCount() {
        return userSessions.size();
    }

    public void setQueryStatistics(boolean b) {
        synchronized (this) {
            if (!b) {
                queryStatisticsData = null;
            }
        }
    }

    public boolean getQueryStatistics() {
        return dbSettings.queryStatistics;
    }

    public void setQueryStatisticsMaxEntries(int n) {
        if (queryStatisticsData != null) {
            synchronized (this) {
                if (queryStatisticsData != null) {
                    queryStatisticsData.setMaxQueryEntries(n);
                }
            }
        }
    }

    public QueryStatisticsData getQueryStatisticsData() {
        if (!dbSettings.queryStatistics) {
            return null;
        }
        if (queryStatisticsData == null) {
            synchronized (this) {
                if (queryStatisticsData == null) {
                    queryStatisticsData = new QueryStatisticsData(dbSettings.queryStatisticsMaxEntries);
                }
            }
        }
        return queryStatisticsData;
    }

    /**
     * Check if the database is currently opening. This is true until all stored
     * SQL statements have been executed.
     *
     * @return true if the database is still starting
     */
    public boolean isStarting() {
        return state == State.STARTING;
    }

    private boolean isMetaReady() {
        return state != State.CONSTRUCTOR_CALLED && state != State.STARTING;
    }

    /**
     * Check if the database is in the process of closing.
     *
     * @return true if the database is closing
     */
    public boolean isClosing() {
        return state == State.CLOSING;
    }

    public boolean isOpened() {
        return state == State.OPENED;
    }

    /**
     * Check if multi version concurrency is enabled for this database.
     *
     * @return true if it is enabled
     */
    public boolean isMultiVersion() {
        return transactionEngine.supportsMVCC();
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public Mode getMode() {
        return mode;
    }

    /**
     * Get the first user defined table.
     *
     * @return the table or null if no table is defined
     */
    public Table getFirstUserTable() {
        for (Table table : getAllTablesAndViews(false)) {
            if (TableAlterHistory.getName().equalsIgnoreCase(table.getName())
                    || ExternalService.getName().equalsIgnoreCase(table.getName()))
                continue;
            if (table.getCreateSQL() != null) {
                if (table.isHidden()) {
                    // LOB tables
                    continue;
                }
                return table;
            }
        }
        return null;
    }

    /**
     * Flush all changes and open a new transaction log.
     */
    public void checkpoint() {
        checkpoint(false);
    }

    public void checkpoint(boolean sync) {
        if (persistent) {
            transactionEngine.checkpoint(sync);
        }
        getTempFileDeleter().deleteUnused();
    }

    /**
     * 把表中还没有执行的异步索引操作尽量执行完。
     * 执行checkpoint或关闭数据库前需要先调用它，否则索引map会保存成不完整的状态。
     *
     * @return 还没执行完的索引操作所属事务的最小事务id，没有就返回Long.MAX_VALUE
     */
    public long flushIndexOperations() {
        long minTid = Long.MAX_VALUE;
        for (Table table : getAllTablesAndViews(false)) {
            long tid = table.flushIndexOperations();
            if (tid < minTid)
                minTid = tid;
        }
        if (closingPendingIndexTransactionId < minTid)
            minTid = closingPendingIndexTransactionId;
        return minTid;
    }

    /**
     * Switch the database to read-only mode.
     *
     * @param readOnly the new value
     */
    public void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public SourceCompiler getCompiler() {
        if (compiler == null) {
            compiler = new SourceCompiler();
        }
        return compiler;
    }

    public int getDefaultTableType() {
        return dbSettings.defaultTableType;
    }

    /**
     * Create a new hash map. Depending on the configuration, the key is case
     * sensitive or case insensitive.
     *
     * @param <V> the value type
     * @return the hash map
     */
    public <V> HashMap<String, V> newStringMap() {
        return dbSettings.databaseToUpper ? new HashMap<String, V>() : new CaseInsensitiveMap<V>();
    }

    /**
     * Compare two identifiers (table names, column names,...) and verify they
     * are equal. Case sensitivity depends on the configuration.
     *
     * @param a the first identifier
     * @param b the second identifier
     * @return true if they match
     */
    public boolean equalsIdentifiers(String a, String b) {
        if (a == b || a.equals(b)) {
            return true;
        }
        if (!dbSettings.databaseToUpper && a.equalsIgnoreCase(b)) {
            return true;
        }
        return false;
    }

    public void backupTo(String fileName, Long lastDate) {
        if (lastDate != null) {
            // 按文件mtime过滤会漏数据和漏删除清单，不能再静默产出错误备份包
            throw DbException.getUnsupportedException(
                    "LAST DATE is not supported, please use: BACKUP TO '<file>' INCREMENTAL FROM '<base backup>'");
        }
        backupTo(fileName, (String) null);
    }

    public void backupTo(String fileName, String baseBackupFile) {
        checkpoint(true); // 备份要等脏页写完，否则备份出来的文件可能不是一致快照
        String baseDir = getStoragePath().replace('\\', '/');
        baseDir = baseDir.substring(0, baseDir.lastIndexOf('/'));
        BackupManifest baseManifest = null;
        byte[] baseManifestBytes = null;
        if (baseBackupFile != null) {
            try {
                File baseFile = new File(baseBackupFile);
                baseManifest = BackupManifest.read(baseFile);
                if (baseManifest.isIncremental()) {
                    throw DbException.getUnsupportedException(
                            "incremental backup cannot be based on an incremental backup: " + baseBackupFile);
                }
                baseManifestBytes = BackupManifest.readManifestBytes(baseFile);
            } catch (IOException e) {
                throw DbException.convertIOException(e, baseBackupFile);
            }
        }
        String finalName = fileName.toLowerCase().endsWith(".zip") ? fileName : fileName + ".zip";
        File finalFile = new File(finalName);
        File tempFile = null;
        try {
            File parent = finalFile.getAbsoluteFile().getParentFile();
            String prefix = finalFile.getName() + ".";
            if (prefix.length() < 3) {
                prefix = "backup.";
            }
            tempFile = File.createTempFile(prefix, ".tmp.zip", parent);
            try (ZipOutputStream out = StorageBase.createZipOutputStream(tempFile.getPath())) {
                BackupContext ctx = new BackupContext(out, baseManifest, baseManifestBytes);
                // 如果有database lob storage，这一步也把它备份了
                for (Storage s : getStorages()) {
                    s.backupTo(baseDir, ctx);
                }
                // 备份table lob storage
                for (DataHandler dh : dataHandlers.values()) {
                    dh.getLobStorage().backupTo(baseDir, ctx);
                }
                ctx.finish();
            }
            try {
                Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile = null;
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        } finally {
            if (tempFile != null) {
                tempFile.delete();
            }
        }
    }

    public Storage getMetaStorage() {
        return storages.get(metaStorageEngineName);
    }

    public List<Storage> getStorages() {
        return new ArrayList<>(storages.values());
    }

    public Storage getStorage(String storageName) {
        return storages.get(storageName);
    }

    public synchronized Storage getStorage(StorageEngine storageEngine) {
        Storage storage = storages.get(storageEngine.getName());
        if (storage != null)
            return storage;
        String storagePath = persistent ? getStoragePath() : null;
        storage = getStorageBuilder(storageEngine, storagePath).openStorage();
        storages.put(storageEngine.getName(), storage);
        if (persistent && lobStorage == null) {
            setLobStorage(storageEngine.getLobStorage(this, storage));
            if (lobStorage instanceof GcTask)
                transactionEngine.addGcTask((GcTask) lobStorage);
        }
        return storage;
    }

    public String getStoragePath() {
        if (storagePath != null)
            return storagePath;
        String baseDir = SysProperties.getBaseDir();
        baseDir = FileUtils.getDirWithSeparator(baseDir);

        String path;
        if (baseDir == null)
            path = "." + File.separator;
        else
            path = baseDir;

        path = path + "db" + Constants.NAME_SEPARATOR + id;
        try {
            path = new File(path).getCanonicalPath();
        } catch (IOException e) {
            throw DbException.convert(e);
        }
        return path;
    }

    public StorageBuilder getStorageBuilder(StorageEngine storageEngine, String storagePath) {
        StorageBuilder storageBuilder = storageEngine.getStorageBuilder();
        if (!persistent) {
            storageBuilder.inMemory();
        } else {
            // 数据库的默认参数被修改过就优先用数据库的，如果存储引擎没有设置也用数据库的默认值
            if (getPageSize() != Constants.DEFAULT_PAGE_SIZE
                    || !storageBuilder.containsKey(DbSetting.PAGE_SIZE)) {
                storageBuilder.pageSize(getPageSize());
            }
            if (getCacheSize() != Constants.DEFAULT_CACHE_SIZE
                    || !storageBuilder.containsKey(DbSetting.CACHE_SIZE)) {
                storageBuilder.cacheSize(getCacheSize());
            }
            storageBuilder.storagePath(storagePath);
            if (isReadOnly()) {
                storageBuilder.readOnly();
            }
            byte[] key = getFileEncryptionKey();
            if (key != null) {
                char[] password = new char[key.length / 2];
                for (int i = 0; i < password.length; i++) {
                    password[i] = (char) (((key[i + i] & 255) << 16) | ((key[i + i + 1]) & 255));
                }
                storageBuilder.encryptionKey(password);
            }
            if (getSettings().compressData) {
                storageBuilder.compress();
                // use a larger page split size to improve the compression ratio
                int pageSize = getPageSize();
                int compressPageSize = 64 * 1024;
                if (pageSize > compressPageSize)
                    compressPageSize = pageSize;
                storageBuilder.pageSize(compressPageSize);
            }
        }
        return storageBuilder;
    }

    @Override
    public String getSQL() {
        return quoteIdentifier(name);
    }

    private static String getCreateSQL(String quotedDbName, Map<String, String> parameters,
            RunMode runMode, boolean ifNotExists) {
        StatementBuilder sql = new StatementBuilder("CREATE DATABASE ");
        if (ifNotExists)
            sql.append("IF NOT EXISTS ");
        sql.append(quotedDbName);
        if (runMode != null) {
            sql.append(" RUN MODE ").append(runMode.toString());
        }
        if (parameters != null && !parameters.isEmpty()) {
            sql.append(" PARAMETERS");
            appendMap(sql, parameters);
        }
        return sql.toString();
    }

    public static void appendMap(StatementBuilder sql, Map<String, String> map) {
        appendMap(sql, map, true);
    }

    public static void appendMap(StatementBuilder sql, Map<String, String> map, boolean singleQuote) {
        sql.resetCount();
        sql.append("(");
        for (Entry<String, String> e : map.entrySet()) {
            if (e.getValue() == null)
                continue;
            sql.appendExceptFirst(",");
            sql.append(e.getKey()).append('=');
            if (singleQuote)
                sql.append("'").append(e.getValue()).append("'");
            else
                sql.append("\"").append(e.getValue()).append("\"");
        }
        sql.append(')');
    }

    public String getTargetNodes() {
        return NetNode.getLocalTcpNode().getHostAndPort();
    }

    public void createRootUserIfNotExists() {
        // 如果已经存在一个Admin权限的用户，那就不再创建root用户了
        // 最常见的是对默认的root用户重命名后会出现这种情况
        for (User user : getAllUsers()) {
            if (user.isAdmin())
                return;
        }
        // 新建session，避免使用system session
        try (ServerSession session = createSession(systemUser)) {
            // executeUpdate()会自动提交，所以不需要再调用一次commit
            session.executeUpdateLocal("CREATE USER IF NOT EXISTS root PASSWORD '' ADMIN");
        }
    }

    synchronized User createAdminUser(String userName, byte[] userPasswordHash) {
        // 新建session，避免使用system session
        try (ServerSession session = createSession(systemUser)) {
            DbObjectLock lock = tryExclusiveAuthLock(session);
            User user = new User(this, allocateObjectId(), userName, false);
            user.setAdmin(true);
            user.setUserPasswordHash(userPasswordHash);
            addDatabaseObject(session, user, lock);
            session.commit();
            return user;
        }
    }

    public User getSystemUser() {
        return systemUser;
    }

    public synchronized void drop() {
        state = State.CLOSED;
        LealoneDatabase.getInstance().removeClosedDatabase(getName());
        if (lobStorage instanceof GcTask) {
            getTransactionEngine().removeGcTask((GcTask) lobStorage);
        }
        for (Storage storage : getStorages()) {
            storage.drop();
        }
    }

    public void setLastConnectionInfo(ConnectionInfo ci) {
        lastConnectionInfo = ci;
    }

    public ExternalService getExternalService() {
        return externalService;
    }

    public TableAlterHistory getTableAlterHistory() {
        return tableAlterHistory;
    }

    public DataHandler getDataHandler(int tableId) {
        DataHandler dh = dataHandlers.get(tableId);
        return dh == null ? this : dh;
    }

    public void addDataHandler(int tableId, DataHandler dataHandler) {
        dataHandlers.put(tableId, dataHandler);
    }

    public void removeDataHandler(int tableId) {
        dataHandlers.remove(tableId);
    }

    public long getDiskSpaceUsed() {
        long sum = 0;
        for (Storage s : getStorages()) {
            sum += s.getDiskSpaceUsed();
        }
        return sum;
    }

    public TransactionalDbObjects[] getTransactionalDbObjectsArray() {
        return dbObjectsArray;
    }

    public void markClosed() {
        setCloseDelay(0);
        for (ServerSession s : getSessions(false)) {
            // 先标记为关闭状态，然后由调度器优雅关闭
            s.markClosed();
            // 及时唤醒调度器
            s.getScheduler().wakeUp();
        }
    }

    public PluginObject findPluginObject(ServerSession session, String name) {
        return find(DbObjectType.PLUGIN, session, name);
    }

    public ArrayList<PluginObject> getAllPluginObjects() {
        HashMap<String, PluginObject> map = getDbObjects(DbObjectType.PLUGIN);
        return new ArrayList<>(map.values());
    }

    public ArrayList<PluginObject> getAllPluginObjects(ServerSession session) {
        if (session == null) {
            return getAllPluginObjects();
        }
        HashMap<String, PluginObject> map = getDbObjects(session, DbObjectType.PLUGIN);
        return new ArrayList<>(map.values());
    }

    private long lastGcMetaId;

    public long getLastGcMetaId() {
        return lastGcMetaId;
    }

    public void setLastGcMetaId(long lastGcMetaId) {
        this.lastGcMetaId = lastGcMetaId;
    }

    private void resetLLMParameters() {
        String llmParametersStr = this.parameters.get(DbSetting.LLM.name());
        if (llmParametersStr != null) {
            systemSession.createNestedSession()
                    .executeUpdateLocal("set llm " + llmParametersStr.replace('"', '\''));
        }
    }

    private CaseInsensitiveMap<String> llmParameters;

    public CaseInsensitiveMap<String> getLLMParameters() {
        return llmParameters;
    }

    public void setLLMParameters(CaseInsensitiveMap<String> llmParameters) {
        this.llmParameters = llmParameters;
    }

    private boolean useLealoneDatabaseLLM() {
        return llmParameters == null && this != LealoneDatabase.getInstance();
    }

    public boolean isAgentEnabled() {
        if (useLealoneDatabaseLLM())
            return LealoneDatabase.getInstance().isAgentEnabled();
        return llmParameters != null && llmParameters.containsKey("PROVIDER");
    }

    public boolean isPromptMode() {
        if (useLealoneDatabaseLLM())
            return LealoneDatabase.getInstance().isPromptMode();
        return MapUtils.getBoolean(llmParameters, "PROMPT_MODE", false);
    }

    public CodeAgent getCodeAgent() {
        if (useLealoneDatabaseLLM())
            return LealoneDatabase.getInstance().getCodeAgent();
        return CodeAgent.getCodeAgent(llmParameters);
    }

    public CodeAgent getCodeAgent(ServerSession session) {
        if (useLealoneDatabaseLLM())
            return LealoneDatabase.getInstance().getCodeAgent(session);
        return CodeAgent.getCodeAgent(llmParameters);
    }
}
