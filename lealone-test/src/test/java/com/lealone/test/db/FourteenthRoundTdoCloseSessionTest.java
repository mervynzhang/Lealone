/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

import org.junit.Test;

import com.lealone.db.Database;
import com.lealone.db.auth.User;
import com.lealone.db.session.ServerSession;

/**
 * Round-14 Phase A regression: Database.closeAllSessionsException must catch
 * Throwable per session, always attempt close even when rollback throws, and
 * continue processing the remaining sessions.
 */
public class FourteenthRoundTdoCloseSessionTest extends DbObjectTestBase {

    public FourteenthRoundTdoCloseSessionTest() {
        super("R14TdoCloseDb");
    }

    private static final class FailingSession extends ServerSession {
        boolean rollbackCalled;
        boolean closeCalled;

        FailingSession(Database db, User user, int id) {
            super(db, user, id);
        }

        @Override
        public void rollback() {
            rollbackCalled = true;
            throw new RuntimeException("rollback-boom");
        }

        @Override
        public void close() {
            closeCalled = true;
            throw new RuntimeException("close-boom");
        }
    }

    private static final class NormalSession extends ServerSession {
        boolean rollbackCalled;
        boolean closeCalled;

        NormalSession(Database db, User user, int id) {
            super(db, user, id);
        }

        @Override
        public void rollback() {
            rollbackCalled = true;
        }

        @Override
        public void close() {
            closeCalled = true;
            super.close();
        }
    }

    @Test
    public void closeAllSessionsContinuesAfterRuntimeException() throws Exception {
        String sideDb = "R14TdoCloseSideDb";
        ServerSession side = createServerSession(getURL(sideDb));
        Database sideDatabase = side.getDatabase();
        try {
            User user = side.getUser();
            FailingSession fail1 = new FailingSession(sideDatabase, user, 99001);
            FailingSession fail2 = new FailingSession(sideDatabase, user, 99002);
            NormalSession ok1 = new NormalSession(sideDatabase, user, 99003);
            NormalSession ok2 = new NormalSession(sideDatabase, user, 99004);

            Field sessionsField = Database.class.getDeclaredField("userSessions");
            sessionsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Set<ServerSession> sessions = (Set<ServerSession>) sessionsField.get(sideDatabase);
            sessions.add(fail1);
            sessions.add(fail2);
            sessions.add(ok1);
            sessions.add(ok2);
            try {
                Method closeAll = Database.class.getDeclaredMethod(
                        "closeAllSessionsException", ServerSession.class);
                closeAll.setAccessible(true);
                closeAll.invoke(sideDatabase, new Object[] { null });

                assertTrue("failing rollback must be attempted", fail1.rollbackCalled);
                assertTrue("close must still be attempted after rollback failure",
                        fail1.closeCalled);
                assertTrue(fail2.rollbackCalled);
                assertTrue(fail2.closeCalled);
                assertTrue("subsequent session rollback must still run", ok1.rollbackCalled);
                assertTrue("subsequent session close must still run", ok1.closeCalled);
                assertTrue(ok2.rollbackCalled);
                assertTrue(ok2.closeCalled);
            } finally {
                sessions.remove(fail1);
                sessions.remove(fail2);
                sessions.remove(ok1);
                sessions.remove(ok2);
            }
        } finally {
            try {
                if (!side.isClosed()) {
                    side.setAutoCommit(true);
                    side.close();
                }
            } catch (Throwable ignore) {
            }
            try {
                if (sideDatabase != null && sideDatabase.isOpened()) {
                    sideDatabase.close(false);
                }
            } catch (Throwable ignore) {
            }
        }
    }
}
