/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.db.auth;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectBase;
import com.lealone.db.DbObjectType;
import com.lealone.db.lock.Lock;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.service.Service;
import com.lealone.db.session.InternalSession;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Table;
import com.lealone.transaction.Transaction;

/**
 * An access right. Rights are regular database objects, but have generated
 * names.
 */
public class Right extends DbObjectBase {

    /**
     * The right bit mask that means: selecting from a table is allowed.
     */
    public static final int SELECT = 1;

    /**
     * The right bit mask that means: deleting rows from a table is allowed.
     */
    public static final int DELETE = 2;

    /**
     * The right bit mask that means: inserting rows into a table is allowed.
     */
    public static final int INSERT = 4;

    /**
     * The right bit mask that means: updating data is allowed.
     */
    public static final int UPDATE = 8;

    /**
     * The right bit mask that means: create/alter/drop schema is allowed.
     */
    public static final int ALTER_ANY_SCHEMA = 16;

    /**
     * The right bit mask that means: execute service is allowed.
     */
    public static final int EXECUTE = 32;

    /**
     * The right bit mask that means: select, insert, update, delete, execute and update
     * for this object is allowed.
     */
    public static final int ALL = SELECT | DELETE | INSERT | UPDATE | EXECUTE;

    /**
     * To whom the right is granted.
     */
    private RightOwner grantee;

    /**
     * The granted role, or null if a right was granted.
     */
    private Role grantedRole;

    /**
     * The granted right.
     */
    private int grantedRight;

    /**
     * The object. If the right is global, this is null.
     */
    private DbObject grantedObject;

    /**
     * The optional GRANTED BY grantor (user or role name); null if not specified.
     */
    private String grantor;

    // True only while this Right is being rewritten for a rename/grant that
    // just validated the grantor in the current transaction. Metadata replay
    // starts false so a dangling GRANTED BY is omitted and repaired.
    private boolean grantorCurrentTransaction;

    private static final class RollbackState {
        final String grantor;
        final boolean grantorCurrentTransaction;
        final int grantedRight;
        final RightOwner owner;
        final DbObject grantedObject;
        final Role grantedRole;
        final Right previousGrant;

        RollbackState(Right right) {
            this.grantor = right.grantor;
            this.grantorCurrentTransaction = right.grantorCurrentTransaction;
            this.grantedRight = right.grantedRight;
            this.owner = right.grantee;
            this.grantedObject = right.grantedObject;
            this.grantedRole = right.grantedRole;
            Right previous = null;
            if (owner != null) {
                if (grantedRole != null) {
                    previous = owner.getRightForRole(grantedRole);
                } else {
                    previous = owner.getRightForObject(grantedObject);
                }
            }
            this.previousGrant = previous;
        }
    }

    /**
     * Capture the pre-change state of a Right before mutating its grantor,
     * mask or grantee membership. The rollback/commit action is registered in
     * the database-wide transaction action log (global sequence), so failed
     * statements reusing an already held lock and full transaction rollbacks
     * restore the state in correct reverse order.
     */
    public static void snapshotBeforeChange(ServerSession session, DbObjectLock lock,
            Right right) {
        if (session == null || right == null) {
            return;
        }
        Transaction transaction;
        try {
            transaction = session.getTransaction();
        } catch (RuntimeException e) {
            return;
        }
        if (transaction == null) {
            return;
        }
        final RollbackState state = new RollbackState(right);
        Database db = session.getDatabase();
        if (db != null) {
            db.addTransactionAction(session, null, () -> restoreRollbackState(right, state),
                    () -> {
                        if (!right.isInvalid()) {
                            right.grantorCurrentTransaction = false;
                        }
                    }, false);
        }
    }

    private static void restoreRollbackState(Right right, RollbackState state) {
        restoreGranteeMembership(right, state);
        if (!right.isInvalid()) {
            right.grantor = state.grantor;
            right.grantorCurrentTransaction = state.grantorCurrentTransaction;
            right.grantedRight = state.grantedRight;
        }
    }

    /**
     * Compatibility no-op: rollback state is now owned by the database
     * transaction action log and cleaned when the transaction settles.
     */
    public static void cleanupFinishedTransactions() {
    }

    private static void restoreGranteeMembership(Right right, RollbackState state) {
        RightOwner owner = state.owner;
        if (owner == null) {
            return;
        }
        if (state.grantedRole != null) {
            if (state.previousGrant == null) {
                // A grant created in this transaction: remove it from the
                // grantee map only if it is still the active mapping.
                owner.revokeRole(state.grantedRole, right);
            } else if (!state.previousGrant.isInvalid()) {
                // A revoke (or rewrite) of an existing grant: put the
                // original mapping back.
                owner.grantRole(state.grantedRole, state.previousGrant);
            }
        } else {
            // Right grant (grantedObject may be null for global rights such as
            // ALTER ANY SCHEMA).
            if (state.previousGrant == null) {
                owner.revokeRight(state.grantedObject, right);
            } else if (!state.previousGrant.isInvalid()) {
                owner.grantRight(state.grantedObject, state.previousGrant);
            }
        }
    }

    public Right(Database db, int id, RightOwner grantee, Role grantedRole) {
        super(db, id, "RIGHT_" + id);
        this.grantee = grantee;
        this.grantedRole = grantedRole;
    }

    public Right(Database db, int id, RightOwner grantee, int grantedRight, DbObject grantedObject) {
        super(db, id, "" + id);
        this.grantee = grantee;
        this.grantedRight = grantedRight;
        this.grantedObject = grantedObject;

        // TODO 如何更优雅的处理临时对象的授权(或者内存数据库中的所有对象的授权)
        // grantedObject有可能为null，如: GRANT ALTER ANY SCHEMA
        if (grantedObject != null
                && (grantedObject.isTemporary() || !grantedObject.getDatabase().isPersistent()))
            setTemporary(true);
    }

    @Override
    public DbObjectType getType() {
        return DbObjectType.RIGHT;
    }

    private static boolean appendRight(StringBuilder buff, int right, int mask, String name,
            boolean comma) {
        if ((right & mask) != 0) {
            if (comma) {
                buff.append(", ");
            }
            buff.append(name);
            return true;
        }
        return comma;
    }

    public String getRights() {
        StringBuilder buff = new StringBuilder();
        if (grantedRight == ALL) {
            buff.append("ALL");
        } else {
            boolean comma = false;
            comma = appendRight(buff, grantedRight, SELECT, "SELECT", comma);
            comma = appendRight(buff, grantedRight, DELETE, "DELETE", comma);
            comma = appendRight(buff, grantedRight, INSERT, "INSERT", comma);
            comma = appendRight(buff, grantedRight, EXECUTE, "EXECUTE", comma);
            comma = appendRight(buff, grantedRight, ALTER_ANY_SCHEMA, "ALTER ANY SCHEMA", comma);
            appendRight(buff, grantedRight, UPDATE, "UPDATE", comma);
        }
        return buff.toString();
    }

    public Role getGrantedRole() {
        return grantedRole;
    }

    public DbObject getGrantedObject() {
        return grantedObject;
    }

    public DbObject getGrantee() {
        return grantee;
    }

    public String getGrantor() {
        return grantor;
    }

    public void setGrantor(String grantor) {
        this.grantor = grantor;
        this.grantorCurrentTransaction = false;
    }

    public void setGrantorFromCurrentTransaction(String grantor) {
        this.grantor = grantor;
        this.grantorCurrentTransaction = grantor != null;
    }

    @Override
    public String getCreateSQL() {
        StringBuilder buff = new StringBuilder();
        buff.append("GRANT ");
        if (grantedRole != null) {
            buff.append(grantedRole.getSQL());
        } else {
            buff.append(getRights());
            if (grantedObject != null) {
                if (grantedObject instanceof Schema) {
                    buff.append(" ON SCHEMA ").append(grantedObject.getSQL());
                } else if (grantedObject instanceof Service) {
                    buff.append(" ON SERVICE ").append(grantedObject.getSQL());
                } else if (grantedObject instanceof Table) {
                    buff.append(" ON ").append(grantedObject.getSQL());
                }
            }
        }
        buff.append(" TO ").append(grantee.getSQL());
        if (grantor != null && database != null && grantorExists(grantor)) {
            buff.append(" GRANTED BY ").append(database.quoteIdentifier(grantor));
        }
        // If the grantor no longer exists, the clause is intentionally omitted so
        // replaying/rewriting the metadata repairs the dangling reference.
        return buff.toString();
    }

    private boolean grantorExists(String grantor) {
        if (grantorCurrentTransaction) {
            return true;
        }
        // No session/auth lock is available here. Use the committed snapshot so
        // an uncommitted rename/create from another transaction is never
        // exposed through metadata queries or script generation.
        return database.findUser(null, grantor) != null
                || database.findRole(null, grantor) != null;
    }

    @Override
    public void removeChildrenAndResources(ServerSession session, DbObjectLock lock) {
        // Cascade rights removal (DROP TABLE/USER/ROLE/SCHEMA and REVOKE) must
        // also restore RightOwner membership maps on transaction rollback.
        if (session != null && lock != null && session.getTransaction() != null) {
            snapshotBeforeChange(session, lock, this);
        }
        if (grantedRole != null) {
            grantee.revokeRole(grantedRole);
        } else {
            grantee.revokeRight(grantedObject);
        }
        super.removeChildrenAndResources(session, lock);
    }

    @Override
    public void invalidate() {
        grantedRight = 0;
        grantedRole = null;
        grantedObject = null;
        grantee = null;
        grantor = null;
        grantorCurrentTransaction = false;
        super.invalidate();
    }

    @Override
    public void checkRename() {
        DbException.throwInternalError();
    }

    public void setRightMask(int rightMask) {
        grantedRight = rightMask;
    }

    public int getRightMask() {
        return grantedRight;
    }
}
