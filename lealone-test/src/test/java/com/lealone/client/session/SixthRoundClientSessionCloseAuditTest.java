/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;

import org.junit.Test;

import com.lealone.db.ConnectionInfo;
import com.lealone.db.DataBuffer;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetBuffer.WritableBuffer;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.TransferOutputStream;
import com.lealone.net.WritableChannel;
import com.lealone.server.protocol.PacketType;

/**
 * Sixth-round audit regression test: ClientSession.close() marks itself closing before
 * sending SessionClose, so only the internal close packet is allowed to flush.
 */
public class SixthRoundClientSessionCloseAuditTest {

    private static final class BioWritableChannel implements WritableChannel {
        volatile boolean closed;
        volatile int writes;
        volatile ByteBuffer lastPacket;

        @Override
        public String getHost() {
            return "127.0.0.1";
        }

        @Override
        public int getPort() {
            return 19210;
        }

        @Override
        public String getLocalHost() {
            return "127.0.0.1";
        }

        @Override
        public int getLocalPort() {
            return 0;
        }

        @Override
        public void setInputBuffer(NetBuffer inputBuffer) {
        }

        @Override
        public boolean isBio() {
            return true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void read() {
        }

        @Override
        public void write(WritableBuffer buffer) {
            writes++;
            ByteBuffer src = buffer.getByteBuffer().duplicate();
            ByteBuffer copy = ByteBuffer.allocate(src.remaining());
            copy.put(src);
            copy.flip();
            lastPacket = copy;
            buffer.recycle();
        }
    }

    @Test
    public void closeSendsSessionCloseWhileClosingAndSucceeds() throws Exception {
        BioWritableChannel channel = new BioWritableChannel();
        NetBuffer in = new NetBuffer(DataBuffer.createDirect());
        NetBuffer out = new NetBuffer(DataBuffer.createDirect());
        TcpClientConnection tcp = new TcpClientConnection(channel, null, 1, false, in, out);
        tcp.setInetSocketAddress(new java.net.InetSocketAddress("127.0.0.1", 19210));
        ConnectionInfo ci = new ConnectionInfo(
                "jdbc:lealone:tcp://127.0.0.1:19210/lealone?user=root&password=");
        int sessionId = 7;
        ClientSession session = new ClientSession(tcp, ci, "127.0.0.1:19210", sessionId);
        tcp.addSession(sessionId, session);

        session.close();

        assertTrue(session.isClosed());
        assertTrue("close should close the BIO tcp connection", channel.closed);
        assertEquals(1, channel.writes);
        ByteBuffer packet = channel.lastPacket;
        assertTrue(packet != null && packet.remaining() >= 17);
        int bodyLength = packet.getInt();
        assertEquals(1 + 4 + 4 + 4, bodyLength);
        assertEquals(TransferOutputStream.REQUEST, packet.get());
        packet.getInt(); // packetId
        assertEquals(PacketType.SESSION_CLOSE.value, packet.getInt());
        assertEquals(sessionId, packet.getInt());
    }
}
