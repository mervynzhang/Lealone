/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.async;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.db.async.SingleThreadAsyncCallback;
import com.lealone.test.TestBase;

public class SingleThreadAsyncCallbackLockTest extends TestBase {

    @Test
    public void testResultPublishedAndHandlerRunsOutsideMonitor() throws Exception {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        CountDownLatch handlerStarted = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        AtomicBoolean holdsLock = new AtomicBoolean(true);

        cb.onComplete(ar -> {
            holdsLock.set(Thread.holdsLock(cb));
            handlerStarted.countDown();
            try {
                releaseHandler.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Thread completer = new Thread(() -> cb.setAsyncResult("ok"));
        completer.setDaemon(true);
        completer.start();
        assertTrue(handlerStarted.await(2, TimeUnit.SECONDS));
        try {
            assertFalse("handler must run outside callback monitor", holdsLock.get());
            // 结果在回调执行前已发布并 countDown
            assertEquals("ok", cb.get(500));

            // 回调仍然阻塞时, 其他线程注册/调用回调不能被 cb 的监视器卡住
            AtomicBoolean registered = new AtomicBoolean();
            Thread registrar = new Thread(() -> {
                cb.onSuccess(r -> {
                    assertEquals("ok", r);
                });
                registered.set(true);
            });
            registrar.setDaemon(true);
            registrar.start();
            registrar.join(1000);
            assertFalse("onSuccess should not block on callback monitor", registrar.isAlive());
            assertTrue(registered.get());
        } finally {
            releaseHandler.countDown();
            completer.join(2000);
        }
        assertFalse(completer.isAlive());
    }

    @Test
    public void testLateHandlerRunsOutsideMonitor() {
        SingleThreadAsyncCallback<String> cb = new SingleThreadAsyncCallback<>();
        cb.setAsyncResult("done");
        AtomicBoolean holdsLock = new AtomicBoolean(true);
        cb.onSuccess(r -> holdsLock.set(Thread.holdsLock(cb)));
        assertFalse("late handler must run outside callback monitor", holdsLock.get());
    }
}
