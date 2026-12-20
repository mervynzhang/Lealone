/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

/**
 * Fourth-round audit: shrinking sequence bounds below the current frontier must
 * not reissue an already-returned boundary value, and the real exhausted
 * frontier must survive shrink/expand cycles without reissuing values.
 */
public class FourthRoundSequenceFrontierAuditTest extends SqlAssertTestBase {

    private void drop(String name) {
        executeUpdate("DROP SEQUENCE IF EXISTS " + name);
    }

    @Test
    public void shrinkNonExhaustedBoundsDoesNotDuplicateAndExpandsFromRealNext() {
        drop("fr4_shrink");
        try {
            executeUpdate("CREATE SEQUENCE fr4_shrink START WITH 1 INCREMENT BY 1 "
                    + "MINVALUE 1 MAXVALUE 100");
            for (int i = 1; i <= 50; i++) {
                assertQueryEquals(i, "SELECT NEXTVAL('fr4_shrink')");
            }
            // 10 has already been issued; shrinking must mark the sequence exhausted
            // instead of handing out 10 a second time.
            executeUpdate("ALTER SEQUENCE fr4_shrink MAXVALUE 10");
            assertSqlFails("SELECT NEXTVAL('fr4_shrink')", ErrorCode.SEQUENCE_EXHAUSTED);
            // Expanding again must resume at the real next value (51), not 11 or 10.
            executeUpdate("ALTER SEQUENCE fr4_shrink MAXVALUE 100");
            assertQueryEquals(51, "SELECT NEXTVAL('fr4_shrink')");
        } finally {
            drop("fr4_shrink");
        }
    }

    @Test
    public void exhaustedFrontierSurvivesShrinkAndExpand() {
        drop("fr4_frontier");
        try {
            executeUpdate("CREATE SEQUENCE fr4_frontier START WITH 1 INCREMENT BY 1 "
                    + "MINVALUE 1 MAXVALUE 3");
            assertQueryEquals(1, "SELECT NEXTVAL('fr4_frontier')");
            assertQueryEquals(2, "SELECT NEXTVAL('fr4_frontier')");
            assertQueryEquals(3, "SELECT NEXTVAL('fr4_frontier')");
            assertSqlFails("SELECT NEXTVAL('fr4_frontier')", ErrorCode.SEQUENCE_EXHAUSTED);

            // Shrinking while exhausted must stay exhausted, not reissue 2.
            executeUpdate("ALTER SEQUENCE fr4_frontier MAXVALUE 2");
            assertSqlFails("SELECT NEXTVAL('fr4_frontier')", ErrorCode.SEQUENCE_EXHAUSTED);
            // Real frontier is still 3, so the next value after expanding is 4.
            executeUpdate("ALTER SEQUENCE fr4_frontier MAXVALUE 100");
            assertQueryEquals(4, "SELECT NEXTVAL('fr4_frontier')");
        } finally {
            drop("fr4_frontier");
        }
    }

    @Test
    public void exhaustedFrontierWithIncrementGreaterThanOneSurvivesShrinkAndExpand() {
        drop("fr4_inc2");
        try {
            executeUpdate("CREATE SEQUENCE fr4_inc2 START WITH 1 INCREMENT BY 2 "
                    + "MINVALUE 1 MAXVALUE 11");
            long[] expected = { 1, 3, 5, 7, 9, 11 };
            for (long e : expected) {
                assertQueryEquals(e, "SELECT NEXTVAL('fr4_inc2')");
            }
            assertSqlFails("SELECT NEXTVAL('fr4_inc2')", ErrorCode.SEQUENCE_EXHAUSTED);

            executeUpdate("ALTER SEQUENCE fr4_inc2 MAXVALUE 5");
            assertSqlFails("SELECT NEXTVAL('fr4_inc2')", ErrorCode.SEQUENCE_EXHAUSTED);
            executeUpdate("ALTER SEQUENCE fr4_inc2 MAXVALUE 20");
            // Real frontier 11 + increment 2 = 13 (must not restart from 7).
            assertQueryEquals(13, "SELECT NEXTVAL('fr4_inc2')");
        } finally {
            drop("fr4_inc2");
        }
    }

    @Test
    public void descendingShrinkDoesNotReissueBoundaryValue() {
        drop("fr4_desc");
        try {
            executeUpdate("CREATE SEQUENCE fr4_desc START WITH 10 INCREMENT BY -1 "
                    + "MINVALUE 1 MAXVALUE 10");
            assertQueryEquals(10, "SELECT NEXTVAL('fr4_desc')");
            assertQueryEquals(9, "SELECT NEXTVAL('fr4_desc')");
            // 9 was already returned; raising min to 9 must be exhausted.
            executeUpdate("ALTER SEQUENCE fr4_desc MINVALUE 9");
            assertSqlFails("SELECT NEXTVAL('fr4_desc')", ErrorCode.SEQUENCE_EXHAUSTED);
            executeUpdate("ALTER SEQUENCE fr4_desc MINVALUE 1");
            assertQueryEquals(8, "SELECT NEXTVAL('fr4_desc')");
        } finally {
            drop("fr4_desc");
        }
    }
}
