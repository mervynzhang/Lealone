/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import com.lealone.common.exceptions.DbException;
import com.lealone.db.Comment;
import com.lealone.db.Database;
import com.lealone.db.DbObject;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.schema.Schema;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.expression.Expression;

/**
 * This class represents the statement
 * COMMENT
 * 
 * @author H2 Group
 * @author zhh
 */
public class SetComment extends DefinitionStatement {

    private String schemaName;
    private String objectName;
    private DbObjectType objectType;
    private String columnName;
    private boolean column;
    private Expression expr;

    public SetComment(ServerSession session) {
        super(session);
    }

    @Override
    public int getType() {
        return SQLStatement.COMMENT;
    }

    public void setSchemaName(String schemaName) {
        this.schemaName = schemaName;
    }

    public void setObjectName(String objectName) {
        this.objectName = objectName;
    }

    public void setObjectType(DbObjectType objectType) {
        this.objectType = objectType;
    }

    public void setColumnName(String columnName) {
        this.columnName = columnName;
    }

    public void setColumn(boolean column) {
        this.column = column;
    }

    public void setCommentExpression(Expression expr) {
        this.expr = expr;
    }

    private Schema getSchema() {
        return session.getDatabase().getSchemaForDdl(session, schemaName);
    }

    @Override
    public int update() {
        session.getUser().checkAdmin();
        Database db = session.getDatabase();
        DbObjectLock lock = db.tryExclusiveCommentLock(session);
        if (lock == null)
            return -1;

        DbObject object = null;
        if (schemaName == null) {
            schemaName = session.getCurrentSchemaName();
        }
        switch (objectType) {
        case CONSTANT:
            object = getSchema().getConstantForDdl(session, objectName);
            break;
        case CONSTRAINT:
            object = getSchema().getConstraintForDdl(session, objectName);
            break;
        case INDEX:
            object = getSchema().getIndexForDdl(session, objectName);
            break;
        case SEQUENCE:
            object = getSchema().getSequenceForDdl(session, objectName);
            break;
        case TABLE_OR_VIEW:
            object = getSchema().getTableOrViewForDdl(session, objectName);
            break;
        case TRIGGER:
            object = getSchema().getTriggerForDdl(session, objectName);
            break;
        case FUNCTION_ALIAS:
            object = getSchema().getFunctionForDdl(session, objectName);
            break;
        case USER_DATATYPE:
            object = getSchema().getUserDataTypeForDdl(session, objectName);
            break;
        case ROLE:
            schemaName = null;
            object = db.getRoleForDdl(session, objectName);
            break;
        case USER:
            schemaName = null;
            object = db.getUserForDdl(session, objectName);
            break;
        case SCHEMA:
            schemaName = null;
            object = db.getSchemaForDdl(session, objectName);
            break;
        default:
        }
        if (object == null) {
            throw DbException.get(ErrorCode.GENERAL_ERROR_1, objectName);
        }
        db.checkObjectLiveForDdl(session, object);
        String text = expr.optimize(session).getValue(session).getString();
        if (object.isTemporary()) {
            // Local/global temporary objects are not persisted; keep comments
            // in memory instead of writing persistent Comment meta rows.
            if (column) {
                Table table = (Table) object;
                final Column column = table.getColumn(columnName);
                final String oldColumnComment = column.getComment();
                db.trackInPlaceObjectUpdate(session, table, lock,
                        () -> column.setComment(oldColumnComment), null);
                column.setComment(text);
            } else {
                final DbObject trackedObject = object;
                final String oldComment = trackedObject.getComment();
                db.trackInPlaceObjectUpdate(session, trackedObject, lock,
                        () -> trackedObject.setComment(oldComment), null);
                trackedObject.setComment(text);
            }
            return 0;
        }
        if (column) {
            Table table = (Table) object;
            final Column column = table.getColumn(columnName);
            final String oldColumnComment = column.getComment();
            db.trackInPlaceObjectUpdate(session, table, lock,
                    () -> column.setComment(oldColumnComment), null);
            column.setComment(text);
            db.updateMeta(session, table);
        } else {
            final DbObject trackedObject = object;
            final String oldComment = trackedObject.getComment();
            db.trackInPlaceObjectUpdate(session, trackedObject, lock,
                    () -> trackedObject.setComment(oldComment), null);
            trackedObject.setComment(text);
            if (objectType == DbObjectType.TABLE_OR_VIEW || objectType == DbObjectType.USER
                    || objectType == DbObjectType.INDEX
                    || objectType == DbObjectType.CONSTRAINT) {
                db.updateMeta(session, trackedObject);
            } else {
                Comment comment = db.findCommentForDdl(session, trackedObject);
                if (comment == null) {
                    if (text == null) {
                        // reset a non-existing comment - nothing to do
                    } else {
                        int id = getObjectId();
                        comment = new Comment(db, id, trackedObject);
                        comment.setCommentText(text);
                        db.addDatabaseObject(session, comment, lock);
                    }
                } else {
                    if (text == null) {
                        db.removeDatabaseObject(session, comment, lock);
                    } else {
                        final Comment trackedComment = comment;
                        final String oldText = trackedComment.getCommentText();
                        db.trackInPlaceObjectUpdate(session, trackedComment, lock,
                                () -> trackedComment.setCommentText(oldText), null);
                        trackedComment.setCommentText(text);
                        db.updateMeta(session, trackedComment);
                    }
                }
            }
        }
        return 0;
    }
}
