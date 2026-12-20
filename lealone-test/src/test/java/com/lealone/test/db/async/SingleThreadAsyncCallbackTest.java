/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.async;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.async.SingleThreadAsyncCallback;
import com.lealone.test.TestBase;

public class SingleThreadAsyncCallbackTest extends TestBase {

    @Test
    public void testTimeoutThrowsDbException() {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        try {
            cb.get(20);
            fail("timeout should not silently return null");
        } catch (DbException e) {
            assertEquals(ErrorCode.NETWORK_TIMEOUT_1, e.getErrorCode());
        }
    }

    @Test
    public void testInterruptThrowsAndRestoresFlag() throws Exception {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                cb.get();
            } catch (Throwable e) {
                error.set(e);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        t.start();
        waitUntilWaiting(t);
        t.interrupt();
        t.join(2000);
        assertFalse("waiter should finish after interrupt", t.isAlive());
        assertTrue("interrupt should surface as DbException but was " + error.get(),
                error.get() instanceof DbException);
        assertTrue("interrupt flag should be restored", Boolean.TRUE.equals(interrupted.get()));
    }

    @Test
    public void testMultipleWaitersAndCompleteHandler() throws Exception {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        AtomicInteger completed = new AtomicInteger();
        cb.onComplete(ar -> completed.incrementAndGet());
        AtomicReference<String> r1 = new AtomicReference<>();
        AtomicReference<String> r2 = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        threads.add(new Thread(() -> r1.set(cb.get(2000))));
        threads.add(new Thread(() -> r2.set(cb.get(2000))));
        for (Thread t : threads)
            t.start();
        for (Thread t : threads)
            waitUntilWaiting(t);
        cb.setAsyncResult("ok");
        for (Thread t : threads)
            t.join(2000);
        assertEquals("ok", r1.get());
        assertEquals("ok", r2.get());
        assertEquals(1, completed.get());
    }

    @Test
    public void testHandlerRegisteredAfterCompletionIsInvoked() {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        cb.setAsyncResult("done");
        AtomicReference<String> result = new AtomicReference<>();
        cb.onSuccess(result::set);
        assertEquals("done", result.get());
    }

    private static void waitUntilWaiting(Thread t) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (!isWaiting(t.getState()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(1);
        }
        assertTrue("waiter should be parked but state was " + t.getState(), isWaiting(t.getState()));
    }

    private static boolean isWaiting(Thread.State state) {
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }
}
