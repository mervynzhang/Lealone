/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net.nio;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.lealone.agent.SystemOutline;
import com.lealone.agent.SystemOutlineNode;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.MapUtils;
import com.lealone.common.util.SystemPropertyUtils;
import com.lealone.db.ConnectionSetting;
import com.lealone.db.DataBuffer;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.NetClient;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.net.WritableChannel.FlushResult;
import com.lealone.server.ProtocolServer;

public class NioEventLoop implements NetEventLoop {

    private static final Logger logger = LoggerFactory.getLogger(NioEventLoop.class);

    private final Map<WritableChannel, WritableChannel> channels = new ConcurrentHashMap<>();
    private final AtomicBoolean selecting = new AtomicBoolean(false);

    private final Scheduler scheduler;
    private final Thread eventLoopThread;
    private final NetBuffer inputBuffer;
    private final NetBuffer outputBuffer;
    private final long loopInterval;
    private final int maxPacketCountPerLoop; // 每次循环最多读取多少个数据包
    private final int maxPacketSize;

    private boolean preferBatchWrite;

    private Selector selector;
    private NetClient netClient; // 在客户端的场景才有
    private volatile boolean closing;

    public boolean isClosing() {
        return closing;
    }

    private final boolean isLoggerEnabled;
    private final boolean isDebugEnabled;

    public NioEventLoop(Scheduler scheduler, long loopInterval, Map<String, String> config) {
        this.scheduler = scheduler;
        this.eventLoopThread = scheduler.getThread();
        this.inputBuffer = scheduler.getInputBuffer();
        this.outputBuffer = scheduler.getOutputBuffer();
        this.loopInterval = loopInterval;
        // 设置过大会占用内存，有可能影响GC暂停时间
        maxPacketCountPerLoop = MapUtils.getInt(config, "max_packet_count_per_loop", 8);
        maxPacketSize = getMaxPacketSize(config);
        preferBatchWrite = MapUtils.getBoolean(config, "prefer_batch_write", true);

        isLoggerEnabled = SystemPropertyUtils.getBoolean("client_logger_enabled", true);
        isDebugEnabled = logger.isDebugEnabled() && isLoggerEnabled;
    }

    @Override
    public void setNetClient(NetClient netClient) {
        this.netClient = netClient;
    }

    @Override
    public NetClient getNetClient() {
        return netClient;
    }

    @Override
    public void setPreferBatchWrite(boolean preferBatchWrite) {
        this.preferBatchWrite = preferBatchWrite;
    }

    @Override
    public Selector getSelector() {
        // Selector.open()很慢，延迟初始化selector可以加快lealone的启动速度
        if (selector == null) {
            try {
                selector = Selector.open();
            } catch (IOException e) {
                throw DbException.convert(e);
            }
        }
        return selector;
    }

    @Override
    public void select() throws IOException {
        select(loopInterval);
    }

    private volatile boolean haveWork;

    @Override
    public void select(long timeout) throws IOException {
        if (selecting.compareAndSet(false, true)) {
            if (haveWork) {
                haveWork = false;
            } else {
                getSelector().select(timeout);
            }
            selecting.set(false);
        }
    }

    @Override
    public void wakeUp() {
        haveWork = true;
        if (selecting.compareAndSet(true, false)) {
            Selector selector = this.selector;
            if (selector != null)
                selector.wakeup();
        }
    }

    @Override
    public boolean isEventLoopThread() {
        Thread t = eventLoopThread;
        if (t != null)
            return Thread.currentThread() == t;
        return scheduler != null && scheduler == SchedulerThread.currentScheduler();
    }

    /**
     * Close a channel on the event-loop thread from another thread. Returns true
     * only when the close actually ran on the event-loop thread within the
     * timeout; callers must use a safe socket-only fallback otherwise and must
     * not touch the event loop's internal maps/buffers/selector directly.
     */
    boolean requestCloseChannel(WritableChannel channel, long timeoutMs) {
        Scheduler s = scheduler;
        if (s == null || s.isStopped() || !s.isStarted())
            return false;
        CountDownLatch done = new CountDownLatch(1);
        try {
            s.handle(() -> {
                try {
                    closeChannel(channel);
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            });
        } catch (Throwable t) {
            return false;
        }
        try {
            return done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void register(AsyncConnection conn) {
        WritableChannel channel = conn.getWritableChannel();
        try {
            SelectionKey oldKey = channel.getSelectionKey();
            if (oldKey != null && !oldKey.isValid())
                getSelector().selectNow(); // 清理上次deregister留下的已取消key
            SelectionKey key = channel.getSocketChannel().register(getSelector(), SelectionKey.OP_READ,
                    new NioAttachment(conn));
            channel.setSelectionKey(key);
            addChannel(channel);
        } catch (IOException e) {
            handleRegisterFailure(conn, channel, e);
            throw DbException.convert(e);
        } catch (IllegalStateException e) {
            // 连接已经被关闭/SelectionKey已经被cancel时, JDK会抛 CancelledKeyException 或
            // IllegalStateException("key is cancelled")。
            handleRegisterFailure(conn, channel, e);
            throw DbException.convert(e);
        }
    }

    private void handleRegisterFailure(AsyncConnection conn, WritableChannel channel, Exception e) {
        // Clean up event-loop state and the channel first, then notify the
        // connection. TcpClientConnection.close() defers session.close() when
        // called from a scheduler/event-loop thread so this path cannot block the
        // scheduler waiting for a session monitor held by a caller that is
        // waiting for this very register task.
        try {
            closeChannel(channel);
        } catch (Throwable ignored) {
        }
        channels.remove(channel);
        if (conn == null)
            return;
        try {
            conn.handleException(e);
        } catch (Throwable t) {
            // 已经清理完事件循环状态，继续向上抛出注册异常
        }
        if (!conn.isClosed()) {
            try {
                conn.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void deregister(AsyncConnection conn) {
        WritableChannel channel = conn.getWritableChannel();
        channels.remove(channel);
        try {
            SelectionKey key = channel.getSelectionKey();
            if (key == null)
                return;
            recycleInBuffer(key);
            if (key.isValid() && (key.interestOps() & SelectionKey.OP_READ) != 0) {
                key.interestOps(key.interestOps() & ~SelectionKey.OP_READ);
            }
            key.cancel();
            // 让selector立即移除已取消的key，避免重新register时抛出CancelledKeyException
            getSelector().selectNow();
        } catch (Exception e) {
            throw DbException.convert(e);
        }
    }

    @Override
    public void addChannel(WritableChannel channel) {
        channels.put(channel, channel);
    }

    private long totalReadBytes;
    private long totalWrittenBytes;

    @Override
    public void read(SelectionKey key) {
        NioAttachment attachment = (NioAttachment) key.attachment();
        AsyncConnection conn = attachment.conn;
        // 如果客户端关闭连接，服务器再次循环读数据检测到连接已经关闭就不再读取数据，避免抛出异常
        if (conn.isClosed()) {
            recycleInBuffer(attachment);
            return;
        }

        SocketChannel channel = (SocketChannel) key.channel();
        int packetLength = attachment.packetLength; // 看看是不是上一次记下的packetLength
        int recyclePos = -1;
        try {
            if (conn.getPacketLengthByteCount() <= 0) { // http server自己读取数据
                conn.handle(null, false);
                return;
            }

            // 继续读上一个未读完的包
            if (attachment.inBuffer != null) {
                NetBuffer inBuffer = attachment.inBuffer;
                ByteBuffer buffer = inBuffer.getByteBuffer();
                if (!read(conn, channel, buffer) || buffer.remaining() > 0) {
                    if (conn.isClosed())
                        recycleInBuffer(attachment);
                    return;
                } else {
                    attachment.inBuffer = null;
                    attachment.packetLength = 0;
                    buffer.flip();
                    if (packetLength == -1) { // 上次连packetLength都没有读出来，先计算packetLength
                        try {
                            packetLength = conn.getPacketLength(buffer);
                            // 这里要区分"包头没读全"和"payload长度就是0"：
                            // 读完包头后packetLength == 0表示这个包已经完整，必须马上交给conn.handle，
                            // 不能留到下面用 packetLength != 0 来判断是否还有未处理的包，
                            // 否则这个包会被当成"还没读到packetLength"而永久丢掉。
                            // 不能改用某个特殊值记状态，因为0是合法的payload长度。
                            checkPacketLength(maxPacketSize, packetLength);
                            if (packetLength == 0)
                                conn.handle(inBuffer, false);
                        } finally {
                            inBuffer.recycle();
                        }
                    } else {
                        try {
                            conn.handle(inBuffer, false);
                        } finally {
                            inBuffer.recycle();
                        }
                        return;
                    }
                }
            }

            // 以下是正常从全局inputBuffer中读数据

            NetBuffer inputBuffer = this.inputBuffer;
            ByteBuffer buffer = inputBuffer.getByteBuffer();
            if (buffer.remaining() == 0) {
                if (inputBuffer.getPacketCount() > 0) {
                    inputBuffer.getDataBuffer().growCapacity(DataBuffer.MIN_GROW);
                } else if (nestCount > 1) { // 嵌套读
                    inputBuffer = new NetBuffer(DataBuffer.createDirect());
                } else {
                    DbException.throwInternalError();
                }
                buffer = inputBuffer.getByteBuffer();
            }

            int start = buffer.position();
            recyclePos = start;
            if (!read(conn, channel, buffer)) {
                if (packetLength != 0)
                    attachment.packetLength = packetLength; // 记下packetLength
                return;
            }
            buffer.flip();
            if (start != 0)
                buffer.position(start); // 从上一个包的后续位置开始读

            while (true) {
                int remaining = buffer.remaining();
                if (remaining == 0) {
                    inputBuffer.recycle(recyclePos);
                    return;
                }
                // 读packetLength
                if (packetLength <= 0) {
                    // 每次循环重新取一次，一些实现会返回不同的值
                    int packetLengthByteCount = conn.getPacketLengthByteCount();
                    if (remaining >= packetLengthByteCount) {
                        packetLength = conn.getPacketLength(buffer);
                        remaining = buffer.remaining();
                    } else {
                        // 可用字节还不够读packetLength
                        attachment.packetLength = -1;
                        attachment.inBuffer = inputBuffer.createReadableBuffer(buffer.position(),
                                packetLengthByteCount);
                        attachment.inBuffer.position(remaining);
                        return;
                    }
                }
                if (remaining >= packetLength) {
                    int nextPos = buffer.position() + packetLength;
                    checkPacketLength(maxPacketSize, packetLength);
                    conn.handle(inputBuffer, false);
                    // 如果没有完整读完一个包，直接跳过剩余的
                    if (buffer.position() != nextPos)
                        buffer.position(nextPos);
                    packetLength = 0;
                    attachment.packetLength = 0;
                } else {
                    if (packetLength != 0) {
                        checkPacketLength(maxPacketSize, packetLength);
                        attachment.packetLength = packetLength; // 记下packetLength
                    }
                    if (remaining == 0) {
                        inputBuffer.recycle(recyclePos);
                    } else {
                        start = buffer.position();
                        // 如果是因为容量不够，扩容后再读一次
                        if (buffer.capacity() - start < packetLength) {
                            buffer = inputBuffer.getDataBuffer().growCapacity(packetLength);
                            buffer.position(start + remaining); // 从新的位置开始读
                            if (read(conn, channel, buffer)) {
                                buffer.flip();
                                buffer.position(start);
                                continue;
                            } else {
                                buffer.position(start); // 恢复位置
                            }
                        }
                        attachment.inBuffer = inputBuffer.createReadableBuffer(start, packetLength);
                        attachment.inBuffer.position(remaining);
                    }
                    return;
                }
            }
        } catch (Exception e) {
            // 发生异常时释放当前连接在共享inputBuffer中已经占用的内存
            if (recyclePos != -1)
                inputBuffer.recycle(recyclePos);
            recycleInBuffer(attachment);
            handleReadException(e, key);
        }
    }

    private boolean read(AsyncConnection conn, SocketChannel channel, ByteBuffer buffer)
            throws IOException {
        int readBytes = channel.read(buffer);
        if (readBytes > 0) {
            if (isDebugEnabled) {
                totalReadBytes += readBytes;
                logger.debug("total read bytes: " + totalReadBytes);
            }
            return true;
        } else {
            // 客户端非正常关闭时，可能会触发JDK的bug，导致run方法死循环，selector.select不会阻塞
            // netty框架在下面这个方法的代码中有自己的不同解决方案
            // io.netty.channel.nio.NioEventLoop.processSelectedKey
            if (readBytes < 0) {
                if (isDebugEnabled) {
                    logger.debug("socket channel closed: " + channel.getRemoteAddress());
                }
                conn.close();
            }
            return false;
        }
    }

    @Override
    public void write() {
        if (outputBuffer.getPacketCount() > 0) {
            // channels is a ConcurrentHashMap: closeChannel() may remove entries
            // while another thread closes a channel, which must not throw CME
            // into the event loop.
            for (WritableChannel channel : channels.keySet()) {
                batchWrite(channel);
            }
        }
    }

    @Override
    public void write(SelectionKey key) {
        WritableChannel channel = ((NioAttachment) key.attachment()).conn.getWritableChannel();
        batchWrite(channel);
    }

    @Override
    public void write(WritableChannel channel, WritableBuffer buffer) {
        if (DbException.ASSERT) {
            DbException.assertTrue(scheduler == SchedulerThread.currentScheduler());
        }
        if (channel == null) {
            recycleBuffer(buffer);
            return;
        }
        if (channel.isClosed()) {
            // 通道关闭了，recycle 后通知连接清理，不能静默丢包留下 pending 回调
            recycleBuffer(buffer);
            handleChannelFailure(channel, channel.getSelectionKey(),
                    new IOException("channel closed while writing"));
            return;
        }
        if (channel.isWritesPausedForBio()) {
            // A caller-driven toBio flush loop owns draining this channel; queue
            // the buffer in order without letting the event loop write it behind
            // the flush loop's back.
            channel.addBuffer(buffer);
            return;
        }
        boolean writeImmediately;
        List<WritableBuffer> channelBuffers = channel.getBuffers();
        int size = channelBuffers == null ? 0 : channelBuffers.size();
        if (size > maxPacketCountPerLoop) {
            channel.addBuffer(buffer);
            batchWrite(channel);
            return;
        } else if (scheduler.isBusy()) {
            writeImmediately = false;
        } else {
            writeImmediately = !preferBatchWrite;
        }
        if (writeImmediately) {
            if (size > 0) { // 前面可能攒了一批
                channel.addBuffer(buffer);
                batchWrite(channel);
                return;
            }
            SelectionKey key = channel.getSelectionKey();
            if (key != null && key.isValid()) {
                if (write(key, channel.getSocketChannel(), buffer))
                    return;
            } else {
                recycleBuffer(buffer);
                // The channel cannot be written anymore; fail the connection so
                // pending callbacks observe the failure instead of losing the packet.
                handleChannelFailure(channel, key,
                        new IOException("invalid selection key while writing to channel"));
                return;
            }
        }
        // 如果没有写完留到后面再写
        channel.addBuffer(buffer);
    }

    private void recycleBuffer(WritableBuffer buffer) {
        if (buffer != null) {
            buffer.recycle();
        }
    }

    private void batchWrite(WritableChannel channel) {
        if (channel == null)
            return;
        SelectionKey key = channel.getSelectionKey();
        if (channel.isClosed()) {
            handleChannelFailure(channel, key,
                    new IOException("channel closed during batch write"));
            return;
        }
        if (channel.isWritesPausedForBio()) {
            // Suppress background writes while the caller-driven flush loop
            // explicitly drains this channel; clear OP_WRITE so the shared
            // event loop does not spin on an always-ready key.
            clearOpWrite(key);
            return;
        }
        List<WritableBuffer> buffers = channel.getBuffers();
        if (buffers == null || buffers.isEmpty()) {
            // A previous partial batch may have left OP_WRITE registered even
            // though there is nothing left to write (for example the last bytes
            // were drained through another path). Clear it so the selector does
            // not keep waking the shared event loop for an always-ready key.
            clearOpWrite(key);
            return;
        }
        if (key == null || !key.isValid()) {
            // Recycle pending buffers and fail/close the connection: leaving a
            // closed channel TcpClientConnection in the pool or silently dropping
            // its queued packets would strand pending callbacks.
            handleChannelFailure(channel, key,
                    new IOException("invalid selection key during batch write"));
            return;
        }
        batchWrite(key, channel.getSocketChannel(), buffers);
        if (channel instanceof NioWritableChannel)
            ((NioWritableChannel) channel).runWriteDrainedCallbacksIfDrained();
    }

    @Override
    public boolean flushPendingWrites(WritableChannel channel) {
        return flushPendingWrites(channel, null) == FlushResult.FLUSHED;
    }

    @Override
    public FlushResult flushPendingWrites(WritableChannel channel, Runnable onDrained) {
        if (channel == null)
            return FlushResult.FAILED;
        if (isEventLoopThread())
            return flushPendingWritesOnLoop(channel, onDrained);
        Scheduler s = scheduler;
        if (s == null || s.isStopped() || !s.isStarted())
            return FlushResult.FAILED;
        CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<FlushResult> result = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            s.handle(() -> {
                try {
                    result.set(flushPendingWritesOnLoop(channel, onDrained));
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            });
        } catch (Throwable t) {
            return FlushResult.FAILED;
        }
        try {
            if (!done.await(FLUSH_DISPATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                return FlushResult.FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FlushResult.FAILED;
        }
        FlushResult r = result.get();
        return r != null ? r : FlushResult.FAILED;
    }

    private static final long FLUSH_DISPATCH_TIMEOUT_MS = 2_000;

    private FlushResult flushPendingWritesOnLoop(WritableChannel channel, Runnable onDrained) {
        SelectionKey key = channel.getSelectionKey();
        if (channel.isClosed()) {
            handleChannelFailure(channel, key,
                    new IOException("channel closed while flushing writes"));
            return FlushResult.FAILED;
        }
        AsyncConnection conn = connectionOf(channel, key);
        if (isConnectionWriteFailed(conn)) {
            handleChannelFailure(channel, key,
                    new IOException("connection failed while flushing writes"));
            return FlushResult.FAILED;
        }
        List<WritableBuffer> buffers = channel.getBuffers();
        if (buffers == null || buffers.isEmpty()) {
            clearOpWrite(key);
            if (channel instanceof NioWritableChannel)
                ((NioWritableChannel) channel).runWriteDrainedCallbacksIfDrained();
            return FlushResult.FLUSHED;
        }
        if (key == null || !key.isValid()) {
            handleChannelFailure(channel, key,
                    new IOException("invalid selection key while flushing writes"));
            return FlushResult.FAILED;
        }
        batchWrite(key, channel.getSocketChannel(), buffers);
        if (channel.isClosed())
            return FlushResult.FAILED;
        if (key != null && !key.isValid()) {
            handleChannelFailure(channel, key,
                    new IOException("selection key invalid during flush writes"));
            return FlushResult.FAILED;
        }
        conn = connectionOf(channel, key);
        if (isConnectionWriteFailed(conn)) {
            handleChannelFailure(channel, key,
                    new IOException("connection failed during flush writes"));
            return FlushResult.FAILED;
        }
        if (channel instanceof NioWritableChannel)
            ((NioWritableChannel) channel).runWriteDrainedCallbacksIfDrained();
        List<WritableBuffer> remaining = channel.getBuffers();
        if (remaining == null || remaining.isEmpty())
            return FlushResult.FLUSHED;
        // Normal EAGAIN/partial write: the remaining buffers stay queued in order
        // and OP_WRITE is registered by batchWrite(). Register the completion
        // callback on the event-loop thread so it cannot race with a drain.
        if (onDrained != null && channel instanceof NioWritableChannel)
            ((NioWritableChannel) channel).addWriteDrainedCallback(onDrained);
        return FlushResult.BACKPRESSURE;
    }

    private static boolean isConnectionWriteFailed(AsyncConnection conn) {
        if (conn == null)
            return false;
        if (conn.isClosed())
            return true;
        if (conn instanceof TcpClientConnection)
            return ((TcpClientConnection) conn).getPendingException() != null;
        return false;
    }

    private static AsyncConnection connectionOf(WritableChannel channel, SelectionKey key) {
        if (key != null && key.attachment() instanceof NioAttachment)
            return ((NioAttachment) key.attachment()).conn;
        if (channel instanceof NioWritableChannel)
            return ((NioWritableChannel) channel).getAsyncConnection();
        return null;
    }

    /**
     * Recycle a channel's buffers, remove it from the event loop, close its
     * socket/channel and propagate the failure to its connection so pending
     * callbacks and the connection pool are cleaned up.
     */
    private void handleChannelFailure(WritableChannel channel, SelectionKey key,
            Exception failure) {
        if (channel == null)
            return;
        recycleInBuffer(key);
        closeChannel(channel);
        AsyncConnection conn = connectionOf(channel, key);
        if (conn != null) {
            if (!conn.isClosed()) {
                try {
                    conn.handleException(failure);
                } catch (Throwable ignored) {
                }
            }
            // Fail pending callbacks/clean the pool even when no NetClient was
            // attached (tests or partially initialized connections); a failed NIO
            // channel must never leave an open TcpClientConnection behind.
            if (!conn.isClosed()) {
                try {
                    conn.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void batchWrite(SelectionKey key, SocketChannel channel, List<WritableBuffer> list) {
        int index = 0;
        int remaining = 0;
        ByteBuffer[] buffers = new ByteBuffer[list.size()];
        Iterator<WritableBuffer> iterator = list.iterator();
        while (iterator.hasNext()) {
            WritableBuffer buffer = iterator.next();
            remaining += buffer.getByteBuffer().remaining();
            buffers[index++] = buffer.getByteBuffer();
        }
        try {
            while (remaining > 0) {
                long written = channel.write(buffers);
                remaining -= written;
                if (written <= 0) {
                    if (!key.isValid()) {
                        handleWriteException(
                                new IOException("selection key invalid during batch write"), key);
                        return;
                    }
                    setOpWrite(key);
                    return; // 还没有写完
                }
            }
        } catch (IOException e) {
            handleWriteException(e, key);
        }
        NioWritableChannel.recycleBuffers(list);
        // All queued bytes were written: OP_WRITE must be removed, otherwise the
        // socket stays writable-ready forever and the shared event loop spins at
        // 100% CPU even after the backpressure has drained.
        clearOpWrite(key);
    }

    private static void setOpWrite(SelectionKey key) {
        if (key == null)
            return;
        try {
            if (key.isValid() && (key.interestOps() & SelectionKey.OP_WRITE) == 0) {
                key.interestOps(key.interestOps() | SelectionKey.OP_WRITE);
            }
        } catch (CancelledKeyException ignored) {
        }
    }

    private static void clearOpWrite(SelectionKey key) {
        if (key == null)
            return;
        try {
            if (key.isValid() && (key.interestOps() & SelectionKey.OP_WRITE) != 0) {
                key.interestOps(key.interestOps() & ~SelectionKey.OP_WRITE);
            }
        } catch (CancelledKeyException ignored) {
        }
    }

    void onChannelWritesResumed(WritableChannel channel) {
        if (channel == null)
            return;
        Scheduler s = scheduler;
        if (s != null && !s.isStopped()) {
            try {
                s.handle(() -> {
                    resumeChannelWriteOnLoop(channel);
                    wakeUp();
                });
                return;
            } catch (Throwable ignored) {
            }
        }
        if (isEventLoopThread())
            resumeChannelWriteOnLoop(channel);
    }

    private void resumeChannelWriteOnLoop(WritableChannel channel) {
        if (channel == null || channel.isClosed() || channel.isWritesPausedForBio())
            return;
        SelectionKey key = channel.getSelectionKey();
        if (key == null)
            return;
        List<WritableBuffer> buffers = channel.getBuffers();
        if (buffers != null && !buffers.isEmpty())
            setOpWrite(key);
    }

    private boolean write(SelectionKey key, SocketChannel channel, WritableBuffer buffer) {
        SystemOutline.createNode(SystemOutlineNode.NioEventLoop_write);
        ByteBuffer bb = buffer.getByteBuffer();
        int remaining = bb.remaining();
        try {
            // 一定要用while循环来写，否则会丢数据！
            while (remaining > 0) {
                long written = channel.write(bb);
                remaining -= written;
                if (written <= 0) {
                    if (!key.isValid()) {
                        recycleBuffer(buffer);
                        handleWriteException(
                                new IOException("selection key invalid during write"), key);
                        return true;
                    }
                    setOpWrite(key);
                    return false; // 还没有写完
                }
                if (isDebugEnabled) {
                    totalWrittenBytes += written;
                    logger.debug(("total written bytes: " + totalWrittenBytes));
                }
            }
            recycleBuffer(buffer);
            // 还是要检测key是否是有效的，否则会抛CancelledKeyException
            clearOpWrite(key);
        } catch (IOException e) {
            recycleBuffer(buffer);
            handleWriteException(e, key);
        }
        return true;
    }

    private int nestCount;

    @Override
    public boolean isInLoop() {
        return nestCount > 0;
    }

    @Override
    public void checkConnectionTimeouts() {
        Selector selector = this.selector;
        if (selector == null || !selector.isOpen()) {
            return;
        }
        long now = System.currentTimeMillis();
        ArrayList<SelectionKey> expired = null;
        try {
            for (SelectionKey key : selector.keys()) {
                Object attachment = key.attachment();
                if (attachment instanceof NioNetClient.ConnectionAttachment
                        && ((NioNetClient.ConnectionAttachment) attachment).connectDeadlineMillis > 0
                        && now >= ((NioNetClient.ConnectionAttachment) attachment).connectDeadlineMillis) {
                    if (expired == null) {
                        expired = new ArrayList<>();
                    }
                    expired.add(key);
                }
            }
        } catch (Throwable ignore) {
        }
        if (expired == null) {
            return;
        }
        for (int i = 0; i < expired.size(); i++) {
            SelectionKey key = expired.get(i);
            Object attachment = key.attachment();
            NioNetClient.ConnectionAttachment pendingConnect = attachment instanceof NioNetClient.ConnectionAttachment
                    ? (NioNetClient.ConnectionAttachment) attachment
                    : null;
            try {
                key.channel().close();
            } catch (Throwable ignore) {
            }
            try {
                key.cancel();
            } catch (Throwable ignore) {
            }
            recycleInBuffer(key);
            if (pendingConnect != null) {
                try {
                    pendingConnect.fail(new SocketTimeoutException("Connect timed out"));
                } catch (Throwable ignore) {
                }
            }
        }
    }

    @Override
    public void handleSelectedKeys() {
        Set<SelectionKey> keys = getSelector().selectedKeys();
        if (!keys.isEmpty()) {
            if (nestCount > 0) {
                keys = new HashSet<>(keys); // 复制一份，避免并发修改异常
            }
            nestCount++;
            try {
                handleSelectedKeys(keys);
            } finally {
                nestCount--;
            }
        }
    }

    private void handleSelectedKeys(Set<SelectionKey> keys) {
        Iterator<SelectionKey> iterator = keys.iterator();
        while (iterator.hasNext()) {
            SelectionKey key = iterator.next();
            if (key.isValid()) {
                int readyOps = key.readyOps();
                if ((readyOps & SelectionKey.OP_READ) != 0) {
                    read(key);
                } else if ((readyOps & SelectionKey.OP_WRITE) != 0) {
                    write(key);
                } else if ((readyOps & SelectionKey.OP_ACCEPT) != 0) {
                    ProtocolServer server = (ProtocolServer) key.attachment();
                    if (server != null)
                        server.accept(scheduler);
                } else if ((readyOps & SelectionKey.OP_CONNECT) != 0) {
                    netClient.connectionEstablished(scheduler, this, key);
                } else {
                    recycleInBuffer(key);
                    key.cancel();
                }
            } else {
                handleInvalidSelectionKey(key,
                        new IOException("selection key is no longer valid"));
            }
            iterator.remove();
        }
    }

    private void handleInvalidSelectionKey(SelectionKey key, Exception failure) {
        Object attachment = key.attachment();
        if (attachment instanceof NioAttachment) {
            AsyncConnection conn = ((NioAttachment) attachment).conn;
            if (conn != null) {
                handleChannelFailure(conn.getWritableChannel(), key, failure);
                return;
            }
        }
        NioNetClient.ConnectionAttachment pendingConnect = null;
        if (attachment instanceof NioNetClient.ConnectionAttachment) {
            pendingConnect = (NioNetClient.ConnectionAttachment) attachment;
            try {
                key.channel().close();
            } catch (Throwable ignored) {
            }
        }
        recycleInBuffer(key);
        try {
            key.cancel();
        } catch (Throwable ignored) {
        }
        if (pendingConnect != null) {
            try {
                pendingConnect.fail(failure);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void closeChannel(WritableChannel channel) {
        if (channel == null) {
            return;
        }
        SelectionKey key = channel.getSelectionKey();
        if (key != null)
            recycleInBuffer(key);
        channels.remove(channel);
        NioWritableChannel.recycleBuffers(channel.getBuffers());
        if (key != null) {
            try {
                if (key.isValid())
                    key.cancel();
            } catch (Throwable ignored) {
            }
        }
        closeChannelSilently(channel);
    }

    @Override
    public void close() {
        closing = true;
        try {
            // 正常关闭SocketChannel，避免让server端捕获到异常关闭信息
            // copy一份channels.keySet()，避免ConcurrentModificationException
            for (WritableChannel channel : new ArrayList<>(channels.keySet())) {
                closeChannel(channel);
            }
        } catch (Throwable t) {
        }
        java.util.List<NioNetClient.ConnectionAttachment> pendingConnects = new ArrayList<>();
        if (this.selector != null) {
            try {
                Selector selector = this.selector;
                try {
                    for (SelectionKey key : new ArrayList<>(selector.keys())) {
                        Object attachment = key.attachment();
                        if (attachment instanceof NioNetClient.ConnectionAttachment) {
                            pendingConnects
                                    .add((NioNetClient.ConnectionAttachment) attachment);
                            try {
                                key.channel().close();
                            } catch (Throwable ignored) {
                            }
                            try {
                                key.cancel();
                            } catch (Throwable ignored) {
                            }
                            recycleInBuffer(key);
                        }
                    }
                } catch (Throwable t) {
                }
                this.selector = null;
                selector.wakeup();
                selector.close();
            } catch (Throwable t) {
            }
        }
        if (this.netClient != null) {
            try {
                NetClient netClient = this.netClient;
                this.netClient = null;
                netClient.close();
            } catch (Throwable t) {
            }
        }
        IOException failure = new IOException(
                "scheduler stopped before connection was established");
        for (int i = 0; i < pendingConnects.size(); i++) {
            try {
                pendingConnects.get(i).fail(failure);
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleReadException(Exception e, SelectionKey key) {
        handleException("read", e, key);
    }

    private void handleWriteException(Exception e, SelectionKey key) {
        handleException("write", e, key);
    }

    private void handleException(String operation, Exception e, SelectionKey key) {
        Object attachment = key.attachment();
        NioAttachment nioAttachment = attachment instanceof NioAttachment
                ? (NioAttachment) attachment
                : null;
        if (nioAttachment == null) {
            recycleInBuffer(key);
            try {
                key.cancel();
            } catch (Throwable ignored) {
            }
            return;
        }
        recycleInBuffer(nioAttachment);
        AsyncConnection conn = nioAttachment.conn;
        if (conn == null) {
            try {
                key.cancel();
            } catch (Throwable ignored) {
            }
            return;
        }
        if (operation != null && isLoggerEnabled)
            logger.warn("Failed to " + operation + " remote address[" + conn.getHostAndPort() + "]: "
                    + e.getMessage());
        handleChannelFailure(conn.getWritableChannel(), key, e);
    }

    private static void recycleInBuffer(SelectionKey key) {
        if (key != null) {
            Object attachment = key.attachment();
            if (attachment instanceof NioAttachment)
                recycleInBuffer((NioAttachment) attachment);
        }
    }

    private static void recycleInBuffer(NioAttachment attachment) {
        if (attachment != null) {
            NetBuffer inBuffer = attachment.inBuffer;
            if (inBuffer != null) {
                attachment.inBuffer = null;
                attachment.packetLength = 0;
                inBuffer.recycle();
            }
        }
    }

    static void closeChannelSilently(WritableChannel channel) {
        if (channel != null) {
            try {
                Socket socket = channel.getSocketChannel().socket();
                if (socket != null) {
                    socket.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                channel.close();
            } catch (Throwable e) {
            }
        }
    }

    public static int getMaxPacketSize(Map<String, String> config) {
        return MapUtils.getInt(config, ConnectionSetting.MAX_PACKET_SIZE.name(), 16 * 1024 * 1024);
    }

    public static void checkPacketLength(int maxPacketSize, int packetLength) throws IOException {
        // 负长度(比如PG包头里length < 4)会让后面 buffer.position() 往回退，
        // 把payload/后续包头当成本包的包头重新解析，必须当成协议错误拒绝。
        if (packetLength < 0)
            throw new IOException("Invalid packet length: " + packetLength);
        if (packetLength > maxPacketSize)
            throw new IOException(
                    "Packet too large, maxPacketSize: " + maxPacketSize + ", receive: " + packetLength);
    }

    @Override
    public boolean needWriteImmediately() {
        return outputBuffer.getPacketCount() > maxPacketCountPerLoop;
    }
}
