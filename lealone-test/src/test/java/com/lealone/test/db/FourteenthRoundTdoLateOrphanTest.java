/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.lealone.db.DbObjectType;
import com.lealone.db.table.Table;

/**
 * Round-14 Phase A regression: a late orphan-meta schedule for an old object
 * whose id has already been reused by a new live object must skip and discard
 * the stale pending instead of stealing the new object's id/token/meta row.
 */
public class FourteenthRoundTdoLateOrphanTest extends DbObjectTestBase {

    public FourteenthRoundTdoLateOrphanTest() {
        super("R14TdoLateOrphanDb");
    }

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    @Test
    public void lateScheduleForOldObjectDoesNotDeleteReusedIdMeta() {
        String oldTable = "R14LATE_OLD";
        dropQuietly("DROP TABLE IF EXISTS " + oldTable);
        executeUpdate("CREATE TABLE " + oldTable + "(id int)");
        Table oldObj = schema.findTableOrView(session, oldTable);
        assertNotNull(oldObj);
        final int oldId = oldObj.getId();
        final String oldSql = oldObj.getCreateSQL();
        executeUpdate("DROP TABLE " + oldTable);
        db.flushOrphanMetaRows();
        assertTrue("old object must be invalidated", oldObj.isInvalid());
        assertFalse("old id must be released after normal drop", db.isObjectIdEnabled(oldId));
        assertFalse(db.hasPendingOrphanMetaRow(oldId));

        ArrayList<String> created = new ArrayList<>();
        Table newObj = null;
        try {
            // 强制让新live对象复用刚释放的oldId(分配器总是取最小空闲id)。
            for (int i = 0; i < 400; i++) {
                String name = "R14LATE_NEW_" + i;
                dropQuietly("DROP TABLE IF EXISTS " + name);
                executeUpdate("CREATE TABLE " + name + "(id int)");
                created.add(name);
                Table t = schema.findTableOrView(session, name);
                assertNotNull(t);
                if (t.getId() == oldId) {
                    newObj = t;
                    break;
                }
            }
            assertNotNull("a new live table must be able to reuse the released id", newObj);
            final int newId = newObj.getId();
            assertEquals(oldId, newId);
            assertNotNull(db.findMeta(session, newId));
            final String newSql = newObj.getCreateSQL();
            assertFalse(oldSql.equals(newSql));

            final AtomicBoolean staleActionRan = new AtomicBoolean();
            // 晚到旧对象清理：id当前owner是另一个活对象，必须跳过且不改写token/meta。
            db.scheduleOrphanMetaRowRemoval(oldId, DbObjectType.TABLE_OR_VIEW, oldSql, true,
                    oldObj, () -> staleActionRan.set(true));
            db.flushOrphanMetaRows();
            assertFalse("stale late schedule must be skipped", staleActionRan.get());
            assertFalse("stale schedule must not create pending for reused id",
                    db.hasPendingOrphanMetaRow(newId));
            assertNotNull("new live object meta must survive late old schedule",
                    db.findMeta(session, newId));
            assertTrue("new live object id must stay enabled", db.isObjectIdEnabled(newId));
            assertFalse("new live object must stay valid", newObj.isInvalid());
            assertEquals(1, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID="
                    + newId));
            assertEquals(newSql, getString(
                    "SELECT SQL FROM INFORMATION_SCHEMA.DB_OBJECTS WHERE ID=" + newId, 1));
        } finally {
            for (String name : created) {
                dropQuietly("DROP TABLE IF EXISTS " + name);
            }
        }
    }
}
