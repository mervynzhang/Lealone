/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.db.async;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;

// 回调函数都在单线程中执行，也就是在当前调度线程中执行，可以优化回调的整个过程
public class SingleThreadAsyncCallback<T> extends AsyncCallback<T> {

    private AsyncResultHandler<T> completeHandler;
    private AsyncHandler<T> successHandler;
    private AsyncHandler<Throwable> failureHandler;
    private volatile AsyncResult<T> asyncResult;
    private final CountDownLatch latch = new CountDownLatch(1);

    @Override
    protected T await(long timeoutMillis) {
        // 使用阻塞IO时已经有结果就不需要等了
        if (asyncResult != null)
            return getResult(asyncResult);
        Thread t = Thread.currentThread();
        if (t instanceof SchedulerThread) {
            Scheduler scheduler = ((SchedulerThread) t).getScheduler();
            scheduler.await(this, timeoutMillis);
            AsyncResult<T> ar = asyncResult;
            if (ar == null)
                throw newTimeoutException(timeoutMillis);
            return getResult(ar);
        }
        // 非调度线程(比如JDBC客户端线程)不能用调度器等待，直接阻塞等待结果。
        // 用 CountDownLatch 支持多个线程同时等待，也避免超时/中断后静默返回 null。
        try {
            if (timeoutMillis > 0) {
                if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    AsyncResult<T> ar = asyncResult;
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
        AsyncResult<T> ar = asyncResult;
        return ar != null ? getResult(ar) : null;
    }

    private static DbException newTimeoutException(long timeoutMillis) {
        return DbException.get(ErrorCode.NETWORK_TIMEOUT_1, "callback timeout: " + timeoutMillis + "ms");
    }

    @Override
    public Future<T> onSuccess(AsyncHandler<T> handler) {
        AsyncResult<T> ar;
        synchronized (this) {
            successHandler = handler;
            ar = asyncResult;
        }
        // 回调必须在锁外执行: handler 内部可能重入回调或等待其他锁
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
    }

    @Override
    public AsyncResult<T> getAsyncResult() {
        return asyncResult;
    }

    @Override
    public void setAsyncResult(AsyncResult<T> asyncResult) {
        AsyncResultHandler<T> complete;
        AsyncHandler<T> success;
        AsyncHandler<Throwable> failure;
        synchronized (this) {
            this.asyncResult = asyncResult;
            complete = completeHandler;
            success = successHandler;
            failure = failureHandler;
        }
        // 先发布结果并唤醒等待者, 再在锁外执行回调, 避免 handler 阻塞/重入造成死锁
        latch.countDown();
        if (complete != null)
            complete.handle(asyncResult);

        if (success != null && asyncResult != null && asyncResult.isSucceeded())
            success.handle(asyncResult.getResult());

        if (failure != null && asyncResult != null && asyncResult.isFailed())
            failure.handle(asyncResult.getCause());
    }
}
