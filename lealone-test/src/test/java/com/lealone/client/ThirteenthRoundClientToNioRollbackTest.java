/*
 * Thirteenth-round audit regression tests: ClientSession.toNio must validate
 * and register the connection before committing channel/scheduler/out state,
 * propagate addSession/register failures, and restore BIO mode on rollback.
 */
package com.lealone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.client.ClientScheduler.ClientSessionInfo;
import com.lealone.client.session.ClientSession;
import com.lealone.db.ConnectionInfo;
import com.lealone.db.Constants;
import com.lealone.db.DataBuffer;
import com.lealone.db.RunMode;
import com.lealone.db.async.AsyncCallback;
import com.lealone.net.AsyncConnection;
import com.lealone.net.NetBuffer;
import com.lealone.net.NetEventLoop;
import com.lealone.net.TcpClientConnection;
import com.lealone.net.WritableChannel;
import com.lealone.net.nio.NioEventLoop;
import com.lealone.net.nio.NioWritableChannel;

public class ThirteenthRoundClientToNioRollbackTest {

    private static final int SESSION_ID = 161;

    private static final class BioFixture implements AutoCloseable {
        final ClientScheduler scheduler;
        final Thread schedulerThread;
        final ServerSocket server;
        final Socket peer;
        final SocketChannel clientChannel;
        final NioWritableChannel channel;
        final TcpClientConnection tcp;
        final ConnectionInfo ci;
        final ClientSession session;

        BioFixture(ClientScheduler scheduler, boolean startScheduler) throws Exception {
            this.scheduler = scheduler;
            schedulerThread = scheduler.getThread();
            schedulerThread.setDaemon(true);
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            clientChannel = SocketChannel.open(server.getLocalSocketAddress());
            peer = server.accept();
            clientChannel.configureBlocking(true);
            clientChannel.socket().setTcpNoDelay(true);
            peer.setTcpNoDelay(true);
            NetBuffer in = new NetBuffer(DataBuffer.createDirect());
            NetBuffer out = new NetBuffer(DataBuffer.createDirect());
            channel = new NioWritableChannel(null, clientChannel);
            tcp = new TcpClientConnection(channel, null, 4, false, in, out);
            tcp.setInetSocketAddress(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort()));
            channel.setAsyncConnection(tcp);
            channel.setInputBuffer(in);
            ci = new ConnectionInfo("jdbc:lealone:tcp://127.0.0.1:" + server.getLocalPort()
                    + "/lealone?user=root&password=");
            session = newSession(tcp, ci, "127.0.0.1:" + server.getLocalPort(), SESSION_ID);
            session.setProtocolVersion(Constants.TCP_PROTOCOL_VERSION_CURRENT);
            session.setAutoCommit(true);
            session.setRunMode(RunMode.CLIENT_SERVER);
            session.setScheduler(scheduler);
            assertTrue(tcp.addSession(SESSION_ID, session));
            if (startScheduler)
                scheduler.start();
        }

        @Override
        public void close() throws Exception {
            try {
                tcp.close();
            } catch (Throwable ignored) {
            }
            try {
                scheduler.stop();
            } catch (Throwable ignored) {
            }
            if (schedulerThread.isAlive())
                schedulerThread.join(2000);
            try {
                peer.close();
            } catch (Throwable ignored) {
            }
            try {
                clientChannel.close();
            } catch (Throwable ignored) {
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static ClientSession newSession(TcpClientConnection tcp, ConnectionInfo ci, String server,
            int id) throws Exception {
        Constructor<ClientSession> ctor = ClientSession.class.getDeclaredConstructor(
                TcpClientConnection.class, ConnectionInfo.class, String.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(tcp, ci, server, id);
    }

    private static Map<String, String> schedulerConfig() {
        Map<String, String> config = new HashMap<>();
        config.put("scheduler_loop_interval", "5");
        return config;
    }

    private static boolean isBio(ClientSession session) throws Exception {
        Field field = ClientSession.class.getDeclaredField("isBio");
        field.setAccessible(true);
        return field.getBoolean(session);
    }

    private static Object transferOut(ClientSession session) throws Exception {
        Field field = ClientSession.class.getDeclaredField("out");
        field.setAccessible(true);
        return field.get(session);
    }

    private static final class FailingRegisterScheduler extends ClientScheduler {
        final NioEventLoop failingLoop;

        FailingRegisterScheduler(Map<String, String> config) {
            super(0, 1, config);
            failingLoop = new NioEventLoop(this, 10, config) {
                @Override
                public void register(AsyncConnection conn) {
                    throw new RuntimeException("synthetic register failure");
                }
            };
        }

        @Override
        public NetEventLoop getNetEventLoop() {
            return failingLoop;
        }
    }

    @Test(timeout = 15000)
    public void addSessionRejectedLeavesSessionInBioMode() throws Exception {
        ClientScheduler scheduler = new ClientScheduler(0, 1, schedulerConfig());
        try (BioFixture f = new BioFixture(scheduler, false)) {
            scheduler.addSession(f.session);
            ClientSessionInfo si = (ClientSessionInfo) f.session.getSessionInfo();
            assertTrue(scheduler.removeSessionPermanently(f.session));
            assertTrue(si.isRemoved());
            Object outBefore = transferOut(f.session);
            NetBuffer inputBefore = f.channel.getInputBuffer();
            int writesBefore = f.channel.getBuffers() == null ? 0 : f.channel.getBuffers().size();

            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            f.session.execute(true, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            Throwable failure = null;
            try {
                ac.get(1500);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("toNio with removed session info must fail", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("unexpected failure: " + text,
                    text.contains("removed from scheduler") || text.contains("session closed"));
            assertFalse("task must not run when toNio fails", taskRan.get());
            assertTrue("channel must remain blocking", f.clientChannel.isBlocking());
            assertNull("channel event loop must remain null", f.channel.getEventLoop());
            assertTrue("session must remain BIO", isBio(f.session));
            assertSame("BIO transfer output stream must be preserved", outBefore,
                    transferOut(f.session));
            assertSame("BIO input buffer must be preserved", inputBefore,
                    f.channel.getInputBuffer());
            assertEquals(writesBefore, f.channel.getBuffers() == null ? 0
                    : f.channel.getBuffers().size());
            assertFalse("session must not stay registered", scheduler.containsSession(f.session));
            assertEquals(0, scheduler.getLoad());
            assertEquals("session info must stay the removed original", si,
                    f.session.getSessionInfo());
        }
    }

    @Test(timeout = 20000)
    public void registerFailureRollsBackToBioAndRestoresState() throws Exception {
        FailingRegisterScheduler scheduler = new FailingRegisterScheduler(schedulerConfig());
        try (BioFixture f = new BioFixture(scheduler, true)) {
            Object outBefore = transferOut(f.session);
            NetBuffer inputBefore = f.channel.getInputBuffer();
            assertNull("no session info before toNio", f.session.getSessionInfo());

            AtomicBoolean taskRan = new AtomicBoolean();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            f.session.execute(true, ac, () -> {
                taskRan.set(true);
                ac.setAsyncResult((Void) null);
            });
            Throwable failure = null;
            try {
                ac.get(3000);
            } catch (Throwable t) {
                failure = t;
            }
            assertNotNull("register failure must fail the async execute", failure);
            String text = (String.valueOf(failure) + " / " + String.valueOf(failure.getCause()))
                    .toLowerCase();
            assertTrue("unexpected register failure: " + text,
                    text.contains("synthetic register failure"));
            assertFalse("task must not run after failed toNio", taskRan.get());
            assertTrue("blocking mode must be restored", f.clientChannel.isBlocking());
            assertNull("channel event loop must be restored to null", f.channel.getEventLoop());
            assertSame("input buffer must be restored", inputBefore, f.channel.getInputBuffer());
            assertTrue("session must be back in BIO mode", isBio(f.session));
            assertSame("out stream must be restored", outBefore, transferOut(f.session));
            assertNull("sessionInfo created by toNio must be rolled back",
                    f.session.getSessionInfo());
            assertFalse("session must not remain registered", scheduler.containsSession(f.session));
            assertFalse("channel must stay open for BIO fallback", f.channel.isClosed());
            assertFalse("tcp connection must stay open", f.tcp.isClosed());
            assertEquals(0, scheduler.getLoad());
        }
    }

    @Test(timeout = 20000)
    public void successfulToNioRegistersAndRunsTaskOnSchedulerThread() throws Exception {
        ClientScheduler scheduler = new ClientScheduler(0, 1, schedulerConfig());
        try (BioFixture f = new BioFixture(scheduler, true)) {
            AtomicReference<Thread> taskThread = new AtomicReference<>();
            AsyncCallback<Void> ac = f.session.createCallback(true);
            f.session.execute(true, ac, () -> {
                taskThread.set(Thread.currentThread());
                ac.setAsyncResult((Void) null);
            });
            ac.get(3000);
            assertSame("switched task must run on the session scheduler thread",
                    scheduler.getThread(), taskThread.get());
            assertFalse("socket must be non-blocking after toNio",
                    f.clientChannel.isBlocking());
            assertNotNull("channel must be attached to the NIO event loop",
                    f.channel.getEventLoop());
            assertSame(scheduler.getNetEventLoop(), f.channel.getEventLoop());
            assertNotNull("connection must be registered with a selection key",
                    f.channel.getSelectionKey());
            assertFalse("session must be in NIO mode", isBio(f.session));
            assertNotNull(f.session.getSessionInfo());
            assertTrue(scheduler.containsSession(f.session));
        }
    }
}
