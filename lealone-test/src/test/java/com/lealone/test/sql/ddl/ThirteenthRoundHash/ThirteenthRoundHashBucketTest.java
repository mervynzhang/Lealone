/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.ThirteenthRoundHash;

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
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.lealone.db.index.Index;
import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.index.hash.NonUniqueHashIndex;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueInt;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-13 Phase B2 RowKeyBucket regressions:
 * (1) transfer/tryTransfer wait for the exact enqueued element token instead
 * of a global dequeued counter (removing/consuming another duplicate or
 * clearing must not falsely complete the transfer);
 * (2) waitingConsumers/runtime counters are reset across serialization and
 * elements/counts are serialized atomically under bucketLock.
 */
public class ThirteenthRoundHashBucketTest extends TenthRoundDdlTestSupport {

    private void cleanup(String table) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + table);
        } catch (Throwable ignore) {
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Value, ?> rawRows(HashIndex<?> index) throws Exception {
        Field f = HashIndex.class.getDeclaredField("rows");
        f.setAccessible(true);
        return (Map<Value, ?>) f.get(index);
    }

    private NonUniqueHashIndex findNonUniqueHashIndex(Table t, String namePrefix) {
        for (Index i : t.getIndexes()) {
            if (i instanceof NonUniqueHashIndex && i.getName().startsWith(namePrefix)) {
                return (NonUniqueHashIndex) i;
            }
        }
        return null;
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

    private static void waitForSize(LinkedTransferQueue<Long> q, int expected, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (q.size() != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(2);
        }
        assertEquals(expected, q.size());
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
    public void transferWaitsForSpecificElementNotOtherDuplicateDequeue() throws Exception {
        String t = "R13H_BKT_XFER";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            NonUniqueHashIndex idx = findNonUniqueHashIndex(table(t), t + "_IDX");
            assertNotNull(idx);
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> q = (LinkedTransferQueue<Long>) rawRows(idx)
                    .get(ValueInt.get(5));
            assertNotNull(q);
            q.clear();
            assertInvariants(q);

            q.add(Long.valueOf(7L));
            AtomicBoolean transferDone = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread transferThread = new Thread(() -> {
                try {
                    q.transfer(Long.valueOf(7L));
                    transferDone.set(true);
                } catch (Throwable e) {
                    error.set(e);
                }
            }, "r13-hash-transfer-duplicate");
            transferThread.setDaemon(true);
            transferThread.start();
            waitForSize(q, 2, 5000);
            // Consuming the pre-existing 7 must not complete the transfer of
            // the second 7 occurrence.
            assertEquals(Long.valueOf(7L), q.poll());
            Thread.sleep(100);
            assertFalse("transfer completed on unrelated duplicate dequeue",
                    transferDone.get());
            assertTrue(transferThread.isAlive());
            assertInvariants(q);
            assertEquals(1, q.size());
            assertEquals(Long.valueOf(7L), q.poll());
            transferThread.join(5000);
            assertFalse("transfer thread hung", transferThread.isAlive());
            assertNull(error.get());
            assertTrue("transfer must finish when its own element is consumed",
                    transferDone.get());
            assertInvariants(q);
            assertTrue(q.isEmpty());
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void interruptedTransferRemovesItsOwnOccurrenceAndLeavesDuplicate() throws Exception {
        String t = "R13H_BKT_INT";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            NonUniqueHashIndex idx = findNonUniqueHashIndex(table(t), t + "_IDX");
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> q = (LinkedTransferQueue<Long>) rawRows(idx)
                    .get(ValueInt.get(5));
            q.clear();
            q.add(Long.valueOf(8L));
            AtomicBoolean interrupted = new AtomicBoolean();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread transferThread = new Thread(() -> {
                try {
                    q.transfer(Long.valueOf(8L));
                } catch (InterruptedException e) {
                    interrupted.set(true);
                } catch (Throwable e) {
                    error.set(e);
                }
            }, "r13-hash-transfer-interrupt");
            transferThread.setDaemon(true);
            transferThread.start();
            waitForSize(q, 2, 5000);
            transferThread.interrupt();
            transferThread.join(5000);
            assertFalse("interrupted transfer hung", transferThread.isAlive());
            assertNull(error.get());
            assertTrue("transfer must throw InterruptedException", interrupted.get());
            assertInvariants(q);
            assertEquals(1, q.size());
            assertEquals("pre-existing duplicate must remain after its transfer is cancelled",
                    Long.valueOf(8L), q.poll());
            assertTrue(q.isEmpty());
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void timedTryTransferTracksOwnTokenAndClearCompletesWaitingTransfer() throws Exception {
        String t = "R13H_BKT_TRY";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            NonUniqueHashIndex idx = findNonUniqueHashIndex(table(t), t + "_IDX");
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> q = (LinkedTransferQueue<Long>) rawRows(idx)
                    .get(ValueInt.get(5));
            q.clear();

            // Timed tryTransfer waits for its own token: consuming another
            // duplicate must not satisfy it.
            q.add(Long.valueOf(9L));
            AtomicReference<Boolean> tryResult = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread tryThread = new Thread(() -> {
                try {
                    tryResult.set(Boolean.valueOf(
                            q.tryTransfer(Long.valueOf(9L), 5, TimeUnit.SECONDS)));
                } catch (Throwable e) {
                    error.set(e);
                }
            }, "r13-hash-trytransfer-token");
            tryThread.setDaemon(true);
            tryThread.start();
            waitForSize(q, 2, 5000);
            assertEquals(Long.valueOf(9L), q.poll());
            Thread.sleep(100);
            assertTrue("tryTransfer must still wait for its own element", tryThread.isAlive());
            assertEquals(Long.valueOf(9L), q.poll());
            tryThread.join(5000);
            assertFalse(tryThread.isAlive());
            assertNull(error.get());
            assertEquals(Boolean.TRUE, tryResult.get());
            assertInvariants(q);
            assertTrue(q.isEmpty());

            // clear() removes the waiting transferred element and completes it.
            q.add(Long.valueOf(11L));
            AtomicBoolean transferDone = new AtomicBoolean();
            Thread transferThread = new Thread(() -> {
                try {
                    q.transfer(Long.valueOf(11L));
                    transferDone.set(true);
                } catch (Throwable e) {
                    error.set(e);
                }
            }, "r13-hash-transfer-clear");
            transferThread.setDaemon(true);
            transferThread.start();
            waitForSize(q, 2, 5000);
            q.clear();
            transferThread.join(5000);
            assertFalse("transfer waiting on cleared element hung", transferThread.isAlive());
            assertNull(error.get());
            assertTrue(transferDone.get());
            assertInvariants(q);
            assertTrue(q.isEmpty());
        } finally {
            cleanup(t);
        }
    }

    @Test
    public void serializationResetsWaitingConsumersAndKeepsCountsConsistent() throws Exception {
        String t = "R13H_BKT_SER";
        cleanup(t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, a int)");
            executeUpdate("CREATE HASH INDEX " + t + "_IDX ON " + t + "(a)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,5)");
            NonUniqueHashIndex idx = findNonUniqueHashIndex(table(t), t + "_IDX");
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> q = (LinkedTransferQueue<Long>) rawRows(idx)
                    .get(ValueInt.get(5));
            q.clear();

            // A waiting consumer must not leak into the serialized form.
            CountDownLatch started = new CountDownLatch(1);
            Thread consumer = new Thread(() -> {
                started.countDown();
                try {
                    q.poll(3, TimeUnit.SECONDS);
                } catch (Throwable ignore) {
                }
            }, "r13-hash-bucket-waiting-consumer");
            consumer.setDaemon(true);
            consumer.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            waitForWaitingConsumer(q, 5000);
            assertTrue(q.hasWaitingConsumer());

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
                oos.writeObject(q);
            }
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> emptyDeserialized = (LinkedTransferQueue<Long>) new ObjectInputStream(
                    new ByteArrayInputStream(bos.toByteArray())).readObject();
            assertFalse("deserialized bucket must not inherit waiting consumers",
                    emptyDeserialized.hasWaitingConsumer());
            assertEquals(0, emptyDeserialized.getWaitingConsumerCount());
            assertFalse("tryTransfer must not succeed without a real waiting consumer",
                    emptyDeserialized.tryTransfer(Long.valueOf(30L)));
            assertTrue(emptyDeserialized.isEmpty());
            assertInvariants(emptyDeserialized);
            consumer.interrupt();
            consumer.join(5000);
            assertInvariants(q);

            q.add(Long.valueOf(21L));
            q.add(Long.valueOf(21L));
            q.add(Long.valueOf(22L));
            ByteArrayOutputStream bos2 = new ByteArrayOutputStream();
            try (ObjectOutputStream oos = new ObjectOutputStream(bos2)) {
                oos.writeObject(q);
            }
            @SuppressWarnings("unchecked")
            LinkedTransferQueue<Long> deserialized = (LinkedTransferQueue<Long>) new ObjectInputStream(
                    new ByteArrayInputStream(bos2.toByteArray())).readObject();
            assertEquals(3, deserialized.size());
            assertInvariants(deserialized);
            assertTrue(deserialized.contains(Long.valueOf(21L)));
            assertTrue(deserialized.contains(Long.valueOf(22L)));
            assertTrue(deserialized.remove(Long.valueOf(21L)));
            assertEquals(2, deserialized.size());
            assertInvariants(deserialized);
            deserialized.add(Long.valueOf(23L));
            assertInvariants(deserialized);
            assertEquals(3, deserialized.size());
            q.clear();
            assertInvariants(q);
        } finally {
            cleanup(t);
        }
    }
}
