/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.TwelfthRoundHash;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-12 Phase B2 L11 regressions: RowKeyBucket must keep counts/total and
 * the backing queue in sync for timed offer/poll, transfer/tryTransfer, take,
 * remove(Object) and serialization, and take must update both atomically.
 */
public class TwelfthRoundHashLowLevelTest extends TenthRoundDdlTestSupport {

    private Index findIndex(Table t, String name) {
        for (Index i : t.getIndexes()) {
            if (name.equalsIgnoreCase(i.getName())) {
                return i;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private LinkedTransferQueue<Long> newBucket(String tableName, String indexName, int value)
            throws Exception {
        NonUniqueHashIndex index = (NonUniqueHashIndex) findIndex(table(tableName), indexName);
        assertNotNull(index);
        Object bucket = rawRows(index).get(com.lealone.db.value.ValueInt.get(value));
        assertNotNull(bucket);
        return (LinkedTransferQueue<Long>) bucket;
    }

    private static void assertInvariants(LinkedTransferQueue<Long> q) {
        Object[] arr = q.toArray();
        assertEquals("size/toArray mismatch", q.size(), arr.length);
        int count = 0;
        for (Iterator<Long> it = q.iterator(); it.hasNext();) {
            assertNotNull(it.next());
            count++;
        }
        assertEquals("size/iterator mismatch", q.size(), count);
        assertEquals("isEmpty/size mismatch", q.isEmpty(), q.size() == 0);
    }

    @Test
    public void rowKeyBucketTimedTransferRemoveAndSerializationKeepInvariants() throws Exception {
        String t = "R12H_LL_BUCKET";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5),(2,5)");
            LinkedTransferQueue<Long> q = newBucket(t, t + "_IDX", 5);
            assertInvariants(q);
            assertEquals(2, q.size());

            // Duplicate injection + Queue.remove(Object) removes exactly one copy.
            q.add(Long.valueOf(1L));
            q.add(Long.valueOf(1L));
            assertEquals(4, q.size());
            assertInvariants(q);
            assertTrue(q.remove(Long.valueOf(1L)));
            assertEquals(3, q.size());
            assertTrue(q.contains(Long.valueOf(1L)));
            assertInvariants(q);

            q.clear();
            assertTrue(q.isEmpty());
            assertInvariants(q);
            assertNull(q.poll(20, TimeUnit.MILLISECONDS));
            assertInvariants(q);

            ExecutorService ex = Executors.newFixedThreadPool(2);
            try {
                // timed poll wakes for offer(E, timeout, unit)
                Future<Long> timedPoll = ex.submit(() -> q.poll(2, TimeUnit.SECONDS));
                Thread.sleep(30);
                assertTrue(q.offer(Long.valueOf(7L), 1, TimeUnit.SECONDS));
                assertEquals(Long.valueOf(7L), timedPoll.get(5, TimeUnit.SECONDS));
                assertInvariants(q);

                // timed offer/poll on a non-empty queue and take()
                q.offer(Long.valueOf(8L), 1, TimeUnit.SECONDS);
                Future<Long> take = ex.submit(() -> q.take());
                assertEquals(Long.valueOf(8L), take.get(5, TimeUnit.SECONDS));
                assertInvariants(q);

                // transfer hands off to a waiting consumer atomically
                Future<Long> consumer = ex.submit(() -> q.take());
                waitForWaitingConsumer(q, 5000);
                q.transfer(Long.valueOf(9L));
                assertEquals(Long.valueOf(9L), consumer.get(5, TimeUnit.SECONDS));
                assertInvariants(q);

                // tryTransfer does not enqueue without a waiting consumer
                assertFalse(q.tryTransfer(Long.valueOf(10L)));
                assertTrue(q.isEmpty());
                assertInvariants(q);

                // tryTransfer with a waiting consumer succeeds
                Future<Long> consumer2 = ex.submit(() -> q.take());
                waitForWaitingConsumer(q, 5000);
                assertTrue(q.tryTransfer(Long.valueOf(11L)));
                assertEquals(Long.valueOf(11L), consumer2.get(5, TimeUnit.SECONDS));
                assertInvariants(q);

                // timed tryTransfer times out and leaves nothing behind
                assertFalse(q.tryTransfer(Long.valueOf(12L), 30, TimeUnit.MILLISECONDS));
                assertTrue(q.isEmpty());
                assertInvariants(q);
            } finally {
                ex.shutdownNow();
            }

            // Serialization must work despite the transient bucket lock and stay consistent.
            q.add(Long.valueOf(21L));
            q.add(Long.valueOf(22L));
            assertInvariants(q);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
                oos.writeObject(q);
            }
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> deserialized = (LinkedTransferQueue<Long>) new ObjectInputStream(
                    new ByteArrayInputStream(bos.toByteArray())).readObject();
            assertEquals(2, deserialized.size());
            assertInvariants(deserialized);
            assertTrue(deserialized.contains(Long.valueOf(21L)));
            deserialized.add(Long.valueOf(23L));
            assertInvariants(deserialized);
            assertEquals(Long.valueOf(21L), deserialized.poll());
            assertInvariants(deserialized);
            assertTrue(deserialized.remove(Long.valueOf(23L)));
            assertInvariants(deserialized);
        } finally {
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }

    private static void waitForWaitingConsumer(LinkedTransferQueue<Long> q, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!q.hasWaitingConsumer() && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertTrue("consumer did not start waiting", q.hasWaitingConsumer());
    }

    @Test
    public void rowKeyBucketTakeAndAddAreAtomicUnderContention() throws Exception {
        String t = "R12H_LL_TAKE";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            LinkedTransferQueue<Long> q = newBucket(t, t + "_IDX", 5);
            q.clear();
            assertInvariants(q);

            int producers = 4;
            int perProducer = 200;
            ExecutorService ex = Executors.newFixedThreadPool(producers + 2);
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(producers);
            try {
                for (int p = 0; p < producers; p++) {
                    final int base = p * 1000;
                    ex.submit(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < perProducer; i++) {
                                q.add(Long.valueOf(base + i));
                            }
                        } catch (Throwable e) {
                            error.compareAndSet(null, e);
                        } finally {
                            done.countDown();
                        }
                    });
                }
                ex.submit(() -> {
                    try {
                        while (done.getCount() > 0 || !q.isEmpty()) {
                            Long v = q.poll(10, TimeUnit.MILLISECONDS);
                            if (v != null) {
                                // consumed
                            }
                        }
                    } catch (Throwable e) {
                        error.compareAndSet(null, e);
                    }
                });
                start.countDown();
                assertTrue("producers did not finish", done.await(10, TimeUnit.SECONDS));
                long deadline = System.currentTimeMillis() + 5000;
                while (!q.isEmpty() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2);
                }
                assertNull(error.get());
                assertInvariants(q);
                assertEquals(0, q.size());
            } finally {
                ex.shutdownNow();
            }
        } finally {
            try {
                executeUpdate("SET AUTOCOMMIT TRUE");
                executeUpdate("DROP TABLE IF EXISTS " + t);
            } catch (Throwable ignore) {
            }
        }
    }
}
