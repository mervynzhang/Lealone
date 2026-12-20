/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.scheduler;

import java.nio.channels.Selector;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.lealone.common.util.MapUtils;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.async.AsyncPeriodicTask;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.async.AsyncTask;
import com.lealone.db.link.LinkableList;
import com.lealone.db.session.Session;
import com.lealone.net.NetBuffer;

public abstract class SchedulerBase implements Scheduler {

    protected final int id;
    protected final String name;

    protected final long loopInterval;
    protected volatile boolean started;
    protected volatile boolean stopped;
    protected volatile boolean startAttempted;
    protected volatile boolean startSucceeded;
    protected volatile boolean stopCompleted;

    public static final int LIFECYCLE_NEVER_STARTED = 0;
    public static final int LIFECYCLE_RUNNING = 1;
    public static final int LIFECYCLE_STOPPED = 2;

    protected SchedulerThread thread;
    protected SchedulerFactory schedulerFactory;

    protected Session currentSession;

    // 执行一些周期性任务，数量不多，以读为主，所以用LinkableList
    // 用LinkableList是安全的，所有的初始PeriodicTask都在main线程中注册，新的PeriodicTask在当前调度线程中注册
    protected final LinkableList<AsyncPeriodicTask> periodicTasks = new LinkableList<>();

    public SchedulerBase(int id, String name, int schedulerCount, Map<String, String> config) {
        this.id = id;
        this.name = name;
        // 默认100毫秒
        loopInterval = MapUtils.getLong(config, "scheduler_loop_interval", 100);

        thread = new SchedulerThread(this);
        thread.setName(name);
        thread.setDaemon(RunMode.isEmbedded(config));
    }

    @Override
    public int getId() {
        return id;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String toString() {
        return name;
    }

    @Override
    public long getLoad() {
        return 0;
    }

    @Override
    public SchedulerThread getThread() {
        return thread;
    }

    @Override
    public SchedulerFactory getSchedulerFactory() {
        return schedulerFactory;
    }

    @Override
    public void setSchedulerFactory(SchedulerFactory schedulerFactory) {
        this.schedulerFactory = schedulerFactory;
    }

    @Override
    public synchronized void start() {
        if (started)
            return;
        started = true;
        stopped = false;
        startAttempted = true;
        startSucceeded = false;
        stopCompleted = false;
        try {
            thread.start();
            startSucceeded = true;
        } catch (Throwable t) {
            started = false;
            stopped = true;
            throw t;
        }
    }

    @Override
    public synchronized void stop() {
        stopped = true;
        started = false;
        wakeUp();
    }

    protected void onStopped() {
        thread = null;
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    @Override
    public boolean isStopped() {
        return stopped;
    }

    public boolean isStartAttempted() {
        return startAttempted;
    }

    public boolean isStartSucceeded() {
        return startSucceeded;
    }

    public boolean isStopCompleted() {
        return stopCompleted;
    }

    public synchronized int getLifecycleState() {
        if (stopped) {
            return LIFECYCLE_STOPPED;
        }
        if (started) {
            return LIFECYCLE_RUNNING;
        }
        return LIFECYCLE_NEVER_STARTED;
    }

    protected abstract void runTasks();

    @Override
    public void handleException(Object message, Throwable t) {
        handleException(message, t, true);
    }

    @Override
    public void handleException(Object message, Throwable t, boolean autoFixBug) {
        getLogger().warn(message, t);
        if (autoFixBug && getCurrentSession() != null) {
            getCurrentSession().autoFixBugIfNeeded(null, message, t);
        }
    }

    @Override
    public void run() {
        while (!stopped) {
            try {
                runTasks();
            } catch (Throwable t) {
                handleException(getName() + ".runTasks exception", t);
            }
        }
        try {
            onStopped();
        } finally {
            stopCompleted = true;
        }
    }

    @Override
    public void wakeUp() {
    }

    @Override
    public <T> AsyncResult<T> await(AsyncCallback<T> ac, long timeoutMillis) {
        return ac.getAsyncResult();
    }

    @Override
    public Session getCurrentSession() {
        return currentSession;
    }

    @Override
    public void setCurrentSession(Session currentSession) {
        this.currentSession = currentSession;
    }

    @Override
    public void executeNextStatement() {
    }

    @Override
    public Object getNetEventLoop() {
        return null;
    }

    @Override
    public Selector getSelector() {
        return null;
    }

    protected void runEventLoop() {
    }

    protected void runMiscTasks() {
    }

    protected void runMiscTasks(ConcurrentLinkedQueue<AsyncTask> miscTasks) {
        if (!miscTasks.isEmpty()) {
            AsyncTask task = miscTasks.poll();
            while (task != null) {
                try {
                    task.run();
                } catch (Throwable t) {
                    handleException("Failed to run misc task: " + task, t);
                }
                task = miscTasks.poll();
            }
        }
    }

    // --------------------- 实现 AsyncTaskHandler 相关的代码 ---------------------
    @Override
    public void addPeriodicTask(AsyncPeriodicTask task) {
        periodicTasks.add(task);
    }

    @Override
    public void removePeriodicTask(AsyncPeriodicTask task) {
        periodicTasks.remove(task);
    }

    /**
     * Pump periodic tasks synchronously from a nested operation that must wait
     * for a scheduler task (for example waiting for an async index rebuild).
     */
    public void runPeriodicTasksNow() {
        // Scheduler task lists are not thread-safe. Only the scheduler's own
        // thread may pump them; callers on other threads must wait for the
        // scheduler thread instead (for example embedded JDBC callers).
        if (!SchedulerThread.isScheduler() || SchedulerThread.currentScheduler() != this) {
            return;
        }
        runMiscTasks();
        // Waiting restore code needs prompt progress from index builders even
        // when the normal 100ms periodic delay has not elapsed yet.
        if (periodicTasks.isEmpty()) {
            return;
        }
        AsyncPeriodicTask task = periodicTasks.getHead();
        while (task != null) {
            try {
                if (task.isPrompt()) {
                    task.resetLast();
                }
                task.run();
            } catch (Throwable t) {
                handleException("Failed to run periodic task: " + task, t);
            }
            task = task.next;
        }
    }

    protected void runPeriodicTasks() {
        if (periodicTasks.isEmpty())
            return;

        AsyncPeriodicTask task = periodicTasks.getHead();
        while (task != null) {
            try {
                task.run();
            } catch (Throwable t) {
                handleException("Failed to run periodic task: " + task, t);
            }
            task = task.next;
        }
    }

    protected NetBuffer inputBuffer;

    @Override
    public NetBuffer getInputBuffer() {
        if (inputBuffer == null)
            inputBuffer = new NetBuffer(DataBuffer.createDirect());
        return inputBuffer;
    }

    protected NetBuffer outputBuffer;

    @Override
    public NetBuffer getOutputBuffer() {
        if (outputBuffer == null)
            outputBuffer = new NetBuffer(DataBuffer.createDirect());
        return outputBuffer;
    }
}
