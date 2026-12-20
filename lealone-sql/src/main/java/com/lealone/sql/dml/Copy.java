/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.sql.dml;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.util.StatementBuilder;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.api.Trigger;
import com.lealone.db.async.AsyncResult;
import com.lealone.db.auth.Right;
import com.lealone.db.lock.DbObjectLock;
import com.lealone.db.result.Result;
import com.lealone.db.row.Row;
import com.lealone.db.session.ServerSession;
import com.lealone.db.session.SessionStatus;
import com.lealone.db.table.Column;
import com.lealone.db.table.Table;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueNull;
import com.lealone.db.value.ValueString;
import com.lealone.sql.PreparedSQLStatement;
import com.lealone.sql.SQLStatement;
import com.lealone.sql.StatementBase;
import com.lealone.sql.executor.YieldableLoopUpdateBase;
import com.lealone.sql.expression.Expression;
import com.lealone.sql.expression.ValueExpression;
import com.lealone.sql.expression.function.JsonFunctionSupport;
import com.lealone.sql.query.Query;

/**
 * PostgreSQL compatible file-based {@code COPY table [(columns)] FROM 'file'}
 * and {@code COPY (query) TO 'file'}.
 */
public class Copy extends ManipulationStatement {

    public static final int FORMAT_TEXT = 0;
    public static final int FORMAT_CSV = 1;
    public static final int FORMAT_JSON = 2;

    public static final int ON_ERROR_STOP = 0;
    public static final int ON_ERROR_IGNORE = 1;
    public static final int ON_ERROR_SET_NULL = 2;

    private Table table;
    private Column[] columns;
    private Query query;
    private boolean to;
    private String fileName;
    private int format = FORMAT_TEXT;
    private int headerLines;
    private boolean delimiterSet;
    private char delimiter;
    private boolean nullStringSet;
    private String nullString;
    private int onError = ON_ERROR_STOP;
    private boolean onErrorSet;
    private boolean forceArray;
    private boolean forceArraySet;
    private boolean formatSet;
    private Reader inputReader;

    public Copy(ServerSession session) {
        super(session);
    }

    public void setTable(Table table) {
        this.table = table;
    }

    public void setColumns(Column[] columns) {
        this.columns = columns;
    }

    public void setQuery(Query query) {
        this.query = query;
    }

    public void setTo(boolean to) {
        this.to = to;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public void setInputReader(Reader inputReader) {
        this.inputReader = inputReader;
    }

    public void setFormat(int format) {
        this.format = format;
        this.formatSet = true;
    }

    public void setHeaderLines(int headerLines) {
        if (headerLines < 0) {
            throw DbException.getInvalidValueException("COPY HEADER", headerLines);
        }
        this.headerLines = headerLines;
    }

    public void setDelimiter(String delimiter) {
        if (delimiter == null || delimiter.length() != 1) {
            throw DbException.getInvalidValueException("COPY DELIMITER", delimiter);
        }
        this.delimiter = delimiter.charAt(0);
        this.delimiterSet = true;
    }

    public void setNullString(String nullString) {
        this.nullString = nullString;
        this.nullStringSet = true;
    }

    public void setOnError(int onError) {
        this.onError = onError;
        this.onErrorSet = true;
    }

    public void setForceArray(boolean forceArray) {
        this.forceArray = forceArray;
        this.forceArraySet = true;
    }

    @Override
    public int getType() {
        return SQLStatement.COPY;
    }

    @Override
    public boolean needRecompile() {
        return false;
    }

    @Override
    public PreparedSQLStatement prepare() {
        if (to) {
            if (query != null) {
                query.prepare();
            }
        } else if (columns == null) {
            columns = table.getColumns();
        }
        return this;
    }

    @Override
    public String getPlanSQL() {
        StatementBuilder buff = new StatementBuilder("COPY ");
        if (to) {
            buff.append('(').append(query.getPlanSQL()).append(") TO ");
        } else {
            buff.append(table.getSQL());
            if (columns != null) {
                buff.append('(');
                for (Column c : columns) {
                    buff.appendExceptFirst(", ");
                    buff.append(c.getSQL());
                }
                buff.append(')');
            }
            buff.append(" FROM ");
        }
        buff.append('\'').append(fileName == null ? "" : fileName).append('\'');
        return buff.toString();
    }

    @Override
    public int update() {
        if (to) {
            validateOptions();
            session.getUser().checkAdmin();
            return copyTo();
        }
        validateOptions();
        session.getUser().checkRight(table, Right.INSERT);
        session.getUser().checkAdmin();
        return copyFrom();
    }

    private char getDelimiter() {
        if (delimiterSet) {
            return delimiter;
        }
        return format == FORMAT_CSV ? ',' : '\t';
    }

    private String getNullString() {
        if (nullStringSet) {
            return nullString;
        }
        return format == FORMAT_CSV ? "" : "\\N";
    }

    private void validateOptions() {
        if (inputReader != null) {
            if (to) {
                throw DbException.getUnsupportedException("COPY TO reader is not supported");
            }
        } else if (fileName == null || fileName.length() == 0) {
            throw DbException.getInvalidValueException("COPY file name", fileName);
        }
        if (to && fileName != null && "STDOUT".equalsIgnoreCase(fileName)) {
            throw DbException.getUnsupportedException("COPY TO STDOUT is not supported");
        }
        if (!to && fileName != null && "STDIN".equalsIgnoreCase(fileName)) {
            throw DbException.getUnsupportedException("COPY FROM STDIN is not supported");
        }
        if (format == FORMAT_JSON) {
            if (!to) {
                throw DbException.getUnsupportedException("COPY FROM with FORMAT json");
            }
            if (headerLines > 0) {
                throw DbException.getUnsupportedException("COPY HEADER with FORMAT json");
            }
            if (delimiterSet) {
                throw DbException.getUnsupportedException("COPY DELIMITER with FORMAT json");
            }
            if (nullStringSet) {
                throw DbException.getUnsupportedException("COPY NULL with FORMAT json");
            }
            if (onErrorSet) {
                throw DbException.getUnsupportedException("COPY ON_ERROR with FORMAT json");
            }
        } else {
            if (forceArraySet) {
                throw DbException.getUnsupportedException(
                        "COPY FORCE_ARRAY is only supported with FORMAT json");
            }
            if (to && onErrorSet) {
                throw DbException.getUnsupportedException("COPY ON_ERROR is only supported with FROM");
            }
            if (to && headerLines > 1) {
                throw DbException.getInvalidValueException("COPY HEADER", headerLines);
            }
        }
        char d = getDelimiter();
        if (d == '\r' || d == '\n' || d == '\0') {
            throw DbException.getInvalidValueException("COPY DELIMITER", String.valueOf(d));
        }
        if (format == FORMAT_TEXT && d == '\\') {
            throw DbException.getInvalidValueException("COPY DELIMITER", String.valueOf(d));
        }
        if (format == FORMAT_CSV && d == '"') {
            throw DbException.getInvalidValueException("COPY DELIMITER", String.valueOf(d));
        }
        if (format != FORMAT_JSON) {
            String ns = getNullString();
            if (ns == null) {
                throw DbException.getInvalidValueException("COPY NULL", null);
            }
            if (ns.indexOf('\0') >= 0 || ns.indexOf('\n') >= 0 || ns.indexOf('\r') >= 0) {
                throw DbException.getInvalidValueException("COPY NULL",
                        ns.replace("\n", "\\n").replace("\r", "\\r"));
            }
            if (ns.indexOf(d) >= 0) {
                throw DbException.getInvalidValueException("COPY NULL (contains delimiter)", ns);
            }
            if (format == FORMAT_TEXT && ns.isEmpty()) {
                throw DbException.getInvalidValueException("COPY NULL for FORMAT text", ns);
            }
            if (format == FORMAT_CSV && ns.indexOf('"') >= 0) {
                // CSV 的 NULL 标记是不带引号的原始字段，包含引号时无法与带引号字段区分
                throw DbException.getInvalidValueException("COPY NULL for FORMAT csv",
                        ns.replace("\"", "\\\""));
            }
        }
    }

    // ---------------- file path validation ----------------

    private static final int MAX_COPY_ROW_CHARS = 16 * 1024 * 1024;

    private static int maxCopyRowChars() {
        long maxMemory = Runtime.getRuntime().maxMemory();
        if (maxMemory <= 0) {
            return MAX_COPY_ROW_CHARS;
        }
        long limit = maxMemory / 64;
        if (limit < 1024 * 1024) {
            limit = 1024 * 1024;
        } else if (limit > MAX_COPY_ROW_CHARS) {
            limit = MAX_COPY_ROW_CHARS;
        }
        return (int) limit;
    }
    private static final String[] COPY_DIR_PROPERTIES = { "lealone.copy.dir",
            "lealone.copy.base.dir", "lealone.copy.root", "lealone.copy.directory" };

    private static String getConfiguredCopyDir() {
        for (String key : COPY_DIR_PROPERTIES) {
            String v = System.getProperty(key);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    private Path resolveCopyPath(String name, boolean forWrite) {
        if (name == null || name.isEmpty()) {
            throw DbException.getInvalidValueException("COPY file name", name);
        }
        if (name.indexOf('\0') >= 0) {
            throw DbException.getInvalidValueException("COPY file name", name);
        }
        if (name.startsWith("classpath:") || name.startsWith("file:")
                || name.startsWith("http:") || name.startsWith("https:")) {
            throw DbException.getInvalidValueException("COPY file path (scheme not allowed)",
                    name);
        }
        Path input;
        try {
            input = Paths.get(name);
        } catch (InvalidPathException e) {
            throw DbException.getInvalidValueException("COPY file name", name);
        }
        for (Path part : input) {
            if ("..".equals(part.toString())) {
                throw DbException.getInvalidValueException("COPY file path (traversal)",
                        name);
            }
        }
        Path baseReal = null;
        String configured = getConfiguredCopyDir();
        if (configured != null) {
            Path base;
            try {
                base = Paths.get(configured).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                throw DbException.getInvalidValueException("COPY directory property", configured);
            }
            if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(base)) {
                throw DbException.getInvalidValueException("COPY directory property", configured);
            }
            try {
                baseReal = base.toRealPath();
            } catch (IOException e) {
                throw DbException.convertIOException(e, configured);
            }
        }
        Path abs;
        if (input.isAbsolute()) {
            abs = input.normalize();
        } else if (baseReal != null) {
            abs = baseReal.resolve(input).normalize();
        } else {
            abs = input.toAbsolutePath().normalize();
        }
        checkNoSymlinkComponents(abs, name);
        Path canonical = canonicalCopyPath(abs);
        if (baseReal != null && !canonical.startsWith(baseReal)) {
            throw DbException.getInvalidValueException(
                    "COPY file path (outside allowed directory)", name);
        }
        if (forWrite) {
            if (Files.exists(canonical, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(canonical, LinkOption.NOFOLLOW_LINKS)) {
                    throw DbException.getInvalidValueException("COPY target file", name);
                }
            }
            Path parent = canonical.getParent();
            if (parent != null && Files.exists(parent, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                throw DbException.getInvalidValueException("COPY target directory",
                        parent.toString());
            }
        } else {
            if (!Files.exists(canonical, LinkOption.NOFOLLOW_LINKS)) {
                throw DbException.get(ErrorCode.FILE_NOT_FOUND_1, name);
            }
            if (Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(canonical, LinkOption.NOFOLLOW_LINKS)) {
                throw DbException.getInvalidValueException("COPY source file", name);
            }
        }
        return canonical;
    }

    private static void checkNoSymlinkComponents(Path abs, String originalName) {
        Path cur = abs.getRoot();
        for (Path part : abs) {
            cur = cur == null ? part : cur.resolve(part);
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cur)) {
                throw DbException.getInvalidValueException(
                        "COPY file path (symlink not allowed)", originalName);
            }
        }
    }

    private static Path canonicalCopyPath(Path abs) {
        Path cur = abs;
        Deque<Path> tail = new ArrayDeque<>();
        while (cur != null && !Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
            Path fileName = cur.getFileName();
            if (fileName != null) {
                tail.addFirst(fileName);
            }
            cur = cur.getParent();
        }
        if (cur == null) {
            return abs;
        }
        Path real;
        try {
            real = cur.toRealPath();
        } catch (IOException e) {
            throw DbException.convertIOException(e, cur.toString());
        }
        for (Path part : tail) {
            real = real.resolve(part);
        }
        return real;
    }

    // 文件身份快照：尽量缩小“检查完路径到真正 open/move 之间被替换”的 TOCTOU 窗口。
    // Java 路径 API 没有 openat/renameat 那样直接比较打开后的 fd 身份，所以这里只能做
    // best-effort：优先比较 Unix fileKey(dev+ino)，不支持 fileKey 时退化为路径+大小+mtime。
    // 极端并发替换的窗口仍然存在，真正的内核级无竞争需要使用 SecureDirectoryStream 等。
    private static final class FileIdentity {
        final Path path;
        final Object fileKey;
        final long size;
        final long lastModified;
        final boolean regular;

        FileIdentity(Path path, BasicFileAttributes attrs) {
            this.path = path;
            this.fileKey = attrs.fileKey();
            this.size = attrs.size();
            this.lastModified = attrs.lastModifiedTime().toMillis();
            this.regular = attrs.isRegularFile() && !attrs.isSymbolicLink();
        }
    }

    private static final class DirIdentity {
        final Path path;
        final Path realPath;
        final Object fileKey;
        final long lastModified;

        DirIdentity(Path path, Path realPath, BasicFileAttributes attrs) {
            this.path = path;
            this.realPath = realPath;
            this.fileKey = attrs.fileKey();
            this.lastModified = attrs.lastModifiedTime().toMillis();
        }
    }

    private static FileIdentity captureFileIdentity(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
            throw new IOException("Not a regular file: " + path);
        }
        return new FileIdentity(path, attrs);
    }

    private static boolean sameFileIdentity(FileIdentity expected, FileIdentity current) {
        if (expected == null || current == null || !expected.regular || !current.regular) {
            return false;
        }
        if (expected.fileKey != null && current.fileKey != null) {
            return expected.fileKey.equals(current.fileKey);
        }
        // 不支持 fileKey 的文件系统上，rename 之后临时文件路径已经变成目标路径；
        // 这里不能比较 path，只比较文件类型/大小/mtime（调用方已经单独校验过路径）。
        return expected.size == current.size && expected.lastModified == current.lastModified;
    }

    private static DirIdentity captureDirIdentity(Path dir) throws IOException {
        if (dir == null) {
            return null;
        }
        BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
            throw new IOException("Not a directory: " + dir);
        }
        return new DirIdentity(dir, dir.toRealPath(), attrs);
    }

    private static boolean sameDirIdentity(DirIdentity expected, Path dir) {
        return sameDirIdentity(expected, dir, false);
    }

    private static boolean sameDirIdentity(DirIdentity expected, Path dir, boolean checkMtime) {
        if (expected == null) {
            return dir == null;
        }
        if (dir == null) {
            return false;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                return false;
            }
            if (expected.fileKey != null && attrs.fileKey() != null) {
                return expected.fileKey.equals(attrs.fileKey());
            }
            if (!expected.path.equals(dir) || !expected.realPath.equals(dir.toRealPath())) {
                return false;
            }
            // COPY TO 创建临时文件/rename 会改变父目录 mtime，不能检查；
            // COPY FROM 读取过程中父目录不应变化，继续校验 mtime。
            return !checkMtime || expected.lastModified == attrs.lastModifiedTime().toMillis();
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static void verifyDirIdentity(DirIdentity expected, Path dir, String originalName) {
        verifyDirIdentity(expected, dir, originalName, false);
    }

    private static void verifyDirIdentity(DirIdentity expected, Path dir, String originalName,
            boolean checkMtime) {
        if (!sameDirIdentity(expected, dir, checkMtime)) {
            throw DbException.getInvalidValueException("COPY target directory",
                    dir != null ? dir.toString() : originalName);
        }
    }

    private static boolean isRowLevelError(Throwable t) {
        try {
            int code = DbException.convert(t).getErrorCode();
            // 22xxx data exceptions and 23xxx integrity constraint violations are row-level errors.
            return code >= 22000 && code < 24000;
        } catch (Throwable e) {
            return false;
        }
    }

    // ---------------- COPY FROM ----------------

    private interface RowSource {
        Expression[] next() throws IOException;
    }

    private int copyFrom() {
        Column[] targetColumns = columns != null ? columns : table.getColumns();
        char delim = getDelimiter();
        String nullStr = getNullString();
        boolean ignore = onError == ON_ERROR_IGNORE;
        if (inputReader != null) {
            try (CopyCharReader reader = new CopyCharReader(inputReader, 8192)) {
                return copyFromReader(reader, targetColumns, delim, nullStr, ignore);
            } catch (IOException e) {
                throw DbException.convertIOException(e, fileName);
            }
        }
        Path file = resolveCopyPath(fileName, false);
        FileIdentity expectedFile;
        DirIdentity expectedDir;
        try {
            expectedFile = captureFileIdentity(file);
            expectedDir = captureDirIdentity(file.getParent());
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            // 尽量缩小解析路径与真正打开文件之间的 TOCTOU 窗口：
            // 打开后再验证路径/父目录身份以及文件身份，变了就拒绝已打开的句柄。
            Path revalidated = resolveCopyPath(fileName, false);
            if (!revalidated.equals(file)) {
                throw DbException.getInvalidValueException("COPY source file", fileName);
            }
            if (!sameDirIdentity(expectedDir, file.getParent(), true)) {
                throw DbException.getInvalidValueException("COPY source directory", fileName);
            }
            FileIdentity opened = captureFileIdentity(file);
            if (!sameFileIdentity(expectedFile, opened)) {
                throw DbException.getInvalidValueException("COPY source file", fileName);
            }
            if (channel.size() != opened.size) {
                throw DbException.getInvalidValueException("COPY source file", fileName);
            }
            try (CopyCharReader reader = new CopyCharReader(new InputStreamReader(
                    Channels.newInputStream(channel), StandardCharsets.UTF_8), 8192)) {
                return copyFromReader(reader, targetColumns, delim, nullStr, ignore);
            }
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
    }

    private int copyFromReader(CopyCharReader reader, Column[] targetColumns, char delim,
            String nullStr, boolean ignore) throws IOException {
        Insert insert = new Insert(session);
        insert.setTable(table);
        insert.setColumns(targetColumns);
        RowSource source;
        if (format == FORMAT_CSV) {
            source = new CsvRowSource(
                    new CsvRowReader(reader, delim, nullStr, maxFieldCount(targetColumns.length)),
                    targetColumns);
        } else {
            source = new TextRowSource(reader, targetColumns, delim, nullStr);
        }
        CopyFromYieldable yieldable = new CopyFromYieldable(insert, table, targetColumns, source,
                ignore);
        return syncExecute(yieldable);
    }

    private final class TextRowSource implements RowSource {
        private final CopyCharReader reader;
        private final Column[] targetColumns;
        private final char delim;
        private final String nullStr;
        private int lineNo;

        TextRowSource(CopyCharReader reader, Column[] targetColumns, char delim, String nullStr)
                throws IOException {
            this.reader = reader;
            this.targetColumns = targetColumns;
            this.delim = delim;
            this.nullStr = nullStr;
            for (int i = 0; i < headerLines; i++) {
                if (readTextLine(reader) == null) {
                    break;
                }
                lineNo++;
            }
        }

        @Override
        public Expression[] next() throws IOException {
            while (true) {
                String line = readTextLine(reader);
                if (line == null) {
                    return null;
                }
                lineNo++;
                List<String> fields = splitTextLine(line, delim, nullStr,
                        maxFieldCount(targetColumns.length));
                Expression[] row = createRow(targetColumns, fields, lineNo);
                if (row != null) {
                    return row;
                }
            }
        }
    }

    private final class CsvRowSource implements RowSource {
        private final CsvRowReader reader;
        private final Column[] targetColumns;
        private int rowNo;

        CsvRowSource(CsvRowReader reader, Column[] targetColumns) throws IOException {
            this.reader = reader;
            this.targetColumns = targetColumns;
            for (int i = 0; i < headerLines; i++) {
                if (reader.nextRow() == null) {
                    break;
                }
                rowNo++;
            }
        }

        @Override
        public Expression[] next() throws IOException {
            while (true) {
                List<String> fields = reader.nextRow();
                if (fields == null) {
                    return null;
                }
                rowNo++;
                Expression[] row = createRow(targetColumns, fields, rowNo);
                if (row != null) {
                    return row;
                }
            }
        }
    }

    // 解析时最多保留 expected+1 个字段：只要超过期望列数就一定是不匹配行，
    // 避免恶意行用海量分隔符撑爆字段列表内存（字段数 DoS）。
    private static int maxFieldCount(int expected) {
        return expected < Integer.MAX_VALUE ? expected + 1 : Integer.MAX_VALUE;
    }

    private Expression[] createRow(Column[] targetColumns, List<String> fields, int rowNo) {
        if (fields.size() != targetColumns.length) {
            if (onError == ON_ERROR_IGNORE) {
                return null;
            }
            throw DbException.get(ErrorCode.COLUMN_COUNT_DOES_NOT_MATCH,
                    "COPY row " + rowNo + ": expected " + targetColumns.length + " fields but got "
                            + fields.size());
        }
        Expression[] row = new Expression[targetColumns.length];
        for (int i = 0; i < targetColumns.length; i++) {
            String field = fields.get(i);
            if (field == null) {
                row[i] = ValueExpression.getNull();
                continue;
            }
            ValueString value = ValueString.get(field);
            if (onError == ON_ERROR_SET_NULL) {
                try {
                    validateColumnValueForSetNull(targetColumns[i], value);
                } catch (DbException e) {
                    if (!isRowLevelError(e)) {
                        throw e;
                    }
                    row[i] = ValueExpression.getNull();
                    continue;
                }
            }
            row[i] = ValueExpression.get(value);
        }
        return row;
    }

    private void validateColumnValueForSetNull(Column column, Value value) {
        Value v = column.convert(value);
        v = v.convertScale(session.getDatabase().getMode().convertOnlyToSmallerScale,
                column.getScale());
        long precision = column.getPrecision();
        if (precision > 0 && !v.checkPrecision(precision)) {
            String s = v.getTraceSQL();
            if (s.length() > 127) {
                s = s.substring(0, 128) + "...";
            }
            throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, column.getCreateSQL(),
                    s + " (" + v.getPrecision() + ")");
        }
    }

    private static Row createInsertRow(ServerSession session, Table table, Column[] columns,
            StatementBase statement, Expression[] expr, int rowNo) {
        Row newRow = table.getTemplateRow();
        int columnLen = columns.length;
        for (int i = 0; i < columnLen; i++) {
            Column c = columns[i];
            int index = c.getColumnId();
            Expression e = expr[i];
            if (e != null) {
                e = e.optimize(session);
                try {
                    Value v = c.convert(e.getValue(session));
                    newRow.setValue(index, v);
                } catch (DbException ex) {
                    throw statement.setRow(ex, rowNo, Copy.getSQL(expr));
                }
            }
        }
        return newRow;
    }

    @Override
    protected void collectLayoutExpressionDependencies(java.util.Set<com.lealone.db.DbObject> deps) {
        if (query != null) {
            for (Table t : query.getTables()) {
                if (t != null) {
                    deps.add(t);
                }
            }
        }
    }

    private static final class CopyFromYieldable extends YieldableLoopUpdateBase {

        private static final int MAX_ROWS_PER_STEP = 1024;

        private final Table table;
        private final Column[] columns;
        private final RowSource source;
        private final boolean ignoreErrors;
        private int rowsRead;
        private int rowSavepoint = -1;
        private int rowWriteSavepoint = -1;
        private boolean rowStarted;
        private Expression[] currentExpr;
        private int currentRowNo;
        private Row pendingRow;
        private boolean pendingFireRow;
        private boolean awaitingCallback;
        private boolean rowNeedsRetry;
        private boolean triggerFired;

        CopyFromYieldable(Insert statement, Table table, Column[] columns, RowSource source,
                boolean ignoreErrors) {
            super(statement, null);
            this.table = table;
            this.columns = columns;
            this.source = source;
            this.ignoreErrors = ignoreErrors;
            pinTableLayout(table);
            pinStatementLayoutTables();
        }

        private void clearCurrentRow() {
            currentExpr = null;
            currentRowNo = 0;
            pendingRow = null;
            pendingFireRow = false;
            rowStarted = false;
            rowSavepoint = -1;
            rowWriteSavepoint = -1;
        }

        private boolean rollbackWriteSavepoint() {
            int sp = rowWriteSavepoint;
            rowWriteSavepoint = -1;
            if (sp >= 0) {
                try {
                    session.rollbackTo(sp);
                } catch (Throwable t) {
                    setPendingException(t);
                    return false;
                }
            }
            return true;
        }

        @Override
        protected void startInternal() {
            session.getUser().checkRight(table, Right.INSERT);
            triggerFired = true;
            table.fire(session, Trigger.INSERT, true);
            super.startInternal();
        }

        @Override
        protected void stopInternal() {
            if (triggerFired) {
                triggerFired = false;
                table.fire(session, Trigger.INSERT, false);
            }
        }

        @Override
        protected void executeLoopUpdate() {
            int budget = MAX_ROWS_PER_STEP;
            while (!loopEnd && pendingException == null && budget-- > 0) {
                session.pumpStatementCancel(rowsRead);
                if (rowNeedsRetry) {
                    // 保留当前行的表达式/保存点和已经准备好的 Row，从同一行重试
                    rowNeedsRetry = false;
                }
                if (awaitingCallback) {
                    suspendForPendingOperation();
                    return;
                }
                if (currentExpr == null) {
                    Expression[] expr;
                    try {
                        expr = source.next();
                    } catch (Throwable t) {
                        setPendingException(t);
                        return;
                    }
                    if (expr == null) {
                        onLoopEnd();
                        return;
                    }
                    rowsRead++;
                    currentExpr = expr;
                    currentRowNo = rowsRead;
                }
                if (!rowStarted) {
                    try {
                        // 捕获保存点用于ON_ERROR ignore撤销整行副作用(含触发器/LOB)
                        rowSavepoint = session.getTransaction().getSavepointId();
                        rowStarted = true;
                        Row newRow = createInsertRow(session, table, columns, statement, currentExpr,
                                currentRowNo);
                        table.validateConvertUpdateSequence(session, newRow);
                        boolean done = false;
                        pendingFireRow = table.fireRow();
                        if (pendingFireRow) {
                            done = fireBeforeRow(table, null, newRow);
                            if (pendingException != null) {
                                return;
                            }
                        }
                        if (done) {
                            clearCurrentRow();
                            if (yieldIfNeeded(rowsRead)) {
                                return;
                            }
                            continue;
                        }
                        pendingRow = newRow;
                    } catch (Throwable t) {
                        if (t == DbObjectLock.LOCKED_EXCEPTION) {
                            throw t;
                        }
                        setPendingException(t);
                        return;
                    }
                }
                // wait/retry 重放时复用 pendingRow，不重跑默认值/序列/触发器/LOB表达式
                final Row pendingNewRow = pendingRow;
                final boolean pendingFire = pendingFireRow;
                // 保存点放在BEFORE触发器之后、写索引之前，wait/retry只回滚本行写入
                rowWriteSavepoint = session.getTransaction().getSavepointId();
                awaitingCallback = true;
                onPendingOperationStart();
                try {
                    table.addRow(session, pendingNewRow, ar -> {
                        if (!awaitingCallback) {
                            return;
                        }
                        awaitingCallback = false;
                        if (isWaitOrRetryResult(ar)) {
                            if (!rollbackWriteSavepoint()) {
                                clearCurrentRow();
                                onPendingOperationComplete(new AsyncResult<>(pendingException));
                                return;
                            }
                            rowNeedsRetry = true;
                            // 保留 currentExpr/pendingRow/保存点以重试同一行；wait/retry 不能触发 AFTER
                            onPendingOperationComplete(ar);
                            return;
                        }
                        if (ar.isSucceeded()) {
                            if (pendingFire && pendingException == null) {
                                fireAfterRow(table, null, pendingNewRow);
                            }
                            if (pendingException == null) {
                                clearCurrentRow();
                            }
                        }
                        onPendingOperationComplete(ar);
                    });
                } catch (Throwable t) {
                    if (t == DbObjectLock.LOCKED_EXCEPTION) {
                        if (awaitingCallback) {
                            awaitingCallback = false;
                            if (rollbackWriteSavepoint()) {
                                rowNeedsRetry = true;
                                onPendingOperationAbortedForRetry();
                            } else {
                                clearCurrentRow();
                                onPendingOperationComplete(new AsyncResult<>(pendingException));
                            }
                        }
                        // callback 已经调用过 onPendingOperationComplete，不能再次调用
                        throw t;
                    }
                    if (awaitingCallback) {
                        awaitingCallback = false;
                        onPendingOperationComplete(new AsyncResult<>(t));
                    } else {
                        throw t;
                    }
                }
                if (awaitingCallback) {
                    // 异步 addRow 还没有回调：让出控制权，回调完成后再继续
                    suspendForPendingOperation();
                    return;
                }
                if (rowNeedsRetry) {
                    // 通常是同步 wait/retry 抛出的 LOCKED_EXCEPTION 中断了本次循环；
                    // 如果没抛异常，也要在状态允许时重试当前行
                    if (!session.needYieldOrWait()) {
                        session.setStatus(SessionStatus.STATEMENT_YIELDED);
                    }
                    return;
                }
                if (pendingException != null) {
                    return;
                }
                if (yieldIfNeeded(rowsRead)) {
                    return;
                }
            }
        }

        @Override
        protected void onPendingOperationComplete(AsyncResult<Integer> ar) {
            if (ar.isSucceeded() && !isWaitOrRetryResult(ar) && pendingException != null) {
                ar = new AsyncResult<>(pendingException);
            }
            super.onPendingOperationComplete(ar);
        }

        @Override
        public void handleException(Throwable t) {
            if (ignoreErrors && rowStarted && isRowLevelError(t)) {
                int sp = rowSavepoint;
                pendingException = null;
                awaitingCallback = false;
                rowNeedsRetry = false;
                clearCurrentRow();
                try {
                    if (sp >= 0) {
                        session.rollbackTo(sp);
                    }
                } catch (Throwable rb) {
                    super.handleException(rb);
                    return;
                }
                session.setStatus(SessionStatus.STATEMENT_RUNNING);
                return;
            }
            super.handleException(t);
        }
    }

    private static final class CopyCharReader implements Closeable {
        private final Reader reader;
        private final char[] buffer;
        private int pos;
        private int count;
        private boolean eof;

        CopyCharReader(Reader reader, int bufferSize) {
            this.reader = reader;
            this.buffer = new char[bufferSize];
        }

        int read() throws IOException {
            if (pos >= count) {
                fill();
            }
            return pos < count ? buffer[pos++] : -1;
        }

        int peek() throws IOException {
            if (pos >= count) {
                fill();
            }
            return pos < count ? buffer[pos] : -1;
        }

        private void fill() throws IOException {
            if (eof) {
                return;
            }
            count = reader.read(buffer);
            pos = 0;
            if (count < 0) {
                count = 0;
                eof = true;
            }
        }

        @Override
        public void close() throws IOException {
            reader.close();
        }
    }

    private static String readTextLine(CopyCharReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        int c;
        int maxRowChars = maxCopyRowChars();
        while ((c = reader.read()) != -1) {
            any = true;
            if (c == '\n') {
                break;
            }
            if (c == '\r') {
                if (reader.peek() == '\n') {
                    reader.read();
                }
                break;
            }
            if (sb.length() >= maxRowChars) {
                throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, "COPY input row",
                        "row exceeds " + maxRowChars + " characters");
            }
            sb.append((char) c);
        }
        return any ? sb.toString() : null;
    }

    private static List<String> splitTextLine(String line, char delim, String nullStr,
            int maxFields) {
        ArrayList<String> rawFields = new ArrayList<>(Math.min(maxFields, 16));
        StringBuilder field = new StringBuilder();
        boolean keepField = true;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                if (keepField) {
                    field.append(c);
                }
                char e = line.charAt(++i);
                if (keepField) {
                    field.append(e);
                }
                if (e == 'x' || e == 'X') {
                    int digits = 0;
                    while (digits < 2 && i + 1 < line.length()) {
                        if (Character.digit(line.charAt(i + 1), 16) < 0) {
                            break;
                        }
                        char h = line.charAt(++i);
                        if (keepField) {
                            field.append(h);
                        }
                        digits++;
                    }
                } else if (e >= '0' && e <= '7') {
                    int digits = 1;
                    while (digits < 3 && i + 1 < line.length()) {
                        char n = line.charAt(i + 1);
                        if (n < '0' || n > '7') {
                            break;
                        }
                        char o = line.charAt(++i);
                        if (keepField) {
                            field.append(o);
                        }
                        digits++;
                    }
                }
            } else if (c == delim) {
                if (rawFields.size() < maxFields) {
                    rawFields.add(field.toString());
                    field.setLength(0);
                    keepField = rawFields.size() < maxFields;
                }
            } else if (keepField) {
                field.append(c);
            }
        }
        if (rawFields.size() < maxFields) {
            rawFields.add(field.toString());
        }
        ArrayList<String> fields = new ArrayList<>(rawFields.size());
        for (String raw : rawFields) {
            if (raw.equals(nullStr)) {
                fields.add(null);
            } else {
                fields.add(unescapeText(raw));
            }
        }
        return fields;
    }

    private static String unescapeText(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder buff = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                buff.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
            case 'b':
                buff.append('\b');
                break;
            case 'f':
                buff.append('\f');
                break;
            case 'n':
                buff.append('\n');
                break;
            case 'r':
                buff.append('\r');
                break;
            case 't':
                buff.append('\t');
                break;
            case 'v':
                buff.append('\u000b');
                break;
            case '\\':
                buff.append('\\');
                break;
            case 'x':
            case 'X': {
                int value = 0;
                int digits = 0;
                while (digits < 2 && i + 1 < s.length()) {
                    int d = Character.digit(s.charAt(i + 1), 16);
                    if (d < 0) {
                        break;
                    }
                    value = (value << 4) | d;
                    i++;
                    digits++;
                }
                if (digits == 0) {
                    buff.append(e);
                } else {
                    buff.append((char) value);
                }
                break;
            }
            default:
                if (e >= '0' && e <= '7') {
                    int value = e - '0';
                    int digits = 1;
                    while (digits < 3 && i + 1 < s.length()) {
                        char n = s.charAt(i + 1);
                        if (n < '0' || n > '7') {
                            break;
                        }
                        value = (value << 3) | (n - '0');
                        i++;
                        digits++;
                    }
                    buff.append((char) value);
                } else {
                    buff.append(e);
                }
                break;
            }
        }
        return buff.toString();
    }

    private static final class CsvRowReader {
        private final CopyCharReader reader;
        private final char delimiter;
        private final String nullString;
        private final int maxFields;

        CsvRowReader(CopyCharReader reader, char delimiter, String nullString, int maxFields) {
            this.reader = reader;
            this.delimiter = delimiter;
            this.nullString = nullString;
            this.maxFields = maxFields;
        }

        List<String> nextRow() throws IOException {
            if (reader.peek() == -1) {
                return null;
            }
            ArrayList<String> row = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean inQuotes = false;
            boolean fieldQuoted = false;
            boolean sawAnything = false;
            int rowChars = 0;
            int maxRowChars = maxCopyRowChars();
            while (true) {
                int ci = reader.read();
                if (ci == -1) {
                    break;
                }
                if (++rowChars > maxRowChars) {
                    throw DbException.get(ErrorCode.VALUE_TOO_LONG_2, "COPY input row",
                            "row exceeds " + maxRowChars + " characters");
                }
                char c = (char) ci;
                if (inQuotes) {
                    if (c == '"') {
                        if (reader.peek() == '"') {
                            reader.read();
                            field.append('"');
                        } else {
                            inQuotes = false;
                        }
                    } else {
                        field.append(c);
                    }
                    continue;
                }
                if (c == '"' && field.length() == 0 && !fieldQuoted) {
                    inQuotes = true;
                    fieldQuoted = true;
                    sawAnything = true;
                } else if (c == delimiter) {
                    if (row.size() < maxFields) {
                        row.add(finishField(field, fieldQuoted));
                    }
                    field.setLength(0);
                    fieldQuoted = false;
                    sawAnything = true;
                } else if (c == '\n' || c == '\r') {
                    if (c == '\r' && reader.peek() == '\n') {
                        reader.read();
                    }
                    if (row.size() < maxFields) {
                        row.add(finishField(field, fieldQuoted));
                    }
                    return row;
                } else {
                    field.append(c);
                    sawAnything = true;
                }
            }
            if (sawAnything || row.size() > 0 || field.length() > 0) {
                if (row.size() < maxFields) {
                    row.add(finishField(field, fieldQuoted));
                }
                return row;
            }
            return null;
        }

        private String finishField(StringBuilder field, boolean quoted) {
            if (quoted) {
                return field.toString();
            }
            String s = field.toString();
            if (nullString != null && s.equals(nullString)) {
                return null;
            }
            return s;
        }
    }

    // ---------------- COPY TO ----------------

    private int copyTo() {
        Path target = resolveCopyPath(fileName, true);
        Path parent = target.getParent();
        if (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw DbException.convertIOException(e, fileName);
            }
            target = resolveCopyPath(fileName, true);
            parent = target.getParent();
        }
        DirIdentity parentIdentity;
        try {
            parentIdentity = captureDirIdentity(parent);
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
        Result result = query.queryNoCache(-1);
        Path temp = null;
        try {
            verifyDirIdentity(parentIdentity, parent, fileName, false);
            temp = createTempSibling(target);
            FileIdentity tempCreated = captureFileIdentity(temp);
            int rows;
            if (format == FORMAT_JSON) {
                rows = writeJson(result, temp);
            } else {
                rows = writeDelimitedText(result, temp);
            }
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            // 写入后重新抓取身份（文件大小/mtime 已被写入改变），同时用 fileKey
            // 确认写的过程中临时路径没有被替换成另一个文件。
            FileIdentity tempIdentity = captureFileIdentity(temp);
            if (tempCreated.fileKey != null && tempIdentity.fileKey != null) {
                if (!tempCreated.fileKey.equals(tempIdentity.fileKey)) {
                    throw DbException.getInvalidValueException("COPY temp file", temp.toString());
                }
            } else if (!tempCreated.path.equals(tempIdentity.path) || !tempIdentity.regular) {
                throw DbException.getInvalidValueException("COPY temp file", temp.toString());
            }
            Path validated = resolveCopyPath(fileName, true);
            if (!validated.equals(target) || !validated.getParent().equals(parent)) {
                throw DbException.getInvalidValueException("COPY target file", fileName);
            }
            // move 前再次确认父目录/临时文件身份，并确认最终目标仍不是 symlink/目录。
            // 注意：路径检查与 rename 之间仍有极小竞争窗口；rename 本身不会跟随最终目标 symlink。
            verifyDirIdentity(parentIdentity, parent, fileName, false);
            if (!sameFileIdentity(tempIdentity, captureFileIdentity(temp))) {
                throw DbException.getInvalidValueException("COPY temp file", temp.toString());
            }
            moveAtomically(temp, target);
            temp = null;
            // 尽力确认 rename 确实发生在预期父目录、并且产物就是刚才写的临时文件
            if (!sameDirIdentity(parentIdentity, target.getParent(), false)
                    || !sameFileIdentity(tempIdentity, captureFileIdentity(target))) {
                throw DbException.getInvalidValueException("COPY target file", fileName);
            }
            return rows;
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        } finally {
            result.close();
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignore) {
                }
            }
        }
    }

    private static Path createTempSibling(Path target) throws IOException {
        Path parent = target.getParent();
        String name = target.getFileName().toString();
        String prefix = "." + (name.length() > 64 ? name.substring(0, 64) : name) + ".";
        try {
            return Files.createTempFile(parent, prefix, ".tmp",
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            return Files.createTempFile(parent, prefix, ".tmp");
        }
    }

    private static void moveAtomically(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private int writeDelimitedText(Result result, Path output) {
        char delim = getDelimiter();
        String nullStr = getNullString();
        boolean csv = format == FORMAT_CSV;
        int columnCount = result.getVisibleColumnCount();
        int rows = 0;
        try (BufferedWriter writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            if (headerLines > 0) {
                String[] header = new String[columnCount];
                for (int i = 0; i < columnCount; i++) {
                    String name = result.getAlias(i);
                    if (name == null || name.isEmpty()) {
                        name = result.getColumnName(i);
                    }
                    header[i] = name;
                }
                writeRow(writer, header, delim, nullStr, csv);
            }
            while (result.next()) {
                Value[] current = result.currentRow();
                String[] values = new String[columnCount];
                for (int i = 0; i < columnCount; i++) {
                    Value v = i < current.length ? current[i] : ValueNull.INSTANCE;
                    if (v == ValueNull.INSTANCE) {
                        values[i] = null;
                    } else {
                        values[i] = v.getString();
                    }
                }
                writeRow(writer, values, delim, nullStr, csv);
                rows++;
            }
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
        return rows;
    }

    private void writeRow(BufferedWriter writer, String[] values, char delim, String nullStr,
            boolean csv) throws IOException {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                writer.write(delim);
            }
            String s = values[i];
            if (s == null) {
                writer.write(nullStr == null ? "" : nullStr);
            } else if (csv) {
                if (needsCsvQuoting(s, delim, nullStr)) {
                    writer.write('"');
                    writer.write(s.replace("\"", "\"\""));
                    writer.write('"');
                } else {
                    writer.write(s);
                }
            } else if (s.equals(nullStr)) {
                // Escape the first character so a non-NULL string equal to the configured NULL
                // string is not read back as NULL.
                writeEscapedTextDistinguishingFirst(writer, s, delim);
            } else {
                writeEscapedText(writer, s, delim);
            }
        }
        writer.newLine();
    }

    private static boolean needsCsvQuoting(String s, char delim, String nullStr) {
        if (s.isEmpty() || (nullStr != null && s.equals(nullStr))) {
            return true;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == delim || c == '"' || c == '\n' || c == '\r') {
                return true;
            }
        }
        return false;
    }

    private static boolean isTextEscapeSpecial(char c) {
        if (c < 0x20 || c == 0x7f) {
            return true;
        }
        switch (c) {
        case '\\':
        case 'b':
        case 'f':
        case 'n':
        case 'r':
        case 't':
        case 'v':
        case 'x':
        case 'X':
            return true;
        default:
            return c >= '0' && c <= '7';
        }
    }

    private static void writeEscapedTextDistinguishingFirst(BufferedWriter writer, String s,
            char delim) throws IOException {
        if (!s.isEmpty()) {
            char first = s.charAt(0);
            if (first == '\\') {
                writer.write("\\\\");
            } else if (isTextEscapeSpecial(first)) {
                writer.write("\\x");
                String hex = Integer.toHexString(first);
                if (hex.length() == 1) {
                    writer.write('0');
                }
                writer.write(hex);
            } else {
                writer.write('\\');
                writer.write(first);
            }
            if (s.length() > 1) {
                writeEscapedText(writer, s.substring(1), delim);
            }
        }
    }

    private static void writeEscapedText(BufferedWriter writer, String s, char delim)
            throws IOException {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
            case '\\':
                writer.write("\\\\");
                break;
            case '\b':
                writer.write("\\b");
                break;
            case '\f':
                writer.write("\\f");
                break;
            case '\n':
                writer.write("\\n");
                break;
            case '\r':
                writer.write("\\r");
                break;
            case '\t':
                writer.write("\\t");
                break;
            case '\u000b':
                writer.write("\\v");
                break;
            default:
                if (c == delim) {
                    if (isTextEscapeSpecial(c)) {
                        // delimiter 本身与转义字符/八进制/十六进制数字冲突时，
                        // 用 \xHH 表示，避免写成 \n/\t/\0/\x 后被解析成别的字符
                        writer.write("\\x");
                        String hex = Integer.toHexString(c);
                        if (hex.length() == 1) {
                            writer.write('0');
                        }
                        writer.write(hex);
                    } else {
                        writer.write('\\');
                        writer.write(c);
                    }
                } else {
                    writer.write(c);
                }
                break;
            }
        }
    }

    private int writeJson(Result result, Path output) {
        int columnCount = result.getVisibleColumnCount();
        String[] names = new String[columnCount];
        for (int i = 0; i < columnCount; i++) {
            String name = result.getAlias(i);
            if (name == null || name.isEmpty()) {
                name = result.getColumnName(i);
            }
            names[i] = name;
        }
        int rows = 0;
        try (BufferedWriter writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            if (forceArray) {
                writer.write('[');
            }
            while (result.next()) {
                if (rows > 0) {
                    writer.write(forceArray ? ',' : '\n');
                }
                Value[] current = result.currentRow();
                StringBuilder object = new StringBuilder("{");
                for (int i = 0; i < columnCount; i++) {
                    if (i > 0) {
                        object.append(",");
                    }
                    Value v = i < current.length ? current[i] : ValueNull.INSTANCE;
                    object.append(JsonFunctionSupport.quote(names[i])).append(':')
                            .append(JsonFunctionSupport.jsonValue(v));
                }
                object.append('}');
                writer.write(object.toString());
                rows++;
            }
            if (forceArray) {
                writer.write(']');
            }
            if (forceArray || rows > 0) {
                writer.newLine();
            }
        } catch (IOException e) {
            throw DbException.convertIOException(e, fileName);
        }
        return rows;
    }
}
