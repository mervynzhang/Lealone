/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db;

import org.junit.Test;

import com.lealone.db.DbObject;
import com.lealone.db.TransactionalDbObjects;
import com.lealone.db.schema.Constant;
import com.lealone.db.value.ValueInt;

/**
 * Fifth-round audit: an empty committed transaction has no undo log and
 * commitTimestamp remains 0. TransactionalDbObjects must record/reconcile the
 * explicit committed/rolled-back result so global temporary DDL does not
 * disappear when reconciled as a rollback.
 */
public class FifthRoundTransactionalDbObjectsAuditTest extends DbObjectTestBase {

    private DbObject newConstant(String name) {
        return new Constant(schema, -1, name, ValueInt.get(1));
    }

    @Test
    public void emptyCommittedTransactionDoesNotReconcileAsRollback() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("fr5_tdo_base"));
        session.setAutoCommit(false);
        dbObjects.copyOnAdd(session, newConstant("fr5_tdo_committed"));
        session.commit();
        session.setAutoCommit(true);
        assertNotNull("empty committed transaction must reconcile as committed",
                dbObjects.find(null, "fr5_tdo_committed"));
        assertNotNull(dbObjects.find(session, "fr5_tdo_committed"));
    }

    @Test
    public void emptyRolledBackTransactionReconcilesAsRollback() {
        TransactionalDbObjects dbObjects = new TransactionalDbObjects();
        dbObjects.add(newConstant("fr5_tdo_rb_base"));
        session.setAutoCommit(false);
        dbObjects.copyOnRemove(session, "fr5_tdo_rb_base");
        session.rollback();
        session.setAutoCommit(true);
        assertNotNull("empty rolled-back transaction must reconcile as rollback",
                dbObjects.find(null, "fr5_tdo_rb_base"));
    }

    @Test
    public void globalTemporaryDdlSurvivesCommitAndDropsOnRollback() {
        executeUpdate("DROP TABLE IF EXISTS fr5_gtt_auto");
        executeUpdate("DROP TABLE IF EXISTS fr5_gtt_commit");
        executeUpdate("DROP TABLE IF EXISTS fr5_gtt_rb");
        try {
            executeUpdate("CREATE GLOBAL TEMPORARY TABLE fr5_gtt_auto(a int)");
            assertNotNull("global temporary table must survive auto-commit",
                    findTable("fr5_gtt_auto"));
            executeUpdate("INSERT INTO fr5_gtt_auto VALUES(1)");
            com.lealone.db.result.Result result = executeQuery("SELECT COUNT(*) FROM fr5_gtt_auto");
            assertTrue(result.next());
            assertEquals(1, getInt(result, 1));

            session.setAutoCommit(false);
            executeUpdate("CREATE GLOBAL TEMPORARY TABLE fr5_gtt_commit(a int)");
            assertNotNull(findTable("fr5_gtt_commit"));
            session.commit();
            session.setAutoCommit(true);
            assertNotNull("global temporary table must survive explicit commit",
                    findTable("fr5_gtt_commit"));

            session.setAutoCommit(false);
            executeUpdate("CREATE GLOBAL TEMPORARY TABLE fr5_gtt_rb(a int)");
            assertNotNull(findTable("fr5_gtt_rb"));
            session.rollback();
            session.setAutoCommit(true);
            assertNull("global temporary table from rolled-back tx must disappear",
                    findTable("fr5_gtt_rb"));
        } finally {
            executeUpdate("SET AUTOCOMMIT TRUE");
            executeUpdate("DROP TABLE IF EXISTS fr5_gtt_auto");
            executeUpdate("DROP TABLE IF EXISTS fr5_gtt_commit");
            executeUpdate("DROP TABLE IF EXISTS fr5_gtt_rb");
        }
    }
}
