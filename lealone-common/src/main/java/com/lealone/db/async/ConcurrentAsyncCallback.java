/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.async;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;

public class ConcurrentAsyncCallback<T> extends AsyncCallback<T> {

    private volatile AsyncResultHandler<T> completeHandler;
    private volatile AsyncHandler<T> successHandler;
    private volatile AsyncHandler<Throwable> failureHandler;
    private volatile AsyncResult<T> asyncResult;

    private final AtomicReference<LatchObject> latchObjectRef = new AtomicReference<>();

    private static class LatchObject {
        final CountDownLatch latch;

        public LatchObject(CountDownLatch latch) {
            this.latch = latch;
        }
    }

    @Override
    protected T await(long timeoutMillis) {
        AsyncResult<T> ar = asyncResult;
        if (ar != null)
            return getResult(ar);
        Thread t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            Scheduler scheduler = ((SchedulerThread) t).getScheduler();
            scheduler.await(this, timeoutMillis);
            ar = asyncResult;
            if (ar == null)
                throw newTimeoutException(timeoutMillis);
            return getResult(ar);
        }
        CountDownLatch latch = getOrCreateLatch();
        if (latch != null) {
            try {
                if (timeoutMillis > 0) {
                    if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                        ar = asyncResult;
                        if (ar == null)
                            throw newTimeoutException(timeoutMillis);
                        return getResult(ar);
                    }
                } else {
                    latch.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw DbException.convert(e);
            }
        }
        ar = asyncResult;
        if (ar == null)
            throw newTimeoutException(timeoutMillis);
        return getResult(ar);
    }

    private static DbException newTimeoutException(long timeoutMillis) {
        return DbException.get(ErrorCode.NETWORK_TIMEOUT_1,
                "callback timeout: " + timeoutMillis + "ms");
    }

    private CountDownLatch getOrCreateLatch() {
        LatchObject lo = latchObjectRef.get();
        if (lo != null)
            return lo.latch;
        LatchObject newLo = new LatchObject(new CountDownLatch(1));
        if (latchObjectRef.compareAndSet(null, newLo))
            return newLo.latch;
        lo = latchObjectRef.get();
        return lo != null ? lo.latch : null;
    }

    @Override
    public Future<T> onSuccess(AsyncHandler<T> handler) {
        AsyncResult<T> ar;
        synchronized (this) {
            successHandler = handler;
            ar = asyncResult;
        }
        if (ar != null && ar.isSucceeded()) {
            handler.handle(ar.getResult());
        }
        return this;
    }

    @Override
    public Future<T> onFailure(AsyncHandler<Throwable> handler) {
        AsyncResult<T> ar;
        synchronized (this) {
            failureHandler = handler;
            ar = asyncResult;
        }
        if (ar != null && ar.isFailed()) {
            handler.handle(ar.getCause());
        }
        return this;
    }

    @Override
    public Future<T> onComplete(AsyncResultHandler<T> handler) {
        AsyncResult<T> ar;
        synchronized (this) {
            completeHandler = handler;
            ar = asyncResult;
        }
        if (ar != null) {
            handler.handle(ar);
        }
        return this;
    }

    @Override
    public void setDbException(DbException e, boolean cancel) {
        setAsyncResult(e);
        if (cancel)
            countDown();
    }

    @Override
    public AsyncResult<T> getAsyncResult() {
        return asyncResult;
    }

    @Override
    public void setAsyncResult(AsyncResult<T> asyncResult) { // 复制集群场景可能会调用多次
        AsyncResultHandler<T> complete;
        AsyncHandler<T> success;
        AsyncHandler<Throwable> failure;
        synchronized (this) {
            this.asyncResult = asyncResult;
            complete = completeHandler;
            success = successHandler;
            failure = failureHandler;
        }
        // 先在锁外发布并唤醒等待者, 再在锁外执行回调, 避免 handler 阻塞/重入造成死锁
        countDown();
        if (complete != null) {
            complete.handle(asyncResult);
        }
        if (success != null && asyncResult != null && asyncResult.isSucceeded()) {
            success.handle(asyncResult.getResult());
        }
        if (failure != null && asyncResult != null && asyncResult.isFailed()) {
            failure.handle(asyncResult.getCause());
        }
    }

    private void countDown() {
        if (!latchObjectRef.compareAndSet(null, new LatchObject(null))) {
            CountDownLatch latch = latchObjectRef.get().latch;
            // 被调用多次时可能为null
            if (latch != null)
                latch.countDown();
        }
    }
}
