/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.db.constraint;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;

public class ConstraintReferentialTest extends ConstraintTestBase {
    @Test
    public void run() {
        executeUpdate("DROP TABLE IF EXISTS parent_table");
        executeUpdate("DROP TABLE IF EXISTS child_table");
        executeUpdate("CREATE TABLE IF NOT EXISTS parent_table (f1 int, f2 int)");
        executeUpdate("CREATE TABLE IF NOT EXISTS child_table (f1 int default -10, f2 int)");

        sql = "ALTER TABLE child_table ADD CONSTRAINT IF NOT EXISTS c_ref1 FOREIGN KEY(f1) REFERENCES parent_table(f1) ON DELETE CASCADE";
        executeUpdate(sql);
        assertFound("child_table", "c_ref1");

        try {
            executeUpdate("insert into child_table(f1) values(10)"); // parent_table还没有记录
            fail();
        } catch (Exception e) {
            assertException(e, ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
        }

        // 测试ON DELETE CASCADE

        executeUpdate("insert into parent_table(f1) values(10)");
        executeUpdate("insert into child_table(f1) values(10)");
        assertEquals(1, getInt("select count(*) from parent_table", 1));
        assertEquals(1, getInt("select count(*) from child_table", 1));
        executeUpdate("delete from parent_table where f1=10");
        assertEquals(0, getInt("select count(*) from parent_table", 1));
        assertEquals(0, getInt("select count(*) from child_table", 1));

        sql = "ALTER TABLE child_table DROP CONSTRAINT IF EXISTS c_ref1";
        executeUpdate(sql);
        assertNotFound("child_table", "c_ref1");

        // 测试ON DELETE SET DEFAULT

        sql = "ALTER TABLE child_table ADD CONSTRAINT IF NOT EXISTS c_ref2 FOREIGN KEY(f1) REFERENCES parent_table(f1)"
                + " ON DELETE CASCADE ON UPDATE RESTRICT ON DELETE NO ACTION ON UPDATE SET NULL"
                + " ON DELETE SET DEFAULT NOT DEFERRABLE";
        sql = "ALTER TABLE child_table ADD CONSTRAINT IF NOT EXISTS c_ref2 FOREIGN KEY(f1) REFERENCES parent_table(f1)"
                + " ON DELETE SET DEFAULT";
        executeUpdate(sql);
        assertFound("child_table", "c_ref2");

        executeUpdate("insert into parent_table(f1) values(10)");
        executeUpdate("insert into child_table(f1) values(10)");
        assertEquals(1, getInt("select count(*) from parent_table", 1));
        assertEquals(1, getInt("select count(*) from child_table", 1));
        try {
            executeUpdate("delete from parent_table where f1=10");
            fail("ON DELETE SET DEFAULT to missing parent must fail");
        } catch (Exception e) {
            assertException(e, ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
        }
        assertEquals(1, getInt("select count(*) from parent_table", 1));
        assertEquals(1, getInt("select count(*) from child_table", 1));
        assertEquals(10, getInt("select f1 from child_table", 1));

        sql = "ALTER TABLE child_table DROP CONSTRAINT IF EXISTS c_ref2";
        executeUpdate(sql);
        assertNotFound("child_table", "c_ref2");
    }

    @Test
    public void onDeleteSetDefaultEvaluatesSequenceOnceAndSkipsUnreferencedRows() {
        executeUpdate("DROP TABLE IF EXISTS c_seq");
        executeUpdate("DROP TABLE IF EXISTS p_seq");
        executeUpdate("DROP SEQUENCE IF EXISTS rd_seq");
        try {
            executeUpdate("CREATE SEQUENCE rd_seq START WITH 1");
            executeUpdate("CREATE TABLE p_seq(id int primary key)");
            executeUpdate("CREATE TABLE c_seq(id int primary key, "
                    + "pid int default next value for rd_seq)");
            executeUpdate("ALTER TABLE c_seq ADD CONSTRAINT c_seq_fk FOREIGN KEY(pid) "
                    + "REFERENCES p_seq(id) ON DELETE SET DEFAULT ON UPDATE SET DEFAULT");

            executeUpdate("INSERT INTO p_seq VALUES(10)");
            executeUpdate("DELETE FROM p_seq WHERE id=10");
            assertEquals(0, getInt("SELECT COUNT(*) FROM p_seq", 1));
            // no referencing child rows: default expression must not be evaluated
            assertEquals(1, getInt("SELECT NEXT VALUE FOR rd_seq", 1));

            executeUpdate("ALTER SEQUENCE rd_seq RESTART WITH 1");
            executeUpdate("INSERT INTO p_seq VALUES(1)");
            executeUpdate("INSERT INTO p_seq VALUES(2)");
            executeUpdate("INSERT INTO c_seq VALUES(1, 2)");
            executeUpdate("DELETE FROM p_seq WHERE id=2");
            assertEquals(1, getInt("SELECT COUNT(*) FROM p_seq WHERE id=1", 1));
            assertEquals(1, getInt("SELECT pid FROM c_seq WHERE id=1", 1));

            executeUpdate("ALTER SEQUENCE rd_seq RESTART WITH 50");
            executeUpdate("INSERT INTO p_seq VALUES(3)");
            executeUpdate("INSERT INTO c_seq VALUES(2, 3)");
            try {
                executeUpdate("DELETE FROM p_seq WHERE id=3");
                fail();
            } catch (Exception e) {
                assertException(e, ErrorCode.REFERENTIAL_INTEGRITY_VIOLATED_PARENT_MISSING_1);
            }
            assertEquals(1, getInt("SELECT COUNT(*) FROM p_seq WHERE id=3", 1));
            assertEquals(3, getInt("SELECT pid FROM c_seq WHERE id=2", 1));

            executeUpdate("DROP TABLE IF EXISTS c_null");
            executeUpdate("DROP TABLE IF EXISTS p_null");
            executeUpdate("CREATE TABLE p_null(id int primary key)");
            executeUpdate("CREATE TABLE c_null(id int primary key, pid int "
                    + "REFERENCES p_null(id) ON DELETE SET DEFAULT)");
            executeUpdate("INSERT INTO p_null VALUES(10)");
            executeUpdate("INSERT INTO c_null VALUES(1, 10)");
            executeUpdate("DELETE FROM p_null WHERE id=10");
            assertEquals(0, getInt("SELECT COUNT(*) FROM p_null", 1));
            assertEquals(1, getInt("SELECT COUNT(*) FROM c_null WHERE id=1 AND pid IS NULL", 1));
        } finally {
            executeUpdate("DROP TABLE IF EXISTS c_null");
            executeUpdate("DROP TABLE IF EXISTS p_null");
            executeUpdate("DROP TABLE IF EXISTS c_seq");
            executeUpdate("DROP TABLE IF EXISTS p_seq");
            executeUpdate("DROP SEQUENCE IF EXISTS rd_seq");
        }
    }
}
