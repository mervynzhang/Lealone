/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.auth.User;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.session.ServerSession;
import com.lealone.sql.SQLStatement;

/**
 * This class represents the statements
 * ALTER USER ADMIN,
 * ALTER USER RENAME,
 * ALTER USER SET PASSWORD
 * 
 * @author H2 Group
 * @author zhh
 */
public class AlterUser extends UserStatement {

    private int type;
    private User user;
    private String userName;
    private String newName;
    private boolean admin;

    public AlterUser(ServerSession session) {
        super(session);
    }

    @Override
    public int getType() {
        return type;
    }

    public void setType(int type) {
        this.type = type;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }

    public void setNewName(String newName) {
        this.newName = newName;
    }

    public void setAdmin(boolean admin) {
        this.admin = admin;
    }

    @Override
    public int update() {
        Database db = session.getDatabase();
        DbObjectLock lock = db.tryExclusiveAuthLock(session);
        if (lock == null)
            return -1;
        if (user == null) {
            user = GrantRevoke.findCurrentUser(session, db, userName);
            if (user == null) {
                throw DbException.get(ErrorCode.USER_NOT_FOUND_1, userName);
            }
        }
        db.checkObjectLiveForDdl(session, user);
        final User trackedUser = user;
        final User.InPlaceState inPlaceState = trackedUser.captureInPlaceState();
        db.trackInPlaceObjectUpdate(session, trackedUser, lock,
                () -> trackedUser.restoreInPlaceState(inPlaceState), null);

        switch (type) {
        case SQLStatement.ALTER_USER_SET_PASSWORD:
            if (user != session.getUser()) {
                session.getUser().checkAdmin();
            }
            if (hash != null && salt != null) {
                CreateUser.setSaltAndHash(user, session, salt, hash);
            } else {
                CreateUser.setPassword(user, session, password);
            }
            db.updateMeta(session, user);
            break;
        case SQLStatement.ALTER_USER_RENAME: {
            session.getUser().checkAdmin();
            if (GrantRevoke.findCurrentUser(session, db, newName) != null
                    || newName.equals(user.getName())) {
                throw DbException.get(ErrorCode.USER_ALREADY_EXISTS_1, newName);
            }
            if (GrantRevoke.findCurrentRole(session, db, newName) != null) {
                throw DbException.get(ErrorCode.ROLE_ALREADY_EXISTS_1, newName);
            }
            String oldName = user.getName();
            db.renameDatabaseObject(session, user, newName, lock);
            GrantRevoke.renameGrantor(session, db, oldName, newName, lock);
            break;
        }
        case SQLStatement.ALTER_USER_ADMIN:
            session.getUser().checkAdmin();
            if (!admin) {
                user.checkOwnsNoSchemas(session);
            }
            user.setAdmin(admin);
            db.updateMeta(session, user);
            break;
        default:
            DbException.throwInternalError("type=" + type);
        }
        return 0;
    }
}
