/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net.nio;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.lealone.db.scheduler.Scheduler;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.WritableChannel;

public class NioWritableChannel implements WritableChannel {

    // 非事件循环线程关闭 channel 时，投递到调度线程并等待其完成清理的最长时间。
    // 超时/调度线程停止时只安全关闭底层 socket/channel，不跨线程修改事件循环内部结构。
    public static final long CLOSE_DISPATCH_TIMEOUT_MS = 200;

    // 单个待发送缓冲超过该阈值时, 把本连接的 SO_SNDBUF 自适应上调一次。
    // 典型场景是 batch=500 的 INSERT, 一个请求约 100k, 8k 发送缓冲会把它拆成
    // 十几个小块, 每块都要等对端 ACK, 撞上 TCP 延迟 ACK 会慢 20 倍以上。
    static final int ADAPTIVE_SEND_BUFFER_THRESHOLD = 32 * 1024;
    static final int ADAPTIVE_SEND_BUFFER_SIZE = 64 * 1024;

    private final String host;
    private final int port;
    private final String localHost;
    private final int localPort;

    private final LinkedList<WritableBuffer> buffers = new LinkedList<>();
    private static final ScheduledThreadPoolExecutor READ_TIMEOUT_WATCHDOG = createTimeoutWatchdog();

    private static ScheduledThreadPoolExecutor createTimeoutWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "lealone-bio-io-watchdog");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private final SocketChannel channel;
    private volatile NetEventLoop eventLoop;
    private volatile SelectionKey selectionKey; // 注册成功了才设置

    private volatile AsyncConnection conn;
    private volatile NetBuffer inputBuffer;
    private volatile boolean closed;
    private final AtomicBoolean closeStarted = new AtomicBoolean();
    private volatile Throwable writeFailure;
    // True while a caller-driven toBio flush loop owns draining this channel.
    // The event loop suppresses background OP_WRITE writes for this channel so
    // the flush loop exercises explicit flush attempts without blocking the
    // shared scheduler.
    private volatile boolean writesPausedForBio;
    private final ReentrantReadWriteLock blockingIoModeLock = new ReentrantReadWriteLock();

    // Callbacks waiting for previously queued buffers to drain. Only registered
    // and run on the event-loop thread; the lock protects cleanup from close().
    private final Object writeCallbackLock = new Object();
    private final List<Runnable> writeDrainedCallbacks = new ArrayList<>();

    // 只在没有显式配置 SOCKET_SEND_BUFFER_SIZE 的客户端连接上开启, 见 NioNetClient。
    private volatile boolean adaptiveSendBuffer;
    // 上调是幂等的, 用 CAS 保证每个连接最多调用一次 setSendBufferSize。
    private final AtomicBoolean sendBufferAdjusted = new AtomicBoolean();
    private int maxPacketSize = 16 * 1024 * 1024;

    public NioWritableChannel(Scheduler scheduler, SocketChannel channel) throws IOException {
        this.channel = channel;
        try {
            Socket socket = channel.socket();
            if (socket != null) {
                socket.setTcpNoDelay(true);
            }
        } catch (Throwable ignore) {
        }
        if (scheduler != null)
            this.eventLoop = (NetEventLoop) scheduler.getNetEventLoop();
        SocketAddress sa = channel.getRemoteAddress();
        if (sa instanceof InetSocketAddress) {
            InetSocketAddress address = (InetSocketAddress) sa;
            host = address.getHostString();
            port = address.getPort();
        } else {
            host = "";
            port = -1;
        }
        sa = channel.getLocalAddress();
        if (sa instanceof InetSocketAddress) {
            InetSocketAddress address = (InetSocketAddress) sa;
            localHost = address.getHostString();
            localPort = address.getPort();
        } else {
            localHost = "";
            localPort = -1;
        }
    }

    public void setAsyncConnection(AsyncConnection conn) {
        this.conn = conn;
    }

    public AsyncConnection getAsyncConnection() {
        return conn;
    }

    @Override
    public String getHost() {
        return host;
    }

    @Override
    public int getPort() {
        return port;
    }

    @Override
    public String getLocalHost() {
        return localHost;
    }

    @Override
    public int getLocalPort() {
        return localPort;
    }

    @Override
    public void setInputBuffer(NetBuffer inputBuffer) {
        this.inputBuffer = inputBuffer;
    }

    @Override
    public NetBuffer getInputBuffer() {
        return inputBuffer;
    }

    @Override
    public List<WritableBuffer> getBuffers() {
        return buffers;
    }

    @Override
    public void addBuffer(WritableBuffer buffer) {
        buffers.add(buffer);
    }

    @Override
    public boolean isBio() {
        return eventLoop == null;
    }

    @Override
    public SocketChannel getSocketChannel() {
        return channel;
    }

    @Override
    public NetEventLoop getEventLoop() {
        return eventLoop;
    }

    public boolean isEventLoopRegistered() {
        SelectionKey key = selectionKey;
        return key != null && key.isValid();
    }

    @Override
    public void setEventLoop(NetEventLoop eventLoop) {
        this.eventLoop = eventLoop;
    }

    @Override
    public void pauseWritesForBio() {
        writesPausedForBio = true;
    }

    @Override
    public void resumeWritesForBio() {
        writesPausedForBio = false;
        NetEventLoop loop = eventLoop;
        if (loop instanceof NioEventLoop) {
            ((NioEventLoop) loop).onChannelWritesResumed(this);
        }
    }

    @Override
    public boolean isWritesPausedForBio() {
        return writesPausedForBio;
    }

    @Override
    public void setSelectionKey(SelectionKey selectionKey) {
        this.selectionKey = selectionKey;
    }

    @Override
    public SelectionKey getSelectionKey() {
        return selectionKey;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    public Throwable getWriteFailure() {
        return writeFailure;
    }

    @Override
    public void close() {
        if (!closeStarted.compareAndSet(false, true))
            return;
        closed = true;
        clearWriteDrainedCallbacks();
        NetEventLoop loop = eventLoop;
        if (loop == null) {
            conn = null;
            inputBuffer = null;
            recycleBuffers(buffers);
            closeSocketSafely();
            return;
        }
        if (loop instanceof NioEventLoop) {
            NioEventLoop nioLoop = (NioEventLoop) loop;
            if (nioLoop.isEventLoopThread()) {
                nioLoop.closeChannel(this);
                selectionKey = null;
                recycleBuffers(buffers);
                return;
            }
            if (nioLoop.requestCloseChannel(this, CLOSE_DISPATCH_TIMEOUT_MS)) {
                // 事件循环线程已完成 closeChannel，此时再清理通道自身的引用是安全的。
                selectionKey = null;
                return;
            }
            // 调度线程停止/阻塞超时：只安全关闭底层 socket/channel，绝不从当前线程
            // 直接操作 eventLoop 的 channels/buffers/selector，避免并发修改。
            closeSocketSafely();
            return;
        }
        loop.closeChannel(this);
        selectionKey = null;
        recycleBuffers(buffers);
    }

    private void closeSocketSafely() {
        try {
            Socket socket = channel.socket();
            if (socket != null)
                socket.close();
        } catch (Throwable ignored) {
        }
        try {
            channel.close();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void read() {
        if (closed)
            return;
        blockingIoModeLock.readLock().lock();
        try {
            if (closed) {
                return;
            }
            NetBuffer inBuffer = inputBuffer;
            AsyncConnection localConn = conn;
            if (localConn == null) {
                return;
            }
            try {
                ByteBuffer buffer = inBuffer.getByteBuffer();
                int packetLengthByteCount = localConn.getPacketLengthByteCount();
                readFully(buffer, packetLengthByteCount);
                int packetLength = localConn.getPacketLength(buffer);
                NioEventLoop.checkPacketLength(maxPacketSize, packetLength);
                buffer.flip();
                if (packetLength > buffer.capacity())
                    buffer = inBuffer.getDataBuffer().growCapacity(packetLength);
                readFully(buffer, packetLength);
                localConn.handle(inBuffer, false);
            } catch (Exception e) {
                localConn.handleException(e);
                close();
            } finally {
                // close() 可能把字段置空，所以局部变量捕获后无论如何都要回收
                if (inBuffer != null)
                    inBuffer.recycle();
            }
        } finally {
            blockingIoModeLock.readLock().unlock();
        }
    }

    private void readFully(ByteBuffer buffer, int len) throws IOException {
        buffer.limit(len);
        // 要在循环里一直读满为止，如果只读一次返回的结果不一定是len
        while (len > 0) {
            int read;
            if (channel.isBlocking()) {
                read = readBlockingWithTimeout(buffer);
            } else {
                read = channel.read(buffer);
            }
            if (read < 0)
                throw new EOFException("Unexpected EOF while reading packet, remaining: " + len);
            if (read == 0 && !channel.isBlocking()) {
                // A blocking read loop must never spin on a non-blocking socket;
                // this also catches a lost BIO/NIO transition early.
                throw new IOException(
                        "Non-blocking channel returned 0 bytes while reading packet, remaining: "
                                + len);
            }
            len -= read;
        }
        buffer.flip();
    }

    private static boolean hasTimeout(int timeout) {
        return timeout > 0 && timeout < Integer.MAX_VALUE;
    }

    private int readBlockingWithTimeout(ByteBuffer buffer) throws IOException {
        Socket socket = channel.socket();
        int timeout = socket == null ? 0 : socket.getSoTimeout();
        if (!hasTimeout(timeout)) {
            return channel.read(buffer);
        }
        final Object lock = new Object();
        final boolean[] finished = new boolean[1];
        final boolean[] timedOut = new boolean[1];
        ScheduledFuture<?> future = scheduleWatchdog(lock, finished, timedOut, timeout);
        try {
            int read;
            blockingIoModeLock.readLock().lock();
            try {
                read = channel.read(buffer);
            } finally {
                blockingIoModeLock.readLock().unlock();
            }
            boolean timed;
            synchronized (lock) {
                finished[0] = true;
                timed = timedOut[0];
            }
            if (timed) {
                throw new SocketTimeoutException("Read timed out");
            }
            return read;
        } catch (IOException e) {
            boolean timed;
            synchronized (lock) {
                finished[0] = true;
                timed = timedOut[0];
            }
            if (timed) {
                throw new SocketTimeoutException("Read timed out");
            }
            throw e;
        } finally {
            future.cancel(false);
        }
    }

    private ScheduledFuture<?> scheduleWatchdog(final Object lock, final boolean[] finished,
            final boolean[] timedOut, int timeout) {
        return READ_TIMEOUT_WATCHDOG.schedule(() -> {
            synchronized (lock) {
                if (finished[0]) {
                    return;
                }
                timedOut[0] = true;
                try {
                    channel.close();
                } catch (IOException ignore) {
                }
            }
        }, timeout, TimeUnit.MILLISECONDS);
    }

    private boolean tryWriteNonBlockingWithProgress(ByteBuffer bb, int timeout) throws IOException {
        if (!channel.isBlocking() || !blockingIoModeLock.writeLock().tryLock()) {
            return false;
        }
        try {
            if (!channel.isOpen()) {
                throw new IOException("channel closed");
            }
            channel.configureBlocking(false);
            Selector selector = null;
            SelectionKey key = null;
            try {
                selector = Selector.open();
                key = channel.register(selector, SelectionKey.OP_WRITE);
                long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeout);
                long deadline = System.nanoTime() + timeoutNanos;
                while (bb.hasRemaining()) {
                    int written = channel.write(bb);
                    long now = System.nanoTime();
                    if (written > 0) {
                        deadline = now + timeoutNanos;
                        continue;
                    }
                    if (now >= deadline) {
                        throw new SocketTimeoutException("Write timed out");
                    }
                    long remaining = deadline - now;
                    long millis = TimeUnit.NANOSECONDS.toMillis(remaining);
                    int selected = selector.select(Math.max(1L, millis));
                    selector.selectedKeys().clear();
                    if (!key.isValid()) {
                        throw new IOException("channel closed while writing");
                    }
                    if (selected > 0) {
                        // Yield when OP_WRITE is reported ready but no bytes
                        // were accepted, avoiding a CPU spin that can starve
                        // the peer's reading thread.
                        java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                    }
                }
                return true;
            } finally {
                if (key != null) {
                    try {
                        key.cancel();
                    } catch (Throwable ignore) {
                    }
                }
                if (selector != null) {
                    try {
                        selector.close();
                    } catch (IOException ignore) {
                    }
                }
                try {
                    if (channel.isOpen()) {
                        channel.configureBlocking(true);
                    }
                } catch (IOException ignore) {
                }
            }
        } finally {
            blockingIoModeLock.writeLock().unlock();
        }
    }

    private void writeBlockingWithTimeout(ByteBuffer bb, int timeout) throws IOException {
        if (tryWriteNonBlockingWithProgress(bb, timeout)) {
            return;
        }
        final Object lock = new Object();
        final boolean[] finished = new boolean[1];
        final boolean[] timedOut = new boolean[1];
        final long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeout);
        final AtomicLong lastProgress = new AtomicLong(System.nanoTime());
        long period = Math.max(1L, Math.min(timeout, 100L));
        ScheduledFuture<?> future = READ_TIMEOUT_WATCHDOG.scheduleAtFixedRate(() -> {
            synchronized (lock) {
                if (finished[0]) {
                    return;
                }
                if (System.nanoTime() - lastProgress.get() < timeoutNanos) {
                    return;
                }
                timedOut[0] = true;
                try {
                    channel.close();
                } catch (IOException ignore) {
                }
            }
        }, period, period, TimeUnit.MILLISECONDS);
        try {
            while (bb.hasRemaining()) {
                // Blocking SocketChannel.write drains the whole buffer before
                // returning, so bound each call to a small slice so real peer
                // progress refreshes the inactivity deadline.
                int chunk = Math.min(bb.remaining(), 1024);
                int originalLimit = bb.limit();
                bb.limit(bb.position() + chunk);
                long written;
                try {
                    written = channel.write(bb);
                } finally {
                    bb.limit(originalLimit);
                }
                if (written <= 0) {
                    throw new IOException("blocking channel write returned " + written
                            + ", remaining " + bb.remaining());
                }
                lastProgress.set(System.nanoTime());
            }
            boolean timed;
            synchronized (lock) {
                finished[0] = true;
                timed = timedOut[0];
            }
            if (timed) {
                throw new SocketTimeoutException("Write timed out");
            }
        } catch (IOException e) {
            boolean timed;
            synchronized (lock) {
                finished[0] = true;
                timed = timedOut[0];
            }
            if (timed) {
                throw new SocketTimeoutException("Write timed out");
            }
            throw e;
        } finally {
            future.cancel(false);
        }
    }

    void setAdaptiveSendBuffer(boolean adaptiveSendBuffer) {
        this.adaptiveSendBuffer = adaptiveSendBuffer;
    }

    void setMaxPacketSize(int maxPacketSize) {
        this.maxPacketSize = maxPacketSize;
    }

    // 只把本连接的内核发送缓冲上调一次, 不改变协议和连接状态:
    // 已经显式配置得更大时不缩小; 任何异常都吞掉, 一次 setsockopt 失败不能让连接断开。
    void adjustSendBufferIfNeeded(int pendingBytes) {
        if (!adaptiveSendBuffer || pendingBytes < ADAPTIVE_SEND_BUFFER_THRESHOLD
                || !sendBufferAdjusted.compareAndSet(false, true))
            return;
        try {
            Socket socket = channel.socket();
            if (socket == null || socket.getSendBufferSize() >= ADAPTIVE_SEND_BUFFER_SIZE)
                return;
            socket.setSendBufferSize(ADAPTIVE_SEND_BUFFER_SIZE);
        } catch (Throwable t) {
            // 上调失败时保持原来的缓冲区, 连接继续可用
        }
    }

    @Override
    public void write(WritableBuffer buffer) {
        if (closed) {
            if (buffer != null)
                buffer.recycle();
            return;
        }
        adjustSendBufferIfNeeded(buffer.getByteBuffer().remaining());
        if (eventLoop != null) {
            eventLoop.write(this, buffer);
        } else {
            ByteBuffer bb = buffer.getByteBuffer();
            int remaining = bb.remaining();
            try {
                if (channel.isBlocking()) {
                    // 阻塞模式下的 SocketChannel 允许另一线程同时进行阻塞读
                    // (例如 Statement.cancel 写取消包)，不要切换 blocking
                    // 模式；写超时通过看门狗在到点时关闭 channel 实现。
                    Socket socket = channel.socket();
                    int timeout = socket == null ? 0 : socket.getSoTimeout();
                    if (hasTimeout(timeout)) {
                        writeBlockingWithTimeout(bb, timeout);
                    } else {
                        while (remaining > 0) {
                            long written = channel.write(bb);
                            if (written <= 0)
                                throw new IOException("blocking channel write returned " + written
                                        + ", remaining " + remaining);
                            remaining -= written;
                        }
                    }
                } else {
                    // A non-blocking channel without an event loop (for example
                    // during the toNio transition window) must never spin in a
                    // blocking write loop: channel.write() returns 0 on EAGAIN.
                    long written = channel.write(bb);
                    if (written > 0)
                        remaining -= written;
                    if (remaining > 0) {
                        throw new IOException("non-blocking channel write could not complete without"
                                + " an event loop, remaining " + remaining);
                    }
                }
            } catch (Exception e) {
                writeFailure = e;
                if (conn != null)
                    conn.handleException(e);
                close();
            } finally {
                buffer.recycle();
            }
        }
    }

    @Override
    public boolean flushPendingWrites() {
        return flushPendingWritesResult() == FlushResult.FLUSHED;
    }

    @Override
    public FlushResult flushPendingWritesResult() {
        return flushPendingWritesResult(null);
    }

    @Override
    public FlushResult flushPendingWritesResult(Runnable onDrained) {
        if (closed) {
            clearWriteDrainedCallbacks();
            return FlushResult.FAILED;
        }
        NetEventLoop loop = eventLoop;
        if (loop != null)
            return loop.flushPendingWrites(this, onDrained);
        // BIO writes are performed synchronously in write(WritableBuffer). If
        // any NIO buffer is still queued after eventLoop was cleared (or during
        // a bad transition), those bytes cannot be confirmed as written: never
        // report FLUSHED and clear callbacks so waiters cannot hang forever.
        List<WritableBuffer> pending = buffers;
        if (pending != null && !pending.isEmpty()) {
            clearWriteDrainedCallbacks();
            return FlushResult.FAILED;
        }
        runWriteDrainedCallbacksIfDrained();
        return FlushResult.FLUSHED;
    }

    void addWriteDrainedCallback(Runnable callback) {
        synchronized (writeCallbackLock) {
            if (!closed)
                writeDrainedCallbacks.add(callback);
        }
    }

    void clearWriteDrainedCallbacks() {
        synchronized (writeCallbackLock) {
            writeDrainedCallbacks.clear();
        }
    }

    void runWriteDrainedCallbacksIfDrained() {
        if (closed || !buffers.isEmpty()) {
            if (closed)
                clearWriteDrainedCallbacks();
            return;
        }
        List<Runnable> callbacks = null;
        synchronized (writeCallbackLock) {
            if (closed || !buffers.isEmpty() || writeDrainedCallbacks.isEmpty())
                return;
            callbacks = new ArrayList<>(writeDrainedCallbacks);
            writeDrainedCallbacks.clear();
        }
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void recycleBuffers(List<WritableBuffer> buffers) {
        if (buffers != null) {
            for (WritableBuffer buffer : buffers)
                buffer.recycle();
            buffers.clear();
        }
    }
}
