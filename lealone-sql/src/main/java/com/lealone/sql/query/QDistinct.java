/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.query;

import com.lealone.db.index.Cursor;
import com.lealone.db.index.Index;
import com.lealone.db.row.SearchRow;
import com.lealone.db.value.Value;

// 单字段/多字段distinct
class QDistinct extends QOperator {

    private final Index index;
    private final int[] columnIds;
    private final int size;
    private Cursor cursor;

    QDistinct(Select select) {
        super(select);
        index = select.getTopTableFilter().getIndex();
        columnIds = index.getColumnIds();
        size = columnIds.length;
    }

    @Override
    public void start() {
        cursor = index.findDistinct(session);
        yieldableSelect.disableOlap(); // 无需从oltp转到olap
        tableIterator.setCursor(cursor);
        super.start();
    }

    @Override
    public void run() {
        if (canBreakLoop()) {
            loopEnd = true;
            return;
        }
        while (next()) {
            if (select.isForUpdate && !tryLockRow()) {
                return; // 锁记录失败
            }
            boolean yield = yieldIfNeeded(++loopCount);
            SearchRow found = cursor.getSearchRow();
            Value[] row = new Value[size];
            for (int i = 0; i < size; i++) {
                row[i] = found.getValue(columnIds[i]);
            }
            // 先计数：target 等待/重试时会抛出 LOCKED_EXCEPTION 中断本次 run，
            // 该输出行由上层重放，不能因为重放而丢掉 rowCount/limit 判断。
            rowCount++;
            result.addRow(row);
            if (canBreakLoop()) {
                break;
            }
            if (yield)
                return;
        }
        loopEnd = true;
    }

    @Override
    public void onLockedException() {
        if (!select.isForUpdate) {
            // distinct 游标在 next() 时已经前进到当前输出行；该行失败时由 INSERT 目标
            // 保留并重放，恢复查询时应该继续游标下一行，不能通过 TableIterator.oldRow
            // 再产出同一行导致重复插入。
            return;
        }
        super.onLockedException();
    }
}
