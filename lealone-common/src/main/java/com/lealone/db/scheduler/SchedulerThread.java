/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.scheduler;

import com.lealone.db.session.Session;

public class SchedulerThread extends Thread {

    private final static ThreadLocal<Scheduler> threadLocal = new ThreadLocal<>();
    private final static ThreadLocal<Session> currentThreadSession = new ThreadLocal<>();

    private final Scheduler scheduler;

    public SchedulerThread(Scheduler scheduler) {
        super(scheduler);
        this.scheduler = scheduler;
    }

    public Scheduler getScheduler() {
        return scheduler;
    }

    public static Session currentSession() {
        Object t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            return ((SchedulerThread) t).getScheduler().getCurrentSession();
        } else {
            return currentThreadSession.get();
        }
    }

    public static Session pushCurrentSession(Session session) {
        Session old = currentThreadSession.get();
        if (session == null) {
            currentThreadSession.remove();
        } else {
            currentThreadSession.set(session);
        }
        return old;
    }

    public static void restoreCurrentSession(Session old) {
        if (old == null) {
            currentThreadSession.remove();
        } else {
            currentThreadSession.set(old);
        }
    }

    public static Object currentObject() {
        Object t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            return ((SchedulerThread) t).getScheduler();
        } else {
            return t;
        }
    }

    public static Scheduler currentScheduler() {
        Thread t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            return ((SchedulerThread) t).getScheduler();
        } else {
            return threadLocal.get();
        }
    }

    public static Scheduler bindScheduler(SchedulerFactory sf) {
        Thread t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            return ((SchedulerThread) t).getScheduler();
        } else {
            Scheduler scheduler = threadLocal.get();
            if (scheduler == null) {
                scheduler = sf.getScheduler();
                threadLocal.set(scheduler);
            }
            return scheduler;
        }
    }

    public static void bindScheduler(Scheduler scheduler) {
        threadLocal.set(scheduler);
    }

    public static boolean isScheduler() {
        return Thread.currentThread() instanceof SchedulerThread;
    }
}
