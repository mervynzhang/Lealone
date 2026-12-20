/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net;

import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;

import com.lealone.net.NetBuffer.WritableBuffer;

public interface NetEventLoop {

    void setNetClient(NetClient netClient);

    NetClient getNetClient();

    void setPreferBatchWrite(boolean preferBatchWrite);

    Selector getSelector();

    void select() throws IOException;

    void select(long timeout) throws IOException;

    void register(AsyncConnection conn);

    void deregister(AsyncConnection conn);

    void wakeUp();

    void addChannel(WritableChannel channel);

    void read(SelectionKey key);

    void write();

    void write(SelectionKey key);

    void write(WritableChannel channel, WritableBuffer buffer);

    void handleSelectedKeys();

    default void checkConnectionTimeouts() {
    }

    void closeChannel(WritableChannel channel);

    void close();

    boolean isInLoop();

    boolean needWriteImmediately();

    /**
     * Whether the current thread is the event-loop thread that owns this loop's
     * selector and channel state.
     */
    default boolean isEventLoopThread() {
        return false;
    }

    /**
     * Force all buffers queued on {@code channel} to be written and report
     * whether the channel is now free of pending buffers. Used before publishing
     * local session state that must not be updated when the write only entered
     * the batch queue. Returns true when the channel has nothing left to write
     * (or the event loop performs synchronous writes).
     */
    default boolean flushPendingWrites(WritableChannel channel) {
        return true;
    }

    /**
     * Three-state flush used by session writes that must publish local state only
     * after the packet reached the socket. See
     * {@link WritableChannel#flushPendingWritesResult(Runnable)}.
     */
    default WritableChannel.FlushResult flushPendingWrites(WritableChannel channel,
            Runnable onDrained) {
        return flushPendingWrites(channel) ? WritableChannel.FlushResult.FLUSHED
                : WritableChannel.FlushResult.FAILED;
    }
}
