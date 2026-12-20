/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.util.Arrays;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg16AnyValueArrayCompatTest extends SqlAssertTestBase {

    @Test
    public void testAnyValueAggregate() {
        executeUpdate("DROP TABLE IF EXISTS ANY_VALUE_T");
        executeUpdate("CREATE TABLE ANY_VALUE_T(id INT, v VARCHAR(10))");
        executeUpdate("INSERT INTO ANY_VALUE_T VALUES (1, NULL), (2, 'x'), (3, 'y')");

        assertQueryEquals("x", "SELECT ANY_VALUE(v) FROM ANY_VALUE_T");
        assertQueryEquals(1, "SELECT ANY_VALUE(id) FROM ANY_VALUE_T");
        assertQueryEquals(2, "SELECT ANY_VALUE(id) FROM ANY_VALUE_T WHERE id >= 2");
        assertQueryNull("SELECT ANY_VALUE(v) FROM ANY_VALUE_T WHERE v IS NULL");
        assertQueryNull("SELECT ANY_VALUE(v) FROM ANY_VALUE_T WHERE id > 100");

        executeUpdate("DROP TABLE IF EXISTS ANY_VALUE_T");
    }

    @Test
    public void testAnyValueGrouped() {
        executeUpdate("DROP TABLE IF EXISTS ANY_VALUE_G");
        executeUpdate("CREATE TABLE ANY_VALUE_G(g INT, v INT)");
        executeUpdate("INSERT INTO ANY_VALUE_G VALUES (1, 10), (1, 11), (2, NULL), (2, 20)");

        assertQueryEquals(10, "SELECT ANY_VALUE(v) FROM ANY_VALUE_G WHERE g = 1");
        assertQueryEquals(20, "SELECT ANY_VALUE(v) FROM ANY_VALUE_G WHERE g = 2");
        assertQueryEquals(2L, "SELECT COUNT(*) FROM (SELECT g, ANY_VALUE(v) FROM ANY_VALUE_G "
                + "GROUP BY g) X");

        executeUpdate("DROP TABLE IF EXISTS ANY_VALUE_G");
    }

    @Test
    public void testArraySortAndReverse() {
        assertArrayEqualsValues(new Object[] { 1, 2, 3 }, "SELECT ARRAY_SORT((3, 1, 2))");
        assertArrayEqualsValues(new Object[] { 3, 2, 1 },
                "SELECT ARRAY_SORT((3, 1, 2), TRUE)");
        assertArrayEqualsValues(new Object[] { null, 1, 3 },
                "SELECT ARRAY_SORT((3, NULL, 1), FALSE, TRUE)");
        assertArrayEqualsValues(new Object[] { 1, 3, null },
                "SELECT ARRAY_SORT((3, NULL, 1), FALSE, FALSE)");
        assertArrayEqualsValues(new Object[] { 3, 2, 1 }, "SELECT ARRAY_REVERSE((1, 2, 3))");
        assertArrayEqualsValues(new Object[] { "b", "a" },
                "SELECT ARRAY_REVERSE(('a', 'b'))");

        assertQueryNull("SELECT ARRAY_SORT(NULL)");
        assertQueryNull("SELECT ARRAY_REVERSE(NULL)");
    }

    @Test
    public void testArraySampleAndShuffle() {
        assertArrayEqualsValues(new Object[] {}, "SELECT ARRAY_SAMPLE((1, 2, 3), 0)");
        Object[] sample = (Object[]) queryObject("SELECT ARRAY_SAMPLE((1, 2, 3), 2)");
        assertEquals(2, sample.length);
        assertTrue(Arrays.asList(1, 2, 3).contains(sample[0]));
        assertTrue(Arrays.asList(1, 2, 3).contains(sample[1]));
        assertNotEquals(sample[0], sample[1]);

        Object[] all = (Object[]) queryObject("SELECT ARRAY_SAMPLE((1, 2, 3), 3)");
        assertEquals(3, all.length);
        Object[] sorted = all.clone();
        Arrays.sort(sorted);
        assertArrayEquals(new Object[] { 1, 2, 3 }, sorted);

        Object[] shuffled = (Object[]) queryObject("SELECT ARRAY_SHUFFLE((1, 2, 3))");
        assertEquals(3, shuffled.length);
        sorted = shuffled.clone();
        Arrays.sort(sorted);
        assertArrayEquals(new Object[] { 1, 2, 3 }, sorted);

        assertArrayEqualsValues(new Object[] { "a" },
                "SELECT ARRAY_SHUFFLE(('a',))");
        assertArrayEqualsValues(new Object[] {}, "SELECT ARRAY_SHUFFLE(())");

        assertSqlFails("SELECT ARRAY_SAMPLE((1, 2, 3), 4)", 22023);
        assertSqlFails("SELECT ARRAY_SAMPLE((1, 2, 3), -1)", 22023);
        assertQueryNull("SELECT ARRAY_SAMPLE(NULL, 1)");
        assertQueryNull("SELECT ARRAY_SAMPLE((1, 2), NULL)");
        assertQueryNull("SELECT ARRAY_SHUFFLE(NULL)");
    }

    private void assertArrayEqualsValues(Object[] expected, String sql) {
        Object actual = queryObject(sql);
        assertTrue("expected array but got " + actual + " for: " + sql, actual instanceof Object[]);
        assertArrayEquals(expected, (Object[]) actual);
    }
}
