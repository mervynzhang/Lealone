/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

/**
 * Tenth-round chained CHANGE TYPE regressions: inference must not skip an
 * intermediate lossy conversion when the chain returns to the original Value
 * type.
 */
public class TenthRoundDdlChainedChangeTypeTest extends TenthRoundDdlTestSupport {

    @Test
    public void chainedVarcharIntVarcharReplaysAllConversions() {
        String t = "T10_CHAIN_VIV";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01'),(2,'002'),(3,NULL)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(20)");
            // No SELECT between the two ALTERs: '01' -> INT 1 -> VARCHAR '1'.
            assertQueryEquals("1", "SELECT s FROM " + t + " WHERE id=1");
            assertQueryEquals("2", "SELECT s FROM " + t + " WHERE id=2");
            assertQueryNull("SELECT s FROM " + t + " WHERE id=3");
            assertTrue("result must be back in VARCHAR type",
                    queryObject("SELECT s FROM " + t + " WHERE id=1") instanceof String);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void chainedIntVarcharIntReplaysAllConversions() {
        String t = "T10_CHAIN_IVI";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, n int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,42),(2,NULL)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n VARCHAR(20)");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN n INT");
            assertQueryEquals(42, "SELECT n FROM " + t + " WHERE id=1");
            assertQueryNull("SELECT n FROM " + t + " WHERE id=2");
            assertTrue("result must be back in INT type",
                    queryObject("SELECT n FROM " + t + " WHERE id=1") instanceof Number);
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void chainedConversionWithIntermediateSelectIsConsistent() {
        String t = "T10_CHAIN_MID";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20))");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'01')");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT s FROM " + t + " WHERE id=1");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(20)");
            assertQueryEquals("1", "SELECT s FROM " + t + " WHERE id=1");
            // A third CHANGE TYPE back to INT must still produce 1.
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s INT");
            assertQueryEquals(1, "SELECT s FROM " + t + " WHERE id=1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }

    @Test
    public void chainedConversionsKeepNarrowingSemantics() {
        String t = "T10_CHAIN_NARROW";
        executeUpdate("DROP TABLE IF EXISTS " + t);
        try {
            executeUpdate("CREATE TABLE " + t + "(id int primary key, s varchar(20), b int)");
            executeUpdate("INSERT INTO " + t + " VALUES(1,'abcdefgh',42)");
            executeUpdate("ALTER TABLE " + t + " DROP COLUMN b");
            executeUpdate("ALTER TABLE " + t + " ALTER COLUMN s VARCHAR(5)");
            executeUpdate("ALTER TABLE " + t + " ADD COLUMN x int DEFAULT 7");
            assertQueryEquals("abcdefgh", "SELECT s FROM " + t + " WHERE id=1");
            assertQueryEquals(7, "SELECT x FROM " + t + " WHERE id=1");
        } finally {
            executeUpdate("DROP TABLE IF EXISTS " + t);
        }
    }
}
