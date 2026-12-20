/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import org.junit.Test;

import com.lealone.client.jdbc.JdbcConnection;
import com.lealone.db.Database;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.index.Index;
import com.lealone.db.index.standard.IndexKey;
import com.lealone.db.index.standard.StandardSecondaryIndex;
import com.lealone.db.lock.Lockable;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueString;
import com.lealone.storage.StorageMap;
import com.lealone.storage.StorageMapCursor;
import com.lealone.test.sql.SqlAssertTestBase;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionMap;
import com.lealone.transaction.aote.log.UndoLog;
import com.lealone.transaction.aote.log.UndoLogRecord;

/**
 * Fifth-round audit: a failed tombstone revive on an IndexKey must restore the
 * original hidden column payload, deleted flag and row id, not leave the old
 * tombstone carrying the rejected new key's payload.
 */
public class FifthRoundIndexKeyReviveAuditTest extends SqlAssertTestBase {

    @Test
    public void failedReviveRestoresIndexKeyPayloadAndDeletedState() throws Exception {
        executeUpdate("DROP TABLE IF EXISTS fr5_ik");
        Connection pin = null;
        AOTransaction tx = null;
        try {
            executeUpdate("CREATE TABLE fr5_ik(a int, b varchar(20))");
            executeUpdate("CREATE INDEX fr5_ik_idx ON fr5_ik(a)");
            executeUpdate("INSERT INTO fr5_ik VALUES(1, 'old')");

            pin = DriverManager.getConnection(getURL());
            pin.setAutoCommit(false);
            pin.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (Statement s = pin.createStatement();
                    ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM fr5_ik")) {
                rs.next();
            }
            executeUpdate("DELETE FROM fr5_ik WHERE a = 1");

            ServerSession s1 = (ServerSession) ((JdbcConnection) conn).getSession();
            Database db = LealoneDatabase.getInstance().findDatabase(dbName.toUpperCase());
            Schema schema = db.getSchema(s1, "PUBLIC");
            Table table = schema.getTableOrView(s1, "FR5_IK");
            table.flushIndexOperations();
            StandardSecondaryIndex secondary = null;
            for (Index idx : table.getIndexes()) {
                if ("FR5_IK_IDX".equalsIgnoreCase(idx.getName())) {
                    secondary = (StandardSecondaryIndex) idx;
                    break;
                }
            }
            assertNotNull("secondary index not found", secondary);

            @SuppressWarnings("unchecked")
            AOTransactionMap<IndexKey, IndexKey> map = (AOTransactionMap<IndexKey, IndexKey>) secondary
                    .getTransactionMap(s1);
            StorageMap<?, ?> raw = map.getRawMap();
            StorageMapCursor<?, ?> cursor = raw.cursor();
            IndexKey tombstone = null;
            Object tombstoneKey = null;
            while (cursor.next()) {
                Object v = cursor.getValue();
                if (v instanceof Lockable) {
                    Lockable l = (Lockable) v;
                    if (l.isIndexKey() && l.getLockedValue() == null) {
                        tombstone = (IndexKey) l;
                        tombstoneKey = cursor.getKey();
                        break;
                    }
                }
            }
            assertNotNull("expected index tombstone", tombstone);
            long oldRowId = tombstone.getKey();
            Value oldColumn = tombstone.getColumn(0);
            assertNotNull(oldColumn);
            assertTrue(tombstone.isDeleted());

            IndexKey rejected = IndexKey.create(999L, new Value[] { ValueString.get("new") });
            tx = map.getTransaction();
            UndoLog failingUndoLog = new UndoLog(tx) {
                @Override
                public UndoLogRecord add(StorageMap<?, ?> m, Object key, Lockable lockable,
                        Object oldValue) {
                    if (oldValue != null)
                        throw new RuntimeException("injected index key revive failure");
                    return super.add(m, key, lockable, oldValue);
                }
            };
            Field undoLogField = AOTransaction.class.getDeclaredField("undoLog");
            undoLogField.setAccessible(true);
            undoLogField.set(tx, failingUndoLog);

            try {
                map.put((IndexKey) tombstoneKey, rejected);
                fail("expected injected revive failure");
            } catch (Throwable expected) {
                // expected
            }

            Lockable after = map.getLockableValue((IndexKey) tombstoneKey);
            assertSame(tombstone, after);
            assertNull("tombstone must stay deleted", after.getLockedValue());
            assertTrue("deleted flag must be restored", tombstone.isDeleted());
            assertEquals("row id must be restored", oldRowId, tombstone.getKey());
            assertNotNull(tombstone.getColumn(0));
            assertEquals("column payload must be restored", oldColumn.getString(),
                    tombstone.getColumn(0).getString());
        } finally {
            if (tx != null && !tx.isClosed()) {
                try {
                    tx.rollback();
                } catch (Throwable ignore) {
                }
            }
            if (pin != null) {
                try {
                    pin.rollback();
                } catch (Throwable ignore) {
                }
                try {
                    pin.close();
                } catch (Throwable ignore) {
                }
            }
            executeUpdate("DROP TABLE IF EXISTS fr5_ik");
        }
    }
}
