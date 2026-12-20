/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.lealone.db.DbObjectType;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;

/**
 * Eighth-round audit (High 7): Schema.remove must be idempotent for duplicate
 * references, and DbObjectLock.unlock must run all handlers and release the
 * underlying lock even if a handler throws.
 */
public class EighthRoundStorageSchemaRemoveTest extends DbObjectTestBase {

    @Test
    public void duplicateSchemaRemoveIsIdempotentAndReleasesLock() {
        String name = "ER8_SCHEMA_RM_SEQ";
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
        try {
            session.setAutoCommit(false);
            executeUpdate("CREATE SEQUENCE " + name + " START WITH 1 INCREMENT BY 1");
            Sequence seq = schema.findSequence(session, name);
            assertNotNull(seq);
            DbObjectLock lock = schema.tryExclusiveLock(DbObjectType.SEQUENCE, session);
            assertNotNull(lock);
            // Simulates two columns of the same table referencing the same sequence.
            schema.remove(session, seq, lock);
            schema.remove(session, seq, lock);
            session.commit();
            session.setAutoCommit(true);

            assertNull(schema.findSequence(null, name));
            assertTrue("removed sequence must be invalidated", seq.isInvalid());
            assertNull("lock handler must release the underlying DDL lock", lock.getTransaction());

            ServerSession s2 = createSession();
            try {
                s2.setAutoCommit(false);
                DbObjectLock lock2 = schema.tryExclusiveLock(DbObjectType.SEQUENCE, s2);
                assertNotNull("sequence DDL lock must not leak", lock2);
                lock2.unlock(s2, true, null);
                s2.removeLock(lock2);
            } finally {
                s2.setAutoCommit(true);
                s2.close();
            }
        } finally {
            session.setAutoCommit(true);
            executeUpdate("DROP SEQUENCE IF EXISTS " + name);
        }
    }

    @Test
    public void unlockRunsAllHandlersAndReleasesLockWhenHandlerThrows() {
        DbObjectLock lock = new DbObjectLock(DbObjectType.SEQUENCE);
        ServerSession holder = createSession();
        ServerSession waiter = createSession();
        try {
            holder.setAutoCommit(false);
            assertTrue(lock.tryExclusiveLock(holder));
            AtomicInteger after = new AtomicInteger();
            lock.addHandler(ar -> {
                throw new RuntimeException("er8-dbobject-handler-failure");
            });
            lock.addHandler(ar -> after.incrementAndGet());
            // Must not throw, must run the handler after the failing one and
            // must release the underlying Lock ref even when a handler fails.
            lock.unlock(holder, true, null);
            holder.removeLock(lock);
            assertEquals(1, after.get());
            assertNull("underlying lock ref must be released", lock.getTransaction());

            waiter.setAutoCommit(false);
            assertTrue("another transaction must be able to acquire released lock",
                    lock.tryExclusiveLock(waiter));
            lock.unlock(waiter, true, null);
            waiter.removeLock(lock);
        } finally {
            holder.setAutoCommit(true);
            waiter.setAutoCommit(true);
            holder.close();
            waiter.close();
        }
    }
}
