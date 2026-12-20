/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.test.sql.ddl.SeventeenthRoundHash;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashSet;

import com.lealone.db.index.hash.HashIndex;
import com.lealone.db.table.Table;
import com.lealone.test.sql.ddl.SixteenthRoundHash.SixteenthRoundHashTestSupport;

/**
 * Shared helpers for round-17 hash index regression tests.
 */
public abstract class SeventeenthRoundHashTestSupport extends SixteenthRoundHashTestSupport {

    @SuppressWarnings("unchecked")
    protected HashSet<Long> lastRekeyDroppedRowKeys(HashIndex<?> idx) throws Exception {
        Field f = idx.getClass().getDeclaredField("lastRekeyDroppedRowKeys");
        f.setAccessible(true);
        return (HashSet<Long>) f.get(idx);
    }

    protected void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.setAutoCommit(true);
            } catch (Throwable ignore) {
            }
            try {
                c.close();
            } catch (Throwable ignore) {
            }
        }
    }

    protected void cleanupQuietly(String t) {
        try (Connection c = getConnection(); Statement s = c.createStatement()) {
            s.execute("SET AUTOCOMMIT TRUE");
            s.executeUpdate("DROP TABLE IF EXISTS " + t);
        } catch (Throwable ignore) {
        }
    }

    protected HashIndex<?> readyIndex(String t) throws Exception {
        Table table = table(t);
        HashIndex<?> idx = findHashIndex(table);
        assertNotNull(idx);
        waitBuildDone(idx, 10000);
        return idx;
    }

}
