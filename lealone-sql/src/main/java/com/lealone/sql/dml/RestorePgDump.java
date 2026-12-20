/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.common.util.StringUtils;
import com.lealone.db.Database;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.schema.Schema;
import com.lealone.db.schema.Sequence;
import com.lealone.db.session.ServerSession;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.StatementBase;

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

    private static final Pattern OWNER_TO = Pattern.compile("(?is)^ALTER\\s+.*\\bOWNER\\s+TO\\b.*$");
    private static final Pattern OWNED_BY = Pattern
            .compile("(?is)^ALTER\\s+SEQUENCE\\b.*\\bOWNED\\s+BY\\b.*$");
    private static final Pattern SET_CONFIG = Pattern
            .compile("(?is)^SELECT\\s+(?:PG_CATALOG\\.)?SET_CONFIG\\s*\\(.*");
    private static final Pattern SETVAL = Pattern.compile(
            "(?is)^SELECT\\s+(?:PG_CATALOG\\.)?SETVAL\\s*\\(\\s*'((?:[^']|'')*)'\\s*(?:::\\s*(?:PG_CATALOG\\.)?REGCLASS)?\\s*,\\s*(-?\\d+)\\s*(?:,\\s*(TRUE|FALSE))?\\s*\\)\\s*$");
    private static final Pattern NEXTVAL = Pattern.compile(
            "(?is)nextval\\s*\\(\\s*'((?:[^']|'')*)'\\s*::\\s*(?:PG_CATALOG\\.)?REGCLASS\\s*\\)");
    private static final Pattern IDENTITY_ADD = Pattern.compile(
            "(?is)^ALTER\\s+TABLE\\s+(?:ONLY\\s+)?(.+?)\\s+ALTER\\s+COLUMN\\s+(\"(?:[^\"]|\"\")+\"|\\S+)\\s+ADD\\s+GENERATED\\s+(?:ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\s*\\((.*)\\)\\s*$");
    private static final Pattern CREATE_SCHEMA = Pattern
            .compile("(?is)^CREATE\\s+SCHEMA\\s+(?!IF\\s+NOT\\s+EXISTS\\b)(.*)$");

    private String fileName;
    private int statementCount;
    private int ignoredCount;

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
        Path path = Paths.get(fileName).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw DbException.get(ErrorCode.FILE_NOT_FOUND_1, fileName);
        }
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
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
                    throw e.addSQL("-- PostgreSQL dump line " + statement.line + ": " + statement.sql);
                }
            }
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
        if (ignoredCount > 0) {
            logger.info("PostgreSQL dump imported {} statements ({} non-data statements ignored)",
                    statementCount, ignoredCount);
        }
        return statementCount;
    }

    private void executeStatement(String sql) {
        String trimmed = sql.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        String upper = StringUtils.toUpperEnglish(trimmed);
        if (upper.startsWith("SET ")) {
            ignoredCount++;
            return;
        }
        if (SET_CONFIG.matcher(trimmed).matches()) {
            ignoredCount++;
            return;
        }
        if (OWNER_TO.matcher(trimmed).matches()) {
            ignoredCount++;
            return;
        }
        if (OWNED_BY.matcher(trimmed).matches()) {
            ignoredCount++;
            return;
        }
        if (upper.startsWith("GRANT ") || upper.startsWith("REVOKE ")) {
            ignoredCount++;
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

    private String translateSql(String sql) {
        Matcher schemaMatcher = CREATE_SCHEMA.matcher(sql);
        if (schemaMatcher.matches()) {
            sql = "CREATE SCHEMA IF NOT EXISTS " + schemaMatcher.group(1);
        }
        if (StringUtils.toUpperEnglish(sql).startsWith("CREATE INDEX")
                || StringUtils.toUpperEnglish(sql).startsWith("CREATE UNIQUE INDEX")) {
            sql = stripIndexPredicate(sql);
        }
        Matcher nextvalMatcher = NEXTVAL.matcher(sql);
        if (nextvalMatcher.find()) {
            StringBuffer sb = new StringBuffer();
            do {
                String literal = unquoteSqlString(nextvalMatcher.group(1));
                nextvalMatcher.appendReplacement(sb,
                        Matcher.quoteReplacement("NEXT VALUE FOR " + toSqlIdentifier(literal)));
            } while (nextvalMatcher.find());
            nextvalMatcher.appendTail(sb);
            sql = sb.toString();
        }
        return sql;
    }

    private String stripIndexPredicate(String sql) {
        int where = findTopLevelWhere(sql);
        if (where < 0) {
            return sql;
        }
        String stripped = sql.substring(0, where).trim();
        logger.warn("PostgreSQL partial index predicate ignored during import: {}", stripped);
        return stripped;
    }

    private static int findTopLevelWhere(String sql) {
        int depth = 0;
        boolean single = false;
        boolean dbl = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (single) {
                if (c == '\'') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        single = false;
                    }
                } else if (c == '\\' && i + 1 < sql.length()) {
                    i++;
                }
                continue;
            }
            if (dbl) {
                if (c == '"') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '"') {
                        i++;
                    } else {
                        dbl = false;
                    }
                }
                continue;
            }
            if (c == '\'') {
                single = true;
            } else if (c == '"') {
                dbl = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && (c == 'W' || c == 'w') && i + 5 <= sql.length()
                    && sql.regionMatches(true, i, "WHERE", 0, 5)
                    && (i == 0 || !isIdentifierChar(sql.charAt(i - 1)))
                    && (i + 5 == sql.length() || !isIdentifierChar(sql.charAt(i + 5)))) {
                return i;
            }
        }
        return -1;
    }

    private void executeSql(String sql) {
        try {
            StatementBase command = (StatementBase) session.prepareStatement(sql);
            session.checkDdlAllowed(command);
            if (command.isQuery()) {
                command.queryNoCache(0);
            } else {
                command.update();
            }
            if (session.isAutoCommit()) {
                session.commit();
            }
        } catch (DbException e) {
            throw e.addSQL(sql);
        }
    }

    private void executeSetval(String sql) {
        Matcher m = SETVAL.matcher(sql);
        if (!m.matches()) {
            executeSql(sql);
            return;
        }
        String seqLiteral = unquoteSqlString(m.group(1));
        long value = Long.parseLong(m.group(2));
        boolean isCalled = m.group(3) == null || Boolean.parseBoolean(m.group(3));
        Sequence sequence = resolveSequence(seqLiteral);
        long increment = sequence.getIncrement(session);
        long next = isCalled ? value + increment : value;
        executeSql("ALTER SEQUENCE " + toSqlIdentifier(seqLiteral) + " RESTART WITH " + next);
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
        executeSql(createSequence);
        executeSql("ALTER TABLE " + tableName + " ALTER COLUMN " + columnName
                + " SET DEFAULT NEXT VALUE FOR " + sequenceName);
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
        copy.setInputReader(parser.copyDataReader());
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
            String p = parts.get(i);
            if (isSimpleIdentifier(p)) {
                sb.append(p);
            } else {
                sb.append('"').append(p.replace("\"", "\"\"")).append('"');
            }
        }
        return sb.toString();
    }

    private static boolean isSimpleIdentifier(String s) {
        if (s.isEmpty() || !(Character.isLetter(s.charAt(0)) || s.charAt(0) == '_')) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            if (!isIdentifierChar(s.charAt(i))) {
                return false;
            }
        }
        return true;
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
                if (c == '\'') {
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
                if (isSimpleIdentifier(part)) {
                    sb.append(part);
                } else {
                    sb.append('"').append(part.replace("\"", "\"\"")).append('"');
                }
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

    private static final class PgDumpParser {
        private final BufferedReader reader;
        private final StringBuilder statement = new StringBuilder();
        private int lineNo;
        private int statementLine;
        private boolean hasContent;
        private boolean singleQuote;
        private boolean doubleQuote;
        private boolean escapeSingleQuote;
        private String dollarTag;
        private int blockCommentDepth;

        PgDumpParser(BufferedReader reader) {
            this.reader = reader;
        }

        private String readLine() throws IOException {
            String line = reader.readLine();
            if (line != null) {
                lineNo++;
            }
            return line;
        }

        ParsedStatement next() throws IOException {
            while (true) {
                String line = readLine();
                if (line == null) {
                    if (hasContent) {
                        String sql = statement.toString().trim();
                        statement.setLength(0);
                        hasContent = false;
                        if (!sql.isEmpty()) {
                            return new ParsedStatement(sql, statementLine,
                                    isCopyFromStdin(sql));
                        }
                    }
                    return null;
                }
                if (!hasContent && !singleQuote && !doubleQuote && dollarTag == null
                        && blockCommentDepth == 0) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("--") || trimmed.startsWith("\\")) {
                        continue;
                    }
                }
                for (int i = 0; i < line.length(); i++) {
                    char c = line.charAt(i);
                    if (blockCommentDepth > 0) {
                        if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '*') {
                            blockCommentDepth++;
                            i++;
                        } else if (c == '*' && i + 1 < line.length()
                                && line.charAt(i + 1) == '/') {
                            blockCommentDepth--;
                            i++;
                        }
                        continue;
                    }
                    if (dollarTag != null) {
                        if (c == '$' && line.startsWith(dollarTag, i)) {
                            statement.append(dollarTag);
                            hasContent = true;
                            i += dollarTag.length() - 1;
                            dollarTag = null;
                        } else {
                            statement.append(c);
                        }
                        continue;
                    }
                    if (singleQuote) {
                        statement.append(c);
                        if (escapeSingleQuote && c == '\\') {
                            if (i + 1 < line.length()) {
                                statement.append(line.charAt(++i));
                            }
                        } else if (c == '\'') {
                            if (i + 1 < line.length() && line.charAt(i + 1) == '\'') {
                                statement.append(line.charAt(++i));
                            } else {
                                singleQuote = false;
                            }
                        }
                        continue;
                    }
                    if (doubleQuote) {
                        statement.append(c);
                        if (c == '"') {
                            if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                                statement.append(line.charAt(++i));
                            } else {
                                doubleQuote = false;
                            }
                        }
                        continue;
                    }
                    if (c == '-' && i + 1 < line.length() && line.charAt(i + 1) == '-') {
                        break;
                    }
                    if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '*') {
                        blockCommentDepth = 1;
                        i++;
                        statement.append(' ');
                        continue;
                    }
                    if (c == '\'') {
                        singleQuote = true;
                        escapeSingleQuote = isEscapeStringPrefix(line, i);
                        statement.append(c);
                        markContent();
                        continue;
                    }
                    if (c == '"') {
                        doubleQuote = true;
                        statement.append(c);
                        markContent();
                        continue;
                    }
                    if (c == '$') {
                        String tag = readDollarTag(line, i);
                        if (tag != null) {
                            dollarTag = tag;
                            statement.append(tag);
                            hasContent = true;
                            i += tag.length() - 1;
                            continue;
                        }
                    }
                    if (c == ';') {
                        String sql = statement.toString().trim();
                        int lineStart = statementLine;
                        statement.setLength(0);
                        hasContent = false;
                        statementLine = 0;
                        if (!sql.isEmpty()) {
                            return new ParsedStatement(sql, lineStart, isCopyFromStdin(sql));
                        }
                        continue;
                    }
                    statement.append(c);
                    if (!Character.isWhitespace(c)) {
                        markContent();
                    }
                }
                if (hasContent) {
                    statement.append('\n');
                }
            }
        }

        private void markContent() {
            if (!hasContent) {
                hasContent = true;
                statementLine = lineNo;
            }
        }

        private static boolean isEscapeStringPrefix(String line, int quoteIndex) {
            if (quoteIndex == 0) {
                return false;
            }
            char c = line.charAt(quoteIndex - 1);
            if (c != 'E' && c != 'e') {
                return false;
            }
            return quoteIndex == 1 || !isIdentifierChar(line.charAt(quoteIndex - 2));
        }

        private static String readDollarTag(String line, int dollarIndex) {
            int j = dollarIndex + 1;
            while (j < line.length()) {
                char c = line.charAt(j);
                if (Character.isLetterOrDigit(c) || c == '_') {
                    j++;
                } else {
                    break;
                }
            }
            if (j >= line.length() || line.charAt(j) != '$') {
                return null;
            }
            if (j > dollarIndex + 1) {
                char first = line.charAt(dollarIndex + 1);
                if (!(Character.isLetter(first) || first == '_')) {
                    return null;
                }
            }
            return line.substring(dollarIndex, j + 1);
        }

        private static boolean isCopyFromStdin(String sql) {
            String upper = StringUtils.toUpperEnglish(sql);
            return upper.startsWith("COPY ") && upper.contains(" FROM STDIN");
        }

        Reader copyDataReader() {
            return new CopyBlockReader(this);
        }
    }

    private static final class CopyBlockReader extends Reader {
        private final PgDumpParser parser;
        private String current;
        private int pos;
        private boolean terminated;

        CopyBlockReader(PgDumpParser parser) {
            this.parser = parser;
        }

        private boolean refill() throws IOException {
            if (terminated) {
                return false;
            }
            while (current == null || pos >= current.length()) {
                String line = parser.readLine();
                if (line == null) {
                    throw new IOException("unterminated COPY data block; missing \\.");
                }
                if ("\\.".equals(line)) {
                    terminated = true;
                    current = null;
                    return false;
                }
                current = line + "\n";
                pos = 0;
                return true;
            }
            return true;
        }

        @Override
        public int read(char[] cbuf, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!refill()) {
                return -1;
            }
            int n = Math.min(len, current.length() - pos);
            current.getChars(pos, pos + n, cbuf, off);
            pos += n;
            return n;
        }

        @Override
        public void close() {
            // Do not close the underlying dump reader.
        }
    }
}
