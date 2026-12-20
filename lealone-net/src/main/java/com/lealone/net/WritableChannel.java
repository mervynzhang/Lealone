/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net;

import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.List;

import com.lealone.net.NetBuffer.WritableBuffer;

public interface WritableChannel {

    /**
     * Result of forcing pending writes out on a channel.
     * <ul>
     * <li>{@link #FLUSHED}: all queued buffers have been handed to the socket.</li>
     * <li>{@link #BACKPRESSURE}: the socket accepted only part of the data (or
     * returned 0) and the remaining buffers stay queued in order for OP_WRITE;
     * this is normal flow control, not a connection failure.</li>
     * <li>{@link #FAILED}: the write cannot continue (channel closed, selection
     * key invalid, or the connection recorded a write failure).</li>
     * </ul>
     */
    enum FlushResult {
        FLUSHED, BACKPRESSURE, FAILED
    }

    String getHost();

    int getPort();

    String getLocalHost();

    int getLocalPort();

    void setInputBuffer(NetBuffer inputBuffer);

    default NetBuffer getInputBuffer() {
        return null;
    }

    default List<WritableBuffer> getBuffers() {
        return null;
    }

    default void addBuffer(WritableBuffer buffer) {
    }

    default boolean isBio() {
        return false;
    }

    default SocketChannel getSocketChannel() {
        throw new UnsupportedOperationException("getSocketChannel");
    }

    default NetEventLoop getEventLoop() {
        return null;
    }

    default void setEventLoop(NetEventLoop eventLoop) {
    }

    /**
     * Temporarily pause background event-loop writes for a channel while a
     * caller-driven NIO -> BIO flush loop explicitly drains its queued buffers.
     * The shared scheduler keeps running; only this channel's background
     * OP_WRITE handling is suppressed.
     */
    default void pauseWritesForBio() {
    }

    default void resumeWritesForBio() {
    }

    default boolean isWritesPausedForBio() {
        return false;
    }

    default SelectionKey getSelectionKey() {
        return null;
    }

    default void setSelectionKey(SelectionKey selectionKey) {
    }

    boolean isClosed();

    void close();

    void read();

    void write(WritableBuffer buffer);

    /**
     * Force pending writes on this channel out and report whether there are no
     * buffers left queued. BIO channels write synchronously, so success means
     * the data was already handed to the socket.
     */
    default boolean flushPendingWrites() {
        return true;
    }

    /**
     * Three-state version of {@link #flushPendingWrites()}. The default maps the
     * legacy boolean contract (false = failed) so existing channels keep their
     * behavior.
     */
    default FlushResult flushPendingWritesResult() {
        return flushPendingWrites() ? FlushResult.FLUSHED : FlushResult.FAILED;
    }

    /**
     * Same as {@link #flushPendingWritesResult()} but, when the result is
     * {@link FlushResult#BACKPRESSURE}, {@code onDrained} is registered so it runs
     * once the queued buffers have actually been written (on the event-loop
     * thread). The callback is never invoked for {@link FlushResult#FAILED}, and
     * is not invoked on {@link FlushResult#FLUSHED} (the caller runs it itself
     * after its own failure checks). Channels that cannot track deferred writes do
     * not return {@code BACKPRESSURE}.
     */
    default FlushResult flushPendingWritesResult(Runnable onDrained) {
        return flushPendingWritesResult();
    }
}
