/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.StringUtils;
import com.lealone.db.Database;
import com.lealone.db.DbObjectType;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.index.Index;
import com.lealone.db.index.IndexRebuilder;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.scheduler.InternalSchedulerBase;
import com.lealone.db.scheduler.Scheduler;
import com.lealone.db.scheduler.SchedulerBase;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.SchemaObject;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.sql.SQLParserBase;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.ddl.AlterSequence;

/**
 * Imports a PostgreSQL {@code pg_dump --format=plain} script into the current database.
 *
 * <p>Supported dump constructs include psql meta-commands (ignored), SET statements (ignored),
 * schema/table/sequence/constraint/index/comment DDL, sequence defaults/setval, PostgreSQL
 * COPY ... FROM stdin data blocks (FORMAT text/csv), identity column DDL emitted by pg_dump,
 * and common PostgreSQL DDL compatibility rewrites.
 */
public class RestorePgDump extends ManipulationStatement {

    private static final Logger logger = LoggerFactory.getLogger(RestorePgDump.class);

    private static final int MAX_STATEMENT_CHARS = 16 * 1024 * 1024;
    private static final int MAX_DOLLAR_TAG_CHARS = 64;
    private static final long INDEX_BUILD_WAIT_TIMEOUT_MILLIS = 30 * 60 * 1000L;

    private static final Pattern SET_CONFIG = Pattern
            .compile("(?is)^SELECT\\s+(?:PG_CATALOG\\.)?SET_CONFIG\\s*\\(.*");
    private static final Pattern SETVAL = Pattern.compile(
            "(?is)^SELECT\\s+(?:PG_CATALOG\\.)?SETVAL\\s*\\(\\s*'((?:[^']|'')*)'\\s*(?:::\\s*(?:PG_CATALOG\\.)?REGCLASS)?\\s*,\\s*(-?\\d+)\\s*(?:,\\s*(TRUE|FALSE))?\\s*\\)\\s*$");
    private static final Pattern IDENTITY_ADD = Pattern.compile(
            "(?is)^ALTER\\s+TABLE\\s+(?:ONLY\\s+)?(.+?)\\s+ALTER\\s+COLUMN\\s+(\"(?:[^\"]|\"\")+\"|\\S+)\\s+ADD\\s+GENERATED\\s+(?:ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\s*\\((.*)\\)\\s*$");
    private static final Pattern CREATE_SCHEMA = Pattern
            .compile("(?is)^CREATE\\s+SCHEMA\\s+(?!IF\\s+NOT\\s+EXISTS\\b)(.*)$");
    private static final Pattern TIME_WITH_TZ = Pattern
            .compile("(?i)\\btime(?:\\s*\\(\\s*\\d+\\s*\\))?\\s+with\\s+time\\s+zone\\b");
    private static final Pattern DEFERRABLE_CLAUSE = Pattern.compile(
            "(?i)(\\)|\\bKEY|\\bUNIQUE|\\bREFERENCES|\\bCASCADE|\\bRESTRICT|\\bACTION|\\bNULL)\\s+(?:NOT\\s+)?DEFERRABLE(?:\\s+INITIALLY\\s+(?:DEFERRED|IMMEDIATE))?");
    private static final Pattern NOT_VALID_CLAUSE = Pattern
            .compile("(?i)\\s+NOT\\s+VALID\\b");
    private static final String IDENT_PATTERN = "(?:\"(?:[^\"]|\"\")+\"|[A-Za-z_][A-Za-z0-9_$]*)";
    private static final String QUALIFIED_IDENT_PATTERN = IDENT_PATTERN
            + "(?:\\s*\\.\\s*" + IDENT_PATTERN + ")*";
    private static final Pattern OWNER_TO = Pattern.compile(
            "(?is)^ALTER\\s+(?:TABLE|SCHEMA|SEQUENCE|INDEX|VIEW|MATERIALIZED\\s+VIEW|TYPE|DOMAIN|FUNCTION|PROCEDURE|AGGREGATE|TRIGGER|DATABASE|TABLESPACE|EXTENSION|FOREIGN\\s+TABLE|SERVER|PUBLICATION|SUBSCRIPTION|LANGUAGE|COLLATION|CONVERSION|OPERATOR|STATISTICS)\\s+(?:ONLY\\s+)?"
                    + QUALIFIED_IDENT_PATTERN + "\\s+OWNER\\s+TO\\s+"
                    + QUALIFIED_IDENT_PATTERN + "\\s*$");
    private static final Pattern SET_STATISTICS = Pattern.compile(
            "(?is)^ALTER\\s+TABLE\\s+(?:ONLY\\s+)?(?:" + IDENT_PATTERN
                    + "(?:\\s*\\.\\s*" + IDENT_PATTERN + ")*)\\s+ALTER\\s+(?:COLUMN\\s+)?"
                    + IDENT_PATTERN + "\\s+SET\\s+STATISTICS\\b.*$");
    private static final Pattern CAST_TEXT = Pattern
            .compile("(?i)(::\\s*(?:PG_CATALOG\\.)?)TEXT\\b");
    private static final Pattern CAST_AS_TEXT = Pattern
            .compile("(?is)(\\bCAST\\s*\\([^()]*\\bAS\\s+(?:PG_CATALOG\\.)?)TEXT(\\s*\\))");
    private static final Pattern ALTER_TYPE_TEXT = Pattern.compile(
            "(?i)(\\bALTER\\s+(?:COLUMN\\s+)?(?:\"(?:[^\"]|\"\")+\"|[A-Za-z_][A-Za-z0-9_$]*)\\s+(?:SET\\s+DATA\\s+)?TYPE\\s+(?:PG_CATALOG\\.)?)TEXT\\b");
    private static final Pattern ADD_COLUMN_TEXT = Pattern.compile(
            "(?i)(\\bADD\\s+COLUMN\\s+)(\"(?:[^\"]|\"\")+\"|[A-Za-z_][A-Za-z0-9_$]*)(\\s+)TEXT\\b");

    private String fileName;
    private int statementCount;
    private int ignoredCount;
    private final Set<Index> buildingIndexes = java.util.Collections
            .newSetFromMap(new IdentityHashMap<Index, Boolean>());
    private final List<String> deferredSequenceComments = new ArrayList<>();
    private final Set<String> skippedMaterializedViews = new HashSet<>();
    private final Set<Index> trackedIndexes = java.util.Collections
            .newSetFromMap(new IdentityHashMap<Index, Boolean>());

    public RestorePgDump(ServerSession session) {
        super(session);
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    @Override
    public int getType() {
        return SQLStatement.BACKUP;
    }

    @Override
    public boolean needRecompile() {
        return false;
    }

    @Override
    public int update() {
        session.getUser().checkAdmin();
        if (fileName == null || fileName.trim().isEmpty()) {
            throw DbException.getInvalidValueException("RESTORE POSTGRESQL DUMP file", fileName);
        }
        statementCount = 0;
        ignoredCount = 0;
        buildingIndexes.clear();
        deferredSequenceComments.clear();
        skippedMaterializedViews.clear();
        trackedIndexes.clear();
        Path path = Paths.get(fileName).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw DbException.get(ErrorCode.FILE_NOT_FOUND_1, fileName);
        }
        boolean oldPgBytea = Value.setPgByteaMode(true);
        java.util.function.Consumer<Index> oldObserver = IndexRebuilder
                .setBuildObserver(index -> trackedIndexes.add(index));
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            PgDumpParser parser = new PgDumpParser(reader);
            ParsedStatement statement;
            while ((statement = parser.next()) != null) {
                try {
                    if (statement.copy) {
                        executeCopy(statement, parser);
                    } else {
                        executeStatement(statement.sql);
                    }
                } catch (DbException e) {
                    throw e.addSQL("-- PostgreSQL dump line " + statement.line + ": "
                            + truncateSql(statement.sql));
                }
                if ((statementCount & 127) == 0) {
                    checkCanceled();
                }
            }
            for (String comment : deferredSequenceComments) {
                executeSql(comment);
                statementCount++;
            }
            deferredSequenceComments.clear();
            waitForIndexBuilds();
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        } finally {
            IndexRebuilder.setBuildObserver(oldObserver);
            Value.setPgByteaMode(oldPgBytea);
        }
        if (ignoredCount > 0) {
            logger.info("PostgreSQL dump imported {} statements ({} non-data statements ignored)",
                    statementCount, ignoredCount);
        }
        return statementCount;
    }

    private static String truncateSql(String sql) {
        if (sql.length() <= 512) {
            return sql;
        }
        return firstLine(sql.substring(0, 512)) + "...";
    }

    private void executeStatement(String sql) {
        String trimmed = sql.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        List<String> tokens = tokenizeTopLevel(trimmed);
        if (tokens.isEmpty()) {
            return;
        }
        if (isSetStatement(tokens) || SET_CONFIG.matcher(trimmed).matches()) {
            ignoredCount++;
            return;
        }
        if (OWNER_TO.matcher(trimmed).matches() || isOwnedBy(tokens)) {
            ignoredCount++;
            return;
        }
        if (isGrantRevoke(tokens) || isAlterDefaultPrivileges(tokens)
                || SET_STATISTICS.matcher(trimmed).matches()) {
            ignoredCount++;
            return;
        }
        if (isMaterializedView(tokens)) {
            recordMaterializedView(trimmed);
            logger.warn("PostgreSQL materialized view statement ignored during import: {}",
                    firstLine(trimmed));
            ignoredCount++;
            return;
        }
        if (isCommentOnSkippedMatviewColumn(trimmed)) {
            logger.warn("PostgreSQL materialized view column comment ignored during import: {}",
                    firstLine(trimmed));
            ignoredCount++;
            return;
        }
        if (isCommentOnConstraint(tokens)) {
            logger.warn("PostgreSQL constraint comment ignored during import: {}",
                    firstLine(trimmed));
            ignoredCount++;
            return;
        }
        if (isExtensionStatement(tokens)) {
            logger.warn("PostgreSQL extension statement ignored during import: {}",
                    firstLine(trimmed));
            ignoredCount++;
            return;
        }
        if (isCommentOnIndex(tokens) && !commentOnIndexExists(trimmed)) {
            logger.warn("PostgreSQL comment on missing constraint index ignored: {}",
                    firstLine(trimmed));
            ignoredCount++;
            return;
        }
        if (isSequenceComment(tokens)) {
            // Execute sequence comments after setval/alter sequence: applying
            // multiple sequence updates and a comment in one explicit transaction
            // in the earlier order can leave the sequence metadata in a stale
            // TDO state after commit.
            String translated = translateSql(trimmed);
            deferredSequenceComments.add(translated != null ? translated : trimmed);
            return;
        }
        if (SETVAL.matcher(trimmed).matches()) {
            executeSetval(trimmed);
            statementCount++;
            return;
        }
        if (IDENTITY_ADD.matcher(trimmed).matches()) {
            executeIdentityAdd(trimmed);
            statementCount++;
            return;
        }
        String translated = translateSql(trimmed);
        if (translated == null) {
            ignoredCount++;
            return;
        }
        executeSql(translated);
        statementCount++;
    }

    private static boolean isSetStatement(List<String> tokens) {
        return "SET".equalsIgnoreCase(tokens.get(0));
    }

    private static boolean isGrantRevoke(List<String> tokens) {
        String first = tokens.get(0);
        return "GRANT".equalsIgnoreCase(first) || "REVOKE".equalsIgnoreCase(first);
    }

    private static boolean isAlterDefaultPrivileges(List<String> tokens) {
        return tokens.size() >= 3 && "ALTER".equalsIgnoreCase(tokens.get(0))
                && "DEFAULT".equalsIgnoreCase(tokens.get(1))
                && "PRIVILEGES".equalsIgnoreCase(tokens.get(2));
    }

    private static boolean isSetStatistics(List<String> tokens) {
        if (!"ALTER".equalsIgnoreCase(tokens.get(0))) {
            return false;
        }
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if ("SET".equalsIgnoreCase(tokens.get(i))
                    && "STATISTICS".equalsIgnoreCase(tokens.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMaterializedView(List<String> tokens) {
        if (tokens.size() >= 3 && "CREATE".equalsIgnoreCase(tokens.get(0))
                && "MATERIALIZED".equalsIgnoreCase(tokens.get(1))
                && "VIEW".equalsIgnoreCase(tokens.get(2))) {
            return true;
        }
        if (tokens.size() >= 3 && "REFRESH".equalsIgnoreCase(tokens.get(0))
                && "MATERIALIZED".equalsIgnoreCase(tokens.get(1))
                && "VIEW".equalsIgnoreCase(tokens.get(2))) {
            return true;
        }
        if (tokens.size() >= 3 && "ALTER".equalsIgnoreCase(tokens.get(0))
                && "MATERIALIZED".equalsIgnoreCase(tokens.get(1))
                && "VIEW".equalsIgnoreCase(tokens.get(2))) {
            return true;
        }
        return tokens.size() >= 4 && "COMMENT".equalsIgnoreCase(tokens.get(0))
                && "ON".equalsIgnoreCase(tokens.get(1))
                && "MATERIALIZED".equalsIgnoreCase(tokens.get(2))
                && "VIEW".equalsIgnoreCase(tokens.get(3));
    }

    private static boolean isCommentOnConstraint(List<String> tokens) {
        return tokens.size() >= 3 && "COMMENT".equalsIgnoreCase(tokens.get(0))
                && "ON".equalsIgnoreCase(tokens.get(1))
                && "CONSTRAINT".equalsIgnoreCase(tokens.get(2));
    }

    private static boolean isCommentOnIndex(List<String> tokens) {
        return tokens.size() >= 3 && "COMMENT".equalsIgnoreCase(tokens.get(0))
                && "ON".equalsIgnoreCase(tokens.get(1))
                && "INDEX".equalsIgnoreCase(tokens.get(2));
    }

    private void recordMaterializedView(String sql) {
        if (!startsWithWord(sql, "CREATE MATERIALIZED VIEW")) {
            return;
        }
        try {
            Cursor c = new Cursor(sql);
            c.readWord(); // CREATE
            c.readWord(); // MATERIALIZED
            c.readWord(); // VIEW
            c.skipWhitespace();
            if (c.readIfWord("IF")) {
                c.readWord(); // NOT
                c.readWord(); // EXISTS
            }
            List<String> parts = c.readQualifiedIdentifierParts();
            if (!parts.isEmpty()) {
                if (parts.size() == 1) {
                    skippedMaterializedViews.add(
                            StringUtils.toUpperEnglish(session.getCurrentSchemaName()) + "."
                                    + parts.get(0));
                } else {
                    skippedMaterializedViews.add(joinIdentifierParts(parts));
                }
            }
        } catch (RuntimeException ignore) {
        }
    }

    private boolean isCommentOnSkippedMatviewColumn(String sql) {
        if (skippedMaterializedViews.isEmpty()) {
            return false;
        }
        int col = findTopLevelKeyword(sql, 0, sql.length(), "COLUMN");
        if (col < 0) {
            return false;
        }
        try {
            Cursor c = new Cursor(sql.substring(col + 6));
            List<String> parts = c.readQualifiedIdentifierParts();
            if (parts.size() < 3) {
                return false;
            }
            List<String> tableParts = parts.subList(0, parts.size() - 1);
            String key;
            if (tableParts.size() == 1) {
                key = StringUtils.toUpperEnglish(session.getCurrentSchemaName()) + "."
                        + tableParts.get(0);
            } else {
                key = joinIdentifierParts(tableParts);
            }
            return skippedMaterializedViews.contains(key);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String joinIdentifierParts(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static boolean isSequenceComment(List<String> tokens) {
        return tokens.size() >= 3 && "COMMENT".equalsIgnoreCase(tokens.get(0))
                && "ON".equalsIgnoreCase(tokens.get(1))
                && "SEQUENCE".equalsIgnoreCase(tokens.get(2));
    }

    private static boolean isExtensionStatement(List<String> tokens) {
        if (tokens.size() >= 2 && "CREATE".equalsIgnoreCase(tokens.get(0))
                && "EXTENSION".equalsIgnoreCase(tokens.get(1))) {
            return true;
        }
        return tokens.size() >= 3 && "COMMENT".equalsIgnoreCase(tokens.get(0))
                && "ON".equalsIgnoreCase(tokens.get(1))
                && "EXTENSION".equalsIgnoreCase(tokens.get(2));
    }

    private static boolean isOwnedBy(List<String> tokens) {
        if (tokens.size() < 4 || !"ALTER".equalsIgnoreCase(tokens.get(0))
                || !"SEQUENCE".equalsIgnoreCase(tokens.get(1))) {
            return false;
        }
        for (int i = 2; i + 1 < tokens.size(); i++) {
            if ("OWNED".equalsIgnoreCase(tokens.get(i))
                    && "BY".equalsIgnoreCase(tokens.get(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private String translateSql(String sql) {
        Matcher schemaMatcher = CREATE_SCHEMA.matcher(sql);
        if (schemaMatcher.matches()) {
            sql = "CREATE SCHEMA IF NOT EXISTS " + schemaMatcher.group(1);
        }
        boolean tableDdl = startsWithWord(sql, "CREATE TABLE") || startsWithWord(sql, "ALTER TABLE");
        sql = transformOutsideQuotes(sql, chunk -> {
            String out = TIME_WITH_TZ.matcher(chunk).replaceAll("VARCHAR");
            if (tableDdl) {
                out = DEFERRABLE_CLAUSE.matcher(out).replaceAll("$1");
                out = NOT_VALID_CLAUSE.matcher(out).replaceAll("");
            }
            return out;
        });
        sql = rewriteTextTypes(sql);
        sql = replaceNamedDollarQuotes(sql);
        if (startsWithWord(sql, "CREATE TABLE")) {
            int open = findFirstTopLevelChar(sql, 0, sql.length(), '(');
            if (open >= 0) {
                int close = findMatchingParen(sql, open);
                if (close >= 0) {
                    String rest = sql.substring(close + 1);
                    String stripped = stripReloptions(rest, sql, "table");
                    if (stripped.length() != rest.length()) {
                        sql = sql.substring(0, close + 1) + stripped;
                    }
                }
            }
        }
        List<String> tokens = tokenizeTopLevel(sql);
        if (isCreateIndex(tokens)) {
            sql = translateCreateIndex(sql, tokens);
            if (sql == null) {
                return null;
            }
        }
        sql = replaceNextvalCalls(sql);
        return sql;
    }

    private static boolean startsWithWord(String sql, String phrase) {
        String trimmed = sql.trim();
        if (trimmed.length() < phrase.length()
                || !trimmed.regionMatches(true, 0, phrase, 0, phrase.length())) {
            return false;
        }
        return trimmed.length() == phrase.length()
                || !isIdentifierChar(trimmed.charAt(phrase.length()));
    }

    private static String rewriteTextTypes(String sql) {
        String result = transformOutsideQuotes(sql, chunk -> {
            String out = CAST_AS_TEXT.matcher(chunk).replaceAll("$1VARCHAR$2");
            out = CAST_TEXT.matcher(out).replaceAll("$1VARCHAR");
            out = ALTER_TYPE_TEXT.matcher(out).replaceAll("$1VARCHAR");
            out = ADD_COLUMN_TEXT.matcher(out).replaceAll("$1$2$3VARCHAR");
            return out;
        });
        if (startsWithWord(result, "CREATE TABLE")) {
            result = rewriteCreateTableTextTypes(result);
        } else if (startsWithWord(sql, "CREATE TABLE")) {
            // Header phrase itself unaffected by cast rewrites; handled above.
        }
        return result;
    }

    private static String rewriteCreateTableTextTypes(String sql) {
        int open = findFirstTopLevelChar(sql, 0, sql.length(), '(');
        if (open < 0) {
            return sql;
        }
        int close = findMatchingParen(sql, open);
        if (close < 0) {
            return sql;
        }
        String body = sql.substring(open + 1, close);
        List<String> items = splitTopLevelCommas(body);
        StringBuilder newBody = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                newBody.append(',');
            }
            newBody.append(rewriteColumnDefinitionTextType(items.get(i)));
        }
        return sql.substring(0, open + 1) + newBody + sql.substring(close);
    }

    private static String rewriteColumnDefinitionTextType(String item) {
        int n = item.length();
        int pos = 0;
        while (pos < n && Character.isWhitespace(item.charAt(pos))) {
            pos++;
        }
        int firstTokenStart = pos;
        if (pos >= n) {
            return item;
        }
        if (item.charAt(pos) == '"') {
            pos = skipIdentifier(item, pos);
            if (pos < 0) {
                return item;
            }
        } else {
            while (pos < n && isIdentifierChar(item.charAt(pos))) {
                pos++;
            }
            if (pos == firstTokenStart) {
                return item;
            }
            String first = item.substring(firstTokenStart, pos);
            if ("CONSTRAINT".equalsIgnoreCase(first) || "PRIMARY".equalsIgnoreCase(first)
                    || "UNIQUE".equalsIgnoreCase(first) || "CHECK".equalsIgnoreCase(first)
                    || "FOREIGN".equalsIgnoreCase(first) || "EXCLUDE".equalsIgnoreCase(first)
                    || "LIKE".equalsIgnoreCase(first)) {
                return item;
            }
        }
        while (pos < n && Character.isWhitespace(item.charAt(pos))) {
            pos++;
        }
        int typeStart = pos;
        while (pos < n && isIdentifierChar(item.charAt(pos))) {
            pos++;
        }
        if (pos > typeStart && "text".equalsIgnoreCase(item.substring(typeStart, pos))) {
            return item.substring(0, typeStart) + "VARCHAR" + item.substring(pos);
        }
        return item;
    }

    private boolean commentOnIndexExists(String sql) {
        int idx = findTopLevelKeyword(sql, 0, sql.length(), "INDEX");
        if (idx < 0) {
            return true;
        }
        try {
            Cursor c = new Cursor(sql.substring(idx + 5));
            List<String> parts = c.readQualifiedIdentifierParts();
            if (parts.isEmpty()) {
                return true;
            }
            String name = parts.get(parts.size() - 1);
            Schema schema = resolveSchema(parts.size() > 1 ? parts.get(parts.size() - 2) : null);
            return schema.findIndex(session, name) != null
                    || schema.findIndex(session, StringUtils.toUpperEnglish(name)) != null;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static boolean isCreateIndex(List<String> tokens) {
        if (tokens.size() < 3 || !"CREATE".equalsIgnoreCase(tokens.get(0))) {
            return false;
        }
        if ("INDEX".equalsIgnoreCase(tokens.get(1))) {
            return true;
        }
        return "UNIQUE".equalsIgnoreCase(tokens.get(1)) && "INDEX".equalsIgnoreCase(tokens.get(2));
    }

    private String translateCreateIndex(String sql, List<String> tokens) {
        boolean unique = tokens.size() > 2 && "UNIQUE".equalsIgnoreCase(tokens.get(1));
        int on = findTopLevelKeyword(sql, 0, sql.length(), "ON");
        if (on < 0) {
            return sql;
        }
        int open = findFirstTopLevelChar(sql, on + 2, sql.length(), '(');
        if (open < 0) {
            return sql;
        }
        int close = findMatchingParen(sql, open);
        if (close < 0) {
            return sql;
        }
        if (isIndexOnSkippedMaterializedView(sql, on)) {
            logger.warn("PostgreSQL index on skipped materialized view ignored during import: {}",
                    firstLine(sql));
            return null;
        }
        int using = findTopLevelKeyword(sql, on + 2, open, "USING");
        if (using >= 0) {
            int p = skipWhitespace(sql, using + 5);
            int e = p;
            while (e < open && isIdentifierChar(sql.charAt(e))) {
                e++;
            }
            String method = sql.substring(p, e);
            if (!"BTREE".equalsIgnoreCase(method) && !"HASH".equalsIgnoreCase(method)) {
                logger.warn("PostgreSQL index access method USING {} ignored during import: {}",
                        method, firstLine(sql));
                return null;
            }
            if ("HASH".equalsIgnoreCase(method) && session != null && !session.isAutoCommit()) {
                logger.warn("PostgreSQL hash index converted to btree inside explicit transaction: {}",
                        firstLine(sql));
                sql = sql.substring(0, using) + sql.substring(e);
                open = findFirstTopLevelChar(sql, on + 2, sql.length(), '(');
                if (open < 0) {
                    return sql;
                }
                close = findMatchingParen(sql, open);
                if (close < 0) {
                    return sql;
                }
            }
        }
        String keyColumns = sql.substring(open + 1, close);
        if (!areSimpleIndexColumns(keyColumns)) {
            logger.warn("PostgreSQL expression/operator-class index ignored during import: {}",
                    firstLine(sql));
            return null;
        }
        String prefix = sql.substring(0, close + 1);
        String rest = sql.substring(close + 1);
        int include = findTopLevelKeyword(rest, 0, rest.length(), "INCLUDE");
        if (include >= 0) {
            int ip = findFirstTopLevelChar(rest, include + 7, rest.length(), '(');
            if (ip < 0) {
                return sql;
            }
            int ipClose = findMatchingParen(rest, ip);
            if (ipClose < 0) {
                return sql;
            }
            logger.warn("PostgreSQL index INCLUDE columns ignored during import: {}",
                    firstLine(sql));
            rest = rest.substring(0, include) + rest.substring(ipClose + 1);
        }
        rest = stripReloptions(rest, sql, "index");
        int where = findTopLevelKeyword(rest, 0, rest.length(), "WHERE");
        if (where >= 0) {
            if (unique) {
                logger.warn("PostgreSQL partial unique index skipped during import: {}",
                        firstLine(sql));
                return null;
            }
            logger.warn("PostgreSQL partial index predicate ignored during import: {}",
                    firstLine(sql));
            rest = rest.substring(0, where);
        }
        return (prefix + rest).trim();
    }

    private boolean isIndexOnSkippedMaterializedView(String sql, int on) {
        if (skippedMaterializedViews.isEmpty()) {
            return false;
        }
        try {
            Cursor c = new Cursor(sql.substring(on + 2));
            c.skipWhitespace();
            c.readIfWord("ONLY");
            List<String> parts = c.readQualifiedIdentifierParts();
            if (parts.isEmpty()) {
                return false;
            }
            String key;
            if (parts.size() == 1) {
                key = StringUtils.toUpperEnglish(session.getCurrentSchemaName()) + "."
                        + parts.get(0);
            } else {
                key = joinIdentifierParts(parts);
            }
            return skippedMaterializedViews.contains(key);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String stripReloptions(String rest, String sql, String kind) {
        int with = findTopLevelKeyword(rest, 0, rest.length(), "WITH");
        if (with >= 0) {
            int p = findFirstTopLevelChar(rest, with + 4, rest.length(), '(');
            if (p >= 0) {
                int close = findMatchingParen(rest, p);
                if (close > p) {
                    logger.warn("PostgreSQL " + kind + " storage parameters ignored during import: {}",
                            firstLine(sql));
                    rest = rest.substring(0, with) + rest.substring(close + 1);
                }
            }
        }
        int ts = findTopLevelKeyword(rest, 0, rest.length(), "TABLESPACE");
        if (ts >= 0) {
            int p = skipWhitespace(rest, ts + 10);
            if (p < rest.length() && rest.charAt(p) == '"') {
                int end = skipDoubleQuoted(rest, p);
                if (end > p) {
                    logger.warn("PostgreSQL " + kind + " TABLESPACE ignored during import: {}",
                            firstLine(sql));
                    rest = rest.substring(0, ts) + rest.substring(end);
                }
            } else {
                int end = p;
                while (end < rest.length() && isIdentifierChar(rest.charAt(end))) {
                    end++;
                }
                if (end > p) {
                    logger.warn("PostgreSQL " + kind + " TABLESPACE ignored during import: {}",
                            firstLine(sql));
                    rest = rest.substring(0, ts) + rest.substring(end);
                }
            }
        }
        return rest;
    }

    private static boolean areSimpleIndexColumns(String keyColumns) {
        List<String> items = splitTopLevelCommas(keyColumns);
        if (items.isEmpty()) {
            return false;
        }
        for (String item : items) {
            if (!isSimpleIndexColumn(item)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSimpleIndexColumn(String item) {
        String s = item.trim();
        if (s.isEmpty()) {
            return false;
        }
        int pos;
        if (s.charAt(0) == '"') {
            pos = skipIdentifier(s, 0);
            if (pos < 0) {
                return false;
            }
        } else {
            pos = 0;
            if (!(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) {
                return false;
            }
            while (pos < s.length() && isIdentifierChar(s.charAt(pos))) {
                pos++;
            }
        }
        String rest = s.substring(pos).trim();
        if (rest.isEmpty()) {
            return true;
        }
        String upper = StringUtils.toUpperEnglish(rest);
        if ("ASC".equals(upper) || "DESC".equals(upper) || "NULLS FIRST".equals(upper)
                || "NULLS LAST".equals(upper)) {
            return true;
        }
        return upper.startsWith("ASC ") || upper.startsWith("DESC ")
                || upper.startsWith("COLLATE ");
    }

    private static int skipIdentifier(String s, int pos) {
        if (pos >= s.length() || s.charAt(pos) != '"') {
            return -1;
        }
        pos++;
        while (pos < s.length()) {
            if (s.charAt(pos) == '"') {
                if (pos + 1 < s.length() && s.charAt(pos + 1) == '"') {
                    pos += 2;
                } else {
                    return pos + 1;
                }
            } else {
                pos++;
            }
        }
        return -1;
    }

    private static List<String> splitTopLevelCommas(String text) {
        List<String> items = new ArrayList<>();
        int start = 0;
        int depth = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\'') {
                i = skipSingleQuoted(text, i);
                continue;
            }
            if (c == '"') {
                i = skipDoubleQuoted(text, i);
                continue;
            }
            if (c == '-' && i + 1 < n && text.charAt(i + 1) == '-') {
                int nl = text.indexOf('\n', i);
                i = nl < 0 ? n : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                int close = text.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(text, i);
                if (tag != null) {
                    int close = text.indexOf(tag, i + tag.length());
                    i = close < 0 ? n : close + tag.length();
                    continue;
                }
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (c == ',' && depth == 0) {
                items.add(text.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        items.add(text.substring(start));
        return items;
    }

    private static String replaceNamedDollarQuotes(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'') {
                int end = skipSingleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '"') {
                int end = skipDoubleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = sql.indexOf('\n', i);
                if (end < 0) {
                    end = n;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    if (close >= 0) {
                        if (tag.length() > 2) {
                            String content = sql.substring(i + tag.length(), close);
                            out.append('\'').append(content.replace("'", "''")).append('\'');
                        } else {
                            out.append(sql, i, close + tag.length());
                        }
                        i = close + tag.length();
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String replaceNextvalCalls(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'') {
                int end = skipSingleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '"') {
                int end = skipDoubleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = sql.indexOf('\n', i);
                if (end < 0) {
                    end = n;
                }
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    int end = close < 0 ? n : close + tag.length();
                    out.append(sql, i, end);
                    i = end;
                    continue;
                }
            }
            if ((c == 'n' || c == 'N' || c == 'p' || c == 'P')
                    && (i == 0 || !isIdentifierChar(sql.charAt(i - 1)))) {
                int pos = i;
                if (sql.regionMatches(true, pos, "pg_catalog.", 0, 11)) {
                    pos += 11;
                }
                if (sql.regionMatches(true, pos, "nextval", 0, 7)) {
                    int afterName = pos + 7;
                    if (afterName == n || !isIdentifierChar(sql.charAt(afterName))) {
                        int p = skipWhitespace(sql, afterName);
                        if (p < n && sql.charAt(p) == '(') {
                            p = skipWhitespace(sql, p + 1);
                            if (p < n && sql.charAt(p) == '\'') {
                                int literalEnd = skipSingleQuoted(sql, p);
                                String literal = unquoteSqlString(
                                        sql.substring(p + 1, literalEnd - 1));
                                int q = skipWhitespace(sql, literalEnd);
                                if (q + 1 < n && sql.charAt(q) == ':' && sql.charAt(q + 1) == ':') {
                                    q = skipWhitespace(sql, q + 2);
                                    if (sql.regionMatches(true, q, "pg_catalog.", 0, 11)) {
                                        q += 11;
                                    }
                                    if (sql.regionMatches(true, q, "regclass", 0, 8)) {
                                        q = skipWhitespace(sql, q + 8);
                                    } else {
                                        q = -1;
                                    }
                                }
                                if (q >= 0 && q < n && sql.charAt(q) == ')') {
                                    out.append("NEXT VALUE FOR ")
                                            .append(toSqlIdentifier(literal));
                                    i = q + 1;
                                    continue;
                                }
                            }
                        }
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int skipSingleQuoted(String sql, int start) {
        boolean escapeString = start > 0 && (sql.charAt(start - 1) == 'E' || sql.charAt(start - 1) == 'e')
                && (start == 1 || !isIdentifierChar(sql.charAt(start - 2)));
        int i = start + 1;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i++);
            if (c == '\'') {
                if (i < n && sql.charAt(i) == '\'') {
                    i++;
                } else {
                    return i;
                }
            } else if (c == '\\' && escapeString && i < n) {
                i++;
            }
        }
        return i;
    }

    private static int skipDoubleQuoted(String sql, int start) {
        int i = start + 1;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i++);
            if (c == '"') {
                if (i < n && sql.charAt(i) == '"') {
                    i++;
                } else {
                    return i;
                }
            }
        }
        return i;
    }

    private static String readDollarTagAt(String sql, int dollarIndex) {
        if (dollarIndex > 0 && isIdentifierChar(sql.charAt(dollarIndex - 1))) {
            return null;
        }
        int j = dollarIndex + 1;
        while (j < sql.length()) {
            char c = sql.charAt(j);
            if (Character.isLetterOrDigit(c) || c == '_') {
                j++;
            } else {
                break;
            }
        }
        if (j >= sql.length() || sql.charAt(j) != '$') {
            return null;
        }
        if (j > dollarIndex + 1) {
            char first = sql.charAt(dollarIndex + 1);
            if (!(Character.isLetter(first) || first == '_')) {
                return null;
            }
        }
        return sql.substring(dollarIndex, j + 1);
    }

    private static int findTopLevelKeyword(String sql, int start, int end, String keyword) {
        int depth = 0;
        int i = start;
        while (i < end) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = skipSingleQuoted(sql, i);
                continue;
            }
            if (c == '"') {
                i = skipDoubleQuoted(sql, i);
                continue;
            }
            if (c == '-' && i + 1 < end && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i);
                i = nl < 0 || nl >= end ? end : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < end && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 || close + 2 > end ? end : close + 2;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    i = close < 0 || close + tag.length() > end ? end
                            : close + tag.length();
                    continue;
                }
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && (c == keyword.charAt(0)
                    || c == Character.toLowerCase(keyword.charAt(0)))
                    && i + keyword.length() <= end
                    && sql.regionMatches(true, i, keyword, 0, keyword.length())
                    && (i == start || !isIdentifierChar(sql.charAt(i - 1)))
                    && (i + keyword.length() == end
                            || !isIdentifierChar(sql.charAt(i + keyword.length())))) {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int findFirstTopLevelChar(String sql, int start, int end, char target) {
        int depth = 0;
        int i = start;
        while (i < end) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = skipSingleQuoted(sql, i);
                continue;
            }
            if (c == '"') {
                i = skipDoubleQuoted(sql, i);
                continue;
            }
            if (c == '-' && i + 1 < end && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i);
                i = nl < 0 || nl >= end ? end : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < end && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 || close + 2 > end ? end : close + 2;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    i = close < 0 || close + tag.length() > end ? end
                            : close + tag.length();
                    continue;
                }
            }
            if (c == target && depth == 0) {
                return i;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')' && depth > 0) {
                depth--;
            }
            i++;
        }
        return -1;
    }

    private static int findMatchingParen(String sql, int open) {
        int depth = 0;
        int i = open;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = skipSingleQuoted(sql, i);
                continue;
            }
            if (c == '"') {
                i = skipDoubleQuoted(sql, i);
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i);
                i = nl < 0 ? n : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                continue;
            }
            if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    i = close < 0 ? n : close + tag.length();
                    continue;
                }
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return -1;
    }

    private static int skipWhitespace(String sql, int pos) {
        while (pos < sql.length() && Character.isWhitespace(sql.charAt(pos))) {
            pos++;
        }
        return pos;
    }

    private static String transformOutsideQuotes(String sql,
            java.util.function.UnaryOperator<String> transformer) {
        StringBuilder out = new StringBuilder(sql.length());
        StringBuilder normal = new StringBuilder();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (normal.length() > 0) {
                    out.append(transformer.apply(normal.toString()));
                    normal.setLength(0);
                }
                int end = skipSingleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
            } else if (c == '"') {
                if (normal.length() > 0) {
                    out.append(transformer.apply(normal.toString()));
                    normal.setLength(0);
                }
                int end = skipDoubleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
            } else if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    if (normal.length() > 0) {
                        out.append(transformer.apply(normal.toString()));
                        normal.setLength(0);
                    }
                    int close = sql.indexOf(tag, i + tag.length());
                    int end = close < 0 ? n : close + tag.length();
                    out.append(sql, i, end);
                    i = end;
                } else {
                    normal.append(c);
                    i++;
                }
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                if (normal.length() > 0) {
                    out.append(transformer.apply(normal.toString()));
                    normal.setLength(0);
                }
                int nl = sql.indexOf('\n', i);
                int end = nl < 0 ? n : nl;
                out.append(sql, i, end);
                i = end;
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                if (normal.length() > 0) {
                    out.append(transformer.apply(normal.toString()));
                    normal.setLength(0);
                }
                int close = sql.indexOf("*/", i + 2);
                int end = close < 0 ? n : close + 2;
                out.append(sql, i, end);
                i = end;
            } else {
                normal.append(c);
                i++;
            }
        }
        if (normal.length() > 0) {
            out.append(transformer.apply(normal.toString()));
        }
        return out.toString();
    }

    private static List<String> tokenizeTopLevel(String sql) {
        List<String> tokens = new ArrayList<>();
        String stripped = stripQuotedContents(sql);
        int n = stripped.length();
        int i = 0;
        while (i < n) {
            char c = stripped.charAt(i);
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n) {
                    char ch = stripped.charAt(i);
                    if (Character.isLetterOrDigit(ch) || ch == '_') {
                        i++;
                    } else {
                        break;
                    }
                }
                tokens.add(stripped.substring(start, i));
            } else {
                i++;
            }
        }
        return tokens;
    }

    private static String stripQuotedContents(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                int end = c == '\'' ? skipSingleQuoted(sql, i) : skipDoubleQuoted(sql, i);
                out.append(' ');
                i = end;
            } else if (c == '$') {
                String tag = readDollarTagAt(sql, i);
                if (tag != null) {
                    int close = sql.indexOf(tag, i + tag.length());
                    int end = close < 0 ? n : close + tag.length();
                    out.append(' ');
                    i = end;
                } else {
                    out.append(c);
                    i++;
                }
            } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i);
                i = nl < 0 ? n : nl;
                out.append(' ');
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? n : close + 2;
                out.append(' ');
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static String firstLine(String sql) {
        int nl = sql.indexOf('\n');
        String s = nl < 0 ? sql : sql.substring(0, nl);
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    private void executeSql(String sql) {
        try {
            StatementBase command = (StatementBase) session.prepareStatement(sql);
            session.checkDdlAllowed(command);
            executeCommand(command);
        } catch (DbException e) {
            throw e.addSQL(sql);
        }
    }

    private void executeCommand(StatementBase command) {
        if (command.isQuery()) {
            command.queryNoCache(0);
        } else {
            executeUpdateWithRetry(command);
        }
        if (session.isAutoCommit()) {
            session.commit();
        }
    }

    private int executeUpdateWithRetry(StatementBase command) {
        int timeout = session.getLockTimeout();
        if (timeout <= 0) {
            timeout = 2000;
        }
        long deadline = System.currentTimeMillis() + timeout;
        int spins = 0;
        while (true) {
            int result;
            try {
                result = command.update();
            } catch (RuntimeException e) {
                if (e == DbObjectLock.LOCKED_EXCEPTION) {
                    resetSessionStatusForRetry();
                    result = -1;
                } else if (e instanceof DbException
                        && ((DbException) e).getErrorCode() == ErrorCode.LOCK_TIMEOUT_1) {
                    throw DbException.get(ErrorCode.LOCK_TIMEOUT_1, command.getSQL(),
                            "DDL lock contention during PostgreSQL dump import");
                } else {
                    throw e;
                }
            }
            if (result >= 0) {
                if (spins > 0) {
                    resetSessionStatusForRetry();
                }
                return result;
            }
            resetSessionStatusForRetry();
            if (System.currentTimeMillis() >= deadline) {
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1, command.getSQL(),
                        "DDL lock contention during PostgreSQL dump import");
            }
            checkCanceled();
            pumpSchedulerForWait();
            if ((spins++ & 15) == 0) {
                Thread.yield();
            } else {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw DbException.get(ErrorCode.STATEMENT_WAS_CANCELED);
                }
            }
        }
    }

    private void resetSessionStatusForRetry() {
        try {
            session.setLockedBy(SessionStatus.STATEMENT_RUNNING, null, null);
        } catch (Throwable ignore) {
        }
    }

    private void pumpSchedulerForWait() {
        // Only a thread that is itself the scheduler thread may pump scheduler
        // tasks synchronously. In embedded mode the synchronous JDBC caller
        // runs concurrently with EmbeddedScheduler's own thread; pumping from
        // the caller would execute the same periodic task/cursor concurrently.
        if (!SchedulerThread.isScheduler()) {
            return;
        }
        Scheduler scheduler = session.getScheduler();
        if (scheduler instanceof InternalSchedulerBase) {
            ((InternalSchedulerBase) scheduler).executeNextStatementExcluding(session);
        } else if (scheduler != null) {
            scheduler.executeNextStatement();
        }
        if (scheduler instanceof SchedulerBase) {
            ((SchedulerBase) scheduler).runPeriodicTasksNow();
        }
    }

    private void waitForIndexBuilds() {
        if (trackedIndexes.isEmpty()) {
            return;
        }
        long deadline = System.currentTimeMillis() + INDEX_BUILD_WAIT_TIMEOUT_MILLIS;
        int spins = 0;
        while (true) {
            boolean building = false;
            for (Index index : trackedIndexes) {
                if (index.isBuilding() && !index.isClosed() && !index.isInvalid()) {
                    building = true;
                    break;
                }
            }
            if (!building) {
                break;
            }
            checkCanceled();
            if (System.currentTimeMillis() >= deadline) {
                throw DbException.get(ErrorCode.LOCK_TIMEOUT_1, "PostgreSQL dump index build",
                        "timed out waiting for imported indexes to finish building");
            }
            pumpSchedulerForWait();
            if ((spins++ & 15) == 0) {
                Thread.yield();
            } else {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw DbException.get(ErrorCode.STATEMENT_WAS_CANCELED);
                }
            }
        }
        for (Index index : trackedIndexes) {
            Table table = index.getTable();
            if (index.isInvalid() || index.isClosed() || table == null
                    || !table.getIndexes().contains(index)) {
                throw DbException.get(ErrorCode.GENERAL_ERROR_1,
                        "Imported index build failed: " + index.getName());
            }
            table.checkIndexAccessGate();
        }
        trackedIndexes.clear();
    }

    private void executeSetval(String sql) {
        Matcher m = SETVAL.matcher(sql);
        if (!m.matches()) {
            executeSql(sql);
            return;
        }
        String seqLiteral = unquoteSqlString(m.group(1));
        long value;
        try {
            value = Long.parseLong(m.group(2));
        } catch (NumberFormatException e) {
            throw DbException.getInvalidValueException("setval value", m.group(2));
        }
        boolean isCalled = m.group(3) == null || Boolean.parseBoolean(m.group(3));
        Sequence sequence = resolveSequence(seqLiteral);
        AlterSequence command = new AlterSequence(session, sequence.getSchema());
        command.setSequence(sequence);
        command.setSetval(value, isCalled);
        try {
            session.checkDdlAllowed(command);
            executeCommand(command);
        } catch (DbException e) {
            throw e.addSQL(sql);
        }
    }

    private Sequence resolveSequence(String literal) {
        List<String> parts = parseQualifiedIdentifier(literal);
        String seqName = parts.get(parts.size() - 1);
        Schema schema = resolveSchema(parts.size() > 1 ? parts.get(parts.size() - 2) : null);
        Sequence sequence = schema.findSequence(session, seqName);
        if (sequence == null) {
            sequence = schema.findSequence(session, StringUtils.toUpperEnglish(seqName));
        }
        if (sequence == null) {
            throw DbException.get(ErrorCode.SEQUENCE_NOT_FOUND_1, literal);
        }
        return sequence;
    }

    private void executeIdentityAdd(String sql) {
        Matcher m = IDENTITY_ADD.matcher(sql);
        if (!m.matches()) {
            executeSql(sql);
            return;
        }
        String tableName = m.group(1).trim();
        String columnName = m.group(2).trim();
        String body = m.group(3);
        Cursor cursor = new Cursor(body);
        String sequenceName = null;
        String options;
        try {
            cursor.skipWhitespace();
            if (cursor.readWord().equalsIgnoreCase("SEQUENCE")
                    && cursor.readWord().equalsIgnoreCase("NAME")) {
                sequenceName = cursor.readQualifiedIdentifierSql();
            }
            options = cursor.remaining().trim();
        } catch (RuntimeException e) {
            executeSql(sql);
            return;
        }
        if (sequenceName == null) {
            executeSql(sql);
            return;
        }
        String createSequence = "CREATE SEQUENCE IF NOT EXISTS " + sequenceName;
        if (!options.isEmpty()) {
            createSequence += " " + options;
        }
        String setDefault = "ALTER TABLE " + tableName + " ALTER COLUMN " + columnName
                + " SET DEFAULT NEXT VALUE FOR " + sequenceName;
        if (!session.isAutoCommit()) {
            executeSql(createSequence);
            executeSql(setDefault);
            return;
        }
        try {
            StatementBase command1 = (StatementBase) session.prepareStatement(createSequence);
            session.checkDdlAllowed(command1);
            executeUpdateWithRetry(command1);
            StatementBase command2 = (StatementBase) session.prepareStatement(setDefault);
            session.checkDdlAllowed(command2);
            executeUpdateWithRetry(command2);
            session.commit();
        } catch (DbException e) {
            try {
                session.rollback();
            } catch (Throwable ignore) {
            }
            throw e.addSQL(sql);
        }
    }

    private void executeCopy(ParsedStatement statement, PgDumpParser parser) {
        CopySpec spec = CopySpec.parse(statement.sql);
        Schema schema = resolveSchema(spec.schema);
        Table table = schema.findTableOrView(session, spec.table);
        if (table == null) {
            table = schema.findTableOrView(session, StringUtils.toUpperEnglish(spec.table));
        }
        if (table == null) {
            throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1,
                    spec.schema == null ? spec.table : spec.schema + "." + spec.table);
        }
        Column[] columns = table.getColumns();
        if (spec.columns != null) {
            columns = new Column[spec.columns.size()];
            for (int i = 0; i < columns.length; i++) {
                columns[i] = resolveColumn(table, spec.columns.get(i));
            }
        }
        Copy copy = new Copy(session);
        copy.setTable(table);
        copy.setColumns(columns);
        copy.setTo(false);
        copy.setFormat(spec.csv ? Copy.FORMAT_CSV : Copy.FORMAT_TEXT);
        if (spec.delimiter != null) {
            copy.setDelimiter(spec.delimiter);
        }
        if (spec.nullString != null) {
            copy.setNullString(spec.nullString);
        }
        if (spec.csv) {
            copy.setNullString(spec.nullString != null ? spec.nullString : "");
        }
        if (spec.headerLines > 0) {
            copy.setHeaderLines(spec.headerLines);
        }
        copy.setInputReader(parser.copyDataReader(spec.csv));
        copy.update();
        if (session.isAutoCommit()) {
            session.commit();
        }
        statementCount++;
    }

    private static Column resolveColumn(Table table, String name) {
        Column column = table.findColumn(name);
        if (column != null) {
            return column;
        }
        String upper = StringUtils.toUpperEnglish(name);
        column = table.findColumn(upper);
        if (column != null) {
            return column;
        }
        for (Column c : table.getColumns()) {
            if (table.getDatabase().equalsIdentifiers(c.getName(), name)) {
                return c;
            }
        }
        throw DbException.get(ErrorCode.COLUMN_NOT_FOUND_1, name);
    }

    private Schema resolveSchema(String schemaName) {
        Database db = session.getDatabase();
        if (schemaName == null) {
            schemaName = session.getCurrentSchemaName();
        }
        Schema schema = db.findSchema(session, schemaName);
        if (schema == null) {
            schema = db.findSchema(session, StringUtils.toUpperEnglish(schemaName));
        }
        if (schema == null) {
            throw DbException.get(ErrorCode.SCHEMA_NOT_FOUND_1, schemaName);
        }
        return schema;
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static String unquoteSqlString(String s) {
        return s.replace("''", "'");
    }

    private static List<String> parseQualifiedIdentifier(String literal) {
        Cursor cursor = new Cursor(literal);
        List<String> parts = new ArrayList<>();
        try {
            cursor.skipWhitespace();
            while (true) {
                parts.add(cursor.readIdentifier());
                cursor.skipWhitespace();
                if (!cursor.readIf('.')) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            parts.clear();
            parts.add(literal);
        }
        return parts;
    }

    private static String toSqlIdentifier(String literal) {
        List<String> parts = parseQualifiedIdentifier(literal);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append('.');
            }
            sb.append(SQLParserBase.quoteIdentifier(parts.get(i)));
        }
        return sb.toString();
    }

    private static final class CopySpec {
        String schema;
        String table;
        List<String> columns;
        boolean csv;
        String delimiter;
        String nullString;
        int headerLines;

        static CopySpec parse(String sql) {
            Cursor c = new Cursor(sql);
            CopySpec spec = new CopySpec();
            c.skipWhitespace();
            if (!c.readWord().equalsIgnoreCase("COPY")) {
                throw DbException.getSyntaxError(sql, 0);
            }
            List<String> name = c.readQualifiedIdentifierParts();
            if (name.size() == 1) {
                spec.table = name.get(0);
            } else {
                spec.schema = name.get(name.size() - 2);
                spec.table = name.get(name.size() - 1);
            }
            c.skipWhitespace();
            if (c.peek() == '(') {
                c.read();
                spec.columns = new ArrayList<>();
                c.skipWhitespace();
                if (c.peek() != ')') {
                    while (true) {
                        spec.columns.add(c.readIdentifier());
                        c.skipWhitespace();
                        if (!c.readIf(',')) {
                            break;
                        }
                        c.skipWhitespace();
                    }
                }
                c.expect(')');
            }
            c.skipWhitespace();
            if (!c.readWord().equalsIgnoreCase("FROM")) {
                throw DbException.getSyntaxError(sql, 0);
            }
            c.skipWhitespace();
            if (!c.readWord().equalsIgnoreCase("STDIN")) {
                throw DbException.getSyntaxError(sql, 0);
            }
            c.skipWhitespace();
            if (c.readIfWord("WITH")) {
                c.skipWhitespace();
                c.expect('(');
                c.skipWhitespace();
                if (c.peek() != ')') {
                    while (true) {
                        String option = c.readWord().toUpperCase();
                        c.skipWhitespace();
                        if (option.equals("FORMAT")) {
                            String fmt = c.readWord();
                            if (fmt.equalsIgnoreCase("CSV")) {
                                spec.csv = true;
                            } else if (!fmt.equalsIgnoreCase("TEXT")) {
                                throw DbException.getUnsupportedException(
                                        "COPY FORMAT " + fmt + " in PostgreSQL dump");
                            }
                        } else if (option.equals("DELIMITER")) {
                            spec.delimiter = c.readStringValue();
                        } else if (option.equals("NULL")) {
                            spec.nullString = c.readStringValue();
                        } else if (option.equals("HEADER")) {
                            String value = c.readWord();
                            if (value.isEmpty() || value.equalsIgnoreCase("TRUE")) {
                                spec.headerLines = 1;
                            } else if (value.equalsIgnoreCase("FALSE")) {
                                spec.headerLines = 0;
                            } else {
                                try {
                                    spec.headerLines = Integer.parseInt(value);
                                } catch (NumberFormatException e) {
                                    throw DbException.getInvalidValueException("COPY HEADER", value);
                                }
                            }
                        } else {
                            throw DbException.getUnsupportedException(
                                    "COPY option " + option + " in PostgreSQL dump");
                        }
                        c.skipWhitespace();
                        if (!c.readIf(',')) {
                            break;
                        }
                        c.skipWhitespace();
                    }
                }
                c.expect(')');
            }
            c.skipWhitespace();
            if (c.peek() != -1) {
                throw DbException.getSyntaxError(sql, c.pos);
            }
            return spec;
        }
    }

    private static final class Cursor {
        private final String s;
        private int pos;

        Cursor(String s) {
            this.s = s;
        }

        void skipWhitespace() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        int peek() {
            return pos < s.length() ? s.charAt(pos) : -1;
        }

        int read() {
            return pos < s.length() ? s.charAt(pos++) : -1;
        }

        boolean readIf(char c) {
            if (peek() == c) {
                pos++;
                return true;
            }
            return false;
        }

        void expect(char c) {
            if (!readIf(c)) {
                throw DbException.getSyntaxError(s, pos);
            }
        }

        boolean readIfWord(String word) {
            int start = pos;
            String w = readWord();
            if (w.equalsIgnoreCase(word)) {
                return true;
            }
            pos = start;
            return false;
        }

        String readWord() {
            skipWhitespace();
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (Character.isLetterOrDigit(c) || c == '_') {
                    pos++;
                } else {
                    break;
                }
            }
            if (start == pos) {
                return "";
            }
            return s.substring(start, pos);
        }

        String readStringValue() {
            skipWhitespace();
            return readString();
        }

        String readString() {
            skipWhitespace();
            boolean escapeString = false;
            if ((peek() == 'E' || peek() == 'e') && pos + 1 < s.length()
                    && s.charAt(pos + 1) == '\'') {
                escapeString = true;
                pos++;
            }
            if (peek() != '\'') {
                String w = readWord();
                if (w.isEmpty()) {
                    throw DbException.getSyntaxError(s, pos);
                }
                return w;
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '\\' && escapeString && pos < s.length()) {
                    char e = s.charAt(pos++);
                    switch (e) {
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'v':
                        sb.append('\u000b');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    default:
                        sb.append(e);
                        break;
                    }
                } else if (c == '\'') {
                    if (peek() == '\'') {
                        sb.append('\'');
                        pos++;
                    } else {
                        return sb.toString();
                    }
                } else {
                    sb.append(c);
                }
            }
            throw DbException.getSyntaxError(s, pos);
        }

        String readIdentifier() {
            skipWhitespace();
            if (peek() == '"') {
                pos++;
                StringBuilder sb = new StringBuilder();
                while (pos < s.length()) {
                    char c = s.charAt(pos++);
                    if (c == '"') {
                        if (peek() == '"') {
                            sb.append('"');
                            pos++;
                        } else {
                            return sb.toString();
                        }
                    } else {
                        sb.append(c);
                    }
                }
                throw DbException.getSyntaxError(s, pos);
            }
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                    pos++;
                } else {
                    break;
                }
            }
            if (start == pos) {
                throw DbException.getSyntaxError(s, pos);
            }
            return StringUtils.toUpperEnglish(s.substring(start, pos));
        }

        List<String> readQualifiedIdentifierParts() {
            List<String> parts = new ArrayList<>();
            skipWhitespace();
            while (true) {
                parts.add(readIdentifier());
                skipWhitespace();
                if (!readIf('.')) {
                    break;
                }
                skipWhitespace();
            }
            return parts;
        }

        String readQualifiedIdentifierSql() {
            StringBuilder sb = new StringBuilder();
            skipWhitespace();
            while (true) {
                String part = readIdentifier();
                if (sb.length() > 0) {
                    sb.append('.');
                }
                sb.append(SQLParserBase.quoteIdentifier(part));
                skipWhitespace();
                if (!readIf('.')) {
                    break;
                }
                skipWhitespace();
            }
            return sb.toString();
        }

        String remaining() {
            return s.substring(pos);
        }
    }

    private static final class ParsedStatement {
        final String sql;
        final int line;
        final boolean copy;

        ParsedStatement(String sql, int line, boolean copy) {
            this.sql = sql;
            this.line = line;
            this.copy = copy;
        }
    }

    private static final class CharStream {
        private final Reader reader;
        private final ArrayDeque<Integer> pushback = new ArrayDeque<>();
        int lineNo = 1;

        CharStream(Reader reader) throws IOException {
            this.reader = reader;
            int c = reader.read();
            if (c >= 0 && c != '\uFEFF') {
                pushback.push(Integer.valueOf(c));
            }
        }

        int read() throws IOException {
            int c = pushback.isEmpty() ? reader.read() : pushback.pop().intValue();
            if (c == '\n') {
                lineNo++;
            }
            return c;
        }

        int peek() throws IOException {
            int c = read();
            if (c >= 0) {
                unread(c);
            }
            return c;
        }

        void unread(int c) {
            if (c < 0) {
                return;
            }
            if (c == '\n') {
                lineNo--;
            }
            pushback.push(Integer.valueOf(c));
        }
    }

    private static final class PgDumpParser {
        private final CharStream cs;
        private final StringBuilder statement = new StringBuilder();
        private int statementLine;
        private boolean hasContent;
        private boolean singleQuote;
        private boolean doubleQuote;
        private boolean escapeSingleQuote;
        private String dollarTag;
        private int blockCommentDepth;
        private boolean atLineStart = true;

        PgDumpParser(Reader reader) throws IOException {
            this.cs = new CharStream(reader);
        }

        ParsedStatement next() throws IOException {
            while (true) {
                int ci = cs.read();
                if (ci < 0) {
                    if (hasContent) {
                        String sql = statement.toString().trim();
                        int line = statementLine;
                        statement.setLength(0);
                        hasContent = false;
                        statementLine = 0;
                        if (!sql.isEmpty()) {
                            return new ParsedStatement(sql, line, isCopyFromStdin(sql));
                        }
                    }
                    return null;
                }
                char c = (char) ci;
                if (blockCommentDepth > 0) {
                    if (c == '/' && cs.peek() == '*') {
                        cs.read();
                        blockCommentDepth++;
                    } else if (c == '*' && cs.peek() == '/') {
                        cs.read();
                        blockCommentDepth--;
                    } else if (c == '\n') {
                        atLineStart = true;
                    }
                    continue;
                }
                if (dollarTag != null) {
                    if (c == '$' && matchesDollarTag()) {
                        append(dollarTag);
                        atLineStart = false;
                        dollarTag = null;
                    } else {
                        append(c);
                        if (c == '\n') {
                            atLineStart = true;
                        }
                    }
                    continue;
                }
                if (singleQuote) {
                    append(c);
                    if (escapeSingleQuote && c == '\\') {
                        int n = cs.read();
                        if (n >= 0) {
                            append((char) n);
                        }
                    } else if (c == '\'') {
                        if (cs.peek() == '\'') {
                            append((char) cs.read());
                        } else {
                            singleQuote = false;
                        }
                    }
                    if (c == '\n') {
                        atLineStart = true;
                    }
                    continue;
                }
                if (doubleQuote) {
                    append(c);
                    if (c == '"') {
                        if (cs.peek() == '"') {
                            append((char) cs.read());
                        } else {
                            doubleQuote = false;
                        }
                    }
                    if (c == '\n') {
                        atLineStart = true;
                    }
                    continue;
                }
                if (!hasContent && atLineStart) {
                    if (c == '\\') {
                        skipLine();
                        statement.setLength(0);
                        atLineStart = true;
                        continue;
                    }
                    if (c == '-' && cs.peek() == '-') {
                        cs.read();
                        skipLine();
                        statement.setLength(0);
                        atLineStart = true;
                        continue;
                    }
                }
                if (c == '\n') {
                    if (hasContent) {
                        append(c);
                    }
                    atLineStart = true;
                    continue;
                }
                if (Character.isWhitespace(c)) {
                    if (hasContent) {
                        append(c);
                    }
                    continue;
                }
                atLineStart = false;
                if (c == '-' && cs.peek() == '-') {
                    cs.read();
                    skipLine();
                    if (hasContent) {
                        append(' ');
                    }
                    continue;
                }
                if (c == '/' && cs.peek() == '*') {
                    cs.read();
                    blockCommentDepth = 1;
                    if (hasContent) {
                        append(' ');
                    }
                    continue;
                }
                if (c == '\'') {
                    singleQuote = true;
                    escapeSingleQuote = isEscapeStringPrefix();
                    append(c);
                    markContent();
                    continue;
                }
                if (c == '"') {
                    doubleQuote = true;
                    append(c);
                    markContent();
                    continue;
                }
                if (c == '$') {
                    String tag = tryDollarTag();
                    if (tag != null) {
                        dollarTag = tag;
                        append(tag);
                        markContent();
                        continue;
                    }
                }
                if (c == ';') {
                    String sql = statement.toString().trim();
                    int line = statementLine;
                    statement.setLength(0);
                    hasContent = false;
                    statementLine = 0;
                    if (!sql.isEmpty()) {
                        boolean copy = isCopyFromStdin(sql);
                        if (copy) {
                            // pg_dump puts COPY header on its own line; data starts on the next line.
                            skipLine();
                            atLineStart = true;
                        }
                        return new ParsedStatement(sql, line, copy);
                    }
                    continue;
                }
                append(c);
                markContent();
            }
        }

        private void append(char c) {
            if (statement.length() >= MAX_STATEMENT_CHARS) {
                throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, "PostgreSQL dump statement",
                        "statement exceeds " + MAX_STATEMENT_CHARS + " characters");
            }
            statement.append(c);
        }

        private void append(String s) {
            if (statement.length() + s.length() > MAX_STATEMENT_CHARS) {
                throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, "PostgreSQL dump statement",
                        "statement exceeds " + MAX_STATEMENT_CHARS + " characters");
            }
            statement.append(s);
        }

        private void skipLine() throws IOException {
            while (true) {
                int c = cs.read();
                if (c < 0) {
                    return;
                }
                if (c == '\n') {
                    return;
                }
            }
        }

        private boolean isEscapeStringPrefix() {
            int len = statement.length();
            if (len == 0) {
                return false;
            }
            char last = statement.charAt(len - 1);
            if (last != 'E' && last != 'e') {
                return false;
            }
            return len == 1 || !isIdentifierChar(statement.charAt(len - 2));
        }

        private boolean matchesDollarTag() throws IOException {
            for (int i = 1; i < dollarTag.length(); i++) {
                int c = cs.read();
                if (c < 0 || c != dollarTag.charAt(i)) {
                    StringBuilder consumed = new StringBuilder();
                    if (c >= 0) {
                        consumed.append((char) c);
                    }
                    for (int j = i - 1; j >= 1; j--) {
                        consumed.append(dollarTag.charAt(j));
                    }
                    for (int j = 0; j < consumed.length(); j++) {
                        cs.unread(consumed.charAt(j));
                    }
                    return false;
                }
            }
            return true;
        }

        private String tryDollarTag() throws IOException {
            if (!statement.isEmpty()
                    && isIdentifierChar(statement.charAt(statement.length() - 1))) {
                return null;
            }
            int c = cs.read();
            if (c < 0) {
                return null;
            }
            if (c == '$') {
                return "$$";
            }
            if (!(Character.isLetter(c) || c == '_')) {
                cs.unread(c);
                return null;
            }
            StringBuilder tag = new StringBuilder("$");
            tag.append((char) c);
            while (true) {
                c = cs.read();
                if (c < 0) {
                    for (int i = tag.length() - 1; i >= 1; i--) {
                        cs.unread(tag.charAt(i));
                    }
                    return null;
                }
                if (c == '$') {
                    tag.append('$');
                    return tag.toString();
                }
                if ((Character.isLetterOrDigit(c) || c == '_')
                        && tag.length() <= MAX_DOLLAR_TAG_CHARS) {
                    tag.append((char) c);
                } else {
                    cs.unread(c);
                    for (int i = tag.length() - 1; i >= 1; i--) {
                        cs.unread(tag.charAt(i));
                    }
                    return null;
                }
            }
        }

        private void markContent() {
            if (!hasContent) {
                hasContent = true;
                statementLine = cs.lineNo;
            }
        }

        private static boolean isCopyFromStdin(String sql) {
            List<String> tokens = tokenizeTopLevel(sql);
            if (tokens.isEmpty() || !"COPY".equalsIgnoreCase(tokens.get(0))) {
                return false;
            }
            for (int i = 1; i + 1 < tokens.size(); i++) {
                if ("FROM".equalsIgnoreCase(tokens.get(i))
                        && "STDIN".equalsIgnoreCase(tokens.get(i + 1))) {
                    return true;
                }
            }
            return false;
        }

        Reader copyDataReader(boolean csv) {
            return new CopyBlockReader(this, csv);
        }

        int readRawChar() throws IOException {
            return cs.read();
        }

        void unreadRawChar(int c) {
            cs.unread(c);
        }
    }

    private static final class CopyBlockReader extends Reader {
        private final PgDumpParser parser;
        private final boolean csv;
        private boolean terminated;
        private boolean atLineStart = true;
        private boolean inQuotes;

        CopyBlockReader(PgDumpParser parser, boolean csv) {
            this.parser = parser;
            this.csv = csv;
        }

        private boolean tryTerminator() throws IOException {
            if (!atLineStart || (csv && inQuotes)) {
                return false;
            }
            int c = parser.readRawChar();
            if (c != '\\') {
                parser.unreadRawChar(c);
                return false;
            }
            int c2 = parser.readRawChar();
            if (c2 != '.') {
                parser.unreadRawChar(c2);
                parser.unreadRawChar(c);
                return false;
            }
            int c3 = parser.readRawChar();
            if (c3 == '\n') {
                terminated = true;
                return true;
            }
            if (c3 == '\r') {
                int c4 = parser.readRawChar();
                if (c4 >= 0 && c4 != '\n') {
                    parser.unreadRawChar(c4);
                }
                terminated = true;
                return true;
            }
            if (c3 < 0) {
                terminated = true;
                return true;
            }
            parser.unreadRawChar(c3);
            parser.unreadRawChar(c2);
            parser.unreadRawChar(c);
            return false;
        }

        private int readSingle() throws IOException {
            if (terminated) {
                return -1;
            }
            if (tryTerminator()) {
                return -1;
            }
            int c = parser.readRawChar();
            if (c < 0) {
                throw new IOException("unterminated COPY data block; missing \\.");
            }
            if (csv && c == '"') {
                inQuotes = !inQuotes;
            }
            if (c == '\n' || c == '\r') {
                atLineStart = true;
            } else {
                atLineStart = false;
            }
            return c;
        }

        @Override
        public int read(char[] cbuf, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            int count = 0;
            while (count < len) {
                int c = readSingle();
                if (c < 0) {
                    break;
                }
                cbuf[off + count++] = (char) c;
            }
            return count == 0 ? -1 : count;
        }

        @Override
        public void close() {
            // Do not close the underlying dump reader.
        }
    }
}
