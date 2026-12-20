/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.scheduler;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler;
import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.SingleThreadAsyncCallback;
import com.lealone.db.scheduler.EmbeddedScheduler;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.net.NetEventLoop;
import com.lealone.server.scheduler.GlobalScheduler;
import com.lealone.test.TestBase;

public class SchedulerAwaitTimeoutTest extends TestBase {

    @Test
    public void testEmbeddedSchedulerAwaitHonorsTimeout() throws Exception {
        EmbeddedScheduler scheduler = new EmbeddedScheduler(0, 1, schedulerConfig());
        assertSchedulerTimeout(scheduler);
    }

    @Test
    public void testClientSchedulerAwaitHonorsTimeout() throws Exception {
        ClientScheduler scheduler = new ClientScheduler(0, 1, schedulerConfig());
        try {
            assertSchedulerTimeout(scheduler);
        } finally {
            closeEventLoop(scheduler);
        }
    }

    @Test
    public void testGlobalSchedulerAwaitHonorsTimeout() throws Exception {
        GlobalScheduler scheduler = new GlobalScheduler(0, 1, schedulerConfig());
        try {
            assertSchedulerTimeout(scheduler);
        } finally {
            closeEventLoop(scheduler);
        }
    }

    private static Map<String, String> schedulerConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "100");
        return config;
    }

    private static void closeEventLoop(Scheduler scheduler) {
        Object loop = scheduler.getNetEventLoop();
        if (loop instanceof NetEventLoop)
            ((NetEventLoop) loop).close();
    }

    private void assertSchedulerTimeout(Scheduler scheduler) throws Exception {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Long> elapsedMillis = new AtomicReference<>();

        SchedulerThread thread = new SchedulerThread(scheduler) {
            @Override
            public void run() {
                long start = System.nanoTime();
                try {
                    cb.get(50);
                    error.set(new AssertionError("expected callback timeout"));
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    elapsedMillis.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                }
            }
        };
        thread.setDaemon(true);
        thread.start();
        thread.join(3000);
        assertFalse("scheduler await must honor timeoutMillis, thread still alive", thread.isAlive());
        assertTrue("expected DbException but got " + error.get(), error.get() instanceof DbException);
        assertEquals(ErrorCode.NETWORK_TIMEOUT_1, ((DbException) error.get()).getErrorCode());
        assertTrue("timeout returned too early: " + elapsedMillis.get(), elapsedMillis.get() >= 30);
        assertTrue("timeout returned too late: " + elapsedMillis.get(), elapsedMillis.get() < 2500);
    }
}
