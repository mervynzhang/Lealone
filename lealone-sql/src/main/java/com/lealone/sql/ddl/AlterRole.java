/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statement
 * ALTER ROLE ... RENAME TO ...
 */
public class AlterRole extends AuthStatement {

    private Role role;
    private String roleName;
    private String newName;

    public AlterRole(ServerSession session) {
        super(session);
    }

    @Override
    public int getType() {
        return SQLStatement.ALTER_USER_RENAME;
    }

    public void setRole(Role role) {
        this.role = role;
    }

    public void setRoleName(String roleName) {
        this.roleName = roleName;
    }

    public void setNewName(String newName) {
        this.newName = newName;
    }

    @Override
    public int update() {
        session.getUser().checkAdmin();
        Database db = session.getDatabase();
        DbObjectLock lock = db.tryExclusiveAuthLock(session);
        if (lock == null)
            return -1;
        if (role == null) {
            role = GrantRevoke.findCurrentRole(session, db, roleName);
            if (role == null) {
                throw DbException.get(ErrorCode.ROLE_NOT_FOUND_1, roleName);
            }
        }

        if (GrantRevoke.findCurrentRole(session, db, newName) != null
                || newName.equals(role.getName())) {
            throw DbException.get(ErrorCode.ROLE_ALREADY_EXISTS_1, newName);
        }
        if (GrantRevoke.findCurrentUser(session, db, newName) != null) {
            throw DbException.get(ErrorCode.USER_ALREADY_EXISTS_1, newName);
        }
        String oldName = role.getName();
        db.renameDatabaseObject(session, role, newName, lock);
        for (Right right : db.getAllRightsForDdl(session)) {
            boolean changed = false;
            String grantor = right.getGrantor();
            if (grantor != null && db.equalsIdentifiers(grantor, oldName)) {
                Right.snapshotBeforeChange(session, lock, right);
                right.setGrantorFromCurrentTransaction(newName);
                changed = true;
            }
            if (changed || right.getGrantee() == role || right.getGrantedRole() == role) {
                if (right.isInvalid()) {
                    continue;
                }
                db.trackInPlaceObjectUpdate(session, right, lock);
                db.updateMeta(session, right);
            }
        }
        return 0;
    }
}
