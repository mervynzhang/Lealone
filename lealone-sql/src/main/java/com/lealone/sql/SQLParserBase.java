/*
 * Copyright 2004-2014 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package com.lealone.sql;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.text.Collator;
import java.util.ArrayList;
import java.util.HashSet;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.exceptions.UnsupportedSchemaException;
import com.lealone.common.util.CaseInsensitiveMap;
import com.lealone.common.util.MathUtils;
import com.lealone.common.util.StatementBuilder;
import com.lealone.common.util.StringUtils;
import com.lealone.common.util.Utils;
import com.lealone.db.Constants;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.DbSetting;
import com.lealone.db.DbSettings;
import com.lealone.db.LealoneDatabase;
import com.lealone.db.Mode;
import com.lealone.db.Procedure;
import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.api.Trigger;
import com.lealone.db.auth.Right;
import com.lealone.db.auth.Role;
import com.lealone.db.auth.User;
import com.lealone.db.constraint.ConstraintReferential;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexColumn;
import com.lealone.db.result.SortOrder;
import com.lealone.db.schema.FunctionAlias;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.schema.UserAggregate;
import com.lealone.db.schema.UserDataType;
import com.lealone.db.service.Service;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionSetting;
import com.lealone.db.table.Column;
import com.lealone.db.table.Column.EnumColumn;
import com.lealone.db.table.Column.ListColumn;
import com.lealone.db.table.Column.MapColumn;
import com.lealone.db.table.Column.SetColumn;
import com.lealone.db.table.CreateTableData;
import com.lealone.db.table.DummyTable;
import com.lealone.db.table.RangeTable;
import com.lealone.db.table.Table;
import com.lealone.db.table.TableView;
import com.lealone.db.value.CompareMode;
import com.lealone.db.value.DataType;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueBoolean;
import com.lealone.db.value.ValueBytes;
import com.lealone.db.value.ValueDate;
import com.lealone.db.value.ValueDecimal;
import com.lealone.db.value.ValueInt;
import com.lealone.db.value.ValueLong;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.db.value.ValueTime;
import com.lealone.db.value.ValueTimestamp;
import com.lealone.sql.admin.CreatePlugin;
import com.lealone.sql.admin.DropPlugin;
import com.lealone.sql.admin.ShutdownDatabase;
import com.lealone.sql.admin.ShutdownPlugin;
import com.lealone.sql.admin.ShutdownServer;
import com.lealone.sql.admin.StartPlugin;
import com.lealone.sql.admin.StartServer;
import com.lealone.sql.config.Config;
import com.lealone.sql.config.LealoneConfig;
import com.lealone.sql.ddl.AlterDatabase;
import com.lealone.sql.ddl.AlterRole;
import com.lealone.sql.ddl.AlterIndexRename;
import com.lealone.sql.ddl.AlterSchemaRename;
import com.lealone.sql.ddl.AlterSequence;
import com.lealone.sql.ddl.AlterTableAddConstraint;
import com.lealone.sql.ddl.AlterTableAlterColumn;
import com.lealone.sql.ddl.AlterTableAlterConstraint;
import com.lealone.sql.ddl.AlterTableDropConstraint;
import com.lealone.sql.ddl.AlterTableRename;
import com.lealone.sql.ddl.AlterTableRenameColumn;
import com.lealone.sql.ddl.AlterTableRenameConstraint;
import com.lealone.sql.ddl.AlterTableSet;
import com.lealone.sql.ddl.AlterUser;
import com.lealone.sql.ddl.AlterView;
import com.lealone.sql.ddl.Analyze;
import com.lealone.sql.ddl.CreateAggregate;
import com.lealone.sql.ddl.CreateConstant;
import com.lealone.sql.ddl.CreateDatabase;
import com.lealone.sql.ddl.CreateFunctionAlias;
import com.lealone.sql.ddl.CreateIndex;
import com.lealone.sql.ddl.CreateRole;
import com.lealone.sql.ddl.CreateSchema;
import com.lealone.sql.ddl.CreateSequence;
import com.lealone.sql.ddl.CreateService;
import com.lealone.sql.ddl.CreateTable;
import com.lealone.sql.ddl.CreateTrigger;
import com.lealone.sql.ddl.CreateUser;
import com.lealone.sql.ddl.CreateUserDataType;
import com.lealone.sql.ddl.CreateView;
import com.lealone.sql.ddl.DeallocateProcedure;
import com.lealone.sql.ddl.DefinitionStatement;
import com.lealone.sql.ddl.DropAggregate;
import com.lealone.sql.ddl.DropConstant;
import com.lealone.sql.ddl.DropDatabase;
import com.lealone.sql.ddl.DropFunctionAlias;
import com.lealone.sql.ddl.DropIndex;
import com.lealone.sql.ddl.DropRole;
import com.lealone.sql.ddl.DropSchema;
import com.lealone.sql.ddl.DropSequence;
import com.lealone.sql.ddl.DropService;
import com.lealone.sql.ddl.DropTable;
import com.lealone.sql.ddl.DropTrigger;
import com.lealone.sql.ddl.DropUser;
import com.lealone.sql.ddl.DropUserDataType;
import com.lealone.sql.ddl.DropView;
import com.lealone.sql.ddl.GrantRevoke;
import com.lealone.sql.ddl.PrepareProcedure;
import com.lealone.sql.ddl.Repack;
import com.lealone.sql.ddl.RepairTable;
import com.lealone.sql.ddl.SetComment;
import com.lealone.sql.ddl.TruncateTable;
import com.lealone.sql.ddl.UserStatement;
import com.lealone.sql.dml.Backup;
import com.lealone.sql.dml.Call;
import com.lealone.sql.dml.Copy;
import com.lealone.sql.dml.Delete;
import com.lealone.sql.dml.ExecuteProcedure;
import com.lealone.sql.dml.ExecuteService;
import com.lealone.sql.dml.ExecuteStatement;
import com.lealone.sql.dml.Explain;
import com.lealone.sql.dml.GenScript;
import com.lealone.sql.dml.Insert;
import com.lealone.sql.dml.Merge;
import com.lealone.sql.dml.NoOperation;
import com.lealone.sql.dml.Restore;
import com.lealone.sql.dml.RestorePgDump;
import com.lealone.sql.dml.RunScript;
import com.lealone.sql.dml.SetDatabase;
import com.lealone.sql.dml.SetSession;
import com.lealone.sql.dml.SetStatement;
import com.lealone.sql.dml.TransactionStatement;
import com.lealone.sql.dml.Update;
import com.lealone.sql.expression.Alias;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ExpressionColumn;
import com.lealone.sql.expression.ExpressionList;
import com.lealone.sql.expression.Operation;
import com.lealone.sql.expression.Parameter;
import com.lealone.sql.expression.Rownum;
import com.lealone.sql.expression.SelectOrderBy;
import com.lealone.sql.expression.SequenceValue;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.Variable;
import com.lealone.sql.expression.Wildcard;
import com.lealone.sql.expression.WindowFunction;
import com.lealone.sql.expression.aggregate.AGroupConcat;
import com.lealone.sql.expression.aggregate.AJsonArrayAgg;
import com.lealone.sql.expression.aggregate.AJsonObjectAgg;
import com.lealone.sql.expression.aggregate.Aggregate;
import com.lealone.sql.expression.aggregate.BuiltInAggregate;
import com.lealone.sql.expression.aggregate.JavaAggregate;
import com.lealone.sql.expression.condition.CompareLike;
import com.lealone.sql.expression.condition.Comparison;
import com.lealone.sql.expression.condition.ConditionAndOr;
import com.lealone.sql.expression.condition.ConditionAny;
import com.lealone.sql.expression.condition.ConditionExists;
import com.lealone.sql.expression.condition.ConditionIn;
import com.lealone.sql.expression.condition.ConditionInSelect;
import com.lealone.sql.expression.condition.ConditionIsJson;
import com.lealone.sql.expression.condition.ConditionNot;
import com.lealone.sql.expression.function.DateTimeFunction;
import com.lealone.sql.expression.function.Function;
import com.lealone.sql.expression.function.FunctionTable;
import com.lealone.sql.expression.function.JavaFunction;
import com.lealone.sql.expression.function.JsonFunction;
import com.lealone.sql.expression.function.StringFunction;
import com.lealone.sql.expression.function.SystemFunction;
import com.lealone.sql.expression.function.TableFunction;
import com.lealone.sql.expression.subquery.SubQuery;
import com.lealone.sql.optimizer.SingleColumnResolver;
import com.lealone.sql.optimizer.TableFilter;
import com.lealone.sql.optimizer.TableFilter.TableFilterVisitor;
import com.lealone.sql.query.Query;
import com.lealone.sql.query.Select;
import com.lealone.sql.query.SelectUnion;

/**
 * The parser is used to convert a SQL statement string to an command object.
 * 
 * @author H2 Group
 * @author zhh
 */
public class SQLParserBase implements SQLParser {

    static {
        Column.setComputedExpressionEvaluator((s, t, e, r) -> {
            TableFilter filter = new TableFilter(s, t, null, false, null);
            IExpression optimized = filter.optimizeExpression(s, e);
            return filter.getExpressionValue(s, optimized, r);
        });
    }

    // used during the tokenizer phase
    protected static final int CHAR_END = 1, CHAR_VALUE = 2, CHAR_QUOTED = 3;
    protected static final int CHAR_NAME = 4, CHAR_SPECIAL_1 = 5, CHAR_SPECIAL_2 = 6;
    protected static final int CHAR_STRING = 7, CHAR_DOT = 8, CHAR_DOLLAR_QUOTED_STRING = 9;

    // this are token types
    protected static final int KEYWORD = 1, IDENTIFIER = 2, PARAMETER = 3, END = 4, VALUE = 5;
    protected static final int EQUAL = 6, BIGGER_EQUAL = 7, BIGGER = 8;
    protected static final int SMALLER = 9, SMALLER_EQUAL = 10, NOT_EQUAL = 11, AT = 12;
    protected static final int MINUS = 13, PLUS = 14, STRING_CONCAT = 15;
    protected static final int OPEN = 16, CLOSE = 17, NULL = 18, TRUE = 19, FALSE = 20;
    protected static final int CURRENT_TIMESTAMP = 21, CURRENT_DATE = 22, CURRENT_TIME = 23, ROWNUM = 24;
    protected static final int SPATIAL_INTERSECTS = 25;

    protected final Database database;
    protected final ServerSession session;
    protected final Mode mode;

    /**
     * @see DbSettings#databaseToUpper
     */
    protected final boolean identifiersToUpper;

    /** indicates character-type for each char in sqlCommand */
    protected int[] characterTypes;
    protected int currentTokenType;
    protected String currentToken;
    protected boolean currentTokenQuoted;
    protected Value currentValue;
    protected String originalSQL;
    /** copy of originalSQL, with comments blanked out */
    protected String sqlCommand;
    /** cached array if chars from sqlCommand */
    protected char[] sqlCommandChars;
    /** index into sqlCommand of previous token */
    protected int lastParseIndex;
    /** index into sqlCommand of current token */
    protected int parseIndex;
    protected CreateView createView;
    protected StatementBase currentStatement;
    protected Select currentSelect;
    protected String schemaName;
    protected boolean rightsChecked;
    protected boolean recompileAlways;
    // 当前解析的是DDL语句时，DDL相关的对象查找必须看到最新已提交DDL视图
    // (ForDdl)，避免RR快照漏掉并发创建/删除后改名/授权的对象。普通SELECT
    // 仍使用事务快照语义。
    protected boolean ddlParsing;
    protected ArrayList<String> expectedList;
    protected ArrayList<Parameter> parameters;
    protected ArrayList<Parameter> indexedParameterList;
    protected boolean isJson;

    public SQLParserBase() {
        this.database = null;
        this.session = null;
        this.mode = Mode.getDefaultMode();
        this.identifiersToUpper = false;
    }

    public SQLParserBase(ServerSession session) {
        this.database = session.getDatabase();
        this.session = session;
        this.mode = database.getMode();
        this.identifiersToUpper = database.getSettings().databaseToUpper;
    }

    @Override
    public void setRightsChecked(boolean rightsChecked) {
        this.rightsChecked = rightsChecked;
    }

    /**
     * Parse a SQL code snippet that represents an expression.
     *
     * @param sql the code snippet
     * @return the expression object
     */
    @Override
    public Expression parseExpression(String sql) {
        parameters = Utils.newSmallArrayList();
        initialize(sql);
        read();
        return readExpression();
    }

    /**
     * Parse a SQL code snippet that represents a table name.
     *
     * @param sql the code snippet
     * @return the table object
     */
    public Table parseTableName(String sql) {
        parameters = Utils.newSmallArrayList();
        initialize(sql);
        read();
        return readTableOrView();
    }

    /**
     * Parse a statement or a list of statements.
     *
     * @param sql the SQL statement to parse
     * @return the parsed statement(s)
     */
    @Override
    public StatementBase parse(String sql) {
        StatementBase s = null;
        try {
            try {
                // first, try the fast variant
                s = parse(sql, false);
            } catch (DbException e) {
                if (e.getErrorCode() == ErrorCode.SYNTAX_ERROR_1) {
                    // Drop the failed fast-parse partial AST before allocating
                    // fresh parse buffers for the detailed error pass.
                    currentStatement = null;
                    currentSelect = null;
                    parameters = null;
                    indexedParameterList = null;
                    createView = null;
                    originalSQL = null;
                    sqlCommand = null;
                    // now, get the detailed exception
                    s = parse(sql, true);
                } else {
                    throw e.addSQL(sql); // 比如update时如果表名不存在就会是ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1
                }
            }

            s.setPrepareAlways(recompileAlways);
            s.setParameterList(parameters);
            boolean hasMore = isToken(";");
            if (hasMore) {
                String remaining = originalSQL.substring(parseIndex);
                if (remaining.trim().length() != 0) {
                    s = new StatementList(session, s, remaining);
                    s.setSQL(sql);
                }
            } else if (currentTokenType != END) {
                throw getSyntaxError();
            }
        } catch (DbException e) {
            throw e.addSQL(originalSQL);
        }
        return s;
    }

    protected StatementBase parse(String sql, boolean withExpectedList) {
        initialize(sql);
        if (withExpectedList) {
            expectedList = Utils.newSmallArrayList();
        } else {
            expectedList = null;
        }
        parameters = Utils.newSmallArrayList();
        currentSelect = null;
        currentStatement = null;
        createView = null;
        recompileAlways = false;
        indexedParameterList = null;
        read();
        return parseStatement();
    }

    protected StatementBase parseStatement() {
        int start = lastParseIndex;
        StatementBase s = null;
        String token = currentToken;
        ddlParsing = isDdlStatementToken(token);
        if (token.isEmpty()) {
            s = new NoOperation(session);
        } else {
            char first = token.charAt(0);
            switch (first) {
            case '?':
                // read the ? as a parameter
                readTerm();
                // this is an 'out' parameter - set a dummy value
                parameters.get(0).setValue(ValueNull.INSTANCE);
                read("=");
                read("CALL");
                s = parseCall();
                break;
            case '(':
                s = parseSelect();
                break;
            case 'a':
            case 'A':
                if (readIf("ALTER")) {
                    s = parseAlter();
                } else if (readIf("ANALYZE")) {
                    s = parseAnalyze();
                }
                break;
            case 'b':
            case 'B':
                if (readIf("BACKUP")) {
                    s = parseBackup();
                } else if (readIf("BEGIN")) {
                    s = parseBegin();
                }
                break;
            case 'c':
            case 'C':
                if (readIf("COMMIT")) {
                    s = parseCommit();
                } else if (readIf("CREATE")) {
                    s = parseCreate();
                } else if (readIf("CALL")) {
                    s = parseCall();
                } else if (readIf("CHECKPOINT")) {
                    s = parseCheckpoint();
                } else if (readIf("COMMENT")) {
                    s = parseComment();
                } else if (readIf("COPY")) {
                    s = parseCopy();
                }
                break;
            case 'd':
            case 'D':
                if (readIf("DELETE")) {
                    s = parseDelete();
                } else if (readIf("DROP")) {
                    s = parseDrop();
                } else if (readIf("DECLARE")) {
                    // support for DECLARE GLOBAL TEMPORARY TABLE...
                    s = parseCreate();
                } else if (readIf("DEALLOCATE")) {
                    s = parseDeallocate();
                }
                break;
            case 'e':
            case 'E':
                if (readIf("EXPLAIN")) {
                    s = parseExplain();
                } else if (readIf("EXECUTE")) {
                    s = parseExecute();
                }
                break;
            case 'f':
            case 'F':
                if (isToken("FROM")) {
                    s = parseSelect();
                }
                break;
            case 'g':
            case 'G':
                if (readIf("GRANT")) {
                    s = parseGrantRevoke(SQLStatement.GRANT);
                }
                break;
            case 'h':
            case 'H':
                if (readIf("HELP")) {
                    s = parseHelp();
                }
                break;
            case 'i':
            case 'I':
                if (readIf("INSERT")) {
                    s = parseInsert();
                }
                break;
            case 'm':
            case 'M':
                if (readIf("MERGE")) {
                    s = parseMerge();
                }
                break;
            case 'p':
            case 'P':
                if (readIf("PREPARE")) {
                    s = parsePrepare();
                }
                break;
            case 'r':
            case 'R':
                if (readIf("ROLLBACK")) {
                    s = parseRollback();
                } else if (readIf("REVOKE")) {
                    s = parseGrantRevoke(SQLStatement.REVOKE);
                } else if (readIf("RUNSCRIPT")) {
                    s = parseRunScript();
                } else if (readIf("RELEASE")) {
                    s = parseReleaseSavepoint();
                } else if (readIf("REPACK")) {
                    s = parseRepack();
                } else if (readIf("REPAIR")) {
                    s = parseRepair();
                } else if (readIf("RESTORE")) {
                    s = parseRestore();
                }
                break;
            case 's':
            case 'S':
                if (isToken("SELECT")) {
                    s = parseSelect();
                } else if (readIf("SET")) {
                    s = parseSet();
                } else if (readIf("SAVEPOINT")) {
                    s = parseSavepoint();
                } else if (readIf("SCRIPT")) {
                    s = parseScript();
                } else if (readIf("SHUTDOWN") || readIf("STOP")) {
                    s = parseShutdown();
                } else if (readIf("SHOW")) {
                    s = parseShow();
                } else if (readIf("START")) {
                    s = parseStart();
                }
                break;
            case 't':
            case 'T':
                if (readIf("TRUNCATE")) {
                    s = parseTruncate();
                } else if (readIf("TABLE")) {
                    s = parseExplicitTable();
                }
                break;
            case 'u':
            case 'U':
                if (readIf("UPDATE")) {
                    s = parseUpdate();
                } else if (readIf("USE")) {
                    s = parseUse();
                }
                break;
            case 'v':
            case 'V':
                if (readIf("VALUES")) {
                    s = parseValues();
                }
                break;
            case 'w':
            case 'W':
                if (readIf("WITH")) {
                    s = parseWith();
                }
                break;
            case ';':
                s = new NoOperation(session);
                break;
            default:
                s = parseStatement(first);
                // throw getSyntaxError();
            }
            if (s == null)
                s = parseStatement(first);
            if (indexedParameterList != null) {
                for (int i = 0, size = indexedParameterList.size(); i < size; i++) {
                    if (indexedParameterList.get(i) == null) {
                        indexedParameterList.set(i, new Parameter(i));
                    }
                }
                parameters = indexedParameterList;
            }
            if (readIf("{")) { // 例如: "INSERT INTO test(id, name) VALUES(?,?) {1:600, 2:'zhh'}";
                do {
                    int index = (int) readLong() - 1;
                    if (index < 0 || index >= parameters.size()) {
                        throw getSyntaxError();
                    }
                    Parameter p = parameters.get(index);
                    if (p == null) {
                        throw getSyntaxError();
                    }
                    read(":");
                    Expression expr = readExpression();
                    expr = expr.optimize(session);
                    p.setValue(expr.getValue(session));
                } while (readIf(","));
                read("}");
                for (Parameter p : parameters) {
                    p.checkSet();
                }
                parameters.clear();
            }
        }
        if (s == null) {
            if (session.getDatabase().isAgentEnabled()) {
                currentTokenType = END;
                return new AgentStatement(session, originalSQL);
            }
            throw getSyntaxError();
        }
        setSQL(s, null, start);
        return s;
    }

    private static boolean isDdlStatementToken(String token) {
        if (token == null) {
            return false;
        }
        return token.equalsIgnoreCase("ALTER") || token.equalsIgnoreCase("CREATE")
                || token.equalsIgnoreCase("DROP") || token.equalsIgnoreCase("GRANT")
                || token.equalsIgnoreCase("REVOKE") || token.equalsIgnoreCase("COMMENT")
                || token.equalsIgnoreCase("TRUNCATE") || token.equalsIgnoreCase("REPACK")
                || token.equalsIgnoreCase("REPAIR") || token.equalsIgnoreCase("ANALYZE")
                || token.equalsIgnoreCase("DECLARE") || token.equalsIgnoreCase("RUNSCRIPT");
    }

    protected StatementBase parseStatement(char first) {
        return null;
    }

    protected DbException getSyntaxError() {
        if (expectedList == null || expectedList.isEmpty()) {
            return DbException.getSyntaxError(sqlCommand, parseIndex);
        }
        StatementBuilder buff = new StatementBuilder();
        for (String e : expectedList) {
            buff.appendExceptFirst(", ");
            buff.append(e);
        }
        return DbException.getSyntaxError(sqlCommand, parseIndex, buff.toString());
    }

    protected StatementBase parseBackup() {
        Backup command = new Backup(session);
        read("TO");
        command.setFileName(readString());
        if (readIf("LAST")) {
            read("DATE");
            command.setLastDate(readString());
        } else if (readIf("INCREMENTAL")) {
            read("FROM");
            command.setBaseFileName(readString());
        }
        return command;
    }

    protected StatementBase parseRestore() {
        if (readIf("FROM")) {
            if (readIf("POSTGRESQL")) {
                read("DUMP");
                RestorePgDump command = new RestorePgDump(session);
                command.setFileName(readString());
                return command;
            }
            Restore command = new Restore(session);
            command.setFileName(readString());
            read("TO");
            command.setTargetDir(readString());
            return command;
        }
        throw getSyntaxError();
    }

    protected StatementBase parseAnalyze() {
        Analyze command = new Analyze(session);
        if (readIf("SAMPLE_SIZE")) {
            command.setSample(readPositiveInt());
        }
        return command;
    }

    protected StatementBase parseShutdown() {
        if (readIf("SERVER")) {
            return parseShutdownServer();
        } else if (readIf("PLUGIN")) {
            return parseShutdownPlugin();
        } else {
            return parseShutdownDatabase();
        }
    }

    protected StatementBase parseShutdownPlugin() {
        return new ShutdownPlugin(session, readUniqueIdentifier());
    }

    protected StatementBase parseShutdownServer() {
        String name = null;
        int port = 0;
        if (currentTokenType == END || isToken(";")) {
            port = -1;
        } else {
            if (currentTokenType == IDENTIFIER)
                name = readUniqueIdentifier();
            else
                port = readInt();
        }
        return new ShutdownServer(session, port, name);
    }

    protected StatementBase parseShutdownDatabase() {
        read("DATABASE");
        String dbName = readUniqueIdentifier();
        boolean immediately = readIf("IMMEDIATELY");
        // 如果已经关闭了什么都不做
        if (LealoneDatabase.getInstance().isClosed(dbName))
            return new NoOperation(session);
        Database db = LealoneDatabase.getInstance().getDatabase(dbName);
        return new ShutdownDatabase(session, db, immediately);
    }

    protected StatementBase parseStartPlugin() {
        return new StartPlugin(session, readUniqueIdentifier());
    }

    protected StatementBase parseStartServer() {
        String name = readUniqueIdentifier();
        CaseInsensitiveMap<String> parameters = parseParameters();
        return new StartServer(session, name, parameters);
    }

    protected StatementBase parseStart() {
        if (readIf("SERVER")) {
            return parseStartServer();
        } else if (readIf("PLUGIN")) {
            return parseStartPlugin();
        } else {
            throw getSyntaxError();
        }
    }

    protected TransactionStatement parseBegin() {
        TransactionStatement command;
        if (!readIf("WORK")) {
            readIf("TRANSACTION");
        }
        command = new TransactionStatement(session, SQLStatement.BEGIN);
        return command;
    }

    protected TransactionStatement parseCommit() {
        TransactionStatement command;
        if (readIf("TRANSACTION")) {
            command = new TransactionStatement(session, SQLStatement.COMMIT_TRANSACTION);
            command.setTransactionName(readUniqueIdentifier());
            return command;
        }
        command = new TransactionStatement(session, SQLStatement.COMMIT);
        readIf("WORK");
        return command;
    }

    protected TransactionStatement parseRollback() {
        TransactionStatement command;
        if (readIf("TRANSACTION")) {
            command = new TransactionStatement(session, SQLStatement.ROLLBACK_TRANSACTION);
            command.setTransactionName(readUniqueIdentifier());
            return command;
        }
        if (readIf("TO")) {
            read("SAVEPOINT");
            command = new TransactionStatement(session, SQLStatement.ROLLBACK_TO_SAVEPOINT);
            command.setSavepointName(readUniqueIdentifier());
        } else {
            readIf("WORK");
            command = new TransactionStatement(session, SQLStatement.ROLLBACK);
        }
        return command;
    }

    protected StatementBase parsePrepare() {
        if (readIf("COMMIT")) {
            TransactionStatement command = new TransactionStatement(session,
                    SQLStatement.PREPARE_COMMIT);
            command.setTransactionName(readUniqueIdentifier());
            return command;
        }
        String procedureName = readAliasIdentifier();
        if (readIf("(")) {
            ArrayList<Column> list = Utils.newSmallArrayList();
            for (int i = 0;; i++) {
                Column column = parseColumnForTable("C" + i, true);
                list.add(column);
                if (readIf(")")) {
                    break;
                }
                read(",");
            }
        }
        read("AS");
        StatementBase prep = parseStatement();
        PrepareProcedure command = new PrepareProcedure(session);
        command.setProcedureName(procedureName);
        command.setPrepared(prep);
        return command;
    }

    protected TransactionStatement parseSavepoint() {
        TransactionStatement command = new TransactionStatement(session, SQLStatement.SAVEPOINT);
        command.setSavepointName(readUniqueIdentifier());
        return command;
    }

    protected StatementBase parseReleaseSavepoint() {
        StatementBase command = new NoOperation(session);
        readIf("SAVEPOINT");
        readUniqueIdentifier();
        return command;
    }

    protected Schema getSchema(String schemaName) {
        if (schemaName == null) {
            return null;
        }
        Schema schema = ddlParsing ? database.findSchemaForDdl(session, schemaName)
                : database.findSchema(session, schemaName);
        if (schema == null) {
            if (equalsToken("SESSION", schemaName)) {
                // for local temporary tables
                schema = ddlParsing ? database.getSchemaForDdl(session,
                        session.getCurrentSchemaName())
                        : database.getSchema(session, session.getCurrentSchemaName());
            } else {
                throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
            }
        }
        return schema;
    }

    private Schema getSchemaForLookup(String schemaName) {
        if (schemaName == null) {
            return null;
        }
        return ddlParsing ? database.getSchemaForDdl(session, schemaName)
                : database.getSchema(session, schemaName);
    }

    protected Schema getSchema() {
        return getSchema(schemaName);
    }

    protected Column readTableColumn(TableFilter filter) {
        String tableAlias = null;
        String columnName = readColumnIdentifier();
        if (readIf(".")) {
            tableAlias = columnName;
            columnName = readColumnIdentifier();
            if (readIf(".")) {
                String schema = tableAlias;
                tableAlias = columnName;
                columnName = readColumnIdentifier();
                if (readIf(".")) {
                    String catalogName = schema;
                    schema = tableAlias;
                    tableAlias = columnName;
                    columnName = readColumnIdentifier();
                    if (!equalsToken(catalogName, database.getShortName())) {
                        throw DbException.get(ErrorCode.DATABASE_NOT_FOUND_1, catalogName);
                    }
                }
                if (!equalsToken(schema, filter.getTable().getSchema().getName())) {
                    throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schema);
                }
            }
            if (!equalsToken(tableAlias, filter.getTableAlias())) {
                throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, tableAlias);
            }
        }
        if (database.getSettings().rowId) {
            if (Column.ROWID.equals(columnName)) {
                return filter.getRowIdColumn();
            }
        }
        return filter.getTable().getColumn(columnName);
    }

    protected Update parseUpdate() {
        Update command = new Update(session);
        currentStatement = command;
        int start = lastParseIndex;
        TableFilter filter = readSimpleTableFilter();
        command.setTableFilter(filter);
        read("SET");
        if (readIf("(")) {
            ArrayList<Column> columns = Utils.newSmallArrayList();
            do {
                Column column = readTableColumn(filter);
                columns.add(column);
            } while (readIf(","));
            read(")");
            read("=");
            Expression expression = readExpression();
            if (columns.size() == 1) {
                // the expression is parsed as a simple value
                command.setAssignment(columns.get(0), expression);
            } else {
                for (int i = 0, size = columns.size(); i < size; i++) {
                    Column column = columns.get(i);
                    Function f = Function.getFunction(database, "ARRAY_GET");
                    f.setParameter(0, expression);
                    f.setParameter(1, ValueExpression.get(ValueInt.get(i + 1)));
                    f.doneWithParameters();
                    command.setAssignment(column, f);
                }
            }
        } else {
            do {
                Column column = readTableColumn(filter);
                read("=");
                Expression expression;
                if (readIf("DEFAULT")) {
                    expression = ValueExpression.getDefault();
                } else {
                    expression = readExpression();
                }
                command.setAssignment(column, expression);
            } while (readIf(","));
        }
        if (readIf("WHERE")) {
            Expression condition = readExpression();
            command.setCondition(condition);
        }
        if (readIf("ORDER")) {
            // for MySQL compatibility
            // (this syntax is supported, but ignored)
            read("BY");
            parseSimpleOrderList();
        }
        if (readIf("LIMIT")) {
            Expression limit = readTerm().optimize(session);
            command.setLimit(limit);
        }
        setSQL(command, "UPDATE", start);
        return command;
    }

    protected TableFilter readSimpleTableFilter() {
        Table table = readTableOrView();
        String alias = null;
        if (readIf("AS")) {
            alias = readAliasIdentifier();
        } else if (currentTokenType == IDENTIFIER) {
            if (!equalsToken("SET", currentToken)) {
                // SET is not a keyword (PostgreSQL supports it as a table name)
                alias = readAliasIdentifier();
            }
        }
        return new TableFilter(session, table, alias, rightsChecked, currentSelect);
    }

    protected Delete parseDelete() {
        Delete command = new Delete(session);
        Expression limit = null;
        if (readIf("TOP")) {
            limit = readTerm().optimize(session);
        }
        currentStatement = command;
        int start = lastParseIndex;
        readIf("FROM");
        TableFilter filter = readSimpleTableFilter();
        command.setTableFilter(filter);
        if (readIf("WHERE")) {
            Expression condition = readExpression();
            command.setCondition(condition);
        }
        if (readIf("LIMIT") && limit == null) {
            limit = readTerm().optimize(session);
        }
        command.setLimit(limit);
        setSQL(command, "DELETE", start);
        return command;
    }

    protected IndexColumn[] parseIndexColumnList() {
        ArrayList<IndexColumn> columns = Utils.newSmallArrayList();
        do {
            IndexColumn column = new IndexColumn();
            column.columnName = readColumnIdentifier();
            columns.add(column);
            if (readIf("ASC")) {
                // ignore
            } else if (readIf("DESC")) {
                column.sortType = SortOrder.DESCENDING;
            }
            if (readIf("NULLS")) {
                if (readIf("FIRST")) {
                    column.sortType |= SortOrder.NULLS_FIRST;
                } else {
                    read("LAST");
                    column.sortType |= SortOrder.NULLS_LAST;
                }
            }
        } while (readIf(","));
        read(")");
        return columns.toArray(new IndexColumn[columns.size()]);
    }

    protected String[] parseColumnList() {
        ArrayList<String> columns = Utils.newSmallArrayList();
        do {
            String columnName = readColumnIdentifier();
            columns.add(columnName);
        } while (readIfMore());
        return columns.toArray(new String[columns.size()]);
    }

    protected Column[] parseColumnList(Table table) {
        ArrayList<Column> columns = Utils.newSmallArrayList();
        HashSet<Column> set = new HashSet<>();
        if (!readIf(")")) {
            do {
                Column column = parseColumn(table);
                if (!set.add(column)) {
                    throw DbException.get(ErrorCode.DUPLICATE_COLUMN_NAME_1, column.getSQL());
                }
                columns.add(column);
            } while (readIfMore());
        }
        return columns.toArray(new Column[columns.size()]);
    }

    protected Column parseColumn(Table table) {
        String columnName = readColumnIdentifier();
        if (database.getSettings().rowId && Column.ROWID.equals(columnName)) {
            return table.getRowIdColumn();
        }
        return table.getColumn(columnName);
    }

    protected boolean readIfMore() {
        if (readIf(",")) {
            return !readIf(")");
        }
        read(")");
        return false;
    }

    protected StatementBase parseHelp() {
        StringBuilder buff = new StringBuilder("SELECT * FROM INFORMATION_SCHEMA.HELP");
        int i = 0;
        ArrayList<Value> paramValues = Utils.newSmallArrayList();
        while (currentTokenType != END) {
            String s = currentToken;
            read();
            if (i == 0) {
                buff.append(" WHERE ");
            } else {
                buff.append(" AND ");
            }
            i++;
            buff.append("UPPER(TOPIC) LIKE ?");
            paramValues.add(ValueString.get("%" + s + "%"));
        }
        return prepare(session, buff.toString(), paramValues);
    }

    protected StatementBase parseShow() {
        ArrayList<Value> paramValues = Utils.newSmallArrayList();
        StringBuilder buff = new StringBuilder("SELECT ");
        if (readIf("DATABASES")) {
            buff.append("DATABASE_NAME FROM INFORMATION_SCHEMA.DATABASES");
        } else if (readIf("SCHEMAS")) {
            buff.append("SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMAS");
        } else if (readIf("TABLES")) {
            String schema = session.getCurrentSchemaName();
            if (readIf("FROM")) {
                schema = readUniqueIdentifier();
            }
            buff.append("TABLE_NAME, TABLE_SCHEMA FROM INFORMATION_SCHEMA.TABLES "
                    + "WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME");
            paramValues.add(ValueString.get(schema));
        } else if (readIf("SERVICES")) {
            String schema = session.getCurrentSchemaName();
            if (readIf("FROM")) {
                schema = readUniqueIdentifier();
            }
            buff.append("SERVICE_NAME,SERVICE_SCHEMA FROM INFORMATION_SCHEMA.SERVICES "
                    + "WHERE SERVICE_SCHEMA=? ORDER BY SERVICE_NAME");
            paramValues.add(ValueString.get(schema));
        } else if (readIf("COLUMNS")) {
            // for MySQL compatibility
            read("FROM");
            String tableName = readIdentifierWithSchema();
            String schemaName = getSchema().getName();
            paramValues.add(ValueString.get(tableName));
            if (readIf("FROM")) {
                schemaName = readUniqueIdentifier();
            }
            buff.append("C.COLUMN_NAME FIELD, "
                    + "C.TYPE_NAME || '(' || C.NUMERIC_PRECISION || ')' TYPE, "
                    + "C.IS_NULLABLE \"NULL\", " + "CASE (SELECT MAX(I.INDEX_TYPE_NAME) FROM "
                    + "INFORMATION_SCHEMA.INDEXES I " + "WHERE I.TABLE_SCHEMA=C.TABLE_SCHEMA "
                    + "AND I.TABLE_NAME=C.TABLE_NAME " + "AND I.COLUMN_NAME=C.COLUMN_NAME)"
                    + "WHEN 'PRIMARY KEY' THEN 'PRI' "
                    + "WHEN 'UNIQUE INDEX' THEN 'UNI' ELSE '' END KEY, "
                    + "IFNULL(COLUMN_DEFAULT, 'NULL') DEFAULT " + "FROM INFORMATION_SCHEMA.COLUMNS C "
                    + "WHERE C.TABLE_NAME=? AND C.TABLE_SCHEMA=? " + "ORDER BY C.ORDINAL_POSITION");
            paramValues.add(ValueString.get(schemaName));
        } else {
            if (!parseShowOther(buff)) {
                throw getSyntaxError();
            }
        }
        boolean b = session.getAllowLiterals();
        try {
            // need to temporarily enable it, in case we are in
            // ALLOW_LITERALS_NUMBERS mode
            session.setAllowLiterals(true);
            return prepare(session, buff.toString(), paramValues);
        } finally {
            session.setAllowLiterals(b);
        }
    }

    protected boolean parseShowOther(StringBuilder buff) {
        return false;
    }

    protected static StatementBase prepare(ServerSession s, String sql, ArrayList<Value> paramValues) {
        StatementBase prep = (StatementBase) s.prepareStatementLocal(sql);
        ArrayList<Parameter> params = prep.getParameters();
        if (params != null) {
            for (int i = 0, size = params.size(); i < size; i++) {
                Parameter p = params.get(i);
                p.setValue(paramValues.get(i));
            }
        }
        return prep;
    }

    protected boolean isSelect() {
        int start = lastParseIndex;
        while (readIf("(")) {
            // need to read ahead, it could be a nested union:
            // ((select 1) union (select 1))
        }
        boolean select = isToken("SELECT") || isToken("FROM");
        parseIndex = start;
        read();
        return select;
    }

    protected Merge parseMerge() {
        Merge command = new Merge(session);
        currentStatement = command;
        read("INTO");
        Table table = readTableOrView();
        command.setTable(table);
        if (readIf("(")) {
            if (isSelect()) {
                command.setQuery(parseSelect());
                read(")");
                return command;
            }
            Column[] columns = parseColumnList(table);
            command.setColumns(columns);
        }
        if (readIf("KEY")) {
            read("(");
            Column[] keys = parseColumnList(table);
            command.setKeys(keys);
        }
        if (readIf("VALUES")) {
            do {
                ArrayList<Expression> values = Utils.newSmallArrayList();
                read("(");
                if (!readIf(")")) {
                    do {
                        if (readIf("DEFAULT")) {
                            values.add(null);
                        } else {
                            values.add(readExpression());
                        }
                    } while (readIfMore());
                }
                command.addRow(values.toArray(new Expression[values.size()]));
            } while (readIf(","));
        } else {
            command.setQuery(parseSelect());
        }
        return command;
    }

    protected StatementBase parseCopy() {
        Copy command = new Copy(session);
        currentStatement = command;
        if (readIf("(")) {
            Query query = parseSelect();
            command.setQuery(query);
            read(")");
            read("TO");
            command.setTo(true);
            parseCopyTarget(command, true);
        } else {
            Table table = readTableOrView();
            command.setTable(table);
            Column[] columns = null;
            if (readIf("(")) {
                columns = parseColumnList(table);
                command.setColumns(columns);
            }
            if (readIf("FROM")) {
                command.setTo(false);
                parseCopyTarget(command, false);
            } else if (readIf("TO")) {
                throw DbException.getUnsupportedException("COPY table TO");
            } else {
                throw getSyntaxError();
            }
        }
        return command;
    }

    private void parseCopyTarget(Copy command, boolean to) {
        if (to) {
            if (readIf("STDOUT")) {
                throw DbException.getUnsupportedException("COPY TO STDOUT is not supported");
            }
            if (readIf("PROGRAM")) {
                throw DbException.getUnsupportedException("COPY TO PROGRAM is not supported");
            }
        } else {
            if (readIf("STDIN")) {
                throw DbException.getUnsupportedException("COPY FROM STDIN is not supported");
            }
            if (readIf("PROGRAM")) {
                throw DbException.getUnsupportedException("COPY FROM PROGRAM is not supported");
            }
        }
        command.setFileName(readCopyString());
        boolean with = readIf("WITH");
        if (readIf("(")) {
            if (!readIf(")")) {
                do {
                    parseCopyOption(command);
                } while (readIf(","));
                read(")");
            }
        } else if (with) {
            throw getSyntaxError();
        }
    }

    private void parseCopyOption(Copy command) {
        if (readIf("FORMAT")) {
            String f = readCopyWord();
            if (equalsToken("TEXT", f)) {
                command.setFormat(Copy.FORMAT_TEXT);
            } else if (equalsToken("CSV", f)) {
                command.setFormat(Copy.FORMAT_CSV);
            } else if (equalsToken("JSON", f)) {
                command.setFormat(Copy.FORMAT_JSON);
            } else if (equalsToken("BINARY", f)) {
                throw DbException.getUnsupportedException("COPY FORMAT binary");
            } else {
                throw DbException.getInvalidValueException("COPY FORMAT", f);
            }
        } else if (readIf("HEADER")) {
            if (currentTokenType == END || isToken(",") || isToken(")")) {
                command.setHeaderLines(1);
            } else if (currentTokenType == VALUE && currentValue.getType() == Value.INT) {
                command.setHeaderLines(readInt());
            } else {
                command.setHeaderLines(readBooleanSetting() ? 1 : 0);
            }
        } else if (readIf("DELIMITER")) {
            command.setDelimiter(readCopyString());
        } else if (readIf("NULL")) {
            command.setNullString(readCopyString());
        } else if (readIf("ON_ERROR")) {
            String value = readCopyWord();
            if (equalsToken("STOP", value)) {
                command.setOnError(Copy.ON_ERROR_STOP);
            } else if (equalsToken("IGNORE", value)) {
                command.setOnError(Copy.ON_ERROR_IGNORE);
            } else if (equalsToken("SET_NULL", value)) {
                command.setOnError(Copy.ON_ERROR_SET_NULL);
            } else {
                throw DbException.getInvalidValueException("COPY ON_ERROR", value);
            }
        } else if (readIf("FORCE_ARRAY")) {
            if (currentTokenType == END || isToken(",") || isToken(")")) {
                command.setForceArray(true);
            } else {
                command.setForceArray(readBooleanSetting());
            }
        } else {
            throw DbException.getUnsupportedException("COPY option " + currentToken);
        }
    }

    private String readCopyWord() {
        if (currentTokenType == END || isToken(",") || isToken(")")) {
            throw getSyntaxError();
        }
        if (currentTokenType == VALUE && currentValue.getType() == Value.STRING) {
            String s = currentValue.getString();
            read();
            return s;
        }
        String s = currentToken;
        read();
        return s;
    }

    private String readCopyString() {
        if (currentTokenType != VALUE || currentValue.getType() != Value.STRING) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "string");
        }
        String s = currentValue.getString();
        read();
        return s;
    }

    protected Insert parseInsert() {
        Insert command = new Insert(session);
        currentStatement = command;
        read("INTO");
        Table table = readTableOrView();
        command.setTable(table);
        Column[] columns = null;
        if (readIf("(")) {
            if (isSelect()) {
                command.setQuery(parseSelect());
                read(")");
                return command;
            }
            columns = parseColumnList(table);
            command.setColumns(columns);
        }
        readIf("DIRECT"); // 兼容H2
        if (readIf("OVERRIDING")) {
            // PostgreSQL identity columns: INSERT ... OVERRIDING SYSTEM/USER VALUE
            if (readIf("SYSTEM")) {
                read("VALUE");
            } else {
                read("USER");
                read("VALUE");
            }
        }
        if (readIf("DEFAULT")) {
            read("VALUES");
            Expression[] expr = {};
            command.addRow(expr);
        } else if (readIf("VALUES")) {
            read("(");
            do {
                ArrayList<Expression> values = Utils.newSmallArrayList();
                if (!readIf(")")) {
                    do {
                        if (readIf("DEFAULT")) {
                            values.add(null);
                        } else {
                            values.add(readExpression());
                        }
                    } while (readIfMore());
                }
                command.addRow(values.toArray(new Expression[values.size()]));
                // the following condition will allow (..),; and (..);
            } while (readIf(",") && readIf("("));
        } else if (readIf("SET")) {
            if (columns != null) {
                throw getSyntaxError();
            }
            ArrayList<Column> columnList = Utils.newSmallArrayList();
            ArrayList<Expression> values = Utils.newSmallArrayList();
            do {
                columnList.add(parseColumn(table));
                read("=");
                Expression expression;
                if (readIf("DEFAULT")) {
                    expression = ValueExpression.getDefault();
                } else {
                    expression = readExpression();
                }
                values.add(expression);
            } while (readIf(","));
            command.setColumns(columnList.toArray(new Column[columnList.size()]));
            command.addRow(values.toArray(new Expression[values.size()]));
        } else {
            command.setQuery(parseSelect());
        }
        return command;
    }

    protected StatementBase parseTruncate() {
        read("TABLE");
        Table table = readDdlTableOrView();
        TruncateTable command = new TruncateTable(session, table.getSchema());
        command.setTable(table);
        return command;
    }

    protected StatementBase parseRepair() {
        read("TABLE");
        Table table = readDdlTableOrView();
        RepairTable command = new RepairTable(session, table.getSchema());
        command.setTable(table);
        return command;
    }

    protected StatementBase parseRepack() {
        boolean verbose = false;
        boolean analyze = false;
        int sample = -1;
        if (readIf("CONCURRENTLY")) {
            throw DbException.getUnsupportedException("REPACK CONCURRENTLY");
        }
        if (readIf("(")) {
            do {
                if (readIf("VERBOSE")) {
                    verbose = readOptionalBoolean(true);
                } else if (readIf("ANALYZE")) {
                    analyze = readOptionalBoolean(true);
                } else if (readIf("SAMPLE_SIZE")) {
                    sample = readPositiveInt();
                } else if (readIf("CONCURRENTLY")) {
                    throw DbException.getUnsupportedException("REPACK CONCURRENTLY");
                } else if (readIf("USING")) {
                    readIf("INDEX");
                    throw DbException.getUnsupportedException("REPACK USING INDEX");
                } else {
                    throw getSyntaxError();
                }
            } while (readIf(","));
            read(")");
        }
        if (readIf("CONCURRENTLY")) {
            throw DbException.getUnsupportedException("REPACK CONCURRENTLY");
        }
        readIf("TABLE");
        Table table = readDdlTableOrView();
        Column[] columns = null;
        if (readIf("(")) {
            ArrayList<Column> columnList = Utils.newSmallArrayList();
            do {
                columnList.add(table.getColumn(readColumnIdentifier(table)));
            } while (readIf(","));
            read(")");
            columns = columnList.toArray(new Column[0]);
        }
        if (readIf("CONCURRENTLY")) {
            throw DbException.getUnsupportedException("REPACK CONCURRENTLY");
        }
        if (readIf("USING")) {
            readIf("INDEX");
            throw DbException.getUnsupportedException("REPACK USING INDEX");
        }
        Repack command = new Repack(session, table.getSchema());
        command.setTable(table);
        command.setVerbose(verbose);
        command.setAnalyze(analyze);
        if (sample >= 0) {
            command.setSample(sample);
        }
        command.setColumns(columns);
        return command;
    }

    protected boolean readOptionalBoolean(boolean defaultValue) {
        if (readIf("TRUE") || readIf("ON")) {
            return true;
        } else if (readIf("FALSE") || readIf("OFF")) {
            return false;
        } else if (currentTokenType == VALUE && currentValue.getType() == Value.BOOLEAN) {
            boolean b = currentValue.getBoolean();
            read();
            return b;
        }
        return defaultValue;
    }

    protected Boolean parseNullsDistinctOption() {
        if (!readIf("NULLS")) {
            return null;
        }
        if (readIf("NOT")) {
            read("DISTINCT");
            return Boolean.TRUE;
        }
        read("DISTINCT");
        return Boolean.FALSE;
    }

    protected boolean readIfExists(boolean ifExists) {
        if (readIf("IF")) {
            read("EXISTS");
            ifExists = true;
        }
        return ifExists;
    }

    protected StatementBase parseComment() {
        DbObjectType type = null;
        read("ON");
        boolean column = false;
        if (readIf("TABLE") || readIf("VIEW")) {
            type = DbObjectType.TABLE_OR_VIEW;
        } else if (readIf("COLUMN")) {
            column = true;
            type = DbObjectType.TABLE_OR_VIEW;
        } else if (readIf("CONSTANT")) {
            type = DbObjectType.CONSTANT;
        } else if (readIf("CONSTRAINT")) {
            type = DbObjectType.CONSTRAINT;
        } else if (readIf("ALIAS")) {
            type = DbObjectType.FUNCTION_ALIAS;
        } else if (readIf("INDEX")) {
            type = DbObjectType.INDEX;
        } else if (readIf("ROLE")) {
            type = DbObjectType.ROLE;
        } else if (readIf("SCHEMA")) {
            type = DbObjectType.SCHEMA;
        } else if (readIf("SEQUENCE")) {
            type = DbObjectType.SEQUENCE;
        } else if (readIf("TRIGGER")) {
            type = DbObjectType.TRIGGER;
        } else if (readIf("USER")) {
            type = DbObjectType.USER;
        } else if (readIf("DOMAIN")) {
            type = DbObjectType.USER_DATATYPE;
        } else {
            throw getSyntaxError();
        }
        SetComment command = new SetComment(session);
        String objectName;
        if (column) {
            // can't use readIdentifierWithSchema() because
            // it would not read schema.table.column correctly
            // if the db name is equal to the schema name
            ArrayList<String> list = Utils.newSmallArrayList();
            do {
                list.add(readUniqueIdentifier());
            } while (readIf("."));
            schemaName = session.getCurrentSchemaName();
            if (list.size() == 4) {
                if (!equalsToken(database.getShortName(), list.get(0))) {
                    throw DbException.getSyntaxError(sqlCommand, parseIndex, "database name");
                }
                list.remove(0);
            }
            if (list.size() == 3) {
                schemaName = list.get(0);
                list.remove(0);
            }
            if (list.size() != 2) {
                throw DbException.getSyntaxError(sqlCommand, parseIndex, "table.column");
            }
            objectName = list.get(0);
            command.setColumn(true);
            command.setColumnName(list.get(1));
        } else {
            objectName = readIdentifierWithSchema();
        }
        command.setSchemaName(schemaName);
        command.setObjectName(objectName);
        command.setObjectType(type);
        read("IS");
        command.setCommentExpression(readExpression());
        return command;
    }

    protected StatementBase parseDrop() {
        if (readIf("TABLE")) {
            boolean ifExists = readIfExists(false);
            String tableName = readIdentifierWithSchema();
            DropTable command = new DropTable(session, getSchema());
            command.setTableName(tableName);
            while (readIf(",")) {
                tableName = readIdentifierWithSchema();
                DropTable next = new DropTable(session, getSchema());
                next.setTableName(tableName);
                command.addNextDropTable(next);
            }
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            if (readIf("CASCADE")) {
                command.setDropAction(ConstraintReferential.CASCADE);
                readIf("CONSTRAINTS");
            } else if (readIf("RESTRICT")) {
                command.setDropAction(ConstraintReferential.RESTRICT);
            } else if (readIf("IGNORE")) {
                command.setDropAction(ConstraintReferential.SET_DEFAULT);
            }
            return command;
        } else if (readIf("INDEX")) {
            boolean ifExists = readIfExists(false);
            String indexName = readIdentifierWithSchema();
            DropIndex command = new DropIndex(session, getSchema());
            command.setIndexName(indexName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("USER")) {
            boolean ifExists = readIfExists(false);
            DropUser command = new DropUser(session);
            command.setUserName(readUniqueIdentifier());
            ifExists = readIfExists(ifExists);
            readIf("CASCADE");
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("SEQUENCE")) {
            boolean ifExists = readIfExists(false);
            String sequenceName = readIdentifierWithSchema();
            DropSequence command = new DropSequence(session, getSchema());
            command.setSequenceName(sequenceName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("SERVICE") || readIf("WORKFLOW")) {
            boolean ifExists = readIfExists(false);
            String constantName = readIdentifierWithSchema();
            DropService command = new DropService(session, getSchema());
            command.setServiceName(constantName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("CONSTANT")) {
            boolean ifExists = readIfExists(false);
            String constantName = readIdentifierWithSchema();
            DropConstant command = new DropConstant(session, getSchema());
            command.setConstantName(constantName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("TRIGGER")) {
            boolean ifExists = readIfExists(false);
            String triggerName = readIdentifierWithSchema();
            DropTrigger command = new DropTrigger(session, getSchema());
            command.setTriggerName(triggerName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("VIEW")) {
            boolean ifExists = readIfExists(false);
            String viewName = readIdentifierWithSchema();
            DropView command = new DropView(session, getSchema());
            command.setViewName(viewName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            Integer dropAction = parseCascadeOrRestrict();
            if (dropAction != null) {
                command.setDropAction(dropAction);
            }
            return command;
        } else if (readIf("ROLE")) {
            boolean ifExists = readIfExists(false);
            DropRole command = new DropRole(session);
            command.setRoleName(readUniqueIdentifier());
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("ALIAS")) {
            boolean ifExists = readIfExists(false);
            String aliasName = readIdentifierWithSchema();
            DropFunctionAlias command = new DropFunctionAlias(session, getSchema());
            command.setAliasName(aliasName);
            ifExists = readIfExists(ifExists);
            command.setIfExists(ifExists);
            return command;
        } else if (readIf("SCHEMA")) {
            return parseDropSchema();
        } else if (readIf("DOMAIN")) {
            return parseDropUserDataType();
        } else if (readIf("TYPE")) {
            return parseDropUserDataType();
        } else if (readIf("DATATYPE")) {
            return parseDropUserDataType();
        } else if (readIf("AGGREGATE")) {
            return parseDropAggregate();
        } else if (readIf("CATALOG")) {
            return parseDropCatalog();
        } else if (readIf("DATABASE")) {
            return parseDropDatabase();
        } else if (readIf("ALL")) { // 兼容H2数据库遗留下来的老语法: DROP ALL OBJECTS
            read("OBJECTS");
            return parseDropDatabase();
        } else if (readIf("PLUGIN")) {
            return parseDropPlugin();
        }
        throw getSyntaxError();
    }

    protected StatementBase parseDropCatalog() {
        return parseDropDatabase();
    }

    protected StatementBase parseDropDatabase() {
        boolean ifExists = readIfExists(false);
        String dbName = readUniqueIdentifier();
        DropDatabase command = new DropDatabase(session, dbName);
        command.setIfExists(ifExists);
        if (readIf("DELETE")) { // 保持兼容
            read("FILES");
        }
        return command;
    }

    protected StatementBase parseDropPlugin() {
        boolean ifExists = readIfExists(false);
        String name = readUniqueIdentifier();
        DropPlugin command = new DropPlugin(session);
        command.setIfExists(ifExists);
        command.setPluginName(name);
        return command;
    }

    protected StatementBase parseDropSchema() {
        boolean ifExists = readIfExists(false);
        DropSchema command = new DropSchema(session);
        command.setSchemaName(readUniqueIdentifier());
        ifExists = readIfExists(ifExists);
        command.setIfExists(ifExists);
        return command;
    }

    protected DropUserDataType parseDropUserDataType() {
        boolean ifExists = readIfExists(false);
        String name = readIdentifierWithSchema();
        DropUserDataType command = new DropUserDataType(session, getSchema());
        command.setTypeName(name);
        ifExists = readIfExists(ifExists);
        command.setIfExists(ifExists);
        return command;
    }

    protected DropAggregate parseDropAggregate() {
        boolean ifExists = readIfExists(false);
        String name = readIdentifierWithSchema();
        DropAggregate command = new DropAggregate(session, getSchema());
        command.setName(name);
        ifExists = readIfExists(ifExists);
        command.setIfExists(ifExists);
        return command;
    }

    protected StatementBase parseExecute() {
        ExecuteStatement command;
        if (readIf("SERVICE") || readIf("WORKFLOW")) {
            String serviceName = readIdentifierWithSchema();
            String methodName = readAliasIdentifier();
            command = new ExecuteService(session, serviceName, methodName);
        } else {
            readIf("PROCEDURE");
            String procedureName = readAliasIdentifier();
            Procedure p = session.getProcedure(procedureName);
            if (p == null) {
                throw DbException.get(ErrorCode.FUNCTION_ALIAS_NOT_FOUND_1, procedureName);
            }
            command = new ExecuteProcedure(session, p);
        }
        if (readIf("(")) {
            if (readIf(")")) {
                return command;
            }
            for (int i = 0;; i++) {
                command.setExpression(i, readExpression());
                if (readIf(")")) {
                    break;
                }
                read(",");
            }
        }
        return command;
    }

    protected DeallocateProcedure parseDeallocate() {
        readIf("PLAN");
        String procedureName = readAliasIdentifier();
        DeallocateProcedure command = new DeallocateProcedure(session);
        command.setProcedureName(procedureName);
        return command;
    }

    protected Explain parseExplain() {
        Explain command = new Explain(session);
        if (readIf("ANALYZE")) {
            command.setExecuteCommand(true);
        } else {
            if (readIf("PLAN")) {
                readIf("FOR");
            }
        }
        if (isToken("SELECT") || isToken("FROM") || isToken("(")) {
            command.setCommand(parseSelect());
        } else if (readIf("DELETE")) {
            command.setCommand(parseDelete());
        } else if (readIf("UPDATE")) {
            command.setCommand(parseUpdate());
        } else if (readIf("INSERT")) {
            command.setCommand(parseInsert());
        } else if (readIf("MERGE")) {
            command.setCommand(parseMerge());
        } else if (readIf("WITH")) {
            command.setCommand(parseWith());
        } else {
            throw getSyntaxError();
        }
        return command;
    }

    protected Query parseSelect() {
        int paramIndex = parameters.size();
        Query command = parseSelectUnion();
        ArrayList<Parameter> params = Utils.newSmallArrayList();
        for (int i = paramIndex, size = parameters.size(); i < size; i++) {
            params.add(parameters.get(i));
        }
        command.setParameterList(params);
        command.init();
        return command;
    }

    protected Query parseSelectUnion() {
        int start = lastParseIndex;
        Query command = parseSelectSub();
        while (true) {
            int type;
            if (readIf("UNION")) {
                if (readIf("ALL")) {
                    type = SelectUnion.UNION_ALL;
                } else {
                    readIf("DISTINCT");
                    type = SelectUnion.UNION;
                }
            } else if (readIf("MINUS") || readIf("EXCEPT")) {
                type = SelectUnion.EXCEPT;
            } else if (readIf("INTERSECT")) {
                type = SelectUnion.INTERSECT;
            } else {
                break;
            }
            command = new SelectUnion(session, type, command, parseSelectSub());
        }
        parseEndOfQuery(command);
        setSQL(command, null, start);
        return command;
    }

    protected Query parseSelectSub() {
        if (readIf("(")) {
            Query command = parseSelectUnion();
            read(")");
            return command;
        }
        Select select = parseSelectSimple();
        return select;
    }

    protected Select parseSelectSimple() {
        boolean fromFirst;
        if (readIf("SELECT")) {
            fromFirst = false;
        } else if (readIf("FROM")) {
            fromFirst = true;
        } else {
            throw getSyntaxError();
        }
        Select command = new Select(session);
        int start = lastParseIndex;
        Select oldSelect = currentSelect;
        currentSelect = command;
        currentStatement = command;
        if (fromFirst) {
            parseSelectSimpleFromPart(command);
            read("SELECT");
            parseSelectSimpleSelectPart(command);
        } else {
            parseSelectSimpleSelectPart(command);
            if (!readIf("FROM")) {
                // select without FROM: convert to SELECT ... FROM
                // SYSTEM_RANGE(1,1)
                Table dual = getDualTable(false);
                TableFilter filter = new TableFilter(session, dual, null, rightsChecked, currentSelect);
                command.addTableFilter(filter, true);
            } else {
                parseSelectSimpleFromPart(command);
            }
        }
        if (readIf("WHERE")) {
            Expression condition = readExpression();
            command.addCondition(condition);
        }
        // the group by is read for the outer select (or not a select)
        // so that columns that are not grouped can be used
        currentSelect = oldSelect;
        if (readIf("GROUP")) {
            read("BY");
            command.setGroupQuery();
            ArrayList<Expression> list = Utils.newSmallArrayList();
            do {
                Expression expr = readExpression();
                list.add(expr);
            } while (readIf(","));
            command.setGroupBy(list);
        }
        currentSelect = command;
        if (readIf("HAVING")) {
            command.setGroupQuery();
            Expression condition = readExpression();
            command.setHaving(condition);
        }
        command.setParameterList(parameters);
        currentSelect = oldSelect;
        setSQL(command, "SELECT", start);
        return command;
    }

    protected void parseEndOfQuery(Query command) {
        if (readIf("ORDER")) {
            read("BY");
            Select oldSelect = currentSelect;
            if (command instanceof Select) {
                currentSelect = (Select) command;
            }
            ArrayList<SelectOrderBy> orderList = Utils.newSmallArrayList();
            do {
                boolean canBeNumber = true;
                if (readIf("=")) {
                    canBeNumber = false;
                }
                SelectOrderBy order = new SelectOrderBy();
                Expression expr = readExpression();
                if (canBeNumber && expr instanceof ValueExpression && expr.getType() == Value.INT) {
                    order.columnIndexExpr = expr;
                } else if (expr instanceof Parameter) {
                    recompileAlways = true;
                    order.columnIndexExpr = expr;
                } else {
                    order.expression = expr;
                }
                if (readIf("DESC")) {
                    order.descending = true;
                } else {
                    readIf("ASC");
                }
                if (readIf("NULLS")) {
                    if (readIf("FIRST")) {
                        order.nullsFirst = true;
                    } else {
                        read("LAST");
                        order.nullsLast = true;
                    }
                }
                orderList.add(order);
            } while (readIf(","));
            command.setOrder(orderList);
            currentSelect = oldSelect;
        }
        if (mode.supportOffsetFetch) {
            // make sure aggregate functions will not work here
            Select temp = currentSelect;
            currentSelect = null;

            // http://sqlpro.developpez.com/SQL2008/
            if (readIf("OFFSET")) {
                command.setOffset(readExpression().optimize(session));
                if (!readIf("ROW")) {
                    read("ROWS");
                }
            }
            if (readIf("FETCH")) {
                if (!readIf("FIRST")) {
                    read("NEXT");
                }
                if (readIf("ROW")) {
                    command.setLimit(ValueExpression.get(ValueInt.get(1)));
                } else {
                    Expression limit = readExpression().optimize(session);
                    command.setLimit(limit);
                    if (!readIf("ROW")) {
                        read("ROWS");
                    }
                }
                read("ONLY");
            }

            currentSelect = temp;
        }
        if (readIf("LIMIT")) {
            Select temp = currentSelect;
            // make sure aggregate functions will not work here
            currentSelect = null;
            Expression limit = readExpression().optimize(session);
            command.setLimit(limit);
            if (readIf("OFFSET")) {
                Expression offset = readExpression().optimize(session);
                command.setOffset(offset);
            } else if (readIf(",")) {
                // MySQL: [offset, ] rowcount
                Expression offset = limit;
                limit = readExpression().optimize(session);
                command.setOffset(offset);
                command.setLimit(limit);
            }
            if (readIf("SAMPLE_SIZE")) {
                Expression sampleSize = readExpression().optimize(session);
                command.setSampleSize(sampleSize);
            }
            currentSelect = temp;
        }
        if (readIf("FOR")) {
            if (readIf("UPDATE")) {
                if (readIf("OF")) {
                    do {
                        readIdentifierWithSchema();
                    } while (readIf(","));
                } else if (readIf("NOWAIT")) {
                    // 忽略
                }
                command.setForUpdate(true);
            } else if (readIf("READ") || readIf("FETCH")) {
                read("ONLY");
            }
        }
    }

    protected void parseSelectSimpleSelectPart(Select command) {
        Select temp = currentSelect;
        // make sure aggregate functions will not work in TOP and LIMIT
        currentSelect = null;
        if (readIf("TOP")) {
            // can't read more complex expressions here because
            // SELECT TOP 1 +? A FROM TEST could mean
            // SELECT TOP (1+?) A FROM TEST or
            // SELECT TOP 1 (+?) AS A FROM TEST
            Expression limit = readTerm().optimize(session);
            command.setLimit(limit);
        } else if (readIf("LIMIT")) {
            Expression offset = readTerm().optimize(session);
            command.setOffset(offset);
            Expression limit = readTerm().optimize(session);
            command.setLimit(limit);
        }
        currentSelect = temp;
        if (readIf("DISTINCT")) {
            command.setDistinct(true);
        } else {
            readIf("ALL");
        }
        ArrayList<Expression> expressions = Utils.newSmallArrayList();
        do {
            if (readIf("*")) {
                expressions.add(new Wildcard(null, null));
            } else {
                Expression expr = readExpression();
                if (readIf("AS") || currentTokenType == IDENTIFIER) {
                    String alias = readAliasIdentifier();
                    boolean aliasColumnName = database.getSettings().aliasColumnName;
                    aliasColumnName |= mode.aliasColumnName;
                    expr = new Alias(expr, alias, aliasColumnName);
                }
                expressions.add(expr);
            }
        } while (readIf(","));
        command.setExpressions(expressions);
    }

    protected void parseSelectSimpleFromPart(Select command) {
        do {
            TableFilter filter = readTableFilter();
            parseJoinTableFilter(filter, command);
        } while (readIf(","));
    }

    protected TableFilter readTableFilter() {
        Table table;
        String alias = null;
        String[] columnAliases;
        if (readIf("(")) {
            if (isSelect()) {
                Query query = parseSelectUnion();
                read(")");
                query.setParameterList(new ArrayList<>(parameters));
                query.init();
                ServerSession s;
                if (createView != null) {
                    s = database.getSystemSession();
                } else {
                    s = session;
                }
                String viewName = session.getNextSystemIdentifier(sqlCommand);
                // 派生表的别名和列别名列表要在创建临时视图之前解析
                alias = readFromAlias(viewName);
                columnAliases = readDerivedColumnAliases();
                table = TableView.createTempView(s, session.getUser(), viewName, query, currentSelect,
                        columnAliases);
                return new TableFilter(session, table, alias, rightsChecked, currentSelect);
            } else {
                TableFilter top;
                top = readTableFilter();
                top = readJoin(top);
                read(")");
                alias = readFromAlias(null);
                if (alias != null) {
                    top.setAlias(alias);
                }
                columnAliases = readDerivedColumnAliases();
                if (columnAliases != null) { // 如 (VALUES(1, 2), (3, 4)) t(a, b)
                    if (!(top.getTable() instanceof FunctionTable)) {
                        throw getSyntaxError();
                    }
                    ((FunctionTable) top.getTable()).setColumnAliases(columnAliases);
                }
                return top;
            }
        } else if (readIf("VALUES")) {
            table = parseValuesTable().getTable();
            alias = readFromAlias(alias);
            columnAliases = readDerivedColumnAliases();
            if (columnAliases != null) {
                ((FunctionTable) table).setColumnAliases(columnAliases);
            }
            return new TableFilter(session, table, alias, rightsChecked, currentSelect);
        } else {
            String tableName = readIdentifierWithSchema(null);
            Schema schema = getSchema();
            boolean foundLeftBracket = readIf("(");
            if (foundLeftBracket && readIf("INDEX")) {
                // Sybase compatibility with "select * from test (index table1_index)"
                readIdentifierWithSchema(null);
                read(")");
                foundLeftBracket = false;
            }
            if (foundLeftBracket) {
                Schema mainSchema = database.getSchema(session, Constants.SCHEMA_MAIN);
                if (equalsToken(tableName, RangeTable.NAME)
                        || equalsToken(tableName, RangeTable.ALIAS)) {
                    Expression min = readExpression();
                    read(",");
                    Expression max = readExpression();
                    if (readIf(",")) {
                        Expression step = readExpression();
                        read(")");
                        table = new RangeTable(mainSchema, min, max, step, false);
                    } else {
                        read(")");
                        table = new RangeTable(mainSchema, min, max, false);
                    }
                } else {
                    Expression expr = readFunction(schema, tableName);
                    if (!(expr instanceof Function)) {
                        throw getSyntaxError();
                    }
                    Function function = (Function) expr;
                    if (!function.isDeterministic()) {
                        recompileAlways = true;
                    }
                    table = new FunctionTable(mainSchema, session, function);
                }
            } else if (equalsToken("DUAL", tableName)) {
                table = getDualTable(false);
            } else {
                table = readTableOrView(tableName);
            }
        }
        alias = readFromAlias(alias);
        if (table instanceof FunctionTable) {
            columnAliases = readDerivedColumnAliases();
            if (columnAliases != null) {
                ((FunctionTable) table).setColumnAliases(columnAliases);
            }
        }
        return new TableFilter(session, table, alias, rightsChecked, currentSelect);
    }

    protected Table getDualTable(boolean noColumns) {
        Schema main = database.findSchema(session, Constants.SCHEMA_MAIN);
        Expression one = ValueExpression.get(ValueLong.get(1));
        return new RangeTable(main, one, one, noColumns);
    }

    protected String readFromAlias(String alias) {
        if (readIf("AS")) {
            alias = readAliasIdentifier();
        } else if (currentTokenType == IDENTIFIER) {
            // left and right are not keywords (because they are functions as well)
            if (!isToken("LEFT") && !isToken("RIGHT") && !isToken("FULL") && !isToken("USING")) {
                alias = readAliasIdentifier();
            }
        }
        return alias;
    }

    // 派生表支持列别名列表，如 (SELECT 1, 2) t(a, b)
    protected String[] readDerivedColumnAliases() {
        if (!isToken("(")) {
            return null;
        }
        read("(");
        return parseColumnList(); // 括号由parseColumnList一起处理掉
    }

    protected void parseJoinTableFilter(TableFilter top, final Select command) {
        top = readJoin(top);
        command.addTableFilter(top, true);
        boolean isOuter = false;
        while (true) {
            TableFilter n = top.getNestedJoin();
            if (n != null) {
                n.visit(new TableFilterVisitor() {
                    @Override
                    public void accept(TableFilter f) {
                        command.addTableFilter(f, false);
                    }
                });
            }
            TableFilter join = top.getJoin();
            if (join == null) {
                break;
            }
            isOuter = isOuter | join.isJoinOuter();
            if (isOuter) {
                command.addTableFilter(join, false);
            } else {
                // make flat so the optimizer can work better
                Expression on = join.getJoinCondition();
                if (on != null) {
                    command.addCondition(on);
                }
                join.removeJoinCondition();
                // 在JoinTest1中删除join字段，这样JoinTest1和JoinTest2就断开了，
                // 如sql = "SELECT rownum, * FROM JoinTest1 JOIN JoinTest2 ON id>30";
                // 但是在Optimizer.optimize()
                // 的 f2[i].addJoin(f2[i + 1], false, null)中又加上
                top.removeJoin();
                command.addTableFilter(join, true);
            }
            top = join;
        }
    }

    protected TableFilter readJoin(TableFilter top) {
        TableFilter last = top;
        while (true) {
            if (readIf("RIGHT")) {
                readIf("OUTER");
                read("JOIN");
                // the right hand side is the 'inner' table usually
                TableFilter newTop = readTableFilter();
                newTop = readJoin(newTop);
                // RIGHT JOIN时右边的表先输出，所以合并列取右边的
                Expression on = readJoinCondition(top, newTop, false);
                addJoin(newTop, top, true, on);
                top = newTop;
                last = newTop;
            } else if (readIf("LEFT")) {
                readIf("OUTER");
                read("JOIN");
                TableFilter join = readTableFilter();
                top = readJoin(top);
                Expression on = readJoinCondition(top, join, true);
                addJoin(top, join, true, on);
                last = join;
            } else if (readIf("FULL")) {
                throw getSyntaxError();
            } else if (readIf("INNER")) {
                read("JOIN");
                TableFilter join = readTableFilter();
                top = readJoin(top);
                Expression on = readJoinCondition(top, join, true);
                addJoin(top, join, false, on);
                last = join;
            } else if (readIf("JOIN")) {
                TableFilter join = readTableFilter();
                top = readJoin(top);
                Expression on = readJoinCondition(top, join, true);
                addJoin(top, join, false, on);
                last = join;
            } else if (readIf("CROSS")) {
                read("JOIN");
                TableFilter join = readTableFilter();
                addJoin(top, join, false, null);
                last = join;
            } else if (readIf("NATURAL")) {
                read("JOIN");
                TableFilter join = readTableFilter();
                Column[] tableCols = last.getTable().getColumns();
                Column[] joinCols = join.getTable().getColumns();
                String tableSchema = last.getTable().getSchema().getName();
                String joinSchema = join.getTable().getSchema().getName();
                Expression on = null;
                for (Column tc : tableCols) {
                    String tableColumnName = tc.getName();
                    for (Column c : joinCols) {
                        String joinColumnName = c.getName();
                        if (equalsToken(tableColumnName, joinColumnName)) {
                            join.addNaturalJoinColumn(c);
                            Expression tableExpr = new ExpressionColumn(database, tableSchema,
                                    last.getTableAlias(), tableColumnName);
                            Expression joinExpr = new ExpressionColumn(database, joinSchema,
                                    join.getTableAlias(), joinColumnName);
                            Expression equal = new Comparison(session, Comparison.EQUAL, tableExpr,
                                    joinExpr);
                            if (on == null) {
                                on = equal;
                            } else {
                                on = new ConditionAndOr(ConditionAndOr.AND, on, equal);
                            }
                        }
                    }
                }
                addJoin(top, join, false, on);
                last = join;
            } else {
                break;
            }
        }
        return top;
    }

    // 解析JOIN的ON或USING子句，USING等价于ON a.col = b.col，
    // 并且SELECT *时USING列只输出一次
    protected Expression readJoinCondition(TableFilter left, TableFilter right,
            boolean skipRightColumns) {
        if (!readIf("USING")) {
            if (readIf("ON")) {
                return readExpression();
            }
            return null;
        }
        read("(");
        ArrayList<String> columnNames = Utils.newSmallArrayList();
        do {
            columnNames.add(readColumnIdentifier());
        } while (readIfMore());
        Expression on = null;
        for (String columnName : columnNames) {
            Column leftColumn = left.getTable().findColumn(columnName);
            Column rightColumn = right.getTable().findColumn(columnName);
            if (leftColumn == null || rightColumn == null) {
                throw DbException.get(ErrorCode.COLUMN_NOT_FOUND_1, columnName);
            }
            // 被标记的列不会出现在SELECT *里，这样USING列只输出一次
            if (skipRightColumns) {
                right.addNaturalJoinColumn(rightColumn);
            } else {
                left.addNaturalJoinColumn(leftColumn);
            }
            Expression leftExpr = new ExpressionColumn(database, left.getSchemaName(),
                    left.getTableAlias(), columnName);
            Expression rightExpr = new ExpressionColumn(database, right.getSchemaName(),
                    right.getTableAlias(), columnName);
            Expression equal = new Comparison(session, Comparison.EQUAL, leftExpr, rightExpr);
            if (on == null) {
                on = equal;
            } else {
                on = new ConditionAndOr(ConditionAndOr.AND, on, equal);
            }
        }
        return on;
    }

    /**
     * Add one join to another. This method creates nested join between them if required.
     *
     * @param top parent join
     * @param join child join
     * @param outer if child join is an outer join
     * @param on the join condition
     * @see TableFilter#addJoin(TableFilter, boolean, Expression)
     */
    protected void addJoin(TableFilter top, TableFilter join, boolean outer, Expression on) {
        if (join.getJoin() != null) {
            String joinTable = Constants.PREFIX_JOIN + parseIndex; // 如：SYSTEM_JOIN_25
            // 嵌套TableFilter对应的DualTable没有字段
            TableFilter n = new TableFilter(session, getDualTable(true), joinTable, rightsChecked,
                    currentSelect);
            n.setNestedJoin(join);
            join = n;
        }
        top.addJoin(join, outer, on);
    }

    protected void setSQL(StatementBase command, String start, int startIndex) {
        int end = lastParseIndex;
        while (end > startIndex && Character.isWhitespace(originalSQL.charAt(end - 1))) {
            end--;
        }
        String sql;
        boolean wholeStatement = startIndex == 0 && end >= originalSQL.length() - 1
                && !originalSQL.isEmpty() && !Character.isWhitespace(originalSQL.charAt(0))
                && originalSQL.charAt(originalSQL.length() - 1) != ';'
                && !Character.isWhitespace(originalSQL.charAt(originalSQL.length() - 1));
        if (start == null && wholeStatement) {
            sql = originalSQL;
        } else if (start != null && wholeStatement
                && originalSQL.regionMatches(true, 0, start, 0, start.length())
                && start.length() < originalSQL.length()
                && Character.isWhitespace(originalSQL.charAt(start.length()))) {
            sql = originalSQL;
        } else if (start != null && end >= originalSQL.length() - 1
                && !originalSQL.isEmpty() && !Character.isWhitespace(originalSQL.charAt(0))
                && originalSQL.charAt(originalSQL.length() - 1) != ';'
                && !Character.isWhitespace(originalSQL.charAt(originalSQL.length() - 1))
                && startIndex > 0 && start.length() <= startIndex
                && originalSQL.regionMatches(true, 0, start, 0, start.length())
                && start.length() < originalSQL.length()
                && Character.isWhitespace(originalSQL.charAt(start.length()))) {
            int p = start.length();
            while (p < startIndex && Character.isWhitespace(originalSQL.charAt(p))) {
                p++;
            }
            sql = p == startIndex ? originalSQL
                    : originalSQL.substring(startIndex, end).trim();
            if (sql != originalSQL && start != null) {
                sql = start + " " + sql;
            }
        } else {
            sql = originalSQL.substring(startIndex, end).trim();
            if (start != null) {
                sql = start + " " + sql;
            }
        }
        command.setSQL(sql);
    }

    protected Expression readExpression() {
        Expression r = readAnd();
        while (readIf("OR")) {
            r = new ConditionAndOr(ConditionAndOr.OR, r, readAnd());
        }
        return r;
    }

    protected Expression readAnd() {
        Expression r = readCondition();
        while (readIf("AND")) {
            r = new ConditionAndOr(ConditionAndOr.AND, r, readCondition());
        }
        return r;
    }

    protected Expression readCondition() {
        if (readIf("NOT")) {
            return new ConditionNot(readCondition());
        }
        if (readIf("EXISTS")) {
            read("(");
            Query query = parseSelect();
            // can not reduce expression because it might be a union except
            // query with distinct
            read(")");
            return new ConditionExists(query);
        }
        Expression r = readConcat();
        while (true) {
            // special case: NOT NULL is not part of an expression (as in CREATE
            // TABLE TEST(ID INT DEFAULT 0 NOT NULL))
            int backup = parseIndex;
            boolean not = false;
            if (readIf("NOT")) {
                not = true;
                if (isToken("NULL") || isToken("ENFORCED")) {
                    // NOT NULL / NOT ENFORCED are constraint clauses, not part of the expression
                    parseIndex = backup;
                    currentToken = "NOT";
                    break;
                }
            }
            if (readIf("LIKE")) {
                Expression b = readConcat();
                Expression esc = null;
                if (readIf("ESCAPE")) {
                    esc = readConcat();
                }
                recompileAlways = true;
                r = new CompareLike(database, r, b, esc, false);
            } else if (readIf("ILIKE")) {
                Expression b = readConcat();
                Expression esc = null;
                if (readIf("ESCAPE")) {
                    esc = readConcat();
                }
                recompileAlways = true;
                CompareLike like = new CompareLike(database, r, b, esc, false);
                like.setIgnoreCase(true);
                r = like;
            } else if (readIf("REGEXP")) {
                Expression b = readConcat();
                r = new CompareLike(database, r, b, null, true);
            } else if (readIf("IS")) {
                if (readIf("NOT")) {
                    if (readIf("JSON")) {
                        r = readIsJson(r, true);
                    } else if (readIf("NULL")) {
                        r = new Comparison(session, Comparison.IS_NOT_NULL, r, null);
                    } else if (readIf("DISTINCT")) {
                        read("FROM");
                        r = new Comparison(session, Comparison.EQUAL_NULL_SAFE, r, readConcat());
                    } else {
                        r = new Comparison(session, Comparison.NOT_EQUAL_NULL_SAFE, r, readConcat());
                    }
                } else if (readIf("JSON")) {
                    r = readIsJson(r, false);
                } else if (readIf("NULL")) {
                    r = new Comparison(session, Comparison.IS_NULL, r, null);
                } else if (readIf("DISTINCT")) {
                    read("FROM");
                    r = new Comparison(session, Comparison.NOT_EQUAL_NULL_SAFE, r, readConcat());
                } else {
                    r = new Comparison(session, Comparison.EQUAL_NULL_SAFE, r, readConcat());
                }
            } else if (readIf("IN")) {
                read("(");
                if (readIf(")")) {
                    r = ValueExpression.get(ValueBoolean.get(false));
                } else {
                    if (isSelect()) {
                        Query query = parseSelect();
                        r = new ConditionInSelect(database, r, query, false, Comparison.EQUAL);
                    } else {
                        ArrayList<Expression> v = Utils.newSmallArrayList();
                        Expression last;
                        do {
                            last = readExpression();
                            v.add(last);
                        } while (readIf(","));
                        if (v.size() == 1 && (last instanceof SubQuery)) {
                            SubQuery s = (SubQuery) last;
                            Query q = s.getQuery();
                            r = new ConditionInSelect(database, r, q, false, Comparison.EQUAL);
                        } else {
                            r = new ConditionIn(database, r, v);
                        }
                    }
                    read(")");
                }
            } else if (readIf("BETWEEN")) {
                Expression low = readConcat();
                read("AND");
                Expression high = readConcat();
                Expression condLow = new Comparison(session, Comparison.SMALLER_EQUAL, low, r);
                Expression condHigh = new Comparison(session, Comparison.BIGGER_EQUAL, high, r);
                r = new ConditionAndOr(ConditionAndOr.AND, condLow, condHigh);
            } else {
                int compareType = getCompareType(currentTokenType);
                if (compareType < 0) {
                    break;
                }
                read();
                if (readIf("ALL")) {
                    read("(");
                    if (isSelect()) {
                        Query query = parseSelect();
                        r = new ConditionInSelect(database, r, query, true, compareType);
                    } else {
                        // 数组值或花括号数组字面量，如 ID <> ALL('{1,2,3}')
                        r = new ConditionAny(database, r, readConcat(), true, compareType);
                    }
                    read(")");
                } else if (readIf("ANY") || readIf("SOME")) {
                    read("(");
                    if (isSelect()) {
                        Query query = parseSelect();
                        r = new ConditionInSelect(database, r, query, false, compareType);
                    } else {
                        // 也可放单个字符串/列，如 ID = ANY('Doe, John'); pgjdbc 的
                        // n.nspname = ANY(current_schemas(true)) 由 PG 插件改写成 ANY(SELECT ...)
                        r = new ConditionAny(database, r, readConcat(), false, compareType);
                    }
                    read(")");
                } else {
                    Expression right = readConcat();
                    if (SysProperties.OLD_STYLE_OUTER_JOIN && readIf("(") && readIf("+")
                            && readIf(")")) {
                        // support for a subset of old-fashioned Oracle outer
                        // join with (+)
                        if (r instanceof ExpressionColumn && right instanceof ExpressionColumn) {
                            ExpressionColumn leftCol = (ExpressionColumn) r;
                            ExpressionColumn rightCol = (ExpressionColumn) right;
                            ArrayList<TableFilter> filters = currentSelect.getTopFilters();
                            for (TableFilter f : filters) {
                                while (f != null) {
                                    leftCol.mapColumns(f, 0);
                                    rightCol.mapColumns(f, 0);
                                    f = f.getJoin();
                                }
                            }
                            TableFilter leftFilter = leftCol.getTableFilter();
                            TableFilter rightFilter = rightCol.getTableFilter();
                            r = new Comparison(session, compareType, r, right);
                            if (leftFilter != null && rightFilter != null) {
                                int idx = filters.indexOf(rightFilter);
                                if (idx >= 0) {
                                    filters.remove(idx);
                                    leftFilter.addJoin(rightFilter, true, r);
                                } else {
                                    rightFilter.mapAndAddFilter(r);
                                }
                                r = ValueExpression.get(ValueBoolean.get(true));
                            }
                        }
                    } else {
                        r = new Comparison(session, compareType, r, right);
                    }
                }
            }
            if (not) {
                r = new ConditionNot(r);
            }
        }
        return r;
    }

    private Expression readIsJson(Expression expression, boolean not) {
        int jsonType = ConditionIsJson.VALUE;
        if (readIf("VALUE")) {
            jsonType = ConditionIsJson.VALUE;
        } else if (readIf("ARRAY")) {
            jsonType = ConditionIsJson.ARRAY;
        } else if (readIf("OBJECT")) {
            jsonType = ConditionIsJson.OBJECT;
        } else if (readIf("SCALAR")) {
            jsonType = ConditionIsJson.SCALAR;
        }
        boolean uniqueKeys = false;
        if (readIf("WITH")) {
            read("UNIQUE");
            readIf("KEYS");
            uniqueKeys = true;
        } else if (readIf("WITHOUT")) {
            read("UNIQUE");
            readIf("KEYS");
            uniqueKeys = false;
        }
        return new ConditionIsJson(expression, jsonType, uniqueKeys, not);
    }

    protected Expression readConcat() {
        Expression r = readSum();
        while (true) {
            if (readIf("||")) {
                r = new Operation(Operation.CONCAT, r, readSum());
            } else if (readIf("~")) {
                if (readIf("*")) {
                    Function function = Function.getFunction(database, "CAST");
                    function.setDataType(new Column("X", Value.STRING_IGNORECASE));
                    function.setParameter(0, r);
                    r = function;
                }
                r = new CompareLike(database, r, readSum(), null, true);
            } else if (readIf("!~")) {
                if (readIf("*")) {
                    Function function = Function.getFunction(database, "CAST");
                    function.setDataType(new Column("X", Value.STRING_IGNORECASE));
                    function.setParameter(0, r);
                    r = function;
                }
                r = new ConditionNot(new CompareLike(database, r, readSum(), null, true));
            } else {
                return r;
            }
        }
    }

    protected Expression readSum() {
        Expression r = readFactor();
        while (true) {
            if (readIf("+")) {
                r = new Operation(Operation.PLUS, r, readFactor());
            } else if (readIf("-")) {
                r = new Operation(Operation.MINUS, r, readFactor());
            } else {
                return r;
            }
        }
    }

    protected Expression readFactor() {
        Expression r = readTerm();
        while (true) {
            if (readIf("*")) {
                r = new Operation(Operation.MULTIPLY, r, readTerm());
            } else if (readIf("/")) {
                r = new Operation(Operation.DIVIDE, r, readTerm());
            } else if (readIf("%")) {
                r = new Operation(Operation.MODULUS, r, readTerm());
            } else {
                return r;
            }
        }
    }

    protected Expression readAggregate(int aggregateType, String aggregateName) {
        if (currentSelect == null) {
            throw getSyntaxError();
        }
        boolean wasGroupQuery = currentSelect.isGroupQuery();
        currentSelect.setGroupQuery();
        Expression r;
        if (aggregateType == Aggregate.COUNT) {
            if (readIf("*")) {
                r = Aggregate.create(Aggregate.COUNT_ALL, null, currentSelect, false);
            } else {
                boolean distinct = readIf("DISTINCT");
                if (!distinct)
                    readIf("ALL"); // ALL是无意义的修饰，等同不写
                Expression on = readExpression();
                if (on instanceof Wildcard && !distinct) {
                    // PostgreSQL compatibility: count(t.*)
                    r = Aggregate.create(Aggregate.COUNT_ALL, null, currentSelect, false);
                } else {
                    r = Aggregate.create(Aggregate.COUNT, on, currentSelect, distinct);
                }
            }
        } else if (aggregateType == Aggregate.GROUP_CONCAT) {
            AGroupConcat agg = null;
            if (equalsToken("GROUP_CONCAT", aggregateName)) {
                boolean distinct = readIf("DISTINCT");
                if (!distinct)
                    readIf("ALL"); // ALL是无意义的修饰，等同不写
                agg = new AGroupConcat(Aggregate.GROUP_CONCAT, readExpression(), currentSelect,
                        distinct);
                if (readIf("ORDER")) {
                    read("BY");
                    agg.setGroupConcatOrder(parseSimpleOrderList());
                }

                if (readIf("SEPARATOR")) {
                    agg.setGroupConcatSeparator(readExpression());
                }
            } else if (equalsToken("STRING_AGG", aggregateName)) {
                // PostgreSQL compatibility: string_agg(expression, delimiter)
                agg = new AGroupConcat(Aggregate.GROUP_CONCAT, readExpression(), currentSelect, false);
                read(",");
                agg.setGroupConcatSeparator(readExpression());
            }
            r = agg;
        } else {
            boolean distinct = readIf("DISTINCT");
            if (!distinct)
                readIf("ALL"); // ALL是无意义的修饰，等同不写
            r = Aggregate.create(aggregateType, readExpression(), currentSelect, distinct);
        }
        read(")");
        if (isToken("OVER")) {
            // 窗口聚合：<聚合函数>(...) OVER (...)
            // 它不是分组聚合，所以要把 readAggregate 开头设置的 isGroupQuery 还原
            // COUNT(*) 解析出来的 aggregateType 是 Aggregate.COUNT，
            // 而节点本身是 ACountAll，真正的类型要看 getAType()
            BuiltInAggregate agg = (BuiltInAggregate) r;
            WindowFunction wf = WindowFunction.fromAggregate(agg.getAType(), agg, agg.isDistinct());
            currentSelect.setGroupQuery(wasGroupQuery);
            return readOver(wf, null);
        }
        return r;
    }

    // 聚合函数名到窗口聚合函数的映射，返回 -1 表示不是聚合函数
    private int getRankWindowType(String name) {
        if (equalsToken("RANK", name)) {
            return WindowFunction.RANK;
        }
        if (equalsToken("DENSE_RANK", name)) {
            return WindowFunction.DENSE_RANK;
        }
        return -1;
    }

    private int getValueWindowType(String name) {
        if (equalsToken("LEAD", name)) {
            return WindowFunction.LEAD;
        }
        if (equalsToken("LAG", name)) {
            return WindowFunction.LAG;
        }
        if (equalsToken("FIRST_VALUE", name)) {
            return WindowFunction.FIRST_VALUE;
        }
        if (equalsToken("LAST_VALUE", name)) {
            return WindowFunction.LAST_VALUE;
        }
        if (equalsToken("NTH_VALUE", name)) {
            return WindowFunction.NTH_VALUE;
        }
        return -1;
    }

    private Expression readValueWindowFunction(int type) {
        Expression value = readExpression();
        Expression offset = null;
        Expression defaultValue = null;
        Expression nth = null;
        if (type == WindowFunction.LEAD || type == WindowFunction.LAG) {
            if (readIf(",")) {
                offset = readExpression();
                if (readIf(",")) {
                    defaultValue = readExpression();
                }
            }
        } else if (type == WindowFunction.NTH_VALUE) {
            read(",");
            nth = readExpression();
        }
        // PostgreSQL accepts the null treatment after the argument list; also allow it
        // just before ')' for compatibility with the SQL standard placement.
        Boolean nullTreatment = readNullTreatment();
        read(")");
        Boolean after = readNullTreatment();
        if (after != null) {
            nullTreatment = after;
        }
        WindowFunction wf = new WindowFunction(type, value);
        wf.setOffset(offset);
        wf.setDefaultValue(defaultValue);
        wf.setNth(nth);
        if (Boolean.TRUE.equals(nullTreatment)) {
            wf.setIgnoreNulls(true);
        }
        return readOver(wf, null);
    }

    private Boolean readNullTreatment() {
        if (readIf("IGNORE")) {
            read("NULLS");
            return Boolean.TRUE;
        }
        if (readIf("RESPECT")) {
            read("NULLS");
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 解析 OVER (...) 子句。
     * <p>
     * 支持 {@code OVER ()}、{@code OVER (PARTITION BY ...)}、{@code OVER (ORDER BY ...)} 以及两者组合；
     * 窗口帧（ROWS/RANGE/GROUPS）和命名窗口不支持，遇到时明确报错。
     *
     * @param wf 已经创建好的窗口函数节点
     * @param emptyWindowReplacement 窗口为空时替换成的表达式（ROW_NUMBER() OVER () 兼容老实现）
     * @throws DbException 语法错误：OVER 出现在 SELECT 之外（DML 的 SET/VALUES/WHERE、CHECK 约束等）
     */
    protected Expression readOver(WindowFunction wf, StatementBase emptyWindowReplacement) {
        // 窗口函数的值依赖整个分区，只有 SELECT 执行器会先物化所有行再回填窗口列。
        // DML/DDL 里没有这个阶段，以前会解析成一个求值为 NULL 的普通表达式：
        //   UPDATE t SET v = RANK() OVER ()                -> v 全写成 NULL
        //   DELETE FROM t WHERE ROW_NUMBER() OVER () = 1   -> 静默删掉一行
        // 静默写坏数据比报错严重得多，所以这里直接拒绝。
        if (currentSelect == null) {
            throw getSyntaxError();
        }
        read("OVER");
        read("(");
        if (readIf(")")) {
            if (emptyWindowReplacement != null) {
                return new Rownum(emptyWindowReplacement);
            }
            markWindowFunctionParsed();
            return wf;
        }
        markWindowFunctionParsed();
        if (readIf("PARTITION")) {
            read("BY");
            ArrayList<Expression> partitionBy = Utils.newSmallArrayList();
            do {
                partitionBy.add(readExpression());
            } while (readIf(","));
            wf.setPartitionBy(partitionBy);
        }
        if (readIf("ORDER")) {
            read("BY");
            wf.setOrderBy(readWindowOrderList());
        }
        if (!readIf(")")) {
            // ROWS/RANGE/GROUPS 帧
            throw DbException.getUnsupportedException("window frame clause (ROWS/RANGE/GROUPS)");
        }
        return wf;
    }

    private void markWindowFunctionParsed() {
        Select select = currentSelect;
        if (select == null && currentStatement instanceof Select) {
            select = (Select) currentStatement;
        }
        if (select != null) {
            select.setWindowFunctionParsed();
        }
    }

    // 窗口定义里的 ORDER BY：和普通 ORDER BY 一样支持 ASC/DESC 和 NULLS FIRST/LAST
    private ArrayList<SelectOrderBy> readWindowOrderList() {
        ArrayList<SelectOrderBy> orderList = Utils.newSmallArrayList();
        do {
            SelectOrderBy order = new SelectOrderBy();
            order.expression = readExpression();
            if (readIf("DESC")) {
                order.descending = true;
            } else {
                readIf("ASC");
            }
            if (readIf("NULLS")) {
                if (readIf("FIRST")) {
                    order.nullsFirst = true;
                } else {
                    read("LAST");
                    order.nullsLast = true;
                }
            }
            orderList.add(order);
        } while (readIf(","));
        return orderList;
    }

    protected ArrayList<SelectOrderBy> parseSimpleOrderList() {
        ArrayList<SelectOrderBy> orderList = Utils.newSmallArrayList();
        do {
            SelectOrderBy order = new SelectOrderBy();
            Expression expr = readExpression();
            order.expression = expr;
            if (readIf("DESC")) {
                order.descending = true;
            } else {
                readIf("ASC");
            }
            orderList.add(order);
        } while (readIf(","));
        return orderList;
    }

    protected JavaFunction readJavaFunction(Schema schema, String functionName) {
        FunctionAlias functionAlias = null;
        if (schema != null) {
            functionAlias = ddlParsing ? schema.findFunctionForDdl(session, functionName)
                    : schema.findFunction(session, functionName);
        } else {
            functionAlias = findFunctionAlias(session.getCurrentSchemaName(), functionName);
        }
        if (functionAlias == null) {
            throw DbException.get(ErrorCode.FUNCTION_NOT_FOUND_1, functionName);
        }
        Expression[] args;
        ArrayList<Expression> argList = Utils.newSmallArrayList();
        int numArgs = 0;
        while (!readIf(")")) {
            if (numArgs++ > 0) {
                read(",");
            }
            argList.add(readExpression());
        }
        args = new Expression[numArgs];
        argList.toArray(args);
        JavaFunction func = new JavaFunction(functionAlias, args);
        return func;
    }

    protected JavaAggregate readJavaAggregate(UserAggregate aggregate) {
        ArrayList<Expression> params = Utils.newSmallArrayList();
        do {
            params.add(readExpression());
        } while (readIf(","));
        read(")");
        Expression[] list = new Expression[params.size()];
        params.toArray(list);
        JavaAggregate agg = new JavaAggregate(aggregate, list, currentSelect);
        currentSelect.setGroupQuery();
        return agg;
    }

    protected int getAggregateType(String name) {
        if (!identifiersToUpper) {
            // if not yet converted to uppercase, do it now
            name = StringUtils.toUpperEnglish(name);
        }
        return Aggregate.getAggregateType(name);
    }

    private boolean isJsonOnNullOption() {
        if (!isToken("NULL") && !isToken("ABSENT")) {
            return false;
        }
        int start = lastParseIndex;
        read();
        boolean result = isToken("ON");
        if (result) {
            read();
            result = isToken("NULL");
        }
        parseIndex = start;
        read();
        return result;
    }

    private Expression readJsonObject(boolean aggregate) {
        ArrayList<Expression> keys = Utils.newSmallArrayList();
        ArrayList<Expression> values = Utils.newSmallArrayList();
        boolean[] nullOnNull = { true };
        boolean[] uniqueKeys = { false };
        if (readIf(")")) {
            if (aggregate) {
                throw getSyntaxError();
            }
            return new JsonFunction(database, JsonFunction.OBJECT, new Expression[0],
                    new Expression[0], true, false);
        }
        if (isJsonOnNullOption()) {
            parseJsonOptions(nullOnNull, uniqueKeys);
            read(")");
            if (aggregate) {
                throw DbException.getUnsupportedException("JSON_OBJECTAGG without key/value");
            }
            return new JsonFunction(database, JsonFunction.OBJECT, new Expression[0],
                    new Expression[0], nullOnNull[0], uniqueKeys[0]);
        }
        do {
            Expression key = readExpression();
            if (!readIf("VALUE")) {
                read(":");
            }
            Expression value = readExpression();
            keys.add(key);
            values.add(value);
            if (aggregate) {
                break;
            }
        } while (readIf(","));
        parseJsonOptions(nullOnNull, uniqueKeys);
        read(")");
        Expression[] keyArray = keys.toArray(new Expression[keys.size()]);
        Expression[] valueArray = values.toArray(new Expression[values.size()]);
        if (aggregate) {
            return createJsonObjectAgg(keyArray[0], valueArray[0], nullOnNull[0], uniqueKeys[0]);
        }
        return new JsonFunction(database, JsonFunction.OBJECT, keyArray, valueArray,
                nullOnNull[0], uniqueKeys[0]);
    }

    private Expression readJsonArray() {
        ArrayList<Expression> values = Utils.newSmallArrayList();
        boolean[] nullOnNull = { true };
        boolean[] ignoredKeys = { false };
        if (readIf(")")) {
            return new JsonFunction(database, JsonFunction.ARRAY, null, new Expression[0], true,
                    false);
        }
        if (isJsonOnNullOption()) {
            parseJsonOptions(nullOnNull, ignoredKeys);
            read(")");
            return new JsonFunction(database, JsonFunction.ARRAY, null, new Expression[0],
                    nullOnNull[0], false);
        }
        do {
            values.add(readExpression());
        } while (readIf(","));
        parseJsonOptions(nullOnNull, ignoredKeys);
        read(")");
        Expression[] array = values.toArray(new Expression[values.size()]);
        return new JsonFunction(database, JsonFunction.ARRAY, null, array, nullOnNull[0], false);
    }

    private Expression readJsonObjectAgg() {
        if (currentSelect == null) {
            throw getSyntaxError();
        }
        currentSelect.setGroupQuery();
        Expression key = readExpression();
        if (!readIf("VALUE")) {
            read(":");
        }
        Expression value = readExpression();
        boolean[] nullOnNull = { true };
        boolean[] uniqueKeys = { false };
        parseJsonOptions(nullOnNull, uniqueKeys);
        read(")");
        return createJsonObjectAgg(key, value, nullOnNull[0], uniqueKeys[0]);
    }

    private AJsonObjectAgg createJsonObjectAgg(Expression key, Expression value,
            boolean nullOnNull, boolean uniqueKeys) {
        if (currentSelect == null) {
            throw getSyntaxError();
        }
        currentSelect.setGroupQuery();
        return new AJsonObjectAgg(key, value, currentSelect, nullOnNull, uniqueKeys);
    }

    private Expression readJsonArrayAgg() {
        if (currentSelect == null) {
            throw getSyntaxError();
        }
        currentSelect.setGroupQuery();
        Expression value = readExpression();
        if (isToken("ORDER")) {
            throw DbException.getUnsupportedException("JSON_ARRAYAGG ORDER BY");
        }
        boolean[] nullOnNull = { true };
        boolean[] ignoredKeys = { false };
        parseJsonOptions(nullOnNull, ignoredKeys);
        if (isToken("ORDER")) {
            throw DbException.getUnsupportedException("JSON_ARRAYAGG ORDER BY");
        }
        read(")");
        return new AJsonArrayAgg(value, currentSelect, nullOnNull[0]);
    }

    private void parseJsonOptions(boolean[] nullOnNull, boolean[] uniqueKeys) {
        while (true) {
            if (readIf("ABSENT")) {
                read("ON");
                read("NULL");
                nullOnNull[0] = false;
            } else if (readIf("NULL")) {
                read("ON");
                read("NULL");
                nullOnNull[0] = true;
            } else if (readIf("WITH")) {
                read("UNIQUE");
                readIf("KEYS");
                uniqueKeys[0] = true;
            } else if (readIf("WITHOUT")) {
                read("UNIQUE");
                readIf("KEYS");
                uniqueKeys[0] = false;
            } else {
                break;
            }
        }
    }

    protected Expression readFunction(Schema schema, String name) {
        if (schema == null) {
            if (equalsToken("JSON_OBJECT", name)) {
                return readJsonObject(false);
            } else if (equalsToken("JSON_ARRAY", name)) {
                return readJsonArray();
            } else if (equalsToken("JSON_OBJECTAGG", name)) {
                return readJsonObjectAgg();
            } else if (equalsToken("JSON_ARRAYAGG", name)) {
                return readJsonArrayAgg();
            }
            // RANK()/DENSE_RANK() 只作为窗口函数支持，它们没有在 SystemFunction 里注册
            int rankType = getRankWindowType(name);
            if (rankType > 0) {
                read(")");
                return readOver(new WindowFunction(rankType, null), null);
            }
            int valueWindowType = getValueWindowType(name);
            if (valueWindowType > 0) {
                return readValueWindowFunction(valueWindowType);
            }
        }
        if (schema != null) {
            UserAggregate aggregate = ddlParsing ? schema.findAggregateForDdl(session, name)
                    : schema.findAggregate(session, name);
            if (aggregate != null) {
                return readJavaAggregate(aggregate);
            }
            return readJavaFunction(schema, name);
        }
        int agg = getAggregateType(name);
        if (agg >= 0) {
            return readAggregate(agg, name);
        }
        Function function = Function.getFunction(database, name);
        if (function == null) {
            Schema currentSchema = getSchema(session.getCurrentSchemaName());
            UserAggregate aggregate = ddlParsing
                    ? currentSchema.findAggregateForDdl(session, name)
                    : currentSchema.findAggregate(session, name);
            if (aggregate != null) {
                return readJavaAggregate(aggregate);
            }
            return readJavaFunction(null, name);
        }
        switch (function.getFunctionType()) {
        case SystemFunction.CAST: {
            function.setParameter(0, readExpression());
            read("AS");
            Column type = parseColumnWithType(null);
            function.setDataType(type);
            read(")");
            break;
        }
        case SystemFunction.CONVERT: {
            if (mode.swapConvertFunctionParameters) {
                Column type = parseColumnWithType(null);
                function.setDataType(type);
                read(",");
                function.setParameter(0, readExpression());
                read(")");
            } else {
                function.setParameter(0, readExpression());
                read(",");
                Column type = parseColumnWithType(null);
                function.setDataType(type);
                read(")");
            }
            break;
        }
        case DateTimeFunction.EXTRACT: {
            function.setParameter(0, ValueExpression.get(ValueString.get(currentToken)));
            read();
            read("FROM");
            function.setParameter(1, readExpression());
            read(")");
            break;
        }
        case DateTimeFunction.DATE_ADD:
        case DateTimeFunction.DATE_DIFF: {
            if (DateTimeFunction.isDatePart(currentToken)) {
                function.setParameter(0, ValueExpression.get(ValueString.get(currentToken)));
                read();
            } else {
                function.setParameter(0, readExpression());
            }
            read(",");
            function.setParameter(1, readExpression());
            read(",");
            function.setParameter(2, readExpression());
            read(")");
            break;
        }
        case StringFunction.SUBSTRING: {
            // Different variants include:
            // SUBSTRING(X,1)
            // SUBSTRING(X,1,1)
            // SUBSTRING(X FROM 1 FOR 1) -- Postgres
            // SUBSTRING(X FROM 1) -- Postgres
            // SUBSTRING(X FOR 1) -- Postgres
            function.setParameter(0, readExpression());
            if (readIf("FROM")) {
                function.setParameter(1, readExpression());
                if (readIf("FOR")) {
                    function.setParameter(2, readExpression());
                }
            } else if (readIf("FOR")) {
                function.setParameter(1, ValueExpression.get(ValueInt.get(0)));
                function.setParameter(2, readExpression());
            } else {
                read(",");
                function.setParameter(1, readExpression());
                if (readIf(",")) {
                    function.setParameter(2, readExpression());
                }
            }
            read(")");
            break;
        }
        case StringFunction.POSITION: {
            // can't read expression because IN would be read too early
            function.setParameter(0, readConcat());
            if (!readIf(",")) {
                read("IN");
            }
            function.setParameter(1, readExpression());
            read(")");
            break;
        }
        case StringFunction.TRIM: {
            Expression space = null;
            if (readIf("LEADING")) {
                function = Function.getFunction(database, "LTRIM");
                if (!readIf("FROM")) {
                    space = readExpression();
                    read("FROM");
                }
            } else if (readIf("TRAILING")) {
                function = Function.getFunction(database, "RTRIM");
                if (!readIf("FROM")) {
                    space = readExpression();
                    read("FROM");
                }
            } else if (readIf("BOTH")) {
                if (!readIf("FROM")) {
                    space = readExpression();
                    read("FROM");
                }
            }
            Expression p0 = readExpression();
            if (readIf(",")) {
                space = readExpression();
            } else if (readIf("FROM")) {
                space = p0;
                p0 = readExpression();
            }
            function.setParameter(0, p0);
            if (space != null) {
                function.setParameter(1, space);
            }
            read(")");
            break;
        }
        case TableFunction.TABLE:
        case TableFunction.TABLE_DISTINCT: {
            int i = 0;
            ArrayList<Column> columns = Utils.newSmallArrayList();
            do {
                String columnName = readAliasIdentifier();
                Column column = parseColumnWithType(columnName);
                columns.add(column);
                read("=");
                function.setParameter(i, readExpression());
                i++;
            } while (readIf(","));
            read(")");
            TableFunction tf = (TableFunction) function;
            tf.setColumns(columns);
            break;
        }
        case SystemFunction.ROW_NUMBER:
            // ROW_NUMBER() OVER () 还是用原来的 Rownum 实现；
            // 带 PARTITION BY / ORDER BY 时解析成 WindowFunction
            read(")");
            return readOver(new WindowFunction(WindowFunction.ROW_NUMBER, null),
                    currentSelect == null ? currentStatement : currentSelect);
        default:
            if (!readIf(")")) {
                int i = 0;
                do {
                    function.setParameter(i++, readExpression());
                } while (readIf(","));
                read(")");
            }
        }
        function.doneWithParameters();
        return function;
    }

    protected Function readFunctionWithoutParameters(String name) {
        if (readIf("(")) {
            read(")");
        }
        Function function = Function.getFunction(database, name);
        function.doneWithParameters();
        return function;
    }

    protected Expression readWildcardOrSequenceValue(String schema, String objectName) {
        if (readIf("*")) {
            return new Wildcard(schema, objectName);
        }
        if (schema == null) {
            schema = session.getCurrentSchemaName();
        }
        if (readIf("NEXTVAL")) {
            Sequence sequence = findSequence(schema, objectName);
            if (sequence != null) {
                return new SequenceValue(sequence);
            }
        } else if (readIf("CURRVAL")) {
            Sequence sequence = findSequence(schema, objectName);
            if (sequence != null) {
                return getCurrentValueFor(sequence);
            }
        }
        return null;
    }

    // CURRENT VALUE FOR <sequence> 和 CURRVAL('sequence') 都转换成 CURRVAL 函数
    private Expression getCurrentValueFor(Sequence sequence) {
        Function function = Function.getFunction(database, "CURRVAL");
        function.setParameter(0,
                ValueExpression.get(ValueString.get(sequence.getSchema().getName())));
        function.setParameter(1, ValueExpression.get(ValueString.get(sequence.getName())));
        function.doneWithParameters();
        return function;
    }

    protected Expression readTermObjectDot(String objectName) {
        Expression expr = readWildcardOrSequenceValue(null, objectName);
        if (expr != null) {
            return expr;
        }
        String name = readColumnIdentifier();
        Schema s = ddlParsing ? database.findSchemaForDdl(session, objectName)
                : database.findSchema(session, objectName);
        if ((!SysProperties.OLD_STYLE_OUTER_JOIN || s != null) && readIf("(")) {
            // only if the token before the dot is a valid schema name,
            // otherwise the old style Oracle outer join doesn't work:
            // t.x = t2.x(+)
            // this additional check is not required
            // if the old style outer joins are not supported
            return readFunction(s, name);
        } else if (readIf(".")) {
            String schema = objectName;
            objectName = name;
            expr = readWildcardOrSequenceValue(schema, objectName);
            if (expr != null) {
                return expr;
            }
            name = readColumnIdentifier();
            if (readIf("(")) {
                String databaseName = schema;
                if (!equalsToken(database.getShortName(), databaseName)) {
                    throw DbException.get(ErrorCode.DATABASE_NOT_FOUND_1, databaseName);
                }
                schema = objectName;
                return readFunction(getSchemaForLookup(schema), name);
            } else if (readIf(".")) {
                String databaseName = schema;
                if (!equalsToken(database.getShortName(), databaseName)) {
                    throw DbException.get(ErrorCode.DATABASE_NOT_FOUND_1, databaseName);
                }
                schema = objectName;
                objectName = name;
                expr = readWildcardOrSequenceValue(schema, objectName);
                if (expr != null) {
                    return expr;
                }
                name = readColumnIdentifier();
                return new ExpressionColumn(database, schema, objectName, name);
            }
            return new ExpressionColumn(database, schema, objectName, name);
        }
        return new ExpressionColumn(database, null, objectName, name);
    }

    protected Expression parseVariable() {
        read();
        Expression r = new Variable(session, readAliasIdentifier());
        if (readIf(":=")) {
            Expression value = readExpression();
            Function function = Function.getFunction(database, "SET");
            function.setParameter(0, r);
            function.setParameter(1, value);
            r = function;
        }
        return r;
    }

    protected Expression readTerm() {
        Expression r;
        switch (currentTokenType) {
        case AT:
            r = parseVariable();
            break;
        case PARAMETER:
            // there must be no space between ? and the number
            boolean indexed = Character.isDigit(sqlCommandChars[parseIndex]);
            read();
            Parameter p;
            if (indexed && currentTokenType == VALUE && currentValue.getType() == Value.INT) {
                if (indexedParameterList == null) {
                    if (parameters == null) {
                        // this can occur when parsing expressions only (for example check constraints)
                        throw getSyntaxError();
                    } else if (parameters.size() > 0) {
                        throw DbException.get(ErrorCode.CANNOT_MIX_INDEXED_AND_UNINDEXED_PARAMS);
                    }
                    indexedParameterList = Utils.newSmallArrayList();
                }
                int index = currentValue.getInt() - 1;
                if (index < 0 || index >= Constants.MAX_PARAMETER_INDEX) {
                    throw DbException.getInvalidValueException("parameter index", index);
                }
                if (indexedParameterList.size() <= index) {
                    indexedParameterList.ensureCapacity(index + 1);
                    while (indexedParameterList.size() <= index) {
                        indexedParameterList.add(null);
                    }
                }
                p = indexedParameterList.get(index);
                if (p == null) {
                    p = new Parameter(index);
                    indexedParameterList.set(index, p);
                }
                read();
            } else {
                if (indexedParameterList != null) {
                    throw DbException.get(ErrorCode.CANNOT_MIX_INDEXED_AND_UNINDEXED_PARAMS);
                }
                p = new Parameter(parameters.size());
            }
            parameters.add(p);
            r = p;
            break;
        case KEYWORD:
            if (isToken("SELECT") || isToken("FROM")) {
                Query query = parseSelect();
                r = new SubQuery(query);
            } else {
                throw getSyntaxError();
            }
            break;
        case IDENTIFIER:
            String name = currentToken;
            if (currentTokenQuoted) {
                read();
                if (readIf("(")) {
                    r = readFunction(null, name);
                } else if (readIf(".")) {
                    r = readTermObjectDot(name);
                } else {
                    r = new ExpressionColumn(database, null, null, name);
                }
            } else {
                read();
                if (readIf(".")) {
                    r = readTermObjectDot(name);
                } else if (equalsToken("CASE", name)) {
                    // CASE must be processed before (,
                    // otherwise CASE(3) would be a function call, which it is
                    // not
                    r = readCase();
                } else if (equalsToken("CURRENT_USER", name)
                        || equalsToken("SESSION_USER", name) || equalsToken("SYSTEM_USER", name)) {
                    r = readFunctionWithoutParameters("USER");
                } else if (readIf("(")) {
                    r = readFunction(null, name);
                } else if (equalsToken("CURRENT", name)) {
                    if (readIf("VALUE")) {
                        read("FOR");
                        r = getCurrentValueFor(readSequence());
                    } else if (readIf("TIMESTAMP")) {
                        r = readFunctionWithoutParameters("CURRENT_TIMESTAMP");
                    } else if (readIf("TIME")) {
                        r = readFunctionWithoutParameters("CURRENT_TIME");
                    } else if (readIf("DATE")) {
                        r = readFunctionWithoutParameters("CURRENT_DATE");
                    } else {
                        r = new ExpressionColumn(database, null, null, name);
                    }
                } else if (equalsToken("NEXT", name) && readIf("VALUE")) {
                    read("FOR");
                    Sequence sequence = readSequence();
                    r = new SequenceValue(sequence);
                } else if (currentTokenType == VALUE && currentValue.getType() == Value.STRING) {
                    if (equalsToken("DATE", name) || equalsToken("D", name)) {
                        String date = currentValue.getString();
                        read();
                        r = ValueExpression.get(ValueDate.parse(date));
                    } else if (equalsToken("TIME", name) || equalsToken("T", name)) {
                        String time = currentValue.getString();
                        read();
                        r = ValueExpression.get(ValueTime.parse(time));
                    } else if (equalsToken("TIMESTAMP", name) || equalsToken("TS", name)) {
                        String timestamp = currentValue.getString();
                        read();
                        r = ValueExpression.get(ValueTimestamp.parse(timestamp));
                    } else if (equalsToken("X", name)) {
                        read();
                        byte[] buffer = StringUtils.convertHexToBytes(currentValue.getString());
                        r = ValueExpression.get(ValueBytes.getNoCopy(buffer));
                    } else if (equalsToken("E", name)) {
                        String text = currentValue.getString();
                        // the PostgreSQL ODBC driver uses
                        // LIKE E'PROJECT\\_DATA' instead of LIKE 'PROJECT\_DATA'
                        // N: SQL-92 "National Language" strings
                        text = StringUtils.replaceAll(text, "\\\\", "\\");
                        read();
                        r = ValueExpression.get(ValueString.get(text));
                    } else if (equalsToken("N", name)) {
                        // SQL-92 "National Language" strings
                        String text = currentValue.getString();
                        read();
                        r = ValueExpression.get(ValueString.get(text));
                    } else {
                        r = new ExpressionColumn(database, null, null, name);
                    }
                } else {
                    r = new ExpressionColumn(database, null, null, name);
                }
            }
            break;
        case MINUS:
            read();
            if (currentTokenType == VALUE) {
                r = ValueExpression.get(currentValue.negate());
                if (r.getType() == Value.LONG && r.getValue(session).getLong() == Integer.MIN_VALUE) {
                    // convert Integer.MIN_VALUE to type 'int'
                    // (Integer.MAX_VALUE+1 is of type 'long')
                    r = ValueExpression.get(ValueInt.get(Integer.MIN_VALUE));
                } else if (r.getType() == Value.DECIMAL
                        && r.getValue(session).getBigDecimal().compareTo(ValueLong.MIN_BD) == 0) {
                    // convert Long.MIN_VALUE to type 'long'
                    // (Long.MAX_VALUE+1 is of type 'decimal')
                    r = ValueExpression.get(ValueLong.get(Long.MIN_VALUE));
                }
                read();
            } else {
                r = new Operation(Operation.NEGATE, readTerm(), null);
            }
            break;
        case PLUS:
            read();
            r = readTerm();
            break;
        case OPEN:
            read();
            if (readIf(")")) {
                r = new ExpressionList(new Expression[0]);
            } else {
                r = readExpression();
                if (readIf(",")) {
                    ArrayList<Expression> list = Utils.newSmallArrayList();
                    list.add(r);
                    while (!readIf(")")) {
                        r = readExpression();
                        list.add(r);
                        if (!readIf(",")) {
                            read(")");
                            break;
                        }
                    }
                    Expression[] array = new Expression[list.size()];
                    list.toArray(array);
                    r = new ExpressionList(array);
                } else if (readIf(":")) {
                    ArrayList<Expression> list = Utils.newSmallArrayList();
                    list.add(r);
                    r = readExpression();
                    list.add(r);
                    while (!readIf(")")) {
                        if (!readIf(",")) {
                            read(")");
                            break;
                        }
                        r = readExpression();
                        list.add(r);
                        read(":");
                        r = readExpression();
                        list.add(r);
                    }
                    Expression[] array = new Expression[list.size()];
                    list.toArray(array);
                    r = new ExpressionList(array);
                } else {
                    read(")");
                }
            }
            break;
        case TRUE:
            read();
            r = ValueExpression.get(ValueBoolean.get(true));
            break;
        case FALSE:
            read();
            r = ValueExpression.get(ValueBoolean.get(false));
            break;
        case CURRENT_TIME:
            read();
            r = readFunctionWithoutParameters("CURRENT_TIME");
            break;
        case CURRENT_DATE:
            read();
            r = readFunctionWithoutParameters("CURRENT_DATE");
            break;
        case CURRENT_TIMESTAMP: {
            Function function = Function.getFunction(database, "CURRENT_TIMESTAMP");
            read();
            if (readIf("(")) {
                if (!readIf(")")) {
                    function.setParameter(0, readExpression());
                    read(")");
                }
            }
            function.doneWithParameters();
            r = function;
            break;
        }
        case ROWNUM:
            read();
            if (readIf("(")) {
                read(")");
            }
            r = new Rownum(currentSelect == null ? currentStatement : currentSelect);
            break;
        case NULL:
            read();
            r = ValueExpression.getNull();
            break;
        case VALUE:
            r = ValueExpression.get(currentValue);
            read();
            break;
        default:
            throw getSyntaxError();
        }
        if (readIf("[")) {
            Function function = Function.getFunction(database, "ARRAY_GET");
            function.setParameter(0, r);
            r = readExpression();
            function.setParameter(1, r);
            r = function;
            read("]");
        }
        while (readIf("::")) {
            // PostgreSQL compatibility, supports chained casts like expr::type1::type2
            if (isToken("PG_CATALOG")) {
                read("PG_CATALOG");
                read(".");
            }
            if (readIf("REGCLASS")) {
                FunctionAlias f = findFunctionAlias(Constants.SCHEMA_MAIN, "PG_GET_OID");
                if (f == null) {
                    throw getSyntaxError();
                }
                Expression[] args = { r };
                JavaFunction func = new JavaFunction(f, args);
                r = func;
            } else {
                Column col = parseColumnWithType(null);
                Function function = Function.getFunction(database, "CAST");
                function.setDataType(col);
                function.setParameter(0, r);
                r = function;
            }
        }
        return r;
    }

    protected Expression readCase() {
        if (readIf("END")) {
            readIf("CASE");
            return ValueExpression.getNull();
        }
        if (readIf("ELSE")) {
            Expression elsePart = readExpression().optimize(session);
            read("END");
            readIf("CASE");
            return elsePart;
        }
        int i;
        Function function;
        if (readIf("WHEN")) {
            function = Function.getFunction(database, "CASE");
            function.setParameter(0, null);
            i = 1;
            do {
                function.setParameter(i++, readExpression());
                read("THEN");
                function.setParameter(i++, readExpression());
            } while (readIf("WHEN"));
        } else {
            Expression expr = readExpression();
            if (readIf("END")) {
                readIf("CASE");
                return ValueExpression.getNull();
            }
            if (readIf("ELSE")) {
                Expression elsePart = readExpression().optimize(session);
                read("END");
                readIf("CASE");
                return elsePart;
            }
            function = Function.getFunction(database, "CASE");
            function.setParameter(0, expr);
            i = 1;
            read("WHEN");
            do {
                function.setParameter(i++, readExpression());
                read("THEN");
                function.setParameter(i++, readExpression());
            } while (readIf("WHEN"));
        }
        if (readIf("ELSE")) {
            function.setParameter(i, readExpression());
        }
        read("END");
        readIf("CASE");
        function.doneWithParameters();
        return function;
    }

    protected int readPositiveInt() {
        int v = readInt();
        if (v < 0) {
            throw DbException.getInvalidValueException("positive integer", v);
        }
        return v;
    }

    protected int readInt() {
        boolean minus = false;
        if (currentTokenType == MINUS) {
            minus = true;
            read();
        } else if (currentTokenType == PLUS) {
            read();
        }
        if (currentTokenType != VALUE) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "integer");
        }
        if (minus) {
            // must do that now, otherwise Integer.MIN_VALUE would not work
            currentValue = currentValue.negate();
        }
        int i = currentValue.getInt();
        read();
        return i;
    }

    protected long readLong() {
        boolean minus = false;
        if (currentTokenType == MINUS) {
            minus = true;
            read();
        } else if (currentTokenType == PLUS) {
            read();
        }
        if (currentTokenType != VALUE) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "long");
        }
        if (minus) {
            // must do that now, otherwise Long.MIN_VALUE would not work
            currentValue = currentValue.negate();
        }
        long i = currentValue.getLong();
        read();
        return i;
    }

    protected boolean readBooleanSetting() {
        if (currentTokenType == VALUE) {
            boolean result = currentValue.getBoolean();
            read();
            return result;
        }
        if (readIf("TRUE") || readIf("ON")) {
            return true;
        } else if (readIf("FALSE") || readIf("OFF")) {
            return false;
        } else {
            throw getSyntaxError();
        }
    }

    protected String readString() {
        Expression expr = readExpression().optimize(session);
        if (!(expr instanceof ValueExpression)) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "string");
        }
        String s = expr.getValue(session).getString();
        return s;
    }

    protected String readIdentifierWithSchema(String defaultSchemaName) {
        if (currentTokenType != IDENTIFIER) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "identifier");
        }
        String s = currentToken;
        read();
        schemaName = defaultSchemaName;
        if (readIf(".")) {
            schemaName = s;
            if (LealoneDatabase.isUnsupportedSchema(schemaName)) {
                throw new UnsupportedSchemaException(session, originalSQL);
            }
            if (currentTokenType != IDENTIFIER) {
                throw DbException.getSyntaxError(sqlCommand, parseIndex, "identifier");
            }
            s = currentToken;
            read();
        }
        if (equalsToken(".", currentToken)) {
            String dbName = database.getShortName();
            if (dbName.equalsIgnoreCase(schemaName)) {
                read(".");
                schemaName = s;
                if (currentTokenType != IDENTIFIER) {
                    throw DbException.getSyntaxError(sqlCommand, parseIndex, "identifier");
                }
                s = currentToken;
                read();
            } else {
                // 不允许跨库访问
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "access the " + schemaName + " database is not allowed");
            }
        }
        return s;
    }

    protected String readIdentifierWithSchema() {
        return readIdentifierWithSchema(session.getCurrentSchemaName());
    }

    protected String readAliasIdentifier() {
        return readColumnIdentifier();
    }

    protected String readUniqueIdentifier() {
        return readColumnIdentifier();
    }

    protected String readColumnIdentifier() {
        if (currentTokenType != IDENTIFIER) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "identifier");
        }
        String s = currentToken;
        read();
        return s;
    }

    protected String readColumnIdentifier(Table table) {
        if (currentTokenType != IDENTIFIER) {
            throw DbException.getSyntaxError(sqlCommand, parseIndex, "identifier");
        }
        String s = currentToken;
        read();
        return s;
    }

    protected String readStringOrIdentifier() {
        // 支持SET character_set_results = NULL
        if (currentTokenType == NULL) {
            read();
            return null;
        } else if (currentTokenType == VALUE) {
            return readString(); // 加单引号
        } else {
            return readUniqueIdentifier(); // 不加单引号
        }
    }

    protected void read(String expected) {
        if (currentTokenQuoted || !equalsToken(expected, currentToken)) {
            addExpected(expected);
            throw getSyntaxError();
        }
        read();
    }

    protected boolean readIf(String token) {
        if (!currentTokenQuoted && equalsToken(token, currentToken)) {
            read();
            return true;
        }
        addExpected(token);
        return false;
    }

    protected boolean isToken(String token) {
        boolean result = equalsToken(token, currentToken) && !currentTokenQuoted;
        if (result) {
            return true;
        }
        addExpected(token);
        return false;
    }

    protected boolean equalsToken(String a, String b) {
        if (a == null) {
            return b == null;
        } else if (a.equals(b)) {
            return true;
        } else if (!identifiersToUpper && a.equalsIgnoreCase(b)) {
            return true;
        }
        return false;
    }

    protected void addExpected(String token) {
        if (expectedList != null) {
            expectedList.add(token);
        }
    }

    protected void read() {
        currentTokenQuoted = false;
        if (expectedList != null) {
            expectedList.clear();
        }
        int[] types = characterTypes;
        lastParseIndex = parseIndex;
        int i = parseIndex;
        int type = types[i];
        while (type == 0) {
            type = types[++i];
        }
        int start = i;
        char[] chars = sqlCommandChars;
        char c = chars[i++];
        currentToken = "";
        switch (type) {
        case CHAR_NAME:
            while (true) {
                type = types[i];
                if (type != CHAR_NAME && type != CHAR_VALUE) {
                    break;
                }
                i++;
            }
            currentToken = StringUtils.cache(sqlCommand.substring(start, i));
            currentTokenType = getTokenType(currentToken);
            parseIndex = i;
            return;
        case CHAR_QUOTED: {
            String result = null;
            while (true) {
                for (int begin = i;; i++) {
                    if (chars[i] == '\"') {
                        if (result == null) {
                            result = sqlCommand.substring(begin, i);
                        } else {
                            result += sqlCommand.substring(begin - 1, i);
                        }
                        break;
                    }
                }
                if (chars[++i] != '\"') {
                    break;
                }
                i++;
            }
            currentToken = StringUtils.cache(result);
            parseIndex = i;
            currentTokenQuoted = true;
            currentTokenType = IDENTIFIER;
            return;
        }
        case CHAR_SPECIAL_2:
            if (types[i] == CHAR_SPECIAL_2) {
                // 例如: f1 list<list<int>>
                if (sqlCommand.charAt(i - 1) == '>' && sqlCommand.charAt(i) == '>') {
                    currentToken = ">";
                    currentTokenType = BIGGER;
                    parseIndex = i;
                    return;
                }
                i++;
            }
            currentToken = sqlCommand.substring(start, i);
            currentTokenType = getSpecialType(currentToken);
            parseIndex = i;
            return;
        case CHAR_SPECIAL_1:
            currentToken = sqlCommand.substring(start, i);
            currentTokenType = getSpecialType(currentToken);
            parseIndex = i;
            return;
        case CHAR_VALUE:
            if (c == '0' && i < chars.length) {
                char prefix = chars[i];
                if (prefix == 'x' || prefix == 'X') {
                    readBasedInteger(start, i + 1, 16);
                    return;
                } else if (prefix == 'o' || prefix == 'O') {
                    readBasedInteger(start, i + 1, 8);
                    return;
                } else if (prefix == 'b' || prefix == 'B') {
                    readBasedInteger(start, i + 1, 2);
                    return;
                }
            }
            readDecimal(start, i);
            return;
        case CHAR_DOT:
            if (types[i] != CHAR_VALUE) {
                currentTokenType = KEYWORD;
                currentToken = ".";
                parseIndex = i;
                return;
            }
            readDecimal(i - 1, i);
            return;
        case CHAR_STRING: {
            String result = null;
            while (true) {
                for (int begin = i;; i++) {
                    if ((!isJson && chars[i] == '\'') || (isJson && chars[i] == '\"')) {
                        if (result == null) {
                            result = sqlCommand.substring(begin, i);
                        } else {
                            result += sqlCommand.substring(begin - 1, i);
                        }
                        break;
                    } else if (isJson && chars[i] == '\\') { // 支持转义字符
                        String s = null;
                        switch (chars[i + 1]) {
                        case '\'':
                            s = "\'";
                            break;
                        case '\"':
                            s = "\"";
                            break;
                        case '\\':
                            s = "\\";
                            i++;
                            break;
                        case 'r':
                            s = "\r";
                            break;
                        case 'n':
                            s = "\n";
                            break;
                        case '\b':
                            s = "\b";
                            break;
                        case '\t':
                            s = "\t";
                            break;
                        case '0':
                            s = "\0";
                            break;
                        case 'u':
                            String hex = sqlCommand.substring(i + 2, i + 6);
                            s = Character.toString((char) Integer.parseInt(hex, 16));
                            if (result == null) {
                                result = sqlCommand.substring(begin, i) + s;
                            } else {
                                result += sqlCommand.substring(begin - 1, i) + s;
                            }
                            i += 5;
                            begin = i + 2;
                            continue;
                        }
                        if (s != null) {
                            if (result == null) {
                                result = sqlCommand.substring(begin, i) + s;
                            } else {
                                result += sqlCommand.substring(begin - 1, i) + s;
                            }
                            ++i;
                            begin = i + 2;
                            continue;
                        }
                    }
                }
                if ((!isJson && chars[++i] != '\'') || (isJson && chars[++i] != '\"')) {
                    break;
                }
                i++;
            }
            if (isJson) {
                currentToken = result;
                checkLiterals(true);
                parseIndex = i;
                currentTokenType = IDENTIFIER;
            } else {
                currentToken = "'";
                checkLiterals(true);
                currentValue = ValueString.get(StringUtils.cache(result), mode.treatEmptyStringsAsNull);
                parseIndex = i;
                currentTokenType = VALUE;
            }
            return;
        }
        case CHAR_DOLLAR_QUOTED_STRING: {
            String result = null;
            int begin = i - 1;
            while (types[i] == CHAR_DOLLAR_QUOTED_STRING) {
                i++;
            }
            result = sqlCommand.substring(begin, i);
            currentToken = "'";
            checkLiterals(true);
            currentValue = ValueString.get(StringUtils.cache(result), mode.treatEmptyStringsAsNull);
            parseIndex = i;
            currentTokenType = VALUE;
            return;
        }
        case CHAR_END:
            currentToken = "";
            currentTokenType = END;
            parseIndex = i;
            return;
        default:
            throw getSyntaxError();
        }
    }

    protected void checkLiterals(boolean text) {
        if (session != null && !session.getAllowLiterals()) {
            int allowed = database.getAllowLiterals();
            if (allowed == Constants.ALLOW_LITERALS_NONE
                    || (text && allowed != Constants.ALLOW_LITERALS_ALL)) {
                throw DbException.get(ErrorCode.LITERALS_ARE_NOT_ALLOWED);
            }
        }
    }

    protected void readHexDecimal(int start, int i) {
        char[] chars = sqlCommandChars;
        char c;
        do {
            c = chars[++i];
        } while ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'));
        parseIndex = i;
        String sub = sqlCommand.substring(start, i);
        BigDecimal bd = new BigDecimal(new BigInteger(sub, 16));
        checkLiterals(false);
        currentValue = ValueDecimal.get(bd);
        currentTokenType = VALUE;
    }

    private static int getDigitValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        } else if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        } else if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    protected void readBasedInteger(int start, int digitsStart, int radix) {
        char[] chars = sqlCommandChars;
        StringBuilder sb = new StringBuilder();
        int j = digitsStart;
        boolean lastWasDigit = false;
        int count = 0;
        while (true) {
            char ch = chars[j];
            if (ch == '_') {
                int nextDigit = getDigitValue(chars[j + 1]);
                if (!lastWasDigit || nextDigit < 0 || nextDigit >= radix) {
                    throw getSyntaxError();
                }
                j++;
                lastWasDigit = false;
                continue;
            }
            int d = getDigitValue(ch);
            if (d >= 0 && d < radix) {
                sb.append(ch);
                j++;
                lastWasDigit = true;
                count++;
                continue;
            }
            break;
        }
        if (count == 0) {
            throw getSyntaxError();
        }
        char trailing = chars[j];
        if (trailing == '_' || Character.isLetterOrDigit(trailing)) {
            throw getSyntaxError();
        }
        BigInteger bi = new BigInteger(sb.toString(), radix);
        parseIndex = j;
        checkLiterals(false);
        currentToken = "0";
        currentTokenType = VALUE;
        if (bi.bitLength() <= 31) {
            currentValue = ValueInt.get(bi.intValue());
        } else if (bi.bitLength() <= 63) {
            currentValue = ValueLong.get(bi.longValue());
        } else {
            currentValue = ValueDecimal.get(new BigDecimal(bi));
        }
    }

    private int readDecimalDigits(char[] chars, int j, StringBuilder sb, boolean atLeastOne) {
        boolean lastWasDigit = false;
        int count = 0;
        while (true) {
            char ch = chars[j];
            if (ch >= '0' && ch <= '9') {
                sb.append(ch);
                j++;
                lastWasDigit = true;
                count++;
            } else if (ch == '_') {
                char next = chars[j + 1];
                if (!lastWasDigit || next < '0' || next > '9') {
                    throw getSyntaxError();
                }
                j++;
                lastWasDigit = false;
            } else {
                break;
            }
        }
        if (atLeastOne && count == 0) {
            throw getSyntaxError();
        }
        return j;
    }

    protected void readDecimal(int start, int i) {
        char[] chars = sqlCommandChars;
        StringBuilder sb = new StringBuilder();
        int j = start;
        boolean hasDot = false;
        if (chars[j] == '.') {
            hasDot = true;
            sb.append('.');
            j++;
            j = readDecimalDigits(chars, j, sb, true);
        } else {
            j = readDecimalDigits(chars, j, sb, true);
            if (chars[j] == '.') {
                hasDot = true;
                sb.append('.');
                j++;
                j = readDecimalDigits(chars, j, sb, false);
            }
        }
        boolean containsE = false;
        char c = chars[j];
        if (c == 'e' || c == 'E') {
            containsE = true;
            sb.append('E');
            j++;
            c = chars[j];
            if (c == '+' || c == '-') {
                sb.append(c);
                j++;
            }
            j = readDecimalDigits(chars, j, sb, true);
        }
        boolean hasL = false;
        if (!hasDot && !containsE && chars[j] == 'L') {
            hasL = true;
            j++;
        }
        char trailing = chars[j];
        if (trailing == '_' || Character.isLetterOrDigit(trailing)) {
            throw getSyntaxError();
        }
        String sub = sb.toString();
        parseIndex = j;
        checkLiterals(false);
        if (!hasDot && !containsE) {
            BigInteger bi = new BigInteger(sub);
            if (!hasL && bi.bitLength() <= 31) {
                currentValue = ValueInt.get(bi.intValue());
                currentTokenType = VALUE;
                return;
            }
            if (bi.compareTo(ValueLong.MAX) <= 0) {
                currentValue = ValueLong.get(bi.longValue());
                currentTokenType = VALUE;
                return;
            }
        }
        BigDecimal bd;
        try {
            bd = new BigDecimal(sub);
        } catch (NumberFormatException e) {
            throw DbException.get(ErrorCode.DATA_CONVERSION_ERROR_1, e, sub);
        }
        currentValue = ValueDecimal.get(bd);
        currentTokenType = VALUE;
    }

    protected void initialize(String sql) {
        if (sql == null) {
            sql = "";
        }
        originalSQL = sql;
        sqlCommand = sql;
        int len = sql.length() + 1;
        char[] command = new char[len];
        int[] types = new int[len];
        len--;
        sql.getChars(0, len, command, 0);
        boolean changed = false;
        command[len] = ' ';
        int startLoop = 0;
        int lastType = 0;
        for (int i = 0; i < len; i++) {
            char c = command[i];
            int type = 0;
            switch (c) {
            case '/':
                if (command[i + 1] == '*') {
                    // block comment
                    changed = true;
                    command[i] = ' ';
                    command[i + 1] = ' ';
                    startLoop = i;
                    i += 2;
                    checkRunOver(i, len, startLoop);
                    while (command[i] != '*' || command[i + 1] != '/') {
                        command[i++] = ' ';
                        checkRunOver(i, len, startLoop);
                    }
                    command[i] = ' ';
                    command[i + 1] = ' ';
                    i++;
                } else if (command[i + 1] == '/') {
                    // single line comment
                    changed = true;
                    startLoop = i;
                    while (true) {
                        c = command[i];
                        if (c == '\n' || c == '\r' || i >= len - 1) {
                            break;
                        }
                        command[i++] = ' ';
                        checkRunOver(i, len, startLoop);
                    }
                } else {
                    type = CHAR_SPECIAL_1;
                }
                break;
            case '-':
                if (command[i + 1] == '-') {
                    // single line comment
                    changed = true;
                    startLoop = i;
                    while (true) {
                        c = command[i];
                        if (c == '\n' || c == '\r' || i >= len - 1) {
                            break;
                        }
                        command[i++] = ' ';
                        checkRunOver(i, len, startLoop);
                    }
                } else {
                    type = CHAR_SPECIAL_1;
                }
                break;
            case '$':
                if (command[i + 1] == '$' && (i == 0 || command[i - 1] <= ' ')) {
                    // dollar quoted string
                    changed = true;
                    command[i] = ' ';
                    command[i + 1] = ' ';
                    startLoop = i;
                    i += 2;
                    checkRunOver(i, len, startLoop);
                    while (command[i] != '$' || command[i + 1] != '$') {
                        types[i++] = CHAR_DOLLAR_QUOTED_STRING;
                        checkRunOver(i, len, startLoop);
                    }
                    command[i] = ' ';
                    command[i + 1] = ' ';
                    i++;
                } else {
                    if (lastType == CHAR_NAME || lastType == CHAR_VALUE) {
                        // $ inside an identifier is supported
                        type = CHAR_NAME;
                    } else {
                        // but not at the start, to support PostgreSQL $1
                        type = CHAR_SPECIAL_1;
                    }
                }
                break;
            case '(':
            case ')':
            case '{':
            case '}':
            case '*':
            case ',':
            case ';':
            case '+':
            case '%':
            case '?':
            case '@':
            case ']':
                type = CHAR_SPECIAL_1;
                break;
            case '!':
            case '<':
            case '>':
            case '|':
            case '=':
            case ':':
            case '&':
            case '~':
                type = CHAR_SPECIAL_2;
                break;
            case '.':
                type = CHAR_DOT;
                break;
            case '\'':
                type = types[i] = CHAR_STRING;
                startLoop = i;
                while (true) {
                    ++i;
                    // if (command[i] == '\\') { // 支持转义字符
                    // ++i;
                    // checkRunOver(i, len, startLoop);
                    // } else
                    if (command[i] != '\'') {
                        checkRunOver(i, len, startLoop);
                    } else {
                        break;
                    }
                }
                break;
            case '[':
                if (mode.squareBracketQuotedNames) {
                    // SQL Server alias for "
                    command[i] = '"';
                    changed = true;
                    type = types[i] = CHAR_QUOTED;
                    startLoop = i;
                    while (command[++i] != ']') {
                        checkRunOver(i, len, startLoop);
                    }
                    command[i] = '"';
                } else {
                    type = CHAR_SPECIAL_1;
                }
                break;
            case '`':
                // MySQL alias for ", but not case sensitive
                command[i] = '"';
                changed = true;
                type = types[i] = CHAR_QUOTED;
                startLoop = i;
                while (command[++i] != '`') {
                    checkRunOver(i, len, startLoop);
                    if (identifiersToUpper) {
                        c = command[i];
                        command[i] = Character.toUpperCase(c);
                    }
                }
                command[i] = '"';
                break;
            case '\"':
                type = types[i] = isJson ? CHAR_STRING : CHAR_QUOTED;
                startLoop = i;
                while (command[++i] != '\"') {
                    checkRunOver(i, len, startLoop);
                }
                break;
            case '_':
                type = CHAR_NAME;
                break;
            case '#':
                if (mode.supportPoundSymbolForColumnNames) {
                    type = CHAR_NAME;
                    break;
                }
            default:
                if (c >= 'a' && c <= 'z') {
                    if (identifiersToUpper) {
                        command[i] = (char) (c - ('a' - 'A'));
                        changed = true;
                    }
                    type = CHAR_NAME;
                } else if (c >= 'A' && c <= 'Z') {
                    type = CHAR_NAME;
                } else if (c >= '0' && c <= '9') {
                    type = CHAR_VALUE;
                } else {
                    if (c <= ' ' || Character.isSpaceChar(c)) {
                        // whitespace
                    } else if (Character.isJavaIdentifierPart(c)) {
                        type = CHAR_NAME;
                        if (identifiersToUpper) {
                            char u = Character.toUpperCase(c);
                            if (u != c) {
                                command[i] = u;
                                changed = true;
                            }
                        }
                    } else {
                        type = CHAR_SPECIAL_1;
                    }
                }
            }
            types[i] = type;
            lastType = type;
        }
        sqlCommandChars = command;
        types[len] = CHAR_END;
        characterTypes = types;
        if (changed) {
            sqlCommand = new String(command);
        }
        parseIndex = 0;
    }

    protected void checkRunOver(int i, int len, int startLoop) {
        if (i >= len) {
            parseIndex = startLoop;
            throw getSyntaxError();
        }
    }

    protected int getSpecialType(String s) {
        char c0 = s.charAt(0);
        if (s.length() == 1) {
            switch (c0) {
            case '?':
            case '$':
                return PARAMETER;
            case '@':
                return AT;
            case '+':
                return PLUS;
            case '-':
                return MINUS;
            case '{':
            case '}':
            case '*':
            case '/':
            case '%':
            case ';':
            case ',':
            case ':':
            case '[':
            case ']':
            case '~':
                return KEYWORD;
            case '(':
                return OPEN;
            case ')':
                return CLOSE;
            case '<':
                return SMALLER;
            case '>':
                return BIGGER;
            case '=':
                return EQUAL;
            default:
                break;
            }
        } else if (s.length() == 2) {
            switch (c0) {
            case ':':
                if ("::".equals(s)) {
                    return KEYWORD;
                } else if (":=".equals(s)) {
                    return KEYWORD;
                }
                break;
            case '>':
                if (">=".equals(s)) {
                    return BIGGER_EQUAL;
                }
                break;
            case '<':
                if ("<=".equals(s)) {
                    return SMALLER_EQUAL;
                } else if ("<>".equals(s)) {
                    return NOT_EQUAL;
                }
                break;
            case '!':
                if ("!=".equals(s)) {
                    return NOT_EQUAL;
                } else if ("!~".equals(s)) {
                    return KEYWORD;
                }
                break;
            case '|':
                if ("||".equals(s)) {
                    return STRING_CONCAT;
                }
                break;
            case '&':
                if ("&&".equals(s)) {
                    return SPATIAL_INTERSECTS;
                }
                break;
            }
        }
        throw getSyntaxError();
    }

    protected int getTokenType(String s) {
        int len = s.length();
        if (len == 0) {
            throw getSyntaxError();
        }
        if (!identifiersToUpper) {
            // if not yet converted to uppercase, do it now
            s = StringUtils.toUpperEnglish(s);
        }
        return getSaveTokenType(s, mode.supportOffsetFetch);
    }

    protected boolean isKeyword(String s) {
        if (!identifiersToUpper) {
            // if not yet converted to uppercase, do it now
            s = StringUtils.toUpperEnglish(s);
        }
        return isKeyword(s, false);
    }

    /**
     * Checks if this string is a SQL keyword.
     *
     * @param s the token to check
     * @param supportOffsetFetch if OFFSET and FETCH are keywords
     * @return true if it is a keyword
     */
    public static boolean isKeyword(String s, boolean supportOffsetFetch) {
        if (s == null || s.length() == 0) {
            return false;
        }
        return getSaveTokenType(s, supportOffsetFetch) != IDENTIFIER;
    }

    protected static int getSaveTokenType(String s, boolean supportOffsetFetch) {
        switch (s.charAt(0)) {
        case 'C':
            if (s.equals("CURRENT_TIMESTAMP")) {
                return CURRENT_TIMESTAMP;
            } else if (s.equals("CURRENT_TIME")) {
                return CURRENT_TIME;
            } else if (s.equals("CURRENT_DATE")) {
                return CURRENT_DATE;
            }
            return getKeywordOrIdentifier(s, "CROSS", KEYWORD);
        case 'D':
            return getKeywordOrIdentifier(s, "DISTINCT", KEYWORD);
        case 'E':
            if ("EXCEPT".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "EXISTS", KEYWORD);
        case 'F':
            if ("FROM".equals(s)) {
                return KEYWORD;
            } else if ("FOR".equals(s)) {
                return KEYWORD;
            } else if ("FULL".equals(s)) {
                return KEYWORD;
            } else if (supportOffsetFetch && "FETCH".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "FALSE", FALSE);
        case 'G':
            return getKeywordOrIdentifier(s, "GROUP", KEYWORD);
        case 'H':
            return getKeywordOrIdentifier(s, "HAVING", KEYWORD);
        case 'I':
            if ("INNER".equals(s)) {
                return KEYWORD;
            } else if ("INTERSECT".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "IS", KEYWORD);
        case 'J':
            return getKeywordOrIdentifier(s, "JOIN", KEYWORD);
        case 'L':
            if ("LIMIT".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "LIKE", KEYWORD);
        case 'M':
            return getKeywordOrIdentifier(s, "MINUS", KEYWORD);
        case 'N':
            if ("NOT".equals(s)) {
                return KEYWORD;
            } else if ("NATURAL".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "NULL", NULL);
        case 'O':
            if ("ON".equals(s)) {
                return KEYWORD;
            } else if (supportOffsetFetch && "OFFSET".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "ORDER", KEYWORD);
        case 'P':
            return getKeywordOrIdentifier(s, "PRIMARY", KEYWORD);
        case 'R':
            return getKeywordOrIdentifier(s, "ROWNUM", ROWNUM);
        case 'S':
            if (s.equals("SYSTIMESTAMP")) {
                return CURRENT_TIMESTAMP;
            } else if (s.equals("SYSTIME")) {
                return CURRENT_TIME;
            } else if (s.equals("SYSDATE")) {
                return CURRENT_TIMESTAMP;
            }
            return getKeywordOrIdentifier(s, "SELECT", KEYWORD);
        case 'T':
            if ("TODAY".equals(s)) {
                return CURRENT_DATE;
            }
            return getKeywordOrIdentifier(s, "TRUE", TRUE);
        case 'U':
            if ("UNIQUE".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "UNION", KEYWORD);
        case 'W':
            if ("WITH".equals(s)) {
                return KEYWORD;
            }
            return getKeywordOrIdentifier(s, "WHERE", KEYWORD);
        default:
            return IDENTIFIER;
        }
    }

    protected static int getKeywordOrIdentifier(String s1, String s2, int keywordType) {
        if (s1.equals(s2)) {
            return keywordType;
        }
        return IDENTIFIER;
    }

    @Override
    public Column parseColumnForTable(String columnSql) {
        initialize(columnSql);
        read();
        String columnName = readColumnIdentifier();
        Column column = parseColumnForTable(columnName, true);
        // Column.getCreateSQL() may contain trailing clauses after the
        // type/generated/default part (used when replaying alter history).
        while (true) {
            if (readIf("CONSTRAINT")) {
                String name = readColumnIdentifier();
                if (readIf("NOT")) {
                    read("NULL");
                    column.setNullable(false);
                    column.setNotNullConstraintName(name);
                } else if (readIf("CHECK")) {
                    Expression expr = readExpression();
                    boolean enforced = parseCheckEnforced();
                    SingleColumnResolver resolver = new SingleColumnResolver(column);
                    column.addCheckConstraint(session, expr, resolver, enforced);
                } else {
                    throw getSyntaxError();
                }
            } else if (readIf("NOT")) {
                read("NULL");
                column.setNullable(false);
            } else if (readIf("NULL")) {
                column.setNullable(true);
            } else if (readIf("NULL_TO_DEFAULT")) {
                column.setConvertNullToDefault(true);
            } else if (readIf("SEQUENCE")) {
                if (column.isAutoIncrement() || column.isComputed()
                        || column.getSequence() != null) {
                    throw getSyntaxError();
                }
                column.setSequence(readSequence());
            } else if (readIf("SELECTIVITY")) {
                column.setSelectivity(readPositiveInt());
            } else if (readIf("COMMENT")) {
                readIf("IS");
                column.setComment(readString());
            } else if (readIf("CHECK")) {
                Expression expr = readExpression();
                boolean enforced = parseCheckEnforced();
                SingleColumnResolver resolver = new SingleColumnResolver(column);
                column.addCheckConstraint(session, expr, resolver, enforced);
            } else {
                break;
            }
        }
        if (currentTokenType != END) {
            throw getSyntaxError();
        }
        return column;
    }

    protected Column parseColumnForTable(String columnName, boolean defaultNullable) {
        Column column;
        boolean isIdentity = false;
        if (readIf("IDENTITY") || readIf("BIGSERIAL")) {
            isIdentity = true;
            column = new Column(columnName, Value.LONG);
            column.setOriginalSQL("IDENTITY");
            parseAutoIncrement(column);
            // PostgreSQL compatibility
            if (!mode.serialColumnIsNotPK) {
                column.setPrimaryKey(true);
            }
        } else if (readIf("SERIAL")) {
            isIdentity = true;
            column = new Column(columnName, Value.INT);
            column.setOriginalSQL("SERIAL");
            parseAutoIncrement(column);
            // PostgreSQL compatibility
            if (!mode.serialColumnIsNotPK) {
                column.setPrimaryKey(true);
            }
        } else {
            column = parseColumnWithType(columnName);
        }
        if (readIf("NOT")) {
            read("NULL");
            column.setNullable(false);
        } else if (readIf("NULL")) {
            column.setNullable(true);
        } else {
            // domains may be defined as not nullable
            column.setNullable(defaultNullable & column.isNullable());
        }
        if (readIf("AS")) {
            if (isIdentity || column.isAutoIncrement() || column.getDefaultExpression() != null) {
                throw getSyntaxError();
            }
            Expression expr = readExpression();
            if (readIf("VIRTUAL")) {
                throw DbException.getUnsupportedException("VIRTUAL generated columns");
            } else if (readIf("STORED")) {
                column.setGeneratedExpression(expr);
            } else {
                column.setComputedExpression(expr);
            }
        } else if (readIf("DEFAULT")) {
            if (isIdentity || column.isAutoIncrement() || column.isComputed()
                    || column.getDefaultExpression() != null) {
                throw getSyntaxError();
            }
            Expression defaultExpression = readExpression();
            column.setDefaultExpression(session, defaultExpression);
        } else if (readIf("GENERATED")) {
            if (isIdentity || column.isAutoIncrement() || column.isComputed()
                    || column.getDefaultExpression() != null) {
                throw getSyntaxError();
            }
            boolean always = readIf("ALWAYS");
            if (!always) {
                read("BY");
                read("DEFAULT");
            }
            read("AS");
            if (readIf("IDENTITY")) {
                isIdentity = true;
                long start = 1, increment = 1;
                if (readIf("(")) {
                    read("START");
                    readIf("WITH");
                    start = readLong();
                    readIf(",");
                    if (readIf("INCREMENT")) {
                        readIf("BY");
                        increment = readLong();
                    }
                    read(")");
                }
                column.setPrimaryKey(true);
                column.setAutoIncrement(true, start, increment);
            } else {
                Expression expr = readExpression();
                if (readIf("VIRTUAL")) {
                    throw DbException.getUnsupportedException("VIRTUAL generated columns");
                }
                readIf("STORED");
                column.setGeneratedExpression(expr);
            }
        }
        if (readIf("NOT")) {
            read("NULL");
            column.setNullable(false);
        } else {
            readIf("NULL");
        }
        if (readIf("AUTO_INCREMENT") || readIf("BIGSERIAL") || readIf("SERIAL")) {
            if (isIdentity || column.isAutoIncrement() || column.isComputed()
                    || column.getDefaultExpression() != null) {
                throw getSyntaxError();
            }
            parseAutoIncrement(column);
            if (readIf("NOT")) {
                read("NULL");
            }
        } else if (readIf("IDENTITY")) {
            if (isIdentity || column.isAutoIncrement() || column.isComputed()
                    || column.getDefaultExpression() != null) {
                throw getSyntaxError();
            }
            parseAutoIncrement(column);
            column.setPrimaryKey(true);
            if (readIf("NOT")) {
                read("NULL");
            }
        }
        if (readIf("NULL_TO_DEFAULT")) {
            column.setConvertNullToDefault(true);
        }
        if (readIf("SEQUENCE")) {
            if (isIdentity || column.isAutoIncrement() || column.isComputed()
                    || column.getSequence() != null) {
                throw getSyntaxError();
            }
            Sequence sequence = readSequence();
            column.setSequence(sequence);
        }
        if (readIf("SELECTIVITY")) {
            int value = readPositiveInt();
            column.setSelectivity(value);
        }
        String comment = readCommentIf();
        if (comment != null) {
            column.setComment(comment);
        }
        return column;
    }

    protected void parseAutoIncrement(Column column) {
        long start = 1, increment = 1;
        if (readIf("(")) {
            start = readLong();
            if (readIf(",")) {
                increment = readLong();
            }
            read(")");
        }
        column.setAutoIncrement(true, start, increment);
    }

    protected String readCommentIf() {
        if (readIf("COMMENT")) {
            readIf("IS");
            return readString();
        }
        return null;
    }

    protected Column parseColumnWithType(String columnName) {
        String original = currentToken;
        boolean regular = false;
        if (readIf("LONG")) {
            if (readIf("RAW")) {
                original += " RAW";
            }
        } else if (readIf("DOUBLE")) {
            if (readIf("PRECISION")) {
                original += " PRECISION";
            }
        } else if (readIf("CHARACTER")) {
            if (readIf("VARYING")) {
                original += " VARYING";
            }
        } else {
            regular = true;
        }
        long precision = -1;
        int displaySize = -1;
        int scale = Integer.MIN_VALUE;
        String comment = null;
        Column templateColumn = null;
        DataType dataType;
        if (!identifiersToUpper) {
            original = StringUtils.toUpperEnglish(original);
        }
        Schema schema = getSchema();
        UserDataType userDataType = null;
        if (schema != null)
            userDataType = ddlParsing ? schema.findUserDataTypeForDdl(session, original)
                    : schema.findUserDataType(session, original);
        if (userDataType != null) {
            templateColumn = userDataType.getColumn();
            dataType = DataType.getDataType(templateColumn.getType());
            comment = templateColumn.getComment();
            original = templateColumn.getOriginalSQL();
            precision = templateColumn.getPrecision();
            displaySize = templateColumn.getDisplaySize();
            scale = templateColumn.getScale();
        } else {
            dataType = DataType.getTypeByName(original);
            if (original.equals("LIST")) {
                read();
                Column element;
                if (readIf("<")) {
                    element = parseColumnWithType("E");
                    read(">");
                } else {
                    element = new Column("E", Value.JAVA_OBJECT);
                }
                return new ListColumn(columnName, element);
            } else if (original.equals("SET")) {
                read();
                Column element;
                if (readIf("<")) {
                    element = parseColumnWithType("E");
                    read(">");
                } else {
                    element = new Column("E", Value.JAVA_OBJECT);
                }
                return new SetColumn(columnName, element);
            } else if (original.equals("MAP")) {
                read();
                Column key, value;
                if (readIf("<")) {
                    key = parseColumnWithType("K");
                    read(",");
                    value = parseColumnWithType("V");
                    read(">");
                } else {
                    key = new Column("K", Value.JAVA_OBJECT);
                    value = new Column("V", Value.JAVA_OBJECT);
                }
                return new MapColumn(columnName, key, value);
            } else if (original.equals("ENUM")) {
                read();
                read("(");
                ArrayList<String> enumerators = new ArrayList<>();
                do {
                    enumerators.add(readString());
                } while (readIfMore());
                return new EnumColumn(columnName, enumerators);
            }
            if (dataType == null) {
                Table table = null;
                if (original.equalsIgnoreCase("void")) {
                    table = new DummyTable(schema, "void");
                } else if (schema != null) {
                    // 列的类型是POJO(对应Table)
                    table = ddlParsing ? schema.findTableOrViewForDdl(session, original)
                            : schema.findTableOrView(session, original);
                }
                if (table != null) {
                    Column c = new Column(columnName, Value.JAVA_OBJECT);
                    c.setTable(table, -1);
                    read();
                    return c;
                } else {
                    throw getSyntaxError();
                }
            }
        }
        if (database.getIgnoreCase() && dataType.type == Value.STRING
                && !equalsToken("VARCHAR_CASESENSITIVE", original)) {
            original = "VARCHAR_IGNORECASE";
            dataType = DataType.getTypeByName(original);
        }
        if (regular) {
            read();
        }
        precision = precision == -1 ? dataType.defaultPrecision : precision;
        displaySize = displaySize == -1 ? dataType.defaultDisplaySize : displaySize;
        // Integer.MIN_VALUE is the "not specified" sentinel because a negative
        // scale such as NUMERIC(5, -1) is a valid declared scale.
        scale = scale == Integer.MIN_VALUE ? dataType.defaultScale : scale;
        if (dataType.supportsPrecision || dataType.supportsScale) {
            if (readIf("(")) {
                if (!readIf("MAX")) {
                    long p = readLong();
                    if (readIf("K")) {
                        p *= 1024;
                    } else if (readIf("M")) {
                        p *= 1024 * 1024;
                    } else if (readIf("G")) {
                        p *= 1024 * 1024 * 1024;
                    }
                    if (p > Long.MAX_VALUE) {
                        p = Long.MAX_VALUE;
                    }
                    original += "(" + p;
                    // Oracle syntax
                    readIf("CHAR");
                    if (dataType.supportsScale) {
                        if (readIf(",")) {
                            scale = readInt();
                            original += ", " + scale;
                        } else {
                            // special case: TIMESTAMP(5) actually means TIMESTAMP(23, 5)
                            if (dataType.type == Value.TIMESTAMP) {
                                scale = MathUtils.convertLongToInt(p);
                                p = precision;
                            } else {
                                scale = 0;
                            }
                        }
                    }
                    precision = p;
                    displaySize = MathUtils.convertLongToInt(precision);
                    original += ")";
                }
                read(")");
            }
        } else if (readIf("(")) {
            // Support for MySQL: INT(11), MEDIUMINT(8) and so on.
            // Just ignore the precision.
            readPositiveInt();
            read(")");
        }
        if (dataType.type == Value.TIME || dataType.type == Value.TIMESTAMP) {
            if (readIf("WITH")) {
                read("TIME");
                read("ZONE");
            } else if (readIf("WITHOUT")) {
                read("TIME");
                read("ZONE");
            }
        }
        if (readIf("FOR")) {
            read("BIT");
            read("DATA");
            if (dataType.type == Value.STRING) {
                dataType = DataType.getTypeByName("BINARY");
            }
        }
        if (readIf("BINARY")) {
            if (dataType.type == Value.STRING) {
                dataType = DataType.getTypeByName("VARCHAR");
            }
        }
        // MySQL compatibility
        readIf("UNSIGNED");
        int type = dataType.type;
        // PostgreSQL 15 allows negative NUMERIC scale and scale > precision;
        // ValueDecimal/Column handle rounding and precision checks by declared precision.
        Column column = new Column(columnName, type, precision, scale, displaySize);
        if (templateColumn != null) {
            column.setNullable(templateColumn.isNullable());
            column.setDefaultExpression(session, templateColumn.getDefaultExpression());
            int selectivity = templateColumn.getSelectivity();
            if (selectivity != Constants.SELECTIVITY_DEFAULT) {
                column.setSelectivity(selectivity);
            }
            SingleColumnResolver resolver = new SingleColumnResolver(column);
            column.copyCheckConstraints(session, templateColumn, columnName, resolver);
        }
        column.setComment(comment);
        column.setOriginalSQL(original);
        return column;
    }

    protected StatementBase parseCreate() {
        boolean orReplace = false;
        if (readIf("OR")) {
            read("REPLACE");
            orReplace = true;
        }
        boolean force = readIf("FORCE");
        if (readIf("VIEW")) {
            return parseCreateView(force, orReplace);
        } else if (readIf("ALIAS")) {
            return parseCreateFunctionAlias(force);
        } else if (readIf("SEQUENCE")) {
            return parseCreateSequence();
        } else if (readIf("USER")) {
            return parseCreateUser();
        } else if (readIf("TRIGGER")) {
            return parseCreateTrigger(force);
        } else if (readIf("ROLE")) {
            return parseCreateRole();
        } else if (readIf("SCHEMA")) {
            return parseCreateSchema();
        } else if (readIf("CONSTANT")) {
            return parseCreateConstant();
        } else if (readIf("DOMAIN")) {
            return parseCreateUserDataType();
        } else if (readIf("TYPE")) {
            return parseCreateUserDataType();
        } else if (readIf("DATATYPE")) {
            return parseCreateUserDataType();
        } else if (readIf("AGGREGATE")) {
            return parseCreateAggregate(force);
        } else if (readIf("DATABASE")) {
            return parseCreateDatabase();
        } else if (readIf("CATALOG")) {
            return parseCreateCatalog();
        } else if (readIf("SERVICE")) {
            return parseCreateService();
        } else if (readIf("WORKFLOW")) {
            CreateService service = parseCreateService();
            service.setWorkflow(true);
            return service;
        } else if (readIf("PLUGIN")) {
            return parseCreatePlugin();
        }
        // table or index
        boolean memory = false, cached = false;
        if (readIf("MEMORY")) {
            memory = true;
        } else if (readIf("CACHED")) {
            cached = true;
        }

        if (readIf("LOCAL")) {
            read("TEMPORARY");
            read("TABLE");
            return parseCreateTable(true, false, cached, !memory);
        } else if (readIf("GLOBAL")) {
            read("TEMPORARY");
            read("TABLE");
            return parseCreateTable(true, true, cached, !memory);
        } else if (readIf("TEMP") || readIf("TEMPORARY")) {
            read("TABLE");
            return parseCreateTable(true, true, cached, !memory);
        } else if (readIf("TABLE")) {
            if (!cached && !memory) {
                cached = database.getDefaultTableType() == Table.TYPE_CACHED;
            }
            return parseCreateTable(false, false, cached, !memory);
        } else {
            boolean hash = false, primaryKey = false, unique = false;
            Boolean nullsNotDistinct = null;
            String indexName = null;
            Schema oldSchema = null;
            boolean ifNotExists = false;
            if (readIf("PRIMARY")) {
                read("KEY");
                if (readIf("HASH")) {
                    hash = true;
                }
                primaryKey = true;
                if (!isToken("ON")) {
                    ifNotExists = readIfNotExists();
                    indexName = readIdentifierWithSchema(null);
                    oldSchema = getSchema();
                }
            } else {
                if (readIf("UNIQUE")) {
                    unique = true;
                    nullsNotDistinct = parseNullsDistinctOption();
                }
                if (readIf("HASH")) {
                    hash = true;
                }
                if (readIf("INDEX")) {
                    if (!isToken("ON")) {
                        ifNotExists = readIfNotExists();
                        indexName = readIdentifierWithSchema(null);
                        oldSchema = getSchema();
                    }
                } else {
                    throw getSyntaxError();
                }
            }
            read("ON");
            String tableName = readIdentifierWithSchema();
            checkSchema(oldSchema);
            CreateIndex command = new CreateIndex(session, getSchema());
            command.setIfNotExists(ifNotExists);
            command.setPrimaryKey(primaryKey);
            command.setTableName(tableName);
            command.setUnique(unique);
            command.setIndexName(indexName);
            command.setComment(readCommentIf());
            boolean usingBeforeColumns = false;
            if (readIf("USING")) {
                usingBeforeColumns = true;
                if (hash) {
                    throw getSyntaxError();
                }
                if (readIf("BTREE")) {
                    // default
                } else if (readIf("HASH")) {
                    hash = true;
                } else {
                    throw getSyntaxError();
                }
            }
            read("(");
            command.setIndexColumns(parseIndexColumnList());

            if (!usingBeforeColumns && readIf("USING")) {
                if (hash) {
                    throw getSyntaxError();
                }
                if (readIf("BTREE")) {
                    // default
                } else if (readIf("HASH")) {
                    hash = true;
                } else {
                    throw getSyntaxError();
                }

            }
            Boolean suffixNulls = parseNullsDistinctOption();
            if (suffixNulls != null) {
                nullsNotDistinct = suffixNulls;
            }
            if (!unique && Boolean.TRUE.equals(nullsNotDistinct)) {
                throw getSyntaxError();
            }
            command.setHash(hash);
            command.setNullsNotDistinct(Boolean.TRUE.equals(nullsNotDistinct));
            return command;
        }
    }

    protected boolean addRoleOrRight(GrantRevoke command) {
        if (readIf("SELECT")) {
            command.addRight(Right.SELECT);
            return true;
        } else if (readIf("DELETE")) {
            command.addRight(Right.DELETE);
            return true;
        } else if (readIf("INSERT")) {
            command.addRight(Right.INSERT);
            return true;
        } else if (readIf("UPDATE")) {
            command.addRight(Right.UPDATE);
            return true;
        } else if (readIf("ALL")) {
            command.addRight(Right.ALL);
            return true;
        } else if (readIf("ALTER")) {
            read("ANY");
            read("SCHEMA");
            command.addRight(Right.ALTER_ANY_SCHEMA);
            command.addTable(null);
            return false;
        } else if (readIf("CONNECT")) {
            // ignore this right
            return true;
        } else if (readIf("RESOURCE")) {
            // ignore this right
            return true;
        } else if (readIf("EXECUTE")) {
            command.addRight(Right.EXECUTE);
            return true;
        } else {
            command.addRoleName(readUniqueIdentifier());
            return false;
        }
    }

    protected GrantRevoke parseGrantRevoke(int operationType) {
        GrantRevoke command = new GrantRevoke(session);
        command.setOperationType(operationType);
        boolean tableClauseExpected = addRoleOrRight(command);
        while (readIf(",")) {
            addRoleOrRight(command);
            if (command.isRightMode() && command.isRoleMode()) {
                throw DbException.get(ErrorCode.ROLES_AND_RIGHT_CANNOT_BE_MIXED);
            }
        }
        if (tableClauseExpected) {
            if (readIf("ON")) {
                if (readIf("SCHEMA")) {
                    Schema schema = database.getSchemaForDdl(session, readAliasIdentifier());
                    command.setSchema(schema);
                } else if (readIf("SERVICE")) {
                    do {
                        Service service = readService();
                        command.addService(service);
                    } while (readIf(","));
                } else {
                    do {
                        Table table = readDdlTableOrView();
                        command.addTable(table);
                    } while (readIf(","));
                }
            }
        }
        if (operationType == SQLStatement.GRANT) {
            read("TO");
        } else {
            read("FROM");
        }
        command.setGranteeName(readUniqueIdentifier());
        if (readIf("WITH")) {
            read("GRANT");
            read("OPTION");
        }
        if (readIf("GRANTED")) {
            read("BY");
            command.setGrantorName(readRoleSpecification());
        }
        if (operationType == SQLStatement.REVOKE) {
            if (!readIf("CASCADE")) {
                readIf("RESTRICT");
            }
        }
        return command;
    }

    protected String readRoleSpecification() {
        if (readIf("CURRENT_USER")) {
            return session.getUser().getName();
        }
        if (readIf("CURRENT_ROLE")) {
            return session.getUser().getName();
        }
        if (readIf("SESSION_USER")) {
            return session.getUser().getName();
        }
        if (readIf("SYSTEM_USER")) {
            return session.getUser().getName();
        }
        return readUniqueIdentifier();
    }

    protected Select parseValues() {
        Select oldSelect = currentSelect;
        Select command = new Select(session);
        currentSelect = command;
        try {
            TableFilter filter = parseValuesTable();
            ArrayList<Expression> list = Utils.newSmallArrayList();
            list.add(new Wildcard(null, null));
            command.setExpressions(list);
            command.addTableFilter(filter, true);
            command.init();
            return command;
        } finally {
            currentSelect = oldSelect;
        }
    }

    // TABLE x 等价于 SELECT * FROM x
    protected Select parseExplicitTable() {
        Select oldSelect = currentSelect;
        Table table = readTableOrView();
        Select command = new Select(session);
        currentSelect = command;
        try {
            ArrayList<Expression> list = Utils.newSmallArrayList();
            list.add(new Wildcard(null, null));
            command.setExpressions(list);
            command.addTableFilter(new TableFilter(session, table, null, rightsChecked, command), true);
            command.init();
            return command;
        } finally {
            currentSelect = oldSelect;
        }
    }

    // WITH后面的查询体可以是SELECT、VALUES或TABLE
    protected Query parseWithQuery() {
        if (readIf("VALUES"))
            return parseValues();
        if (readIf("TABLE"))
            return parseExplicitTable();
        return parseSelect();
    }

    protected TableFilter parseValuesTable() {
        Schema mainSchema = database.getSchema(session, Constants.SCHEMA_MAIN);
        TableFunction tf = (TableFunction) Function.getFunction(database, "TABLE");
        ArrayList<Column> columns = Utils.newSmallArrayList();
        ArrayList<ArrayList<Expression>> rows = Utils.newSmallArrayList();
        do {
            int i = 0;
            ArrayList<Expression> row = Utils.newSmallArrayList();
            boolean multiColumn = readIf("(");
            do {
                Expression expr = readExpression();
                expr = expr.optimize(session);
                int type = expr.getType();
                long prec;
                int scale, displaySize;
                Column column;
                String columnName = "C" + (i + 1);
                if (rows.isEmpty()) {
                    if (type == Value.UNKNOWN) {
                        type = Value.STRING;
                    }
                    DataType dt = DataType.getDataType(type);
                    prec = dt.defaultPrecision;
                    scale = dt.defaultScale;
                    displaySize = dt.defaultDisplaySize;
                    column = new Column(columnName, type, prec, scale, displaySize);
                    columns.add(column);
                }
                prec = expr.getPrecision();
                scale = expr.getScale();
                displaySize = expr.getDisplaySize();
                if (i >= columns.size()) {
                    throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
                }
                Column c = columns.get(i);
                type = Value.getHigherOrder(c.getType(), type);
                prec = Math.max(c.getPrecision(), prec);
                scale = Math.max(c.getScale(), scale);
                displaySize = Math.max(c.getDisplaySize(), displaySize);
                column = new Column(columnName, type, prec, scale, displaySize);
                columns.set(i, column);
                row.add(expr);
                i++;
            } while (multiColumn && readIf(","));
            if (multiColumn) {
                read(")");
            }
            rows.add(row);
        } while (readIf(","));
        int columnCount = columns.size();
        int rowCount = rows.size();
        for (int i = 0; i < rowCount; i++) {
            if (rows.get(i).size() != columnCount) {
                throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH);
            }
        }
        for (int i = 0; i < columnCount; i++) {
            Column c = columns.get(i);
            if (c.getType() == Value.UNKNOWN) {
                c = new Column(c.getName(), Value.STRING, 0, 0, 0);
                columns.set(i, c);
            }
            Expression[] array = new Expression[rowCount];
            for (int j = 0; j < rowCount; j++) {
                array[j] = rows.get(j).get(i);
            }
            ExpressionList list = new ExpressionList(array);
            tf.setParameter(i, list);
        }
        tf.setColumns(columns);
        tf.doneWithParameters();
        Table table = new FunctionTable(mainSchema, session, tf);
        TableFilter filter = new TableFilter(session, table, null, rightsChecked, currentSelect);
        return filter;
    }

    protected Call parseCall() {
        Call command = new Call(session);
        currentStatement = command;
        command.setExpression(readExpression());
        return command;
    }

    protected CreateRole parseCreateRole() {
        CreateRole command = new CreateRole(session);
        command.setIfNotExists(readIfNotExists());
        command.setRoleName(readUniqueIdentifier());
        return command;
    }

    protected StatementBase parseCreateCatalog() {
        return parseCreateDatabase();
    }

    protected StatementBase parseCreateDatabase() {
        boolean ifNotExists = readIfNotExists();
        String dbName = readUniqueIdentifier();
        RunMode runMode = parseRunMode();
        CaseInsensitiveMap<String> parameters = parseParameters();
        return new CreateDatabase(session, dbName, ifNotExists, runMode, parameters);
    }

    protected StatementBase parseCreatePlugin() {
        CreatePlugin command = new CreatePlugin(session);
        boolean ifNotExists = readIfNotExists();
        command.setIfNotExists(ifNotExists);
        String name = readUniqueIdentifier();
        command.setPluginName(name);
        read("IMPLEMENT");
        read("BY");
        String implementBy = readString();
        command.setImplementBy(implementBy);
        if (readIf("CLASS")) {
            read("PATH");
            String classPath = readExpression().getValue(session).getString();
            command.setClassPath(classPath);
        }
        CaseInsensitiveMap<String> parameters = parseParameters();
        command.setParameters(parameters);
        return command;
    }

    protected CreateService parseCreateService() {
        boolean ifNotExists = readIfNotExists();
        String serviceName = readIdentifierWithSchema();
        if (equalsToken("SESSION", schemaName)) {
            // support weird syntax: declare global temporary table session.xy
            // (...) not logged
            schemaName = session.getCurrentSchemaName();
        }
        Schema schema = getSchema();
        CreateService command = new CreateService(session, schema);
        command.setIfNotExists(ifNotExists);
        command.setServiceName(serviceName);
        command.setComment(readCommentIf());
        if (readIf("(")) {
            do {
                CreateTable serviceMethod = parseCreateServiceMethod(schema);
                command.addServiceMethod(serviceMethod);
            } while (readIfMore());
        }
        CaseInsensitiveMap<String> parameters = parseParameters();
        if (readIf("LANGUAGE")) {
            String language = readExpression().getValue(session).getString();
            command.setLanguage(language);
        }
        if (readIf("PACKAGE")) {
            String packageName = readExpression().getValue(session).getString();
            command.setPackageName(packageName);
        }
        if (readIf("IMPLEMENT")) {
            readIf("BY");
            String implementBy = readString();
            command.setImplementBy(implementBy);
        }
        if (readIf("GENERATE")) {
            read("CODE");
            String codePath = readExpression().getValue(session).getString();
            command.setGenCode(true);
            command.setCodePath(codePath);
            if (readIf("GENERATOR")) {
                readIf("NAME");
                command.setCodeGenerator(readStringOrIdentifier());
            }
        }
        if (readIf("CODE")) {
            read("PATH");
            String codePath = readExpression().getValue(session).getString();
            command.setCodePath(codePath);
        }
        if (parameters == null)
            parameters = parseParameters();
        command.setServiceParameters(parameters);
        return command;
    }

    protected CreateTable parseCreateServiceMethod(Schema schema) {
        boolean ifNotExists = readIfNotExists();
        String tableName = readColumnIdentifier();
        CreateTable command = new CreateTable(session, schema);
        command.setIfNotExists(ifNotExists);
        command.setTableName(tableName);
        command.setComment(readCommentIf());
        if (readIf("(")) {
            if (!readIf(")")) {
                parseTableDefinition(schema, command, tableName);
            }
        }
        if (readIf("HIDDEN")) {
            command.setHidden(true);
        }
        Column column = parseColumnForTable("R", true);
        command.addColumn(column);
        if (command.getComment() == null && column.getComment() != null) {
            command.setComment(column.getComment());
            column.setComment(null);
        }
        return command;
    }

    protected RunMode parseRunMode() {
        if (readIf("RUN")) {
            read("MODE");
            if (readIf("CLIENT_SERVER"))
                return RunMode.CLIENT_SERVER;
            else if (readIf("REPLICATION"))
                return RunMode.REPLICATION;
            else if (readIf("EMBEDDED"))
                return RunMode.EMBEDDED;
            else {
                read("SHARDING");
                return RunMode.SHARDING;
            }
        }
        return null;
    }

    protected CreateSchema parseCreateSchema() {
        CreateSchema command = new CreateSchema(session);
        command.setIfNotExists(readIfNotExists());
        command.setSchemaName(readUniqueIdentifier());
        if (readIf("AUTHORIZATION")) {
            command.setAuthorization(readUniqueIdentifier());
        } else {
            command.setAuthorization(session.getUser().getName());
        }
        return command;
    }

    protected void parseConfigParameters(Config config) {
        if (readIf("(")) {
            if (readIf(")"))
                return;
            // 参数名都是大小写不敏感的
            CaseInsensitiveMap<String> parameters = new CaseInsensitiveMap<>();
            String k, v;
            do {
                k = readUniqueIdentifier();
                if (k.equalsIgnoreCase("log")) {
                    read(":");
                    config.setLogParameters(parseParameters());
                } else if (k.equalsIgnoreCase("scheduler")) {
                    read(":");
                    config.setSchedulerParameters(parseParameters());
                } else if (k.equalsIgnoreCase("storage_engine")) {
                    read(":");
                    config.addStorageEngine(parseParameters());
                } else if (k.equalsIgnoreCase("transaction_engine")) {
                    read(":");
                    config.addTransactionEngine(parseParameters());
                } else if (k.equalsIgnoreCase("sql_engine")) {
                    read(":");
                    config.addSqlEngine(parseParameters());
                } else if (k.equalsIgnoreCase("protocol_server_engine")) {
                    read(":");
                    config.addProtocolServerEngine(parseParameters());
                } else {
                    if (readIf("=") || readIf(":"))
                        v = readString();
                    else
                        v = "1";
                    parameters.put(k, v);
                }
            } while (readIf(","));
            read(")");
            config.setParameters(parameters);
        }
    }

    protected CaseInsensitiveMap<String> parseParameters() {
        if (readIf("PARAMETERS")) {
            read("(");
            return parseParameters0();
        } else if (readIf("(")) {
            return parseParameters0();
        }
        return null;
    }

    protected CaseInsensitiveMap<String> parseParameters0() {
        if (readIf(")"))
            return null;
        // 参数名都是大小写不敏感的
        CaseInsensitiveMap<String> parameters = new CaseInsensitiveMap<>();
        String k, v;
        do {
            if (readIf(")"))
                return parameters;
            k = readUniqueIdentifier();
            if (readIf("=") || readIf(":"))
                v = readString();
            else
                v = "1";
            parameters.put(k, v);
        } while (readIf(","));
        read(")");
        return parameters;
    }

    protected CreateSequence parseCreateSequence() {
        boolean ifNotExists = readIfNotExists();
        String sequenceName = readIdentifierWithSchema();
        CreateSequence command = new CreateSequence(session, getSchema());
        command.setIfNotExists(ifNotExists);
        command.setSequenceName(sequenceName);
        while (true) {
            if (readIf("AS")) {
                // PostgreSQL sequence data type; bounds are applied unless explicitly given.
                if (readIf("BIGINT") || readIf("INT8")) {
                    command.setDataType(CreateSequence.TYPE_BIGINT);
                } else if (readIf("INTEGER") || readIf("INT") || readIf("INT4")) {
                    command.setDataType(CreateSequence.TYPE_INTEGER);
                } else if (readIf("SMALLINT") || readIf("INT2")) {
                    command.setDataType(CreateSequence.TYPE_SMALLINT);
                } else {
                    throw getSyntaxError();
                }
            } else if (readIf("START")) {
                readIf("WITH");
                command.setStartWith(readExpression());
            } else if (readIf("INCREMENT")) {
                readIf("BY");
                command.setIncrement(readExpression());
            } else if (readIf("MINVALUE")) {
                command.setMinValue(readExpression());
            } else if (readIf("NOMINVALUE")) {
                command.setMinValue(null);
            } else if (readIf("MAXVALUE")) {
                command.setMaxValue(readExpression());
            } else if (readIf("NOMAXVALUE")) {
                command.setMaxValue(null);
            } else if (readIf("CYCLE")) {
                command.setCycle(true);
            } else if (readIf("NOCYCLE")) {
                command.setCycle(false);
            } else if (readIf("NO")) {
                if (readIf("MINVALUE")) {
                    command.setMinValue(null);
                } else if (readIf("MAXVALUE")) {
                    command.setMaxValue(null);
                } else if (readIf("CYCLE")) {
                    command.setCycle(false);
                } else if (readIf("CACHE")) {
                    command.setCacheSize(ValueExpression.get(ValueLong.get(1)));
                }
            } else if (readIf("CACHE")) {
                command.setCacheSize(readExpression());
            } else if (readIf("NOCACHE")) {
                command.setCacheSize(ValueExpression.get(ValueLong.get(1)));
            } else if (readIf("BELONGS_TO_TABLE")) {
                command.setBelongsToTable(true);
            } else if (readIf("NOT_TRANSACTIONAL")) {
                command.setTransactional(false);
            } else if (readIf("TRANSACTIONAL")) {
                command.setTransactional(true);
            } else {
                break;
            }
        }
        return command;
    }

    protected boolean readIfNotExists() {
        if (readIf("IF")) {
            read("NOT");
            read("EXISTS");
            return true;
        }
        return false;
    }

    protected CreateConstant parseCreateConstant() {
        boolean ifNotExists = readIfNotExists();
        String constantName = readIdentifierWithSchema();
        Schema schema = getSchema();
        if (isKeyword(constantName)) {
            throw DbException.get(ErrorCode.CONSTANT_ALREADY_EXISTS_1, constantName);
        }
        read("VALUE");
        Expression expr = readExpression();
        CreateConstant command = new CreateConstant(session, schema);
        command.setConstantName(constantName);
        command.setExpression(expr);
        command.setIfNotExists(ifNotExists);
        return command;
    }

    protected CreateAggregate parseCreateAggregate(boolean force) {
        boolean ifNotExists = readIfNotExists();
        String name = readIdentifierWithSchema();
        CreateAggregate command = new CreateAggregate(session, getSchema());
        command.setForce(force);
        if (isKeyword(name) || Function.getFunction(database, name) != null
                || getAggregateType(name) >= 0) {
            throw DbException.get(ErrorCode.FUNCTION_ALIAS_ALREADY_EXISTS_1, name);
        }
        command.setName(name);
        command.setIfNotExists(ifNotExists);
        read("FOR");
        command.setJavaClassName(readUniqueIdentifier());
        return command;
    }

    protected CreateUserDataType parseCreateUserDataType() {
        boolean ifNotExists = readIfNotExists();
        String name = readIdentifierWithSchema();
        CreateUserDataType command = new CreateUserDataType(session, getSchema());
        command.setTypeName(name);
        read("AS");
        Column col = parseColumnForTable("VALUE", true);
        if (readIf("CHECK")) {
            Expression expr = readExpression();
            SingleColumnResolver resolver = new SingleColumnResolver(col);
            col.addCheckConstraint(session, expr, resolver);
        }
        col.rename(null);
        command.setColumn(col);
        command.setIfNotExists(ifNotExists);
        return command;
    }

    protected CreateTrigger parseCreateTrigger(boolean force) {
        boolean ifNotExists = readIfNotExists();
        String triggerName = readIdentifierWithSchema(null);
        Schema schema = getSchema();
        boolean insteadOf, isBefore;
        if (readIf("INSTEAD")) {
            read("OF");
            isBefore = true;
            insteadOf = true;
        } else if (readIf("BEFORE")) {
            insteadOf = false;
            isBefore = true;
        } else {
            read("AFTER");
            insteadOf = false;
            isBefore = false;
        }
        int typeMask = 0;
        boolean onRollback = false;
        do {
            if (readIf("INSERT")) {
                typeMask |= Trigger.INSERT;
            } else if (readIf("UPDATE")) {
                typeMask |= Trigger.UPDATE;
            } else if (readIf("DELETE")) {
                typeMask |= Trigger.DELETE;
            } else if (readIf("SELECT")) {
                typeMask |= Trigger.SELECT;
            } else if (readIf("ROLLBACK")) {
                onRollback = true;
            } else {
                throw getSyntaxError();
            }
        } while (readIf(","));
        read("ON");
        String tableName = readIdentifierWithSchema();
        checkSchema(schema);
        CreateTrigger command = new CreateTrigger(session, getSchema());
        command.setForce(force);
        command.setTriggerName(triggerName);
        command.setIfNotExists(ifNotExists);
        command.setInsteadOf(insteadOf);
        command.setBefore(isBefore);
        command.setOnRollback(onRollback);
        command.setTypeMask(typeMask);
        command.setTableName(tableName);
        if (readIf("FOR")) {
            read("EACH");
            read("ROW");
            command.setRowBased(true);
        } else {
            command.setRowBased(false);
        }
        if (readIf("QUEUE")) {
            command.setQueueSize(readPositiveInt());
        }
        command.setNoWait(readIf("NOWAIT"));
        if (readIf("AS")) {
            command.setTriggerSource(readString());
        } else {
            read("CALL");
            command.setTriggerClassName(readUniqueIdentifier());
        }
        return command;
    }

    protected void parseUserSaltAndHash(UserStatement command) {
        command.setSalt(readExpression());
        read("HASH");
        command.setHash(readExpression());
        while (true) {
            if (readIf("SALT_MONGO")) {
                command.setSaltMongo(readExpression());
                read("HASH_MONGO");
                command.setHashMongo(readExpression());
            } else if (readIf("SALT_MYSQL")) {
                command.setSaltMySQL(readExpression());
                read("HASH_MYSQL");
                command.setHashMySQL(readExpression());
            } else if (readIf("SALT_POSTGRESQL")) {
                command.setSaltPostgreSQL(readExpression());
                read("HASH_POSTGRESQL");
                command.setHashPostgreSQL(readExpression());
            } else {
                break;
            }
        }
    }

    protected CreateUser parseCreateUser() {
        CreateUser command = new CreateUser(session);
        command.setIfNotExists(readIfNotExists());
        command.setUserName(readUniqueIdentifier());
        command.setComment(readCommentIf());
        if (readIf("PASSWORD")) {
            command.setPassword(readExpression());
        } else if (readIf("SALT")) {
            parseUserSaltAndHash(command);
        } else if (readIf("IDENTIFIED")) {
            read("BY");
            // uppercase if not quoted
            command.setPassword(ValueExpression.get(ValueString.get(readColumnIdentifier())));
        } else {
            throw getSyntaxError();
        }
        if (readIf("ADMIN")) {
            command.setAdmin(true);
        }
        return command;
    }

    protected CreateFunctionAlias parseCreateFunctionAlias(boolean force) {
        boolean ifNotExists = readIfNotExists();
        String aliasName = readIdentifierWithSchema();
        if (isKeyword(aliasName) || Function.getFunction(database, aliasName) != null
                || getAggregateType(aliasName) >= 0) {
            throw DbException.get(ErrorCode.FUNCTION_ALIAS_ALREADY_EXISTS_1, aliasName);
        }
        CreateFunctionAlias command = new CreateFunctionAlias(session, getSchema());
        command.setForce(force);
        command.setAliasName(aliasName);
        command.setIfNotExists(ifNotExists);
        command.setDeterministic(readIf("DETERMINISTIC"));
        if (readIf("AS")) {
            command.setSource(readString());
        } else {
            read("FOR");
            command.setJavaClassMethod(readStringOrIdentifier());
        }
        return command;
    }

    protected Query parseWith() {
        boolean recursive = readIf("RECURSIVE");
        do { // 支持多个逗号分隔的CTE
            String tempViewName = readIdentifierWithSchema();
            Schema schema = getSchema();
            ArrayList<Column> columns = Utils.newSmallArrayList();
            String[] cols = null;
            if (readIf("(")) { // 列名列表是可选的，非递归CTE可以省略
                cols = parseColumnList(); // 括号由parseColumnList一起处理掉
                for (String c : cols) {
                    columns.add(new Column(c, Value.STRING));
                }
            }
            Table old = session.findLocalTempTable(tempViewName);
            if (old != null) {
                if (!(old instanceof TableView)) {
                    throw DbException.get(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1, tempViewName);
                }
                TableView tv = (TableView) old;
                if (!tv.isTableExpression()) {
                    throw DbException.get(ErrorCode.TABLE_OR_VIEW_ALREADY_EXISTS_1, tempViewName);
                }
                session.removeLocalTempTable(old);
            }
            Table recursiveTable = null;
            boolean cteRecursive = false;
            String querySQL;
            try {
                if (recursive && cols != null) { // 递归CTE先创建一个空临时表，AS里的查询可以引用它自己
                    CreateTableData data = new CreateTableData();
                    data.id = database.allocateObjectId();
                    data.columns = columns;
                    data.tableName = tempViewName;
                    data.temporary = true;
                    data.persistData = true;
                    data.persistIndexes = false;
                    data.create = true;
                    data.session = session;
                    recursiveTable = schema.createTable(data);
                    session.addLocalTempTable(recursiveTable);
                }
                read("AS");
                read("(");
                Query withQuery = parseWithQuery();
                read(")");
                withQuery.prepare();
                if (recursiveTable != null) {
                    cteRecursive = withQuery.getTables().contains(recursiveTable);
                }
                querySQL = StringUtils.cache(withQuery.getPlanSQL());
            } finally {
                if (recursiveTable != null) {
                    session.removeLocalTempTable(recursiveTable);
                }
            }
            int id = database.allocateObjectId();
            TableView view = new TableView(schema, id, tempViewName, querySQL, null, cols, session,
                    cteRecursive);
            view.setTableExpression(true);
            view.setTemporary(true);
            session.addLocalTempTable(view);
            view.setOnCommitDrop(true);
        } while (readIf(","));
        Query q = parseWithQuery();
        q.setPrepareAlways(true);
        return q;
    }

    protected CreateView parseCreateView(boolean force, boolean orReplace) {
        boolean ifNotExists = readIfNotExists();
        String viewName = readIdentifierWithSchema();
        CreateView command = new CreateView(session, getSchema());
        this.createView = command;
        command.setViewName(viewName);
        command.setIfNotExists(ifNotExists);
        command.setComment(readCommentIf());
        command.setOrReplace(orReplace);
        command.setForce(force);
        if (readIf("(")) {
            String[] cols = parseColumnList();
            command.setColumnNames(cols);
        }
        String select = StringUtils.cache(sqlCommand.substring(parseIndex));
        read("AS");
        try {
            Query query = parseSelect();
            query.prepare();
            command.setSelect(query);
        } catch (DbException e) {
            if (force) {
                command.setSelectSQL(select);
                while (currentTokenType != END) {
                    read();
                }
            } else {
                throw e;
            }
        }
        return command;
    }

    protected TransactionStatement parseCheckpoint() {
        boolean sync = false;
        int mode = TransactionStatement.CHECKPOINT_MODE_DEFAULT;
        boolean flushUnlogged = false;
        if (readIf("SYNC")) {
            // 兼容原来的CHECKPOINT_SYNC命令
            sync = true;
        } else if (readIf("FLUSH_UNLOGGED")) {
            flushUnlogged = true;
        } else if (readIf("(")) {
            if (readIf(")")) {
                throw getSyntaxError();
            }
            boolean modeSpecified = false;
            boolean flushSpecified = false;
            do {
                if (readIf("MODE")) {
                    if (modeSpecified) {
                        throw DbException.getUnsupportedException(
                                "duplicate CHECKPOINT option: MODE");
                    }
                    if (readIf("FAST")) {
                        mode = TransactionStatement.CHECKPOINT_MODE_FAST;
                    } else if (readIf("SPREAD")) {
                        mode = TransactionStatement.CHECKPOINT_MODE_SPREAD;
                    } else {
                        throw getSyntaxError();
                    }
                    modeSpecified = true;
                } else if (readIf("FLUSH_UNLOGGED")) {
                    if (flushSpecified) {
                        throw DbException.getUnsupportedException(
                                "duplicate CHECKPOINT option: FLUSH_UNLOGGED");
                    }
                    flushUnlogged = true;
                    flushSpecified = true;
                } else {
                    throw getSyntaxError();
                }
            } while (readIf(","));
            read(")");
        }
        TransactionStatement command = new TransactionStatement(session, SQLStatement.CHECKPOINT);
        command.setCheckpointSync(sync);
        command.setCheckpointMode(mode);
        command.setFlushUnlogged(flushUnlogged);
        return command;
    }

    protected StatementBase parseAlter() {
        if (readIf("TABLE")) {
            return parseAlterTable();
        } else if (readIf("USER")) {
            return parseAlterUser();
        } else if (readIf("ROLE")) {
            return parseAlterRole();
        } else if (readIf("INDEX")) {
            return parseAlterIndex();
        } else if (readIf("SCHEMA")) {
            return parseAlterSchema();
        } else if (readIf("SEQUENCE")) {
            return parseAlterSequence();
        } else if (readIf("VIEW")) {
            return parseAlterView();
        } else if (readIf("DATABASE")) {
            return parseAlterDatabase();
        } else if (readIf("CATALOG")) {
            return parseAlterCatalog();
        }
        throw getSyntaxError();
    }

    protected void checkSchema(Schema old) {
        if (old != null && getSchema() != old) {
            throw DbException.get(ErrorCode.SCHEMA_NAME_MUST_MATCH);
        }
    }

    protected StatementBase parseAlterCatalog() {
        return parseAlterDatabase();
    }

    protected StatementBase parseAlterDatabase() {
        String dbName = readUniqueIdentifier();
        Database db = LealoneDatabase.getInstance().getDatabase(dbName);
        RunMode runMode = parseRunMode();
        CaseInsensitiveMap<String> parameters = parseParameters();
        return new AlterDatabase(session, db, runMode, parameters);
    }

    protected AlterIndexRename parseAlterIndex() {
        String indexName = readIdentifierWithSchema();
        Schema old = getSchema();
        AlterIndexRename command = new AlterIndexRename(session, old);
        command.setOldIndex(old.findIndexForDdl(session, indexName));
        read("RENAME");
        read("TO");
        String newName = readIdentifierWithSchema(old.getName());
        checkSchema(old);
        command.setNewName(newName);
        return command;
    }

    protected AlterView parseAlterView() {
        String viewName = readIdentifierWithSchema();
        AlterView command = new AlterView(session, getSchema());
        Table tableView = getSchema().findTableOrViewForDdl(session, viewName);
        if (!(tableView instanceof TableView)) {
            throw DbException.get(ErrorCode.VIEW_NOT_FOUND_1, viewName);
        }
        TableView view = (TableView) tableView;
        command.setView(view);
        read("RECOMPILE");
        return command;
    }

    protected StatementBase parseAlterSchema() {
        String schemaName = readIdentifierWithSchema();
        return parseAlterSchemaRename(schemaName);
    }

    protected AlterSchemaRename parseAlterSchemaRename(String schemaName) {
        Schema old = getSchema();
        AlterSchemaRename command = new AlterSchemaRename(session);
        command.setOldSchema(getSchema(schemaName));
        read("RENAME");
        read("TO");
        String newName = readIdentifierWithSchema(old.getName());
        checkSchema(old);
        command.setNewName(newName);
        return command;
    }

    protected AlterSequence parseAlterSequence() {
        String sequenceName = readIdentifierWithSchema();
        Sequence sequence = getSchema().getSequenceForDdl(session, sequenceName);
        AlterSequence command = new AlterSequence(session, sequence.getSchema());
        command.setSequence(sequence);
        while (true) {
            if (readIf("RESTART")) {
                read("WITH");
                command.setStartWith(readExpression());
            } else if (readIf("INCREMENT")) {
                read("BY");
                command.setIncrement(readExpression());
            } else if (readIf("MINVALUE")) {
                command.setMinValue(readExpression());
            } else if (readIf("NOMINVALUE")) {
                command.setMinValue(null);
            } else if (readIf("MAXVALUE")) {
                command.setMaxValue(readExpression());
            } else if (readIf("NOMAXVALUE")) {
                command.setMaxValue(null);
            } else if (readIf("CYCLE")) {
                command.setCycle(true);
            } else if (readIf("NOCYCLE")) {
                command.setCycle(false);
            } else if (readIf("NO")) {
                if (readIf("MINVALUE")) {
                    command.setMinValue(null);
                } else if (readIf("MAXVALUE")) {
                    command.setMaxValue(null);
                } else if (readIf("CYCLE")) {
                    command.setCycle(false);
                } else if (readIf("CACHE")) {
                    command.setCacheSize(ValueExpression.get(ValueLong.get(1)));
                }
            } else if (readIf("CACHE")) {
                command.setCacheSize(readExpression());
            } else if (readIf("NOCACHE")) {
                command.setCacheSize(ValueExpression.get(ValueLong.get(1)));
            } else if (readIf("NOT_TRANSACTIONAL")) {
                command.setTransactional(false);
            } else if (readIf("TRANSACTIONAL")) {
                command.setTransactional(true);
            } else {
                break;
            }
        }
        return command;
    }

    protected AlterUser parseAlterUser() {
        String userName = readUniqueIdentifier();
        if (readIf("SET")) {
            AlterUser command = new AlterUser(session);
            command.setType(SQLStatement.ALTER_USER_SET_PASSWORD);
            command.setUserName(userName);
            if (readIf("PASSWORD")) {
                command.setPassword(readExpression());
            } else if (readIf("SALT")) {
                parseUserSaltAndHash(command);
            } else {
                throw getSyntaxError();
            }
            return command;
        } else if (readIf("RENAME")) {
            read("TO");
            AlterUser command = new AlterUser(session);
            command.setType(SQLStatement.ALTER_USER_RENAME);
            command.setUserName(userName);
            String newName = readUniqueIdentifier();
            command.setNewName(newName);
            return command;
        } else if (readIf("ADMIN")) {
            AlterUser command = new AlterUser(session);
            command.setType(SQLStatement.ALTER_USER_ADMIN);
            command.setUserName(userName);
            if (readIf("TRUE")) {
                command.setAdmin(true);
            } else if (readIf("FALSE")) {
                command.setAdmin(false);
            } else {
                throw getSyntaxError();
            }
            return command;
        }
        throw getSyntaxError();
    }

    protected AlterRole parseAlterRole() {
        String roleName = readUniqueIdentifier();
        read("RENAME");
        read("TO");
        AlterRole command = new AlterRole(session);
        command.setRoleName(roleName);
        command.setNewName(readUniqueIdentifier());
        return command;
    }

    protected void readIfEqualOrTo() {
        if (!readIf("=")) {
            readIf("TO");
        }
    }

    protected StatementBase parseUse() {
        readIfEqualOrTo();
        SetSession command = new SetSession(session, SessionSetting.SCHEMA);
        command.setString(readAliasIdentifier());
        return command;
    }

    protected StatementBase parseSet() {
        if (readIf("@")) { // session变量
            return parseSetVariable();
        } else if (readIf(DbSetting.LLM.getName())) {
            readIfEqualOrTo();
            CaseInsensitiveMap<String> parameters = parseParameters();
            SetDatabase command = new SetDatabase(session, DbSetting.LLM);
            command.setParameters(parameters);
            return command;
        } else if (readIf("LEALONE")) {
            readIfEqualOrTo();
            LealoneConfig command = new LealoneConfig(session);
            parseConfigParameters(command.getConfig());
            return command;
        } else if (readIf("AUTOCOMMIT")) {
            readIfEqualOrTo();
            boolean value = readBooleanSetting();
            int setting = value ? SQLStatement.SET_AUTOCOMMIT_TRUE : SQLStatement.SET_AUTOCOMMIT_FALSE;
            return new TransactionStatement(session, setting);
        } else if (readIf(SessionSetting.TRANSACTION_ISOLATION_LEVEL.name())) {
            SetSession command = new SetSession(session, SessionSetting.TRANSACTION_ISOLATION_LEVEL);
            readIfEqualOrTo();
            // 支持标识符和数字两种格式
            if (currentTokenType == IDENTIFIER)
                command.setString(readAliasIdentifier());
            else
                command.setExpression(readExpression());
            return command;
        } else if (readIf("PASSWORD")) {
            readIfEqualOrTo();
            AlterUser command = new AlterUser(session);
            command.setType(SQLStatement.ALTER_USER_SET_PASSWORD);
            command.setUser(session.getUser());
            command.setPassword(readExpression());
            return command;
        } else if (readIf("SALT")) {
            readIfEqualOrTo();
            AlterUser command = new AlterUser(session);
            command.setType(SQLStatement.ALTER_USER_SET_PASSWORD);
            command.setUser(session.getUser());
            parseUserSaltAndHash(command);
            return command;
            // 以下是特殊的SetType
        } else if (readIf(SessionSetting.SCHEMA.getName())) {
            readIfEqualOrTo();
            SetSession command = new SetSession(session, SessionSetting.SCHEMA);
            command.setString(readAliasIdentifier());
            return command;
        } else if (readIf(SessionSetting.SCHEMA_SEARCH_PATH.getName())) {
            readIfEqualOrTo();
            SetSession command = new SetSession(session, SessionSetting.SCHEMA_SEARCH_PATH);
            ArrayList<String> list = Utils.newSmallArrayList();
            list.add(readAliasIdentifier());
            while (readIf(",")) {
                list.add(readAliasIdentifier());
            }
            String[] schemaNames = new String[list.size()];
            list.toArray(schemaNames);
            command.setStringArray(schemaNames);
            return command;
        } else if (readIf(DbSetting.ALLOW_LITERALS.getName())) {
            readIfEqualOrTo();
            SetDatabase command = new SetDatabase(session, DbSetting.ALLOW_LITERALS);
            if (readIf("NONE")) {
                command.setInt(Constants.ALLOW_LITERALS_NONE);
            } else if (readIf("ALL")) {
                command.setInt(Constants.ALLOW_LITERALS_ALL);
            } else if (readIf("NUMBERS")) {
                command.setInt(Constants.ALLOW_LITERALS_NUMBERS);
            } else {
                command.setInt(readPositiveInt());
            }
            return command;
        } else if (readIf(DbSetting.COLLATION.getName())) {
            readIfEqualOrTo();
            return parseSetCollation();
        } else if (readIf(DbSetting.BINARY_COLLATION.getName())) {
            readIfEqualOrTo();
            return parseSetBinaryCollation();
        } else if (readIf(DbSetting.LOB_COMPRESSION_ALGORITHM.getName())) {
            readIfEqualOrTo();
            SetDatabase command = new SetDatabase(session, DbSetting.LOB_COMPRESSION_ALGORITHM);
            if (currentTokenType == VALUE) {
                command.setString(readString());
            } else {
                command.setString(readUniqueIdentifier());
            }
            return command;
        } else if (readIf(DbSetting.DATABASE_EVENT_LISTENER.getName())) {
            readIfEqualOrTo();
            SetDatabase command = new SetDatabase(session, DbSetting.DATABASE_EVENT_LISTENER);
            command.setString(readString());
            return command;
        } else if (readIf(DbSetting.DEFAULT_TABLE_TYPE.getName())) {
            readIfEqualOrTo();
            SetDatabase command = new SetDatabase(session, DbSetting.DEFAULT_TABLE_TYPE);
            if (readIf("MEMORY")) {
                command.setInt(Table.TYPE_MEMORY);
            } else if (readIf("CACHED")) {
                command.setInt(Table.TYPE_CACHED);
            } else {
                command.setInt(readPositiveInt());
            }
            return command;
        } else if (readIf(DbSetting.MODE.getName())) {
            readIfEqualOrTo();
            SetDatabase command = new SetDatabase(session, DbSetting.MODE);
            if (currentTokenType == VALUE) {
                command.setString(readString()); // 加单引号
            } else {
                command.setString(readUniqueIdentifier()); // 不加单引号
            }
            return command;
        } else {
            StatementBase other = parseSetOther();
            if (other != null)
                return other;
            if (!identifiersToUpper)
                currentToken = currentToken.toUpperCase();
            // 先看看是否是session级的参数，然后再看是否是database级的
            SetStatement command;
            try {
                command = new SetSession(session, SessionSetting.valueOf(currentToken));
            } catch (Throwable t1) {
                try {
                    command = new SetDatabase(session, DbSetting.valueOf(currentToken));
                } catch (Throwable t2) {
                    throw getSyntaxError();
                }
            }
            read();
            readIfEqualOrTo();
            command.setExpression(readExpression());
            return command;
        }
    }

    protected StatementBase parseSetOther() {
        return null;
    }

    protected StatementBase parseSetVariable() {
        SetSession command = new SetSession(session, SessionSetting.VARIABLE);
        command.setString(readAliasIdentifier());
        readIfEqualOrTo();
        command.setExpression(readExpression());
        return command;
    }

    protected SetDatabase parseSetCollation() {
        SetDatabase command = new SetDatabase(session, DbSetting.COLLATION);
        String name = readAliasIdentifier();
        command.setString(name);
        if (equalsToken(name, CompareMode.OFF)) {
            return command;
        }
        Collator coll = CompareMode.getCollator(name);
        if (coll == null) {
            throw DbException.getInvalidValueException("collation", name);
        }
        if (readIf("STRENGTH")) {
            if (readIf("PRIMARY")) {
                command.setInt(Collator.PRIMARY);
            } else if (readIf("SECONDARY")) {
                command.setInt(Collator.SECONDARY);
            } else if (readIf("TERTIARY")) {
                command.setInt(Collator.TERTIARY);
            } else if (readIf("IDENTICAL")) {
                command.setInt(Collator.IDENTICAL);
            }
        } else {
            command.setInt(coll.getStrength());
        }
        return command;
    }

    protected SetDatabase parseSetBinaryCollation() {
        SetDatabase command = new SetDatabase(session, DbSetting.BINARY_COLLATION);
        String name = readAliasIdentifier();
        command.setString(name);
        if (equalsToken(name, CompareMode.UNSIGNED) || equalsToken(name, CompareMode.SIGNED)) {
            return command;
        }
        throw DbException.getInvalidValueException(DbSetting.BINARY_COLLATION.getName(), name);
    }

    protected RunScript parseRunScript() {
        RunScript command = new RunScript(session);
        read("FROM");
        command.setFileNameExpr(readExpression());
        if (readIf("COMPRESSION")) {
            command.setCompressionAlgorithm(readUniqueIdentifier());
        }
        if (readIf("CIPHER")) {
            command.setCipher(readUniqueIdentifier());
            if (readIf("PASSWORD")) {
                command.setPassword(readExpression());
            }
        }
        if (readIf("CHARSET")) {
            command.setCharset(Charset.forName(readString()));
        }
        return command;
    }

    protected GenScript parseScript() {
        GenScript command = new GenScript(session);
        boolean data = true, passwords = true, settings = true, dropTables = false, simple = false;
        if (readIf("SIMPLE")) {
            simple = true;
        }
        if (readIf("NODATA")) {
            data = false;
        }
        if (readIf("NOPASSWORDS")) {
            passwords = false;
        }
        if (readIf("NOSETTINGS")) {
            settings = false;
        }
        if (readIf("DROP")) {
            dropTables = true;
        }
        if (readIf("BLOCKSIZE")) {
            long blockSize = readLong();
            command.setLobBlockSize(blockSize);
        }
        command.setData(data);
        command.setPasswords(passwords);
        command.setSettings(settings);
        command.setDrop(dropTables);
        command.setSimple(simple);
        if (readIf("TO")) {
            command.setFileNameExpr(readExpression());
            if (readIf("COMPRESSION")) {
                command.setCompressionAlgorithm(readUniqueIdentifier());
            }
            if (readIf("CIPHER")) {
                command.setCipher(readUniqueIdentifier());
                if (readIf("PASSWORD")) {
                    command.setPassword(readExpression());
                }
            }
            if (readIf("CHARSET")) {
                command.setCharset(Charset.forName(readString()));
            }
        }
        if (readIf("SCHEMA")) {
            HashSet<String> schemaNames = new HashSet<>();
            do {
                schemaNames.add(readUniqueIdentifier());
            } while (readIf(","));
            command.setSchemaNames(schemaNames);
        } else if (readIf("TABLE")) {
            ArrayList<Table> tables = Utils.newSmallArrayList();
            do {
                tables.add(readTableOrView());
            } while (readIf(","));
            command.setTables(tables);
        }
        return command;
    }

    protected Table readTableOrView() {
        return readTableOrView(readIdentifierWithSchema(null));
    }
    protected Table readDdlTableOrView() {
        return readDdlTableOrView(readIdentifierWithSchema(null));
    }

    /**
     * DDL parse-time table lookup: destructive/layout DDL must see the latest
     * committed schema plus this transaction's own changes, not an old RR
     * snapshot, otherwise an RR session cannot ALTER/DROP a table that was
     * created after its snapshot was materialized.
     */
    protected Table readDdlTableOrView(String tableName) {
        if (schemaName != null) {
            Schema schema = database.findSchemaForDdl(session, schemaName);
            if (schema == null) {
                if (equalsToken("SESSION", schemaName)) {
                    schema = database.getSchemaForDdl(session, session.getCurrentSchemaName());
                } else {
                    // 显式schema在ForDdl视图中不存在时必须报SCHEMA_NOT_FOUND，
                    // 不能回退到RR快照里的旧schema/旧表。
                    throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
                }
            }
            return schema.getTableOrViewForDdl(session, tableName);
        }
        Schema current = database.findSchemaForDdl(session, session.getCurrentSchemaName());
        if (current == null) {
            current = database.getSchemaForDdl(session, session.getCurrentSchemaName());
        }
        Table table = current == null ? null : current.findTableOrViewForDdl(session, tableName);
        if (table != null) {
            return table;
        }
        String[] schemaNames = session.getSchemaSearchPath();
        if (schemaNames != null) {
            for (String name : schemaNames) {
                Schema s = database.findSchemaForDdl(session, name);
                if (s == null) {
                    continue;
                }
                table = s.findTableOrViewForDdl(session, tableName);
                if (table != null) {
                    return table;
                }
            }
        }
        throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, tableName);
    }


    protected Table readTableOrView(String tableName) {
        if (ddlParsing) {
            return readDdlTableOrView(tableName);
        }
        // same algorithm than readSequence
        if (schemaName != null) {
            return getSchema().getTableOrView(session, tableName);
        }
        Table table = database.getSchema(session, session.getCurrentSchemaName())
                .findTableOrView(session, tableName);
        if (table != null) {
            return table;
        }
        String[] schemaNames = session.getSchemaSearchPath();
        if (schemaNames != null) {
            for (String name : schemaNames) {
                Schema s = database.getSchema(session, name);
                table = s.findTableOrView(session, tableName);
                if (table != null) {
                    return table;
                }
            }
        }
        throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1, tableName);
    }

    protected Service readService() {
        return readService(readIdentifierWithSchema(null));
    }

    protected Service readService(String serviceName) {
        // DDL view: GRANT ON SERVICE must see the latest committed service.
        Schema schema = schemaName != null ? getSchema()
                : getSchemaForLookup(session.getCurrentSchemaName());
        Service service = schema == null ? null
                : schema.findServiceForDdl(session, serviceName);
        if (service != null) {
            return service;
        }
        if (schemaName != null) {
            throw DbException.get(ErrorCode.SERVICE_NOT_FOUND_1, serviceName);
        }
        String[] schemaNames = session.getSchemaSearchPath();
        if (schemaNames != null) {
            for (String name : schemaNames) {
                Schema s = getSchemaForLookup(name);
                service = s == null ? null : s.findServiceForDdl(session, serviceName);
                if (service != null) {
                    return service;
                }
            }
        }
        throw DbException.get(ErrorCode.SERVICE_NOT_FOUND_1, serviceName);
    }

    protected FunctionAlias findFunctionAlias(String schema, String aliasName) {
        Schema s = getSchemaForLookup(schema);
        FunctionAlias functionAlias = s == null ? null
                : (ddlParsing ? s.findFunctionForDdl(session, aliasName)
                        : s.findFunction(session, aliasName));
        if (functionAlias != null) {
            return functionAlias;
        }
        String[] schemaNames = session.getSchemaSearchPath();
        if (schemaNames != null) {
            for (String n : schemaNames) {
                Schema ns = getSchemaForLookup(n);
                if (ns == null) {
                    continue;
                }
                functionAlias = ddlParsing ? ns.findFunctionForDdl(session, aliasName)
                        : ns.findFunction(session, aliasName);
                if (functionAlias != null) {
                    return functionAlias;
                }
            }
        }
        return null;
    }

    protected Sequence findSequence(String schema, String sequenceName) {
        Schema s = getSchemaForLookup(schema);
        Sequence sequence = s == null ? null
                : (ddlParsing ? s.findSequenceForDdl(session, sequenceName)
                        : s.findSequence(session, sequenceName));
        if (sequence != null) {
            return sequence;
        }
        String[] schemaNames = session.getSchemaSearchPath();
        if (schemaNames != null) {
            for (String n : schemaNames) {
                Schema ns = getSchemaForLookup(n);
                if (ns == null) {
                    continue;
                }
                sequence = ddlParsing ? ns.findSequenceForDdl(session, sequenceName)
                        : ns.findSequence(session, sequenceName);
                if (sequence != null) {
                    return sequence;
                }
            }
        }
        return null;
    }

    protected Sequence readSequence() {
        // same algorithm as readTableOrView
        String sequenceName = readIdentifierWithSchema(null);
        if (schemaName != null) {
            return ddlParsing ? getSchema().getSequenceForDdl(session, sequenceName)
                    : getSchema().getSequence(session, sequenceName);
        }
        Sequence sequence = findSequence(session.getCurrentSchemaName(), sequenceName);
        if (sequence != null) {
            return sequence;
        }
        throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, sequenceName);
    }

    protected StatementBase parseAlterTable() {
        readIf("ONLY"); // PostgreSQL ALTER TABLE ONLY compatibility
        Table table = readDdlTableOrView();
        if (readIf("ADD")) {
            StatementBase command = parseAlterTableAddConstraintIf(table.getName(), table.getSchema());
            if (command != null) {
                return command;
            }
            return parseAlterTableAddColumn(table);
        } else if (readIf("SET")) {
            read("REFERENTIAL_INTEGRITY");
            int type = SQLStatement.ALTER_TABLE_SET_REFERENTIAL_INTEGRITY;
            boolean value = readBooleanSetting();
            AlterTableSet command = new AlterTableSet(session, table, type, value);
            if (readIf("CHECK")) {
                command.setCheckExisting(true);
            } else if (readIf("NOCHECK")) {
                command.setCheckExisting(false);
            }
            return command;
        } else if (readIf("RENAME")) {
            if (readIf("COLUMN")) {
                // PostgreSQL syntax
                String columnName = readColumnIdentifier();
                read("TO");
                AlterTableRenameColumn command = new AlterTableRenameColumn(session, table.getSchema());
                command.setTable(table);
                Column column = table.getColumn(columnName);
                command.setColumn(column);
                String newName = readColumnIdentifier();
                command.setNewColumnName(newName);
                return command;
            }
            if (readIf("CONSTRAINT")) {
                String oldName = readIdentifierWithSchema(table.getSchema().getName());
                checkSchema(table.getSchema());
                read("TO");
                String newConstraintName = readIdentifierWithSchema(table.getSchema().getName());
                checkSchema(table.getSchema());
                return new AlterTableRenameConstraint(session, table.getSchema(), table, oldName,
                        newConstraintName);
            }
            read("TO");
            String newName = readIdentifierWithSchema(table.getSchema().getName());
            checkSchema(table.getSchema());
            AlterTableRename command = new AlterTableRename(session, getSchema());
            command.setOldTable(table);
            command.setNewTableName(newName);
            command.setHidden(readIf("HIDDEN"));
            return command;
        } else if (readIf("DROP")) {
            if (readIf("CONSTRAINT")) {
                boolean ifExists = readIfExists(false);
                String constraintName = readIdentifierWithSchema(table.getSchema().getName());
                ifExists = readIfExists(ifExists);
                checkSchema(table.getSchema());
                if (!readIf("CASCADE")) {
                    readIf("RESTRICT");
                }
                AlterTableDropConstraint command = new AlterTableDropConstraint(session, getSchema(),
                        ifExists);
                command.setTable(table);
                command.setConstraintName(constraintName);
                return command;
            } else if (readIf("FOREIGN")) {
                // MySQL compatibility
                read("KEY");
                String constraintName = readIdentifierWithSchema(table.getSchema().getName());
                checkSchema(table.getSchema());
                AlterTableDropConstraint command = new AlterTableDropConstraint(session, getSchema(),
                        false);
                command.setTable(table);
                command.setConstraintName(constraintName);
                return command;
            } else if (readIf("INDEX")) {
                // MySQL compatibility
                String indexName = readIdentifierWithSchema();
                DropIndex command = new DropIndex(session, getSchema());
                command.setIndexName(indexName);
                return command;
            } else if (readIf("PRIMARY")) {
                read("KEY");
                Index idx = table.getPrimaryKey();
                DropIndex command = new DropIndex(session, table.getSchema());
                command.setIndexName(idx.getName());
                return command;
            } else {
                readIf("COLUMN");
                boolean ifExists = readIfExists(false);
                AlterTableAlterColumn command = new AlterTableAlterColumn(session, table.getSchema());
                command.setType(SQLStatement.ALTER_TABLE_DROP_COLUMN);
                String columnName = readColumnIdentifier();
                command.setTable(table);
                if (ifExists && !table.doesColumnExist(columnName)) {
                    return new NoOperation(session);
                }
                command.setOldColumn(table.getColumn(columnName));
                return command;
            }
        } else if (readIf("CHANGE")) {
            // MySQL compatibility
            readIf("COLUMN");
            String columnName = readColumnIdentifier();
            Column column = table.getColumn(columnName);
            String newColumnName = readColumnIdentifier();
            // new column type ignored. RENAME and MODIFY are
            // a single command in MySQL but two different commands in H2.
            parseColumnForTable(newColumnName, column.isNullable());
            AlterTableRenameColumn command = new AlterTableRenameColumn(session, table.getSchema());
            command.setTable(table);
            command.setColumn(column);
            command.setNewColumnName(newColumnName);
            return command;
        } else if (readIf("MODIFY")) {
            // MySQL compatibility
            readIf("COLUMN");
            String columnName = readColumnIdentifier();
            Column column = table.getColumn(columnName);
            return parseAlterTableAlterColumnType(table, columnName, column);
        } else if (readIf("ALTER")) {
            if (isToken("CONSTRAINT")) {
                read("CONSTRAINT");
                String constraintName = readIdentifierWithSchema(table.getSchema().getName());
                checkSchema(table.getSchema());
                boolean enforced;
                if (readIf("ENFORCED")) {
                    enforced = true;
                } else {
                    read("NOT");
                    read("ENFORCED");
                    enforced = false;
                }
                return new AlterTableAlterConstraint(session, table.getSchema(), table,
                        constraintName, enforced);
            }
            readIf("COLUMN");
            String columnName = readColumnIdentifier();
            Column column = table.getColumn(columnName);
            if (readIf("RENAME")) {
                read("TO");
                AlterTableRenameColumn command = new AlterTableRenameColumn(session, table.getSchema());
                command.setTable(table);
                command.setColumn(column);
                String newName = readColumnIdentifier();
                command.setNewColumnName(newName);
                return command;
            } else if (readIf("DROP")) {
                // PostgreSQL compatibility
                if (readIf("DEFAULT")) {
                    AlterTableAlterColumn command = new AlterTableAlterColumn(session,
                            table.getSchema());
                    command.setTable(table);
                    command.setOldColumn(column);
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_DEFAULT);
                    command.setDefaultExpression(null);
                    return command;
                } else if (readIf("EXPRESSION")) {
                    boolean ifExists = readIfExists(false);
                    AlterTableAlterColumn command = new AlterTableAlterColumn(session,
                            table.getSchema());
                    command.setTable(table);
                    command.setOldColumn(column);
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_DROP_EXPRESSION);
                    command.setIfExists(ifExists);
                    return command;
                }
                read("NOT");
                read("NULL");
                AlterTableAlterColumn command = new AlterTableAlterColumn(session, table.getSchema());
                command.setTable(table);
                command.setOldColumn(column);
                command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_NULL);
                return command;
            } else if (readIf("TYPE")) {
                // PostgreSQL compatibility
                return parseAlterTableAlterColumnType(table, columnName, column);
            } else if (readIf("SET")) {
                if (readIf("DATA")) {
                    // Derby compatibility
                    read("TYPE");
                    return parseAlterTableAlterColumnType(table, columnName, column);
                }
                AlterTableAlterColumn command = new AlterTableAlterColumn(session, table.getSchema());
                command.setTable(table);
                command.setOldColumn(column);
                if (readIf("NULL")) {
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_NULL);
                    return command;
                } else if (readIf("NOT")) {
                    read("NULL");
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_NOT_NULL);
                    return command;
                } else if (readIf("DEFAULT")) {
                    Expression defaultExpression = readExpression();
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_DEFAULT);
                    command.setDefaultExpression(defaultExpression);
                    return command;
                } else if (readIf("EXPRESSION")) {
                    read("AS");
                    Expression computedExpression = readExpression();
                    command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_SET_EXPRESSION);
                    command.setComputedExpression(computedExpression);
                    return command;
                }
            } else if (readIf("RESTART")) {
                readIf("WITH");
                Expression start = readExpression();
                AlterSequence command = new AlterSequence(session, table.getSchema());
                command.setColumn(column);
                command.setStartWith(start);
                return command;
            } else if (readIf("SELECTIVITY")) {
                AlterTableAlterColumn command = new AlterTableAlterColumn(session, table.getSchema());
                command.setTable(table);
                command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_SELECTIVITY);
                command.setOldColumn(column);
                command.setSelectivity(readExpression());
                return command;
            } else {
                return parseAlterTableAlterColumnType(table, columnName, column);
            }
        }
        throw getSyntaxError();
    }

    protected AlterTableAlterColumn parseAlterTableAlterColumnType(Table table, String columnName,
            Column column) {
        Column newColumn = parseColumnForTable(columnName, column.isNullable());
        AlterTableAlterColumn command = new AlterTableAlterColumn(session, table.getSchema());
        command.setTable(table);
        command.setType(SQLStatement.ALTER_TABLE_ALTER_COLUMN_CHANGE_TYPE);
        command.setOldColumn(column);
        command.setNewColumn(newColumn);
        return command;
    }

    protected void parseAddColumnConstraint(Schema schema, AlterTableAlterColumn command,
            String tableName, Column column) {
        String constraintName = null;
        boolean constraintNamePending = false;
        boolean hasPrimaryKey = false;
        if (column.isAutoIncrement() && column.isPrimaryKey()) {
            column.setPrimaryKey(false);
            IndexColumn[] cols = { new IndexColumn() };
            cols[0].columnName = column.getName();
            cols[0].column = column;
            AlterTableAddConstraint pk = new AlterTableAddConstraint(session, schema, false);
            pk.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY);
            pk.setTableName(tableName);
            pk.setIndexColumns(cols);
            command.addConstraintCommand(pk);
            hasPrimaryKey = true;
        }
        while (true) {
            if (readIf("CONSTRAINT")) {
                if (constraintNamePending) {
                    throw getSyntaxError();
                }
                constraintName = readColumnIdentifier();
                constraintNamePending = true;
                continue;
            }
            if (readIf("NOT")) {
                read("NULL");
                column.setNullable(false);
                if (constraintNamePending) {
                    column.setNotNullConstraintName(constraintName);
                    constraintName = null;
                    constraintNamePending = false;
                }
                continue;
            }
            if (readIf("NULL")) {
                column.setNullable(true);
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            if (readIf("PRIMARY")) {
                if (hasPrimaryKey) {
                    throw getSyntaxError();
                }
                read("KEY");
                boolean hash = readIf("HASH");
                column.setNullable(false);
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = column.getName();
                cols[0].column = column;
                AlterTableAddConstraint pk = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    pk.setConstraintName(constraintName);
                }
                pk.setPrimaryKeyHash(hash);
                pk.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY);
                pk.setTableName(tableName);
                pk.setIndexColumns(cols);
                command.addConstraintCommand(pk);
                hasPrimaryKey = true;
                if (readIf("AUTO_INCREMENT")) {
                    if (column.isAutoIncrement() || column.isComputed()
                            || column.getSequence() != null
                            || column.getDefaultExpression() != null) {
                        throw getSyntaxError();
                    }
                    parseAutoIncrement(column);
                }
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            if (readIf("UNIQUE")) {
                boolean nullsNotDistinct = Boolean.TRUE.equals(parseNullsDistinctOption());
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = column.getName();
                cols[0].column = column;
                AlterTableAddConstraint unique = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    unique.setConstraintName(constraintName);
                }
                unique.setNullsNotDistinct(nullsNotDistinct);
                unique.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_UNIQUE);
                unique.setIndexColumns(cols);
                unique.setTableName(tableName);
                command.addConstraintCommand(unique);
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            if (readIf("REFERENCES")) {
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = column.getName();
                cols[0].column = column;
                AlterTableAddConstraint ref = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    ref.setConstraintName(constraintName);
                }
                ref.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL);
                ref.setIndexColumns(cols);
                ref.setTableName(tableName);
                parseReferences(ref, schema, tableName);
                command.addConstraintCommand(ref);
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            if (readIf("CHECK")) {
                Expression expr = readExpression();
                boolean enforced = parseCheckEnforced();
                if (constraintNamePending) {
                    AlterTableAddConstraint check = new AlterTableAddConstraint(session, schema,
                            false);
                    check.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK);
                    check.setConstraintName(constraintName);
                    check.setTableName(tableName);
                    check.setCheckExpression(expr);
                    check.setEnforced(enforced);
                    command.addConstraintCommand(check);
                } else {
                    SingleColumnResolver resolver = new SingleColumnResolver(column);
                    column.addCheckConstraint(session, expr, resolver, enforced);
                }
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            break;
        }
        if (constraintNamePending) {
            // support "col type NOT NULL CONSTRAINT name"
            if (!column.isNullable() && column.getNotNullConstraintName() == null) {
                column.setNotNullConstraintName(constraintName);
            } else {
                throw getSyntaxError();
            }
        }
    }

    protected AlterTableAlterColumn parseAlterTableAddColumn(Table table) {
        readIf("COLUMN");
        Schema schema = table.getSchema();
        AlterTableAlterColumn command = new AlterTableAlterColumn(session, schema);
        command.setType(SQLStatement.ALTER_TABLE_ADD_COLUMN);
        command.setTable(table);
        ArrayList<Column> columnsToAdd = Utils.newSmallArrayList();
        if (readIf("(")) {
            command.setIfNotExists(false);
            do {
                String columnName = readColumnIdentifier(table);
                Column column = parseColumnForTable(columnName, true);
                parseAddColumnConstraint(schema, command, table.getName(), column);
                columnsToAdd.add(column);
            } while (readIf(","));
            read(")");
        } else {
            boolean ifNotExists = readIfNotExists();
            command.setIfNotExists(ifNotExists);
            String columnName = readColumnIdentifier(table);
            Column column = parseColumnForTable(columnName, true);
            parseAddColumnConstraint(schema, command, table.getName(), column);
            columnsToAdd.add(column);
            if (readIf("BEFORE")) {
                command.setAddBefore(readColumnIdentifier(table));
            } else if (readIf("AFTER")) {
                command.setAddAfter(readColumnIdentifier());
            }
        }
        command.setNewColumns(columnsToAdd);
        return command;
    }

    protected int parseAction() {
        Integer result = parseCascadeOrRestrict();
        if (result != null) {
            return result;
        }
        if (readIf("NO")) {
            read("ACTION");
            return ConstraintReferential.RESTRICT;
        }
        read("SET");
        if (readIf("NULL")) {
            return ConstraintReferential.SET_NULL;
        }
        read("DEFAULT");
        return ConstraintReferential.SET_DEFAULT;
    }

    protected Integer parseCascadeOrRestrict() {
        if (readIf("CASCADE")) {
            return ConstraintReferential.CASCADE;
        } else if (readIf("RESTRICT")) {
            return ConstraintReferential.RESTRICT;
        } else {
            return null;
        }
    }

    protected DefinitionStatement parseAlterTableAddConstraintIf(String tableName, Schema schema) {
        String constraintName = null, comment = null;
        boolean ifNotExists = false;
        boolean allowIndexDefinition = mode.indexDefinitionInCreateTable;
        if (readIf("CONSTRAINT")) {
            ifNotExists = readIfNotExists();
            constraintName = readIdentifierWithSchema(schema.getName());
            checkSchema(schema);
            comment = readCommentIf();
            allowIndexDefinition = true;
        }
        if (readIf("PRIMARY")) {
            read("KEY");
            AlterTableAddConstraint command = new AlterTableAddConstraint(session, schema, ifNotExists);
            command.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY);
            command.setComment(comment);
            command.setConstraintName(constraintName);
            command.setTableName(tableName);
            if (readIf("HASH")) {
                command.setPrimaryKeyHash(true);
            }
            read("(");
            command.setIndexColumns(parseIndexColumnList());
            if (readIf("INDEX")) {
                String indexName = readIdentifierWithSchema();
                command.setIndexName(indexName);
                command.setIndex(getSchema().findIndexForDdl(session, indexName));
            }
            return command;
        } else if (allowIndexDefinition && (isToken("INDEX") || isToken("KEY"))) {
            // MySQL的古怪语法， 例如:
            // CREATE TABLE IF NOT EXISTS t (f1 int,CONSTRAINT IF NOT EXISTS my_constraint INDEX int)
            // 也是合法的，其中“INDEX int”被当成了字段
            // 而“CONSTRAINT IF NOT EXISTS my_constraint”被忽视了

            // MySQL need to read ahead, as it could be a column name
            int start = lastParseIndex;
            read();
            if (DataType.getTypeByName(currentToken) != null) {
                // known data type
                parseIndex = start; // 重新从"INDEX"或"KEY"开始
                read();
                return null;
            }
            // 如果不指定索引名，例如:
            // CREATE TABLE IF NOT EXISTS t (f1 int,CONSTRAINT IF NOT EXISTS my_constraint INDEX(f1))
            // 当执行CreateIndex.update()时会自动生成一个索引名(以"INDEX_"开头)
            CreateIndex command = new CreateIndex(session, schema);
            command.setComment(comment);
            command.setTableName(tableName);
            if (!readIf("(")) {
                // 指定索引名，例如:
                // CREATE TABLE IF NOT EXISTS t
                // (f1 int,CONSTRAINT IF NOT EXISTS my_constraint INDEX my_index(f1))
                command.setIndexName(readUniqueIdentifier());
                read("(");
            }
            command.setIndexColumns(parseIndexColumnList());
            // MySQL compatibility
            if (readIf("USING")) {
                read("BTREE");
            }
            return command;
        }
        AlterTableAddConstraint command;
        if (readIf("NOT")) {
            read("NULL");
            command = new AlterTableAddConstraint(session, schema, ifNotExists);
            command.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_NOT_NULL);
            if (readIf("(")) {
                command.setNotNullColumnName(readColumnIdentifier());
                read(")");
            } else {
                command.setNotNullColumnName(readColumnIdentifier());
            }
        } else if (readIf("CHECK")) {
            command = new AlterTableAddConstraint(session, schema, ifNotExists);
            command.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK);
            command.setCheckExpression(readExpression());
        } else if (readIf("UNIQUE")) {
            readIf("KEY");
            readIf("INDEX");
            command = new AlterTableAddConstraint(session, schema, ifNotExists);
            command.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_UNIQUE);
            Boolean nullsNotDistinct = parseNullsDistinctOption();
            if (nullsNotDistinct != null) {
                command.setNullsNotDistinct(nullsNotDistinct);
            }
            if (!readIf("(")) {
                constraintName = readUniqueIdentifier();
                read("(");
            }
            command.setIndexColumns(parseIndexColumnList());
            Boolean suffixNulls = parseNullsDistinctOption();
            if (suffixNulls != null) {
                command.setNullsNotDistinct(suffixNulls);
            }
            if (readIf("INDEX")) {
                String indexName = readIdentifierWithSchema();
                command.setIndexName(indexName);
                command.setIndex(schema.findIndexForDdl(session, indexName));
            }
            // MySQL compatibility
            if (readIf("USING")) {
                read("BTREE");
            }
        } else if (readIf("FOREIGN")) {
            command = new AlterTableAddConstraint(session, schema, ifNotExists);
            command.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL);
            read("KEY");
            read("(");
            command.setIndexColumns(parseIndexColumnList());
            if (readIf("INDEX")) {
                String indexName = readIdentifierWithSchema();
                command.setIndexName(indexName);
                command.setIndex(schema.findIndexForDdl(session, indexName));
            }
            read("REFERENCES");
            parseReferences(command, schema, tableName);
        } else {
            if (constraintName != null) {
                throw getSyntaxError();
            }
            return null;
        }
        while (true) {
            if (readIf("NOCHECK")) {
                command.setCheckExisting(false);
            } else if (readIf("CHECK")) {
                command.setCheckExisting(true);
            } else if (readIf("ENFORCED")) {
                command.setEnforced(true);
                command.setCheckExisting(true);
            } else if (readIf("NOT")) {
                read("ENFORCED");
                command.setEnforced(false);
                command.setCheckExisting(false);
            } else {
                break;
            }
        }
        command.setTableName(tableName);
        command.setConstraintName(constraintName);
        command.setComment(comment);
        return command;
    }

    protected void parseReferences(AlterTableAddConstraint command, Schema schema, String tableName) {
        if (readIf("(")) {
            command.setRefTableName(schema, tableName);
            command.setRefIndexColumns(parseIndexColumnList());
        } else {
            String refTableName = readIdentifierWithSchema(schema.getName());
            command.setRefTableName(getSchema(), refTableName);
            if (readIf("(")) {
                command.setRefIndexColumns(parseIndexColumnList());
            }
        }
        if (readIf("INDEX")) {
            String indexName = readIdentifierWithSchema();
            command.setRefIndexName(indexName);
            command.setRefIndex(getSchema().findIndexForDdl(session, indexName));
        }
        while (readIf("ON")) {
            if (readIf("DELETE")) {
                command.setDeleteAction(parseAction());
            } else {
                read("UPDATE");
                command.setUpdateAction(parseAction());
            }
        }
        if (isToken("NOT")) {
            int start = lastParseIndex;
            read();
            boolean deferrable = isToken("DEFERRABLE");
            parseIndex = start;
            read();
            if (deferrable) {
                read("NOT");
                read("DEFERRABLE");
            }
        } else {
            readIf("DEFERRABLE");
        }
    }

    protected boolean parseCheckEnforced() {
        if (readIf("ENFORCED")) {
            return true;
        } else if (readIf("NOT")) {
            read("ENFORCED");
            return false;
        }
        return true;
    }

    protected void parseColumnCheck(Column column) {
        if (readIf("CHECK")) {
            Expression expr = readExpression();
            boolean enforced = parseCheckEnforced();
            SingleColumnResolver resolver = new SingleColumnResolver(column);
            column.addCheckConstraint(session, expr, resolver, enforced);
        }
    }

    protected void parseColumnCheck(Schema schema, CreateTable command, String tableName,
            String constraintName, Column column) {
        if (readIf("CHECK")) {
            Expression expr = readExpression();
            boolean enforced = parseCheckEnforced();
            if (constraintName != null) {
                AlterTableAddConstraint check = new AlterTableAddConstraint(session, schema, false);
                check.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK);
                check.setConstraintName(constraintName);
                check.setTableName(tableName);
                check.setCheckExpression(expr);
                check.setEnforced(enforced);
                command.addConstraintCommand(check);
            } else {
                SingleColumnResolver resolver = new SingleColumnResolver(column);
                column.addCheckConstraint(session, expr, resolver, enforced);
            }
        }
    }

    protected Column parseColumn(Schema schema, CreateTable command, String tableName) {
        String columnName = readColumnIdentifier();
        Column column = parseColumnForTable(columnName, true);
        boolean hasPrimaryKey = false;
        if (column.isAutoIncrement() && column.isPrimaryKey()) {
            column.setPrimaryKey(false);
            IndexColumn[] cols = { new IndexColumn() };
            cols[0].columnName = column.getName();
            cols[0].column = column;
            AlterTableAddConstraint pk = new AlterTableAddConstraint(session, schema, false);
            pk.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY);
            pk.setTableName(tableName);
            pk.setIndexColumns(cols);
            command.addConstraintCommand(pk);
            hasPrimaryKey = true;
        }
        command.addColumn(column);
        String constraintName = null;
        boolean constraintNamePending = false;
        while (true) {
            if (readIf("CONSTRAINT")) {
                if (constraintNamePending) {
                    throw getSyntaxError();
                }
                constraintName = readColumnIdentifier();
                constraintNamePending = true;
                continue;
            }
            boolean consumed = false;
            if (readIf("PRIMARY")) {
                if (hasPrimaryKey) {
                    throw getSyntaxError();
                }
                read("KEY");
                boolean hash = readIf("HASH");
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = column.getName();
                cols[0].column = column;
                AlterTableAddConstraint pk = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    pk.setConstraintName(constraintName);
                }
                pk.setPrimaryKeyHash(hash);
                pk.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_PRIMARY_KEY);
                pk.setTableName(tableName);
                pk.setIndexColumns(cols);
                command.addConstraintCommand(pk);
                hasPrimaryKey = true;
                if (readIf("AUTO_INCREMENT")) {
                    if (column.isAutoIncrement() || column.isComputed()
                            || column.getSequence() != null
                            || column.getDefaultExpression() != null) {
                        throw getSyntaxError();
                    }
                    parseAutoIncrement(column);
                }
                consumed = true;
            } else if (readIf("UNIQUE")) {
                boolean nullsNotDistinct = Boolean.TRUE
                        .equals(parseNullsDistinctOption());
                AlterTableAddConstraint unique = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    unique.setConstraintName(constraintName);
                }
                unique.setNullsNotDistinct(nullsNotDistinct);
                unique.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_UNIQUE);
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = columnName;
                cols[0].column = column;
                unique.setIndexColumns(cols);
                unique.setTableName(tableName);
                command.addConstraintCommand(unique);
                consumed = true;
            } else if (readIf("NOT")) {
                read("NULL");
                column.setNullable(false);
                if (constraintNamePending) {
                    column.setNotNullConstraintName(constraintName);
                }
                consumed = true;
            } else if (readIf("NULL")) {
                column.setNullable(true);
                consumed = true;
            } else if (readIf("CHECK")) {
                Expression expr = readExpression();
                boolean enforced = parseCheckEnforced();
                if (constraintNamePending) {
                    AlterTableAddConstraint check = new AlterTableAddConstraint(session, schema,
                            false);
                    check.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_CHECK);
                    check.setConstraintName(constraintName);
                    check.setTableName(tableName);
                    check.setCheckExpression(expr);
                    check.setEnforced(enforced);
                    command.addConstraintCommand(check);
                } else {
                    SingleColumnResolver resolver = new SingleColumnResolver(column);
                    column.addCheckConstraint(session, expr, resolver, enforced);
                }
                consumed = true;
            } else if (readIf("REFERENCES")) {
                AlterTableAddConstraint ref = new AlterTableAddConstraint(session, schema, false);
                if (constraintNamePending) {
                    ref.setConstraintName(constraintName);
                }
                ref.setType(SQLStatement.ALTER_TABLE_ADD_CONSTRAINT_REFERENTIAL);
                IndexColumn[] cols = { new IndexColumn() };
                cols[0].columnName = columnName;
                cols[0].column = column;
                ref.setIndexColumns(cols);
                ref.setTableName(tableName);
                parseReferences(ref, schema, tableName);
                command.addConstraintCommand(ref);
                consumed = true;
            }
            if (consumed) {
                constraintName = null;
                constraintNamePending = false;
                continue;
            }
            break;
        }
        if (constraintNamePending) {
            // support "col type NOT NULL CONSTRAINT name"
            if (!column.isNullable() && column.getNotNullConstraintName() == null) {
                column.setNotNullConstraintName(constraintName);
            } else {
                throw getSyntaxError();
            }
        }
        return column;
    }

    protected void parseTableDefinition(Schema schema, CreateTable command, String tableName) {
        do {
            DefinitionStatement c = parseAlterTableAddConstraintIf(tableName, schema);
            if (c != null) {
                command.addConstraintCommand(c);
            } else {
                parseColumn(schema, command, tableName);
            }
        } while (readIfMore());
    }

    protected CreateTable parseCreateTable(boolean temp, boolean globalTemp, boolean persistIndexes,
            boolean persistData) {
        boolean ifNotExists = readIfNotExists();
        String tableName = readIdentifierWithSchema();
        if (temp && globalTemp && equalsToken("SESSION", schemaName)) {
            // support weird syntax: declare global temporary table session.xy
            // (...) not logged
            schemaName = session.getCurrentSchemaName();
            globalTemp = false;
        }
        Schema schema = getSchema();
        CreateTable command = new CreateTable(session, schema);
        command.setPersistIndexes(persistIndexes);
        command.setPersistData(persistData);
        command.setTemporary(temp);
        command.setGlobalTemporary(globalTemp);
        command.setIfNotExists(ifNotExists);
        command.setTableName(tableName);
        command.setComment(readCommentIf());
        if (readIf("(")) {
            if (!readIf(")")) {
                parseTableDefinition(schema, command, tableName);
            }
        }
        if (readIf("ENGINE")) {
            readIf("=");
            command.setStorageEngineName(readStringOrIdentifier());
        } else if (database.getSettings().defaultStorageEngine != null) {
            command.setStorageEngineName(database.getSettings().defaultStorageEngine);
        }
        command.setStorageEngineParams(parseParameters());
        if (temp) {
            if (readIf("ON")) {
                read("COMMIT");
                if (readIf("DROP")) {
                    command.setOnCommitDrop();
                } else if (readIf("DELETE")) {
                    read("ROWS");
                    command.setOnCommitTruncate();
                }
            } else if (readIf("NOT")) {
                read("PERSISTENT");
                command.setPersistData(false);
            }
        } else if (!persistIndexes && readIf("NOT")) {
            read("PERSISTENT");
            command.setPersistData(false);
        }
        if (readIf("HIDDEN")) {
            command.setHidden(true);
        }
        if (readIf("PACKAGE")) {
            String packageName = readExpression().getValue(session).getString();
            command.setPackageName(packageName);
        }
        if (readIf("GENERATE")) {
            read("CODE");
            String codePath = readExpression().getValue(session).getString();
            command.setGenCode(true);
            command.setCodePath(codePath);
            if (readIf("GENERATOR")) {
                readIf("NAME");
                command.setCodeGenerator(readStringOrIdentifier());
            }
        }
        if (readIf("AS")) {
            command.setQuery(parseSelect());
        }
        return command;
    }

    protected static int getCompareType(int tokenType) {
        switch (tokenType) {
        case EQUAL:
            return Comparison.EQUAL;
        case BIGGER_EQUAL:
            return Comparison.BIGGER_EQUAL;
        case BIGGER:
            return Comparison.BIGGER;
        case SMALLER:
            return Comparison.SMALLER;
        case SMALLER_EQUAL:
            return Comparison.SMALLER_EQUAL;
        case NOT_EQUAL:
            return Comparison.NOT_EQUAL;
        default:
            return -1;
        }
    }

    /**
     * Add double quotes around an identifier if required.
     *
     * @param s the identifier
     * @return the quoted identifier
     */
    public static String quoteIdentifier(String s) {
        if (s == null || s.length() == 0) {
            return "\"\"";
        }
        char c = s.charAt(0);
        // lowercase a-z is quoted as well
        if ((!Character.isLetter(c) && c != '_') || Character.isLowerCase(c)) {
            return StringUtils.quoteIdentifier(s);
        }
        for (int i = 1, length = s.length(); i < length; i++) {
            c = s.charAt(i);
            if ((!Character.isLetterOrDigit(c) && c != '_') || Character.isLowerCase(c)) {
                return StringUtils.quoteIdentifier(s);
            }
        }
        if (isKeyword(s, true)) {
            return StringUtils.quoteIdentifier(s);
        }
        return s;
    }

    protected StatementBase noOperation() {
        return new NoOperation(session);
    }
}
