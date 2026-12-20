/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Map;

import org.junit.Test;

import com.lealone.db.Comment;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;

/**
 * Round-15 regression: rolling back addDatabaseObject must invalidate the
 * added object and release its object id/owner mapping for all object types
 * (USER/ROLE/SCHEMA/TABLE/COMMENT/RIGHT), not only schema objects.
 */
public class FifteenthRoundTdoObjectIdRollbackTest extends DbObjectTestBase {

    public FifteenthRoundTdoObjectIdRollbackTest() {
        super("R15TdoIdRollbackDb");
    }

    private ServerSession newSession() {
        return createSession();
    }

    private void closeQuietly(ServerSession s) {
        if (s != null) {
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

    private void dropQuietly(String sql) {
        try {
            executeUpdate(sql);
        } catch (Throwable ignore) {
        }
    }

    private static final class Tracked {
        final String type;
        final DbObject object;
        final int id;

        Tracked(String type, DbObject object) {
            this.type = type;
            this.object = object;
            this.id = object.getId();
        }
    }

    @Test
    public void rollbackReleasesIdsAndOwnersForMultipleObjectTypes() throws Exception {
        String table = "R15ID_T";
        String user = "R15ID_U";
        String role = "R15ID_R";
        String schemaName = "R15ID_S";
        String grantee = "R15ID_G";
        dropQuietly("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
        dropQuietly("DROP TABLE IF EXISTS " + table);
        dropQuietly("DROP USER IF EXISTS " + user);
        dropQuietly("DROP ROLE IF EXISTS " + role);
        dropQuietly("DROP USER IF EXISTS " + grantee);
        executeUpdate("CREATE USER " + grantee + " PASSWORD 'p'");
        User granteeObj = db.findUser(session, grantee);
        assertNotNull(granteeObj);

        Field field = Database.class.getDeclaredField("objectIdOwners");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Integer, Object> owners = (Map<Integer, Object>) field.get(db);

        ServerSession tx = newSession();
        ArrayList<Tracked> tracked = new ArrayList<>();
        try {
            tx.setAutoCommit(false);
            tx.executeUpdateLocal("CREATE TABLE " + table + "(id int)");
            tx.executeUpdateLocal("CREATE USER " + user + " PASSWORD 'p'");
            tx.executeUpdateLocal("CREATE ROLE " + role);
            tx.executeUpdateLocal("CREATE SCHEMA " + schemaName);
            tx.executeUpdateLocal("COMMENT ON SCHEMA " + schemaName + " IS 'tmp'");
            tx.executeUpdateLocal("GRANT SELECT ON " + table + " TO " + grantee);

            Table tableObj = db.findSchemaForDdl(tx, "PUBLIC").findTableOrViewForDdl(tx, table);
            User userObj = db.findUserForDdl(tx, user);
            Role roleObj = db.findRoleForDdl(tx, role);
            Schema schemaObj = db.findSchemaForDdl(tx, schemaName);
            Comment commentObj = db.findCommentForDdl(tx, schemaObj);
            Right rightObj = null;
            for (Right right : db.getAllRightsForDdl(tx)) {
                if (right != null && !right.isInvalid() && right.getGrantee() == granteeObj
                        && right.getGrantedObject() == tableObj) {
                    rightObj = right;
                    break;
                }
            }
            assertNotNull("table must be visible in tx", tableObj);
            assertNotNull("user must be visible in tx", userObj);
            assertNotNull("role must be visible in tx", roleObj);
            assertNotNull("schema must be visible in tx", schemaObj);
            assertNotNull("comment must be visible in tx", commentObj);
            assertNotNull("right must be visible in tx", rightObj);
            tracked.add(new Tracked("TABLE", tableObj));
            tracked.add(new Tracked("USER", userObj));
            tracked.add(new Tracked("ROLE", roleObj));
            tracked.add(new Tracked("SCHEMA", schemaObj));
            tracked.add(new Tracked("COMMENT", commentObj));
            tracked.add(new Tracked("RIGHT", rightObj));
            for (Tracked t : tracked) {
                assertTrue(t.type + " id must be >0", t.id > 0);
                assertTrue(t.type + " id must be enabled before rollback",
                        db.isObjectIdEnabled(t.id));
                assertTrue(t.type + " owner must be registered before rollback",
                        owners.containsKey(t.id));
            }

            tx.rollback();
            tx.setAutoCommit(true);
            db.flushOrphanMetaRows();

            for (Tracked t : tracked) {
                assertTrue(t.type + " object must be invalidated after rollback",
                        t.object.isInvalid());
                assertFalse(t.type + " id must be released after rollback",
                        db.isObjectIdEnabled(t.id));
                assertNull(t.type + " meta row must be rolled back", db.findMeta(session, t.id));
                assertFalse(t.type + " owner mapping must be removed",
                        owners.containsKey(t.id));
                assertFalse(t.type + " must not leave pending orphan meta row",
                        db.hasPendingOrphanMetaRow(t.id));
            }
            assertNull(db.findUser(session, user));
            assertNull(db.findRole(session, role));
            assertNull(db.findSchema(session, schemaName));
            assertNull(schema.findTableOrView(session, table));
        } finally {
            closeQuietly(tx);
            dropQuietly("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
            dropQuietly("DROP TABLE IF EXISTS " + table);
            dropQuietly("DROP USER IF EXISTS " + user);
            dropQuietly("DROP ROLE IF EXISTS " + role);
            dropQuietly("DROP USER IF EXISTS " + grantee);
        }
    }
}
