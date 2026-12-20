/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net.nio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.EOFException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;

import org.junit.Test;

import com.lealone.db.DataBuffer;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.WritableChannel;

public class NioWritableChannelReadTest {

    private static final class TestConnection extends AsyncConnection {
        volatile Exception exception;

        TestConnection(WritableChannel writableChannel) {
            super(writableChannel, true);
        }

        @Override
        public void handle(NetBuffer buffer, boolean autoRecycle) {
        }

        @Override
        public void handleException(Exception e) {
            exception = e;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ServerSocket server;
        final Socket peer;
        final SocketChannel channel;
        final NioWritableChannel writableChannel;
        final TestConnection conn;
        final NetBuffer inputBuffer;

        Fixture(int maxPacketSize) throws Exception {
            server = new ServerSocket(0);
            channel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            writableChannel = new NioWritableChannel(null, channel);
            writableChannel.setMaxPacketSize(maxPacketSize);
            conn = new TestConnection(writableChannel);
            writableChannel.setAsyncConnection(conn);
            inputBuffer = new NetBuffer(DataBuffer.createDirect());
            writableChannel.setInputBuffer(inputBuffer);
        }

        void write(byte[] bytes) throws Exception {
            peer.getOutputStream().write(bytes);
            peer.getOutputStream().flush();
        }

        @Override
        public void close() throws Exception {
            peer.close();
            channel.close();
            server.close();
        }
    }

    @Test
    public void testBioReadRejectsNegativePacketLength() throws Exception {
        try (Fixture f = new Fixture(64)) {
            f.write(new byte[] { (byte) -1, (byte) -1, (byte) -1, (byte) -1 });
            f.writableChannel.read();
            assertNotNull(f.conn.exception);
            assertTrue(f.conn.exception.getMessage().contains("Invalid packet length"));
            assertTrue(f.writableChannel.isClosed());
        }
    }

    @Test
    public void testBioReadRejectsPacketLargerThanMaxPacketSize() throws Exception {
        try (Fixture f = new Fixture(64)) {
            f.write(new byte[] { 0, 0, 0, 65 });
            f.writableChannel.read();
            assertNotNull(f.conn.exception);
            assertTrue(f.conn.exception.getMessage().contains("Packet too large"));
            assertTrue(f.writableChannel.isClosed());
        }
    }

    @Test
    public void testBioReadThrowsOnUnexpectedEof() throws Exception {
        try (Fixture f = new Fixture(64)) {
            f.write(new byte[] { 0, 0 });
            f.peer.close();
            f.writableChannel.read();
            assertNotNull(f.conn.exception);
            assertTrue(f.conn.exception instanceof EOFException);
            assertTrue(f.writableChannel.isClosed());
        }
    }

    @Test
    public void testWriteRecyclesBufferWhenChannelClosed() throws Exception {
        try (Fixture f = new Fixture(64)) {
            NetBuffer outputBuffer = new NetBuffer(DataBuffer.createDirect());
            outputBuffer.appendByte((byte) 1);
            NetBuffer.WritableBuffer buffer = outputBuffer.createWritableBuffer(0, 1);
            assertEquals(1, outputBuffer.getPacketCount());
            f.writableChannel.close();
            f.writableChannel.write(buffer);
            assertEquals(0, outputBuffer.getPacketCount());
        }
    }
}
