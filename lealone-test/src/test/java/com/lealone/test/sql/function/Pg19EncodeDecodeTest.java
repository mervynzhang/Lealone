/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 */
package com.lealone.test.sql.function;

import java.sql.SQLException;
import java.sql.Types;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;

import org.junit.Test;

import com.lealone.test.sql.SqlAssertTestBase;

public class Pg19EncodeDecodeTest extends SqlAssertTestBase {

    @Test
    public void testHex() {
        assertQueryEquals("1234567890abcdef",
                "SELECT ENCODE(X'1234567890abcdef', 'hex')");
        assertQueryEquals("616263", "SELECT ENCODE('abc', 'hex')");
        assertQueryEquals("6869", "SELECT ENCODE(CAST(X'6869' AS BINARY), 'HEX')");

        assertBytes(new byte[] { 0x12, 0x34, 0x56, 0x78, (byte) 0x90, (byte) 0xab, (byte) 0xcd,
                (byte) 0xef }, "SELECT DECODE('1234567890abcdef', 'hex')");
        assertBytes(new byte[] { 0x68, 0x69 }, "SELECT DECODE('68 69', 'hex')");

        assertSqlFails("SELECT DECODE('123', 'hex')", 22023);
        assertSqlFails("SELECT DECODE('12xz', 'hex')", 22023);
    }

    @Test
    public void testBase64AndBase64Url() {
        assertQueryEquals("MTIzAAE=", "SELECT ENCODE(X'3132330001', 'base64')");
        assertBytes(new byte[] { 0x31, 0x32, 0x33, 0x00, 0x01 },
                "SELECT DECODE('MTIzAAE=', 'base64')");
        assertQueryEquals("aGVsbG8=", "SELECT ENCODE('hello', 'base64')");
        assertBytes("hello".getBytes(), "SELECT DECODE(' aGVs\nbG8= ', 'base64')");

        assertQueryEquals("-_8", "SELECT ENCODE(X'fbff', 'base64url')");
        assertBytes(new byte[] { (byte) 0xfb, (byte) 0xff },
                "SELECT DECODE('-_8', 'base64url')");
        assertQueryEquals("MTIzAAE", "SELECT ENCODE(X'3132330001', 'BASE64URL')");

        assertSqlFails("SELECT DECODE('aGVsbG8', 'base64')", 22023);
        assertSqlFails("SELECT DECODE('a!G=', 'base64')", 22023);
    }

    @Test
    public void testBase32Hex() {
        assertQueryEquals("D1IMOR3F", "SELECT ENCODE('hello', 'base32hex')");
        assertQueryEquals("64P36001", "SELECT ENCODE(X'3132330001', 'base32hex')");
        assertBytes("hello".getBytes(), "SELECT DECODE('D1IMOR3F', 'base32hex')");
        assertBytes("hello".getBytes(), "SELECT DECODE('d1imor3f', 'base32hex')");
        assertBytes(new byte[] { 0x31, 0x32, 0x33, 0x00, 0x01 },
                "SELECT DECODE('64P36001', 'base32hex')");
        assertBytes("hello".getBytes(), "SELECT DECODE('D1IM OR3F', 'base32hex')");
        assertSqlFails("SELECT DECODE('D1IMOR3!', 'base32hex')", 22023);
    }

    @Test
    public void testEscape() {
        assertQueryEquals("A" + "\\000" + "\\\\" + "\\377",
                "SELECT ENCODE(X'41005cff', 'escape')");
        assertBytes(new byte[] { 0x41, 0x00, 0x5c, (byte) 0xff },
                "SELECT DECODE(ENCODE(X'41005cff', 'escape'), 'escape')");
        assertSqlFails("SELECT DECODE(CHAR(92) || 'x', 'escape')", 22018);
    }

    @Test
    public void testNullAndInvalidFormat() {
        assertQueryNull("SELECT ENCODE(NULL, 'hex')");
        assertQueryNull("SELECT ENCODE(X'00', NULL)");
        assertQueryNull("SELECT DECODE(NULL, 'hex')");
        assertQueryNull("SELECT DECODE('00', NULL)");

        assertSqlFails("SELECT ENCODE(X'00', 'bogus')", 22023);
        assertSqlFails("SELECT DECODE('00', 'bogus')", 22023);
    }

    @Test
    public void testResultTypes() throws SQLException {
        try (ResultSet r = stmt.executeQuery(
                "SELECT ENCODE(X'00', 'hex'), DECODE('00', 'hex')")) {
            assertTrue(r.next());
            ResultSetMetaData meta = r.getMetaData();
            assertEquals(Types.VARCHAR, meta.getColumnType(1));
            assertEquals(Types.VARBINARY, meta.getColumnType(2));
        }
    }

    @Test
    public void testOracleDecodePreserved() {
        assertQueryEquals("two", "SELECT DECODE(2, 1, 'one', 2, 'two', 'other')");
        assertQueryEquals("other", "SELECT DECODE(3, 1, 'one', 2, 'two', 'other')");
    }

    private void assertBytes(byte[] expected, String sql) {
        Object actual = queryObject(sql);
        assertTrue("expected byte[] but got " + actual + " for: " + sql, actual instanceof byte[]);
        assertArrayEquals(expected, (byte[]) actual);
    }
}
