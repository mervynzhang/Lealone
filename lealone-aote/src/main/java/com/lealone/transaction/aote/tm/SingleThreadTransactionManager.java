/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.transaction.aote.tm;

import java.util.List;

import com.lealone.common.util.BitField;
import com.lealone.transaction.aote.AOTransaction;
import com.lealone.transaction.aote.AOTransactionEngine;

public class SingleThreadTransactionManager extends TransactionManager {

    private final BitField bf = new BitField(8);
    private AOTransaction[] transactions;
    private int currentTransactionCount;

    public SingleThreadTransactionManager(AOTransactionEngine te) {
        super(te);
        transactions = new AOTransaction[8];
    }

    @Override
    public synchronized AOTransaction removeTransaction(long tid, int bitIndex) {
        AOTransaction t = transactions[bitIndex];
        // 同一个事务可能被重复移除(提交和回滚并发)，不能重复递减，否则计数可能变成负数
        // 槽位可能已被新事务复用，tid 不匹配时不能移除
        // 检查、清槽位和递减必须原子(加synchronized)，否则两个线程可能都读到同一个t并重复递减
        if (t == null || t.getTransactionId() != tid)
            return null;
        transactions[bitIndex] = null;
        bf.clear(bitIndex);
        currentTransactionCount--;
        super.removeTransaction(t);
        return t;
    }

    @Override
    public synchronized void addTransaction(AOTransaction t) {
        currentTransactionCount++;
        int index = bf.nextClearBit(0);
        bf.set(index);
        if (index >= transactions.length) {
            AOTransaction[] newTransactions = new AOTransaction[transactions.length * 2];
            System.arraycopy(transactions, 0, newTransactions, 0, transactions.length);
            transactions = newTransactions;
        }
        t.setBitIndex(index);
        transactions[index] = t;
    }

    @Override
    public synchronized void currentTransactions(List<AOTransaction> list) {
        AOTransaction[] transactions = this.transactions;
        for (int i = 0, length = transactions.length; i < length; i++) {
            AOTransaction t = transactions[i];
            if (t != null)
                list.add(t);
        }
    }

    @Override
    public synchronized int currentTransactionCount() {
        return currentTransactionCount;
    }
}
