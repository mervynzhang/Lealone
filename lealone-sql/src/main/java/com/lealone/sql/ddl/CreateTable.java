/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql.ddl;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;

import com.lealone.common.exceptions.ConfigException;
import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.DbSetting;
import com.lealone.db.SysProperties;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.plugin.PluginManager;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.CreateTableData;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableAlterHistory;
import com.lealone.db.table.TableCodeGenerator;
import com.lealone.db.table.TableSetting;
import com.lealone.db.value.DataType;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.dml.Insert;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.optimizer.TableFilter;
import com.lealone.sql.query.Query;
import com.lealone.storage.StorageSetting;

/**
 * This class represents the statement
 * CREATE TABLE
 * 
 * @author H2 Group
 * @author zhh
 */
public class CreateTable extends SchemaStatement {

    protected final CreateTableData data = new CreateTableData();
    protected IndexColumn[] pkColumns;
    protected boolean ifNotExists;

    private final ArrayList<DefinitionStatement> constraintCommands = new ArrayList<>();
    private boolean onCommitDrop;
    private boolean onCommitTruncate;
    private Query asQuery;
    private String comment;
    private String packageName;
    private boolean genCode;
    private String codePath;
    private String codeGenerator;

    public CreateTable(ServerSession session, Schema schema) {
        super(session, schema);
        data.persistIndexes = true;
        data.persistData = true;
    }

    @Override
    public int getType() {
        return SQLStatement.CREATE_TABLE;
    }

    public void setQuery(Query query) {
        this.asQuery = query;
    }

    public void setTemporary(boolean temporary) {
        data.temporary = temporary;
    }

    public void setTableName(String tableName) {
        data.tableName = tableName;
    }

    @Override
    public String getTableName() {
        return data.tableName;
    }

    /**
     * Add a column to this table.
     *
     * @param column the column to add
     */
    public void addColumn(Column column) {
        data.columns.add(column);
    }

    /**
     * Add a constraint statement to this statement.
     * The primary key definition is one possible constraint statement.
     *
     * @param command the statement to add
     */
    public void addConstraintCommand(DefinitionStatement command) {
        if (command instanceof CreateIndex) {
            constraintCommands.add(command);
        } else {
            AlterTableAddConstraint con = (AlterTableAddConstraint) command;
            boolean alreadySet;
            if (con.getType() == SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY) {
                alreadySet = setPrimaryKeyColumns(con.getIndexColumns());
            } else {
                alreadySet = false;
            }
            if (!alreadySet) {
                constraintCommands.add(command);
            }
        }
    }

    public void setIfNotExists(boolean ifNotExists) {
        this.ifNotExists = ifNotExists;
    }

    private void validateParameters() {
        CaseInsensitiveMap<String> parameters = new CaseInsensitiveMap<>();
        if (data.storageEngineParams != null)
            parameters.putAll(data.storageEngineParams);
        if (parameters.isEmpty())
            return;

        HashSet<String> recognizedSettingOptions = new HashSet<>(
                StorageSetting.values().length + TableSetting.values().length);
        recognizedSettingOptions.addAll(DbSetting.getRecognizedStorageSetting());
        for (StorageSetting s : StorageSetting.values())
            recognizedSettingOptions.add(s.name());
        for (TableSetting s : TableSetting.values())
            recognizedSettingOptions.add(s.name());

        parameters.removeAll(recognizedSettingOptions);
        if (!parameters.isEmpty()) {
            throw new ConfigException(String.format("Unrecognized parameters: %s for table %s, " //
                    + "recognized setting options: %s", //
                    parameters.keySet(), data.tableName, recognizedSettingOptions));
        }
    }

    @Override
    public int update() {
        validateParameters();
        boolean needsIndexLock = false;
        boolean needsConstraintLock = false;
        for (int i = 0; i < constraintCommands.size(); i++) {
            DefinitionStatement command = constraintCommands.get(i);
            if (command instanceof CreateIndex) {
                needsIndexLock = true;
            } else if (command instanceof AlterTableAddConstraint) {
                needsConstraintLock = true;
            }
        }
        // Acquire all schema DDL locks in a fixed order before creating the
        // table or taking any table lock, so a lock conflict returns -1 without
        // leaving a half-created table or silently skipping inline constraints
        // and indexes.
        boolean[] schemaLockNew = new boolean[1];
        DbObjectLock lock = trySchemaLock(schema, DbObjectType.TABLE_OR_VIEW, session,
                schemaLockNew);
        if (lock == null)
            return -1;
        DbObjectLock indexLock = null;
        boolean indexLockNew = false;
        if (needsIndexLock) {
            boolean[] newFlag = new boolean[1];
            indexLock = trySchemaLock(schema, DbObjectType.INDEX, session, newFlag);
            if (indexLock == null) {
                releaseSchemaLock(lock, schemaLockNew[0], session);
                return -1;
            }
            indexLockNew = newFlag[0];
        }
        DbObjectLock constraintLock = null;
        boolean constraintLockNew = false;
        if (needsConstraintLock) {
            boolean[] newFlag = new boolean[1];
            constraintLock = trySchemaLock(schema, DbObjectType.CONSTRAINT, session, newFlag);
            if (constraintLock == null) {
                releaseSchemaLock(indexLock, indexLockNew, session);
                releaseSchemaLock(lock, schemaLockNew[0], session);
                return -1;
            }
            constraintLockNew = newFlag[0];
        }

        Database db = session.getDatabase();
        if (!db.isPersistent()) {
            data.persistIndexes = false;
        }
        if (schema.findTableOrViewForDdl(session, data.tableName) != null) {
            if (ifNotExists) {
                return 0;
            }
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1, data.tableName);
        }
        if (asQuery != null) {
            asQuery.prepare();
            if (data.columns.isEmpty()) {
                generateColumnsFromQuery();
            } else if (data.columns.size() != asQuery.getColumnCount()) {
                throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
            }
        }
        if (pkColumns != null) {
            for (Column c : data.columns) {
                for (IndexColumn idxCol : pkColumns) {
                    if (c.getName().equals(idxCol.columnName)) {
                        c.setNullable(false);
                    }
                }
            }
        }
        checkNotNullConstraintNames(db);
        data.id = getObjectId();
        data.create = !session.getDatabase().isStarting();
        data.session = session;
        boolean isSessionTemporary = data.temporary && !data.globalTemporary;
        Table table = schema.createTable(data);
        if (!data.temporary && !session.getDatabase().isStarting() && table.getId() > 0) {
            // A reused table id must not inherit alter-history rows (positive
            // versions or negative deferred evidence) from a previously
            // dropped table whose deferred cleanup may still be pending.
            TableAlterHistory history = session.getDatabase().getTableAlterHistory();
            if (history != null && history.isReady() && !history.isHistoryTable(table)) {
                int tableId = table.getId();
                long tableToken = db.getObjectIdToken(tableId);
                try {
                    history.deleteRecords(session, tableId);
                } catch (RuntimeException e) {
                    // Failure before schema.add: release the freshly allocated
                    // id/owner and table resources instead of leaking them.
                    db.cleanupFailedAddedObject(table, tableId, tableToken);
                    throw e;
                }
            }
        }
        ArrayList<Sequence> sequences = new ArrayList<>();
        for (Column c : data.columns) {
            if (c.isAutoIncrement()) {
                int objId = getObjectId();
                c.convertAutoIncrementToSequence(session, schema, objId, data.temporary, lock);
            }
            Sequence seq = c.getSequence();
            if (seq != null) {
                sequences.add(seq);
            }
        }
        // INFORMATION_SCHEMA、PERFORMANCE_SCHEMA的表不生成代码
        if (schema.getId() >= 0 && !session.getDatabase().isStarting()
                && CreateService.isAgentEnabled(session)) {
            if (packageName == null)
                packageName = "model";
            if (codePath == null)
                codePath = new File(SysProperties.getBaseDir(), "src").getAbsolutePath();
            genCode = true;
        }
        table.setComment(comment);
        table.setPackageName(packageName);
        table.setCodePath(codePath);
        if (isSessionTemporary) {
            if (onCommitDrop) {
                table.setOnCommitDrop(true);
            }
            if (onCommitTruncate) {
                table.setOnCommitTruncate(true);
            }
            session.addLocalTempTable(table);
        } else {
            schema.add(session, table, lock);
        }
        try {
            boolean[] tableLockNew = new boolean[1];
            if (!table.tryExclusiveLock(session, tableLockNew)) {
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                        "table " + data.tableName + " (CREATE TABLE)",
                        "table is locked by another transaction");
            }
            TableFilter tf = new TableFilter(session, table, null, false, null);
            for (Column c : data.columns) {
                c.prepareExpression(session, tf);
            }
            for (Sequence sequence : sequences) {
                table.addSequence(sequence);
            }
            for (DefinitionStatement command : constraintCommands) {
                int result;
                if (command instanceof CreateIndex) {
                    result = ((CreateIndex) command).update(indexLock);
                } else {
                    result = ((AlterTableAddConstraint) command).update(constraintLock);
                }
                if (result < 0) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1,
                            "table " + data.tableName + " (CREATE TABLE)",
                            "another transaction is executing DDL on table " + data.tableName);
                }
            }
            if (asQuery != null) {
                Insert insert = new Insert(session);
                insert.setQuery(asQuery);
                insert.setTable(table);
                insert.prepare();
                insert.update();
            }
        } catch (RuntimeException e) {
            db.checkPowerOff();
            // 这里必须做即时删除: 建表失败后如果不把表从schema里摘掉, 失败的语句会把表留在schema里。
            // 传null(不注册回滚handler)是因为 schema.add 已经用同一个lock给这份快照注册过handler了,
            // 再注册一次没有意义(同一快照会被处理两次, 虽然TransactionalDbObjects的commit/rollback
            // 有幂等保护, 但没必要); 反过来用lock还会在"语句级回滚已先发生"的路径上
            // 把handler注册到已经unlock过的锁上, 变成stale handler。
            schema.remove(session, table, null);
            throw e;
        }

        String varName = "disable_generate_code";
        if (session.getDatabase().getSettings().databaseToUpper)
            varName = varName.toUpperCase();
        boolean disableGenCode = session.getVariable(varName).getBoolean();

        // 数据库在启动阶段执行建表语句时不用再生成代码
        if (genCode && !session.getDatabase().isStarting() && !disableGenCode) {
            if (codeGenerator == null)
                codeGenerator = "default_table_code_generator"; // 采用ORM框架的默认值，兼容老版本
            TableCodeGenerator tGenerator = PluginManager.getPlugin(TableCodeGenerator.class,
                    codeGenerator);
            if (tGenerator == null)
                throw DbException.get(ErrorCode.PLUGIN_NOT_FOUND_1, codeGenerator);
            tGenerator.genCode(session, table, table, 1);
        }
        return 0;
    }

    private void checkNotNullConstraintNames(Database db) {
        for (int i = 0; i < data.columns.size(); i++) {
            String name = data.columns.get(i).getNotNullConstraintName();
            if (name == null) {
                continue;
            }
            for (int j = 0; j < i; j++) {
                String other = data.columns.get(j).getNotNullConstraintName();
                if (other != null && db.equalsIdentifiers(other, name)) {
                    throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, name);
                }
            }
            if (AlterTableAddConstraint.constraintNameExists(session, schema, name, null)) {
                throw DbException.get(ErrorCode.CONSTRAINT_ALREADY_EXISTS_1, name);
            }
        }
    }

    private void generateColumnsFromQuery() {
        int columnCount = asQuery.getColumnCount();
        ArrayList<Expression> expressions = asQuery.getExpressions();
        for (int i = 0; i < columnCount; i++) {
            Expression expr = expressions.get(i);
            int type = expr.getType();
            String name = expr.getAlias();
            long precision = expr.getPrecision();
            int displaySize = expr.getDisplaySize();
            DataType dt = DataType.getDataType(type);
            if (precision > 0 && //
                    (dt.defaultPrecision == 0 //
                            || (dt.defaultPrecision > precision
                                    && dt.defaultPrecision < Byte.MAX_VALUE))) {
                // dont' set precision to MAX_VALUE if this is the default
                precision = dt.defaultPrecision;
            }
            int scale = expr.getScale();
            if (scale > 0 && (dt.defaultScale == 0
                    || (dt.defaultScale > scale && dt.defaultScale < precision))) {
                scale = dt.defaultScale;
            }
            if (scale > precision) {
                precision = scale;
            }
            Column col = new Column(name, type, precision, scale, displaySize);
            addColumn(col);
        }
    }

    /**
     * Sets the primary key columns, but also check if a primary key
     * with different columns is already defined.
     *
     * @param columns the primary key columns
     * @return true if the same primary key columns where already set
     */
    private boolean setPrimaryKeyColumns(IndexColumn[] columns) {
        if (pkColumns != null) {
            int len = columns.length;
            if (len != pkColumns.length) {
                throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
            }
            for (int i = 0; i < len; i++) {
                if (!columns[i].columnName.equals(pkColumns[i].columnName)) {
                    throw DbException.get(ErrorCode.SECOND_PRIMARY_KEY);
                }
            }
            return true;
        }
        this.pkColumns = columns;
        return false;
    }

    public void setPersistIndexes(boolean persistIndexes) {
        data.persistIndexes = persistIndexes;
    }

    public void setPersistData(boolean persistData) {
        data.persistData = persistData;
        if (!persistData) {
            data.persistIndexes = false;
        }
    }

    public void setGlobalTemporary(boolean globalTemporary) {
        data.globalTemporary = globalTemporary;
    }

    public void setHidden(boolean isHidden) {
        data.isHidden = isHidden;
    }

    /**
     * This temporary table is dropped on commit.
     */
    public void setOnCommitDrop() {
        this.onCommitDrop = true;
    }

    /**
     * This temporary table is truncated on commit.
     */
    public void setOnCommitTruncate() {
        this.onCommitTruncate = true;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public String getComment() {
        return comment;
    }

    public void setStorageEngineName(String storageEngineName) {
        data.storageEngineName = storageEngineName;
    }

    public void setStorageEngineParams(CaseInsensitiveMap<String> storageEngineParams) {
        data.storageEngineParams = storageEngineParams;
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public String getPackageName() {
        return packageName;
    }

    public void setGenCode(boolean genCode) {
        this.genCode = genCode;
    }

    public boolean isGenCode() {
        return genCode;
    }

    public void setCodePath(String codePath) {
        this.codePath = codePath;
    }

    public String getCodePath() {
        return codePath;
    }

    public void setCodeGenerator(String codeGenerator) {
        this.codeGenerator = codeGenerator;
    }

    public CreateTableData getCreateTableData() {
        return data;
    }
}
