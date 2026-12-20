/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net;

import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.lealone.common.util.MapUtils;
import com.lealone.db.ConnectionSetting;

public class AsyncConnectionPool {

    private static final AtomicInteger exclusiveSize = new AtomicInteger();
    private static volatile int maxExclusiveSize;

    public static boolean isExceededMaxExclusiveSize() {
        return exclusiveSize.get() > maxExclusiveSize;
    }

    public static void incrementExclusiveSize() {
        exclusiveSize.incrementAndGet();
    }

    public static void decrementExclusiveSize() {
        exclusiveSize.decrementAndGet();
    }

    public static int getMaxExclusiveSize() {
        return maxExclusiveSize;
    }

    public static void setMaxExclusiveSize(int maxExclusiveSize) {
        AsyncConnectionPool.maxExclusiveSize = maxExclusiveSize;
    }

    public static void setMaxExclusiveSize(Map<String, String> config) {
        AsyncConnectionPool.maxExclusiveSize = MapUtils.getInt(config,
                ConnectionSetting.MAX_EXCLUSIVE_SIZE.name(),
                Runtime.getRuntime().availableProcessors() * 10);
    }

    private final List<AsyncConnection> list = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lock = new Object();

    public AsyncConnection getConnection() {
        if (list == null || list.isEmpty()) {
            return null;
        }
        for (AsyncConnection c : list) {
            synchronized (c) {
                if (!c.isClosed() && !c.isClosing())
                    return c;
            }
        }
        return null;
    }

    public AsyncConnection getConnection(Map<String, String> config) {
        if (list == null || list.isEmpty())
            return null;
        if (!isShared(config)) {
            // 专用连接如果空闲了也可以直接复用；通过连接级预留保证选路与
            // markClosing/removeSession 原子化。
            for (AsyncConnection c : list) {
                if (c.tryReserveForReuse(true)) {
                    return c;
                }
            }
            return null;
        }
        ArrayList<AsyncConnection> candidates = new ArrayList<>(list);
        while (!candidates.isEmpty()) {
            AsyncConnection best = null;
            int min = Integer.MAX_VALUE;
            for (AsyncConnection c : candidates) {
                if (c.isClosed() || c.isClosing())
                    continue;
                int maxSharedSize = c.getMaxSharedSize();
                if (maxSharedSize == 1)
                    continue;
                int size = c.getSharedSize();
                if (maxSharedSize > 0 && size >= maxSharedSize)
                    continue;
                if (size < min) {
                    best = c;
                    min = size;
                }
            }
            if (best == null) {
                return null;
            }
            if (best.tryReserveForReuse(false)) {
                return best;
            }
            candidates.remove(best);
        }
        return null;
    }

    public void addConnection(AsyncConnection conn) {
        synchronized (lock) {
            if (closed.get())
                return;
            if (!conn.isShared())
                incrementExclusiveSize();
            list.add(conn);
        }
    }

    public void removeConnection(AsyncConnection conn) {
        // 删除已经存在的连接才递减计数器
        boolean removed;
        synchronized (lock) {
            removed = list.remove(conn);
        }
        if (removed && !conn.isShared()) {
            decrementExclusiveSize();
        }
    }

    public boolean isEmpty() {
        return list.isEmpty();
    }

    public void close() {
        ArrayList<AsyncConnection> snapshot;
        synchronized (lock) {
            if (!closed.compareAndSet(false, true))
                return;
            snapshot = new ArrayList<>(list);
            list.clear();
        }
        for (AsyncConnection c : snapshot) {
            if (!c.isShared())
                decrementExclusiveSize();
            try {
                c.close();
            } catch (Throwable e) {
            }
        }
    }

    public void checkTimeout(long currentTime) {
        for (AsyncConnection c : list) {
            c.checkTimeout(currentTime);
        }
    }

    public static int getMaxSharedSize(Map<String, String> config) {
        if (isShared(config))
            return MapUtils.getInt(config, ConnectionSetting.MAX_SHARED_SIZE.name(), 3);
        else
            return 1; // 独享模式
    }

    public static boolean isShared(Map<String, String> config) {
        // 为null时默认是独享模式
        return MapUtils.getBoolean(config, ConnectionSetting.IS_SHARED.name(), false);
    }
}
