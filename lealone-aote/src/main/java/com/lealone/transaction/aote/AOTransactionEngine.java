/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.db.api.ErrorCode;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.ShutdownHookUtils;
import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.db.plugin.PluginManager;
import com.lealone.db.scheduler.EmbeddedScheduler;
import com.lealone.db.scheduler.InternalScheduler;
import com.lealone.db.scheduler.SchedulerFactory;
import com.lealone.db.scheduler.SchedulerFactoryBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.storage.Storage;
import com.lealone.storage.StorageEventListener;
import com.lealone.storage.StorageMap;
import com.lealone.transaction.TransactionEngine;
import com.lealone.transaction.TransactionEngineBase;
import com.lealone.transaction.aote.log.LogSyncService;
import com.lealone.transaction.aote.log.RedoLog;
import com.lealone.transaction.aote.tm.TransactionManager;

//Async adaptive Optimization Transaction Engine
public class AOTransactionEngine extends TransactionEngineBase implements StorageEventListener {

    private static final String NAME = "AOTE";
    private static final AtomicInteger logSyncServiceIndex = new AtomicInteger(0);
    private static final Logger logger = LoggerFactory.getLogger(AOTransactionEngine.class);

    private final AtomicLong lastTransactionId = new AtomicLong();
    // 进程级全局水位：多个AOTE引擎/重启场景在同一JVM内共享，保证即使新引擎
    // 在openMap/恢复水位之前就调用beginTransaction，也不会复用旧run已经用过的txId。
    private static final AtomicLong GLOBAL_TRANSACTION_ID_WATERMARK = new AtomicLong();
    // 串行化水位恢复与txId分配的最终确认，避免restore与nextTransactionId交错时
    // 返回已经低于恢复水位的候选tid
    private final Object transactionIdLock = new Object();
    // restore设置过的单调水位；候选tid必须严格大于二者
    private volatile long restoredTransactionWatermark;
    private volatile long restoredEpochWatermark;
    // 已向引擎注册的storage根目录(可能位于base_dir之外)，用于启动/首次分配前扫描水位
    private final LinkedHashMap<String, Boolean> storagePaths = new LinkedHashMap<>(16, 0.75f,
            true);
    private final Map<String, Integer> storagePathRefCounts = new HashMap<>();
    private final Map<StorageMap<?, ?>, Boolean> registeredStorageMaps = new IdentityHashMap<>();
    private final Object storagePathLock = new Object();
    private static final int MAX_STORAGE_PATHS = 256;
    private String baseDirCanonical;
    // 每次引擎运行分配一个不同的redo epoch，追加到redo记录/abort marker中。
    // 重启恢复时按(epoch, transactionId)跳过失败事务，避免txId重启复用后
    // 旧abort marker错误跳过新run中合法提交的redo记录。
    private static final AtomicLong REDO_EPOCH_GENERATOR = new AtomicLong(
            System.currentTimeMillis());
    private final AtomicLong redoEpoch = new AtomicLong(
            REDO_EPOCH_GENERATOR.updateAndGet(v -> Math.max(v + 1, System.currentTimeMillis())));

    // repeatable read 事务数
    private final AtomicInteger rrtCount = new AtomicInteger();

    private TransactionManager[] transactionManagers;

    private LogSyncService logSyncService; // 实际上就是logSyncServices[0]
    private LogSyncService[] logSyncServices;
    private SchedulerFactory schedulerFactory;

    public AOTransactionEngine() {
        super(NAME);
    }

    public LogSyncService getLogSyncService() {
        return logSyncService;
    }

    public LogSyncService[] getLogSyncServices() {
        return logSyncServices;
    }

    private int nextLogSyncServiceIndex() {
        return SchedulerFactoryBase.getAndIncrementIndex(logSyncServiceIndex) % logSyncServices.length;
    }

    @Override
    public void addGcTask(GcTask gcTask) {
        logSyncServices[nextLogSyncServiceIndex()].getCheckpointService().addGcTask(gcTask);
    }

    @Override
    public void removeGcTask(GcTask gcTask) {
        for (int i = 0; i < logSyncServices.length; i++) {
            logSyncServices[i].getCheckpointService().removeGcTask(gcTask);
        }
    }

    public void decrementRrtCount() {
        rrtCount.decrementAndGet();
    }

    @Override
    public boolean containsRepeatableReadTransactions() {
        return rrtCount.get() > 0;
    }

    public long getMaxRepeatableReadTransactionId() {
        long maxTid = -1;
        for (AOTransaction t : currentTransactions()) {
            if (t.isRepeatableRead() && t.getTransactionId() > maxTid)
                maxTid = t.getTransactionId();
        }
        return maxTid;
    }

    @Override
    public List<AOTransaction> currentTransactions() {
        // 还没有初始化时直接返回emptyList
        if (transactionManagers == null)
            return Collections.emptyList();
        int length = transactionManagers.length;
        int count = 0;
        for (int i = 0; i < length; i++) {
            count += transactionManagers[i].currentTransactionCount();
        }
        if (count == 0)
            return Collections.emptyList();
        ArrayList<AOTransaction> list = new ArrayList<>(count);
        for (int i = 0; i < length; i++) {
            transactionManagers[i].currentTransactions(list);
        }
        return list;
    }

    ///////////////////// 实现StorageEventListener接口 /////////////////////

    @Override
    public synchronized void beforeClose(Storage storage) {
        // 事务引擎已经关闭了，此时忽略存储引擎的事件响应
        if (logSyncService == null)
            return;
        // 这里不能再发起异步checkpoint: StorageBase.close() 在beforeClose之后紧接着就会
        // 同步保存这个storage的所有map, 异步任务反而会和下面"注销map"竞争 ——
        // 等它真的跑起来时map已经从检查点服务里摘掉了, 或者storage已经关闭,
        // 保存只会失败(日志里出现过 "Failed to execute save: Directory does not exist")。
        // 需要落盘的数据由紧接着的 save() 负责。
        // StorageBase.close()走的是map.save()而不是CheckpointService，不会设置map的lastTransactionId；
        // 这里先把还没执行的异步索引操作flush掉，再把redo log里最新的lastTransactionId设置到map上，
        // 避免关闭时写出的chunk header把lastTransactionId写成-1。
        long pendingTransactionId = Long.MAX_VALUE;
        boolean beforeCheckpointFailed = false;
        try {
            pendingTransactionId = runBeforeCheckpointHandler();
        } catch (Throwable t) {
            beforeCheckpointFailed = true;
            logger.warn("Failed to flush index operations before closing storage", t);
        }
        for (String mapName : storage.getMapNames()) {
            StorageMap<?, ?> map = storage.getMap(mapName);
            // 先摘掉map(removeMap会等正在进行的checkpoint结束)，再设置lastTransactionId
            removeStorageMap(map);
            prepareMapLastTransactionIdForClose(map, pendingTransactionId, beforeCheckpointFailed);
        }
    }

    private void prepareMapLastTransactionIdForClose(StorageMap<?, ?> map, long pendingTransactionId,
            boolean beforeCheckpointFailed) {
        if (map == null || map.isInMemory() || logSyncService == null)
            return;
        if (beforeCheckpointFailed) {
            // 前置flush失败时无法确认哪些索引操作已经生效，不能把lastTransactionId推进到
            // redo log末尾，否则未执行的索引操作会随redo log一起被截断。
            map.setLastTransactionId(-1);
            map.setLastRedoEpoch(0);
            return;
        }
        // 关闭storage前刚flush过所有索引操作，并且已提交的数据都还在内存map里，
        // 取所有redo log service里最大的lastTransactionId作为本次保存的进度是安全的
        // (索引map没有自己的redo log，不能简单用主service的值，否则可能低估很多)。
        long lastTransactionId = logSyncService.getRedoLog().getLastTransactionId();
        if (logSyncServices != null) {
            for (int i = 0; i < logSyncServices.length; i++) {
                LogSyncService service = logSyncServices[i];
                if (service != null) {
                    long tid = service.getRedoLog().getLastTransactionId();
                    if (tid > lastTransactionId)
                        lastTransactionId = tid;
                }
            }
        }
        // 与CheckpointService保持一致：还有索引操作未落盘时，chunk的lastTransactionId
        // 必须严格小于待处理事务id，否则恢复时validateRedoLog会误以为该事务已落盘。
        if (pendingTransactionId != Long.MAX_VALUE) {
            long maxSafeTransactionId = pendingTransactionId > 0 ? pendingTransactionId - 1 : 0;
            if (maxSafeTransactionId < lastTransactionId)
                lastTransactionId = maxSafeTransactionId;
        }
        if (lastTransactionId >= 0)
            map.setLastTransactionId(lastTransactionId);
        else
            map.setLastTransactionId(-1);
        if (lastTransactionId >= 0)
            map.setLastRedoEpoch(getRedoEpoch());
        else
            map.setLastRedoEpoch(0);
    }

    @Override
    public void afterStorageMapOpen(StorageMap<?, ?> map) {
        if (logSyncService == null)
            return;
        synchronized (registeredStorageMaps) {
            if (registeredStorageMaps.containsKey(map)) {
                return;
            }
            registeredStorageMaps.put(map, Boolean.TRUE);
        }
        // 内存表刷脏页时已经被过滤了
        int index = nextLogSyncServiceIndex();
        logSyncServices[index].getCheckpointService().addMap(map);

        // 内存表和索引不需要写redo log
        if (!map.isInMemory() && !map.getKeyType().isKeyOnly()) {
            logSyncServices[index].getRedoLog().addMap(map);
        }
        // 打开storage中的任意map时登记整个storage根目录并恢复水位，
        // 使位于base_dir之外的storage中其他尚未openMap的map也已参与水位恢复
        Storage storage = map.getStorage();
        if (storage != null && !storage.isInMemory() && storage.getStoragePath() != null) {
            String path = canonicalPath(storage.getStoragePath());
            synchronized (storagePathLock) {
                Integer count = storagePathRefCounts.get(path);
                storagePathRefCounts.put(path, count == null ? 1 : count + 1);
            }
        }
        registerStorage(map.getStorage());
    }

    public boolean isStorageMapRegistered(StorageMap<?, ?> map) {
        synchronized (registeredStorageMaps) {
            return registeredStorageMaps.containsKey(map);
        }
    }

    public void removeStorageMap(StorageMap<?, ?> map) {
        synchronized (registeredStorageMaps) {
            if (registeredStorageMaps.remove(map) == null) {
                return;
            }
        }
        for (int i = 0; i < logSyncServices.length; i++) {
            logSyncServices[i].getCheckpointService().removeMap(map);
            logSyncServices[i].getRedoLog().removeMap(map.getName());
        }
        RedoLog.clearSidecarCompactState(map);
        Storage storage = map.getStorage();
        if (storage != null && !storage.isInMemory() && storage.getStoragePath() != null) {
            String path = canonicalPath(storage.getStoragePath());
            synchronized (storagePathLock) {
                Integer count = storagePathRefCounts.get(path);
                if (count != null) {
                    if (count <= 1) {
                        storagePathRefCounts.remove(path);
                        if (!path.equals(baseDirCanonical))
                            storagePaths.remove(path);
                    } else {
                        storagePathRefCounts.put(path, count - 1);
                    }
                }
            }
        }
    }

    ///////////////////// 实现TransactionEngine接口 /////////////////////

    @Override
    public synchronized void init(Map<String, String> config) {
        if (logSyncService != null)
            return;
        super.init(config);
        Object baseDirValue = config.get("base_dir");
        baseDirCanonical = baseDirValue != null ? canonicalPath(baseDirValue.toString()) : null;
        initServices();
        synchronized (storagePathLock) {
            if (baseDirCanonical != null
                    && logSyncService.getRedoLog().isBaseDirWatermarkScanned())
                putStoragePathLocked(baseDirCanonical);
        }
        scanRegisteredStoragePaths();
        setGlobalShutdownHook();
    }

    private static void setGlobalShutdownHook() {
        ShutdownHookUtils.setGlobalShutdownHook(2, AOTransactionEngine.class, () -> {
            for (TransactionEngine te : PluginManager.getPlugins(TransactionEngine.class)) {
                te.close();
            }
        });
    }

    @Override
    public void close() {
        close(true);
    }

    public synchronized void close(boolean stopScheduler) {
        if (logSyncService == null)
            return;
        for (int i = 0; i < logSyncServices.length; i++) {
            if (logSyncServices[i].isRunning())
                logSyncServices[i].getCheckpointService().executeCheckpointAsync(true);
        }
        try {
            for (int i = 0; i < logSyncServices.length; i++) {
                if (logSyncServices[i].isRunning())
                    logSyncServices[i].close();
            }
        } catch (Exception e) {
        }
        if (stopScheduler) {
            try {
                schedulerFactory.stop();
            } catch (Exception e) {
            }
        }
        logSyncService = null;
        logSyncServices = null;
        schedulerFactory = null;
        super.close();
    }

    public long nextTransactionId() {
        // 从进程级水位取号并同步推进本地水位，避免不同引擎实例之间
        // 分配出重复/倒退的transactionId(同时用做commitTimestamp水位)。
        // 发布候选tid之后必须重新确认：如果并发restoreRedoWatermark推进了
        // lastTransactionId/GLOBAL/restored水位，当前候选已失效，必须重试。
        int spin = 0;
        while (true) {
            long tid = GLOBAL_TRANSACTION_ID_WATERMARK.updateAndGet(v -> {
                long local = lastTransactionId.get();
                long restored = Math.max(restoredTransactionWatermark, restoredEpochWatermark);
                return Math.max(Math.max(v, local), restored) + 1;
            });
            lastTransactionId.accumulateAndGet(tid, Math::max);
            synchronized (transactionIdLock) {
                long required = Math.max(restoredTransactionWatermark, restoredEpochWatermark);
                long global = GLOBAL_TRANSACTION_ID_WATERMARK.get();
                long local = lastTransactionId.get();
                if (global == tid && local <= tid && tid > required)
                    return tid;
            }
            if (++spin < 32)
                Thread.onSpinWait();
            else {
                spin = 0;
                LockSupport.parkNanos(1_000L);
            }
        }
    }

    /**
     * 恢复重启后的txId/commitTimestamp共用水位线和redo epoch水位。
     * 水位只能单调前进，避免新事务复用旧事务的txId或者让旧的abort marker
     * 命中新的run。
     */
    public void restoreRedoWatermark(long transactionId, long epoch) {
        synchronized (transactionIdLock) {
            if (transactionId > 0) {
                if (transactionId > restoredTransactionWatermark)
                    restoredTransactionWatermark = transactionId;
                lastTransactionId.accumulateAndGet(transactionId, Math::max);
                GLOBAL_TRANSACTION_ID_WATERMARK.accumulateAndGet(transactionId, Math::max);
            }
            if (epoch > 0) {
                if (epoch > restoredEpochWatermark)
                    restoredEpochWatermark = epoch;
                redoEpoch.accumulateAndGet(epoch + 1, Math::max);
                lastTransactionId.accumulateAndGet(epoch, Math::max);
                GLOBAL_TRANSACTION_ID_WATERMARK.accumulateAndGet(epoch, Math::max);
            }
        }
    }

    /** 测试/嵌入式重新初始化场景下重置进程级txId水位。 */
    public static void resetGlobalTransactionIdWatermark(long value) {
        GLOBAL_TRANSACTION_ID_WATERMARK.set(Math.max(0, value));
    }

    public static long getGlobalTransactionIdWatermark() {
        return GLOBAL_TRANSACTION_ID_WATERMARK.get();
    }

    /**
     * 显式登记一个storage根目录(例如位于base_dir之外)。登记后立即扫描该目录下
     * 所有map的chunk header/redo tail/sidecar/epoch元数据并恢复水位，保证后续
     * 第一次beginTransaction不会复用旧run的txId。
     */
    public void registerStoragePath(String storagePath) {
        if (storagePath == null || storagePath.isEmpty())
            return;
        String path = canonicalPath(storagePath);
        synchronized (storagePathLock) {
            if (isCoveredByScannedRootLocked(path))
                return;
            if (logSyncService == null) {
                // init前登记，等init扫描时处理；扫描失败会从已处理集合移除以便重试
                putStoragePathLocked(path);
                return;
            }
        }
        // 只有扫描成功后才标记已处理；失败时保持未登记，后续openMap/register可重试
        if (scanStoragePath(path)) {
            synchronized (storagePathLock) {
                putStoragePathLocked(path);
            }
        }
    }

    public void registerStorage(Storage storage) {
        if (storage == null || storage.isInMemory())
            return;
        registerStoragePath(storage.getStoragePath());
    }

    private boolean scanStoragePath(String storagePath) {
        if (logSyncService == null)
            return false;
        try {
            return logSyncService.getRedoLog().scanStoragePathWatermark(storagePath);
        } catch (Throwable t) {
            logger.warn("Failed to scan storage path for redo watermark: " + storagePath, t);
            return false;
        }
    }

    private void scanRegisteredStoragePaths() {
        if (logSyncService == null || storagePaths.isEmpty())
            return;
        List<String> snapshot;
        synchronized (storagePathLock) {
            snapshot = new ArrayList<>(storagePaths.keySet());
        }
        for (String path : snapshot) {
            if (path.equals(baseDirCanonical))
                continue;
            if (!scanStoragePath(path)) {
                synchronized (storagePathLock) {
                    storagePaths.remove(path);
                }
            }
        }
    }

    private static String canonicalPath(String path) {
        if (path == null)
            return null;
        try {
            return new File(path).getCanonicalPath();
        } catch (Throwable t) {
            return new File(path).getAbsolutePath();
        }
    }

    private boolean isCoveredByScannedRootLocked(String path) {
        // 只能跳过已经扫描过的同一个storage根目录；不能用base_dir前缀覆盖
        // 启动后才新出现在base_dir下的storage根目录，否则其兄弟map的redo水位
        ///abort marker不会被扫描到。
        return storagePaths.containsKey(path);
    }

    private void putStoragePathLocked(String path) {
        storagePaths.put(path, Boolean.TRUE);
        if (storagePaths.size() > MAX_STORAGE_PATHS) {
            Iterator<String> it = storagePaths.keySet().iterator();
            while (it.hasNext() && storagePaths.size() > MAX_STORAGE_PATHS / 2) {
                String k = it.next();
                if (!k.equals(path) && !k.equals(baseDirCanonical))
                    it.remove();
            }
        }
    }

    public long getRedoEpoch() {
        return redoEpoch.get();
    }

    @Override
    public AOTransaction beginTransaction(RunMode runMode, int isolationLevel,
            InternalScheduler scheduler) {
        if (logSyncService == null) {
            // 直接抛异常对上层很不友好，还不如用默认配置初始化
            init(getDefaultConfig());
        }
        long tid = nextTransactionId();
        AOTransaction t = createTransaction(tid, runMode, isolationLevel);
        if (t.isRepeatableRead())
            rrtCount.incrementAndGet();

        if (scheduler == null) {
            // 如果当前线程不是调度线程就给事务绑定一个Scheduler
            scheduler = (InternalScheduler) SchedulerThread.bindScheduler(schedulerFactory);
        }
        t.setScheduler(scheduler);
        TransactionManager tm;
        if (SchedulerThread.isScheduler()) {
            tm = transactionManagers[scheduler.getId()];
        } else {
            tm = transactionManagers[transactionManagers.length - 1];
        }
        t.setTransactionManager(tm);
        tm.addTransaction(t);
        return t;
    }

    private static Map<String, String> getDefaultConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", SysProperties.getBaseDir());
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_PERIODIC);
        return config;
    }

    private AOTransaction createTransaction(long tid, RunMode runMode, int isolationLevel) {
        return new AOTransaction(this, tid, runMode, isolationLevel);
    }

    @Override
    public boolean supportsMVCC() {
        return true;
    }

    @Override
    public void checkpoint() {
        checkpoint(false);
    }

    @Override
    public void checkpoint(boolean sync) {
        for (int i = 0; i < logSyncServices.length; i++) {
            if (logSyncServices[i].isRunning()) {
                if (sync)
                    logSyncServices[i].getCheckpointService().executeCheckpointSync();
                else
                    logSyncServices[i].getCheckpointService().executeCheckpointAsync(false);
            }
        }
    }

    private volatile LongSupplier beforeCheckpointHandler;

    @Override
    public void setBeforeCheckpointHandler(LongSupplier handler) {
        beforeCheckpointHandler = handler;
    }

    // 由CheckpointService在保存StorageMap前调用，用于执行完所有异步索引操作，
    // 返回还没执行完的索引操作所属事务的最小事务id
    @Override
    public long runBeforeCheckpointHandler() {
        LongSupplier handler = beforeCheckpointHandler;
        if (handler == null)
            return Long.MAX_VALUE;
        try {
            return handler.getAsLong();
        } catch (Throwable t) {
            // 不能静默返回Long.MAX_VALUE: 那等于告诉检查点"没有待处理的事务"，
            // 检查点就会用当前的lastTransactionId去截断redo log，把还没生效的索引操作永久丢掉。
            // 抛出去让检查点放弃本次保存(见CheckpointService.save)。
            throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                    "Failed to run before checkpoint handler: " + t);
        }
    }

    @Override
    public void recover(StorageMap<?, ?> map, List<StorageMap<?, ?>> indexMaps) {
        if (logSyncService == null)
            return;
        if (!map.isInMemory()) {
            logSyncService.getRedoLog().redo(map, indexMaps);
        }
    }

    @Override
    public Runnable getFsyncService() {
        return logSyncService;
    }

    private void initServices() {
        SchedulerFactory sf = SchedulerFactory.getDefaultSchedulerFactory();
        if (sf == null) {
            sf = SchedulerFactory.getSchedulerFactory(EmbeddedScheduler.class, config);
        }
        schedulerFactory = sf;
        int schedulerCount = schedulerFactory.getSchedulerCount();
        // 多加一个
        transactionManagers = new TransactionManager[schedulerCount + 1];
        for (int i = 0; i < schedulerCount; i++) {
            transactionManagers[i] = TransactionManager.create(this, true);
        }
        transactionManagers[schedulerCount] = TransactionManager.create(this, false);

        initLogSyncServices(schedulerCount);
    }

    private void initLogSyncServices(int schedulerCount) {
        config.put("scheduler_count", schedulerCount + "");
        logSyncService = LogSyncService.create(config);
        logSyncService.getRedoLog().setTransactionEngine(this);
        logSyncService.setCheckpointService(new CheckpointService(this, config, logSyncService));
        logSyncService.getRedoLog().setSyncServiceIndex(0);
        logSyncService.getRedoLog().init(); // 兼容老版本的redo log

        // 嵌入式场景需要启动logSyncService
        if (RunMode.isEmbedded(config)) {
            logSyncService.setName("FsyncService-0");
            logSyncService.start();
        }

        schedulerCount = Math.max(1, schedulerCount / 2); // 默认是scheduler的一半
        logSyncServices = new LogSyncService[schedulerCount];
        logSyncServices[0] = logSyncService;
        for (int i = 1; i < schedulerCount; i++) {
            logSyncServices[i] = LogSyncService.create(config);
            logSyncServices[i].setName("FsyncService-" + i);
            logSyncServices[i].getRedoLog().setTransactionEngine(this);
            logSyncServices[i]
                    .setCheckpointService(new CheckpointService(this, config, logSyncServices[i]));
            logSyncServices[i].getRedoLog().setSyncServiceIndex(i);
            logSyncServices[i].start();
        }
    }
}
