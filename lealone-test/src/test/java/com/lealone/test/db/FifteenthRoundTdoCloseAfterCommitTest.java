/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.auth.User;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.server.scheduler.ServerSessionInfo;

/**
 * Round-15 regressions: close-after-commit registration is idempotent (no
 * chained lambda per scheduler timeout round) and timeout checks do not
 * re-register or re-log the same request while the async commit is in flight.
 */
public class FifteenthRoundTdoCloseAfterCommitTest extends DbObjectTestBase {

    public FifteenthRoundTdoCloseAfterCommitTest() {
        super("R15TdoCloseAfterCommitDb");
    }

    private ServerSession newSession() {
        return createSession();
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
            try {
                s.setStatus(SessionStatus.TRANSACTION_NOT_START);
            } catch (Throwable ignore) {
            }
            try {
                if (!s.isAutoCommit())
                    s.rollback();
            } catch (Throwable ignore) {
            }
            try {
                s.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    @Test
    public void registerCloseAfterCommitIsIdempotentAndRunsFirstActionOnce() {
        ServerSession s = newSession();
        try {
            s.setStatus(SessionStatus.TRANSACTION_COMMITTING);
            AtomicInteger first = new AtomicInteger();
            AtomicInteger second = new AtomicInteger();
            AtomicInteger third = new AtomicInteger();
            assertTrue(s.registerCloseAfterCommit(first::incrementAndGet));
            assertTrue("duplicate registration must still report accepted",
                    s.registerCloseAfterCommit(second::incrementAndGet));
            assertTrue(s.registerCloseAfterCommit(third::incrementAndGet));
            assertTrue(s.isCloseRequested());
            // 状态仍在COMMITTING时不应提前执行
            s.notifyCloseAfterCommitIfReady();
            assertEquals(0, first.get());
            s.setStatus(SessionStatus.TRANSACTION_NOT_START);
            s.notifyCloseAfterCommitIfReady();
            assertEquals("first action must run exactly once", 1, first.get());
            assertEquals("duplicate action must not be chained", 0, second.get());
            assertEquals("duplicate action must not be chained", 0, third.get());
            s.notifyCloseAfterCommitIfReady();
            assertEquals("action must not run twice", 1, first.get());
            assertFalse("session no longer committing must reject new registration",
                    s.registerCloseAfterCommit(first::incrementAndGet));
            assertEquals(1, first.get());
        } finally {
            closeQuietly(s);
        }
    }

    private static final class CloseRequestedSession extends ServerSession {
        int checks;

        CloseRequestedSession(Database db, User user, int id) {
            super(db, user, id);
        }

        @Override
        public boolean isCloseRequested() {
            checks++;
            return true;
        }
    }

    @Test
    public void timeoutCheckSkipsAlreadyRequestedCloseAfterCommit() throws Exception {
        CloseRequestedSession fake = new CloseRequestedSession(db, session.getUser(), 99151);
        // conn/scheduler为null：若超时检查没有先看到已登记的close请求就会访问conn而抛NPE
        ServerSessionInfo info = new ServerSessionInfo(null, null, fake, 77, 1);
        Method m = ServerSessionInfo.class.getDeclaredMethod("checkSessionTimeout", long.class);
        m.setAccessible(true);
        long future = System.currentTimeMillis() + 10000L;
        m.invoke(info, Long.valueOf(future));
        m.invoke(info, Long.valueOf(future + 1000L));
        assertTrue("timeout check must consult close-request flag", fake.checks >= 2);
    }
}
