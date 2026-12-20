/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import org.junit.Test;

import com.lealone.db.api.ErrorCode;
import com.lealone.test.sql.SqlAssertTestBase;

public class SixthRoundRegexOptionNegationTest extends SqlAssertTestBase {

    @Test
    public void negatedPartialNewlineOptionActsAsInverseW() {
        // p: newline affects . but not ^ $; negating p must also invert anchors.
        assertQueryTrue("SELECT REGEXP_LIKE('x' || CHR(10) || 'a' || CHR(10) || 'y', "
                + "'(?-p:^a$)')");
        assertQueryTrue("SELECT REGEXP_LIKE('a' || CHR(10) || 'b', '(?-p:a.b)')");
        assertQueryTrue("SELECT REGEXP_LIKE('x' || CHR(10) || 'a' || CHR(10) || 'y', "
                + "'(?-p)^a$')");
        assertQueryTrue("SELECT REGEXP_LIKE('x' || CHR(10) || 'a' || CHR(10) || 'y', "
                + "'(?w:^a$)')");
        assertQueryTrue("SELECT REGEXP_LIKE('a' || CHR(10) || 'b', '(?w:a.b)')");

        assertQueryFalse("SELECT REGEXP_LIKE('x' || CHR(10) || 'a' || CHR(10) || 'y', "
                + "'(?p:^a$)')");
        assertQueryFalse("SELECT REGEXP_LIKE('a' || CHR(10) || 'b', '(?p:a.b)')");
    }

    @Test
    public void negatedNewlineOptionsMatchPostgresInversePairs() {
        String multilineA = "'x' || CHR(10) || 'a' || CHR(10) || 'y'";
        String multilineAB = "'a' || CHR(10) || 'b'";

        // Negated w is p: anchors are not newline-sensitive, dot excludes newline.
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineA + ", '(?-w:^a$)')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineAB + ", '(?-w:a.b)')");

        // Negated n/m is s: anchors are not newline-sensitive, dot matches newline.
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineA + ", '(?-n:^a$)')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineAB + ", '(?-n:a.b)')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineA + ", '(?-m:^a$)')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineAB + ", '(?-m:a.b)')");

        // Negated s is n: anchors are newline-sensitive, dot excludes newline.
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineA + ", '(?-s:^a$)')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineAB + ", '(?-s:a.b)')");

        // Sequential inline flags follow the same negation model.
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineA + ", '(?n-p:^a$)')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineAB + ", '(?n-p:a.b)')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineA + ", '(?n-w:^a$)')");
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineAB + ", '(?n-w:a.b)')");
    }

    @Test
    public void otherNegatedInlineOptionsFollowPostgresSemantics() {
        assertQueryFalse("SELECT REGEXP_LIKE('A', '(?-i:a)', 'i')");
        assertQueryTrue("SELECT REGEXP_LIKE('A', '(?-c:a)')");
        assertQueryTrue("SELECT REGEXP_LIKE('A', '(?-c:a)', 'i')");

        // Negated x is tight syntax, negated t is expanded syntax.
        assertQueryTrue("SELECT REGEXP_LIKE('a b', '(?-x:a b)', 'x')");
        assertQueryFalse("SELECT REGEXP_LIKE('ab', '(?-x:a b)', 'x')");
        assertQueryTrue("SELECT REGEXP_LIKE('ab', '(?-t:a b)')");
        assertQueryFalse("SELECT REGEXP_LIKE('a b', '(?-t:a b)')");

        // Scoped option changes are restored when the group ends.
        String multilineAB = "'x' || CHR(10) || 'a' || CHR(10) || 'b'";
        assertQueryFalse("SELECT REGEXP_LIKE(" + multilineAB + ", '(?p:(?-p:^a$).b)')");
        assertQueryTrue("SELECT REGEXP_LIKE(" + multilineAB + ", '(?w:(?-p:^a$).b)')");

        assertSqlFails("SELECT REGEXP_LIKE('a', '(?-z:a)')", ErrorCode.LIKE_ESCAPE_ERROR_1);
        assertSqlFails("SELECT REGEXP_LIKE('a', '(?-)')", ErrorCode.LIKE_ESCAPE_ERROR_1);
    }
}
