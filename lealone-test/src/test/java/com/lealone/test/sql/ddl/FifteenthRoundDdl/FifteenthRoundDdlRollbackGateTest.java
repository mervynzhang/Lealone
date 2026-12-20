/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.FifteenthRoundDdl;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.db.constraint.Constraint;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.TenthRoundDdlTestSupport;

/**
 * Round-15 DDL rollback regression: DROP TABLE rollback must restore not only
 * constraint lists but also the constraints' index ownership flags, and the
 * DROP TABLE gate must be cleared so subsequent DML/FK checks work normally.
 */
public class FifteenthRoundDdlRollbackGateTest extends TenthRoundDdlTestSupport {

    private HashMap<String, Object> captureOwnership(Table table) {
        HashMap<String, Object> map = new HashMap<>();
        ArrayList<Constraint> constraints = table.getConstraints();
        if (constraints != null) {
            for (Constraint c : constraints) {
                map.put(c.getName(), c.snapshotIndexOwnership());
            }
        }
        return map;
    }

    private static boolean sameOwnership(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a instanceof boolean[] && b instanceof boolean[]) {
            return Arrays.equals((boolean[]) a, (boolean[]) b);
        }
        return a != null && a.equals(b);
    }

    @Test
    public void dropTableRollbackRestoresConstraintOwnershipAndGate() throws Exception {
        final String parent = "R15RB_PARENT";
        final String child1 = "R15RB_CHILD1";
        final String child2 = "R15RB_CHILD2";
        executeUpdate("DROP TABLE IF EXISTS " + child2);
        executeUpdate("DROP TABLE IF EXISTS " + child1);
        executeUpdate("DROP TABLE IF EXISTS " + parent);
        try {
            executeUpdate("CREATE TABLE " + parent + "(a int)");
            executeUpdate("INSERT INTO " + parent + " VALUES(10),(20)");
            executeUpdate("CREATE TABLE " + child1 + "(id int primary key, p int, "
                    + "CONSTRAINT FK_R15B_1 FOREIGN KEY(p) REFERENCES " + parent + "(a))");
            executeUpdate("CREATE TABLE " + child2 + "(id int primary key, p int, "
                    + "CONSTRAINT FK_R15B_2 FOREIGN KEY(p) REFERENCES " + parent + "(a))");
            executeUpdate("INSERT INTO " + child1 + " VALUES(1,10)");
            executeUpdate("INSERT INTO " + child2 + " VALUES(1,20)");

            Table parentTable = table(parent);
            HashMap<String, Object> before = captureOwnership(parentTable);
            assertFalse("expected FK constraints on parent", before.isEmpty());
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("DROP TABLE " + child1);
                c1.rollback();
                c1.setAutoCommit(true);
            }
            HashMap<String, Object> after = captureOwnership(parentTable);
            assertEquals(before.keySet(), after.keySet());
            for (String name : before.keySet()) {
                assertTrue("constraint index ownership must be restored for " + name
                        + " before=" + Arrays.deepToString(new Object[] { before.get(name) })
                        + " after=" + Arrays.deepToString(new Object[] { after.get(name) }),
                        sameOwnership(before.get(name), after.get(name)));
            }

            // DROP TABLE gate must be cleared and FK/unique behavior restored.
            executeUpdate("INSERT INTO " + child1 + " VALUES(2,20)");
            assertEquals(2, count("SELECT COUNT(*) FROM " + child1));
            assertSqlFails("INSERT INTO " + child2 + " VALUES(2,999)",
                    ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            // Second rollback cycle to ensure repeated gate cleanup works.
            try (Connection c1 = getConnection(); Statement s1 = c1.createStatement()) {
                c1.setAutoCommit(false);
                s1.executeUpdate("DROP TABLE " + child2);
                c1.rollback();
                c1.setAutoCommit(true);
            }
            executeUpdate("INSERT INTO " + child2 + " VALUES(2,10)");
            assertEquals(2, count("SELECT COUNT(*) FROM " + child2));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            try {
                executeUpdate("DROP TABLE IF EXISTS " + child2);
                executeUpdate("DROP TABLE IF EXISTS " + child1);
                executeUpdate("DROP TABLE IF EXISTS " + parent);
            } catch (Throwable ignore) {
            }
        }
    }
}
