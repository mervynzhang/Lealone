/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net.nio;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.lealone.db.ConnectionSetting;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.async.AsyncCallback;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.net.AsyncConnection;
import com.lealone.net.AsyncConnectionManager;
import com.lealone.net.AsyncConnectionPool;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetClientBase;
import com.lealone.net.NetEventLoop;
import com.lealone.net.NetFactory;
import com.lealone.net.NetNode;
import com.lealone.net.TcpClientConnection;
import com.lealone.common.util.MapUtils;

public class NioNetClient extends NetClientBase {

    // 用户显式配置了 SOCKET_SEND_BUFFER_SIZE 时以用户配置为准, 不再自适应上调;
    // 没配置时连接先用默认 8k, 遇到大于 32k 的单个待发送缓冲再上调到 64k。
    static boolean isAdaptiveSendBuffer(Map<String, String> config) {
        return config == null || !config.containsKey(ConnectionSetting.SOCKET_SEND_BUFFER_SIZE.name());
    }

    static class ConnectionAttachment {
        private AsyncConnectionManager connectionManager;
        private InetSocketAddress inetSocketAddress;
        private AsyncCallback<AsyncConnection> ac;
        private int maxSharedSize;
        private boolean shared;
        private boolean adaptiveSendBuffer;
        private int maxPacketSize;
        long connectDeadlineMillis;
        private final AtomicBoolean acCompleted = new AtomicBoolean();

        void complete(AsyncConnection conn) {
            if (ac != null && acCompleted.compareAndSet(false, true))
                ac.setAsyncResult(conn);
        }

        void fail(Throwable e) {
            if (ac != null && acCompleted.compareAndSet(false, true))
                ac.setAsyncResult(e);
        }
    }

    @Override
    protected void createConnectionInternal(Map<String, String> config, NetNode node, //
            AsyncConnectionManager connectionManager, AsyncCallback<AsyncConnection> ac,
            Scheduler scheduler) {
        SocketChannel channel = null;
        ConnectionAttachment attachment = null;
        AsyncConnection conn = null;
        InetSocketAddress inetSocketAddress = node.getInetSocketAddress();
        boolean block = NetFactory.isBio(config);
        if (!block && scheduler == null) {
            if (ac != null) {
                ac.setAsyncResult(new IOException("scheduler is null"));
            }
            return;
        }
        if (!block && scheduler != null) {
            NetEventLoop eventLoop = (NetEventLoop) scheduler.getNetEventLoop();
            if (eventLoop instanceof NioEventLoop && ((NioEventLoop) eventLoop).isClosing()) {
                if (ac != null) {
                    ac.setAsyncResult(new IOException("event loop is closing"));
                }
                return;
            }
        }
        try {
            channel = SocketChannel.open();
            channel.configureBlocking(block);
            initSocket(channel.socket(), config);

            if (block) {
                int networkTimeout = MapUtils.getInt(config,
                        ConnectionSetting.NETWORK_TIMEOUT.name(),
                        Constants.DEFAULT_NETWORK_TIMEOUT);
                if (networkTimeout > 0) {
                    channel.socket().connect(inetSocketAddress, networkTimeout);
                } else {
                    channel.connect(inetSocketAddress);
                }
                NioWritableChannel writableChannel = new NioWritableChannel(null, channel);
                writableChannel.setAdaptiveSendBuffer(isAdaptiveSendBuffer(config));
                writableChannel.setMaxPacketSize(NioEventLoop.getMaxPacketSize(config));
                if (connectionManager != null) {
                    conn = connectionManager.createConnection(writableChannel, false, scheduler);
                } else {
                    NetBuffer inBuffer = new NetBuffer(DataBuffer.createDirect());
                    NetBuffer outBuffer = new NetBuffer(DataBuffer.createDirect());
                    conn = new TcpClientConnection(writableChannel, this, 1, false, inBuffer,
                            outBuffer);
                    writableChannel.setInputBuffer(inBuffer);
                }
                writableChannel.setAsyncConnection(conn);
                conn.setInetSocketAddress(inetSocketAddress);
                if (connectionManager == null || !connectionManager.addConnectionLazy())
                    addConnection(inetSocketAddress, conn);
                AsyncConnection established = conn;
                conn = null;
                ac.setAsyncResult(established);
            } else {
                NetEventLoop eventLoop = (NetEventLoop) scheduler.getNetEventLoop();
                if (eventLoop == null) {
                    if (ac != null) {
                        ac.setAsyncResult(new IOException("event loop is null"));
                    }
                    channel.close();
                    return;
                }
                attachment = new ConnectionAttachment();
                attachment.connectionManager = connectionManager;
                attachment.inetSocketAddress = inetSocketAddress;
                attachment.ac = ac;
                attachment.maxSharedSize = AsyncConnectionPool.getMaxSharedSize(config);
                attachment.shared = AsyncConnectionPool.isShared(config);
                attachment.adaptiveSendBuffer = isAdaptiveSendBuffer(config);
                attachment.maxPacketSize = NioEventLoop.getMaxPacketSize(config);
                int connectTimeout = MapUtils.getInt(config,
                        ConnectionSetting.NETWORK_TIMEOUT.name(),
                        Constants.DEFAULT_NETWORK_TIMEOUT);
                if (connectTimeout > 0 && connectTimeout < Integer.MAX_VALUE) {
                    attachment.connectDeadlineMillis = System.currentTimeMillis() + connectTimeout;
                }
                channel.register(eventLoop.getSelector(), SelectionKey.OP_CONNECT, attachment);
                channel.connect(inetSocketAddress);
                // 如果前面已经在执行事件循环，此时就不能再次进入事件循环
                // 否则两次删除SelectionKey会出现java.util.ConcurrentModificationException
                if (!eventLoop.isInLoop()) {
                    if (eventLoop.getSelector().selectNow() > 0) {
                        eventLoop.handleSelectedKeys();
                    }
                }
            }
        } catch (Exception e) {
            if (ac.getAsyncResult() == null) {
                try {
                    if (conn != null)
                        conn.close();
                    else if (channel != null)
                        channel.close();
                } catch (Throwable ignored) {
                }
                if (attachment != null)
                    attachment.fail(e);
                else
                    ac.setAsyncResult(e);
            }
        }
    }

    @Override
    public void connectionEstablished(Scheduler scheduler, NetEventLoop eventLoop, SelectionKey key) {
        SocketChannel channel = (SocketChannel) key.channel();
        if (!channel.isConnected() && !channel.isConnectionPending())
            return;
        ConnectionAttachment attachment = (ConnectionAttachment) key.attachment();
        AsyncConnection conn = null;
        try {
            if (channel.isConnectionPending()) {
                channel.finishConnect();
            }
            NioWritableChannel writableChannel = new NioWritableChannel(scheduler, channel);
            writableChannel.setAdaptiveSendBuffer(attachment.adaptiveSendBuffer);
            writableChannel.setMaxPacketSize(attachment.maxPacketSize);
            writableChannel.setSelectionKey(key);
            if (attachment.connectionManager != null) {
                conn = attachment.connectionManager.createConnection(writableChannel, false, scheduler);
            } else {
                NetBuffer inBuffer = scheduler.getInputBuffer();
                NetBuffer outBuffer = scheduler.getOutputBuffer();
                conn = new TcpClientConnection(writableChannel, this, attachment.maxSharedSize,
                        attachment.shared, inBuffer, outBuffer);
                writableChannel.setInputBuffer(inBuffer);
            }
            writableChannel.setAsyncConnection(conn);
            eventLoop.addChannel(writableChannel);
            conn.setInetSocketAddress(attachment.inetSocketAddress);
            if (attachment.connectionManager == null
                    || !attachment.connectionManager.addConnectionLazy())
                addConnection(attachment.inetSocketAddress, conn);
            // Finish all selection-key setup before publishing the connection:
            // completing ac first and then failing in interestOps/register would
            // invoke the callback twice and leak the half-initialized connection.
            key.interestOps(key.interestOps() & ~SelectionKey.OP_CONNECT);
            key.attach(null);
            // 连接创建成功后在SelectionKey里重新携带一个更简单的NioAttachment，老的ConnectionAttachment会被GC掉
            channel.register(eventLoop.getSelector(), SelectionKey.OP_READ, new NioAttachment(conn));
        } catch (Throwable e) {
            try {
                key.attach(null);
            } catch (Throwable ignored) {
            }
            try {
                if (key.isValid())
                    key.cancel();
            } catch (Throwable ignored) {
            }
            if (conn != null) {
                try {
                    conn.close();
                } catch (Throwable ignored) {
                }
            } else {
                try {
                    channel.close();
                } catch (Throwable ignored) {
                }
            }
            attachment.fail(e);
            return;
        }
        attachment.complete(conn);
    }
}
