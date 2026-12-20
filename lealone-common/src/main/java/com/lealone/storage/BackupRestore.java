/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.storage;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.lealone.common.exceptions.DbException;

// 把备份包恢复到目标目录，增量包要求目标目录里已经有基准包的内容，失败时不留下半成品
public class BackupRestore {

    private static final String TMP_DIR = ".restore_tmp";
    private static final String ROLLBACK_DIR = ".restore_rollback";
    private static final String STATE_FILE = ".restore_state";
    private static final String STATE_TMP_FILE = STATE_FILE + ".tmp";
    private static final String STATE_PREFIX = "STATE=";
    private static final String CREATED_PREFIX = "CREATED=";
    private static final String OVERWRITTEN_PREFIX = "OVERWRITTEN=";
    private static final String STATE_IN_PROGRESS = "IN_PROGRESS";
    private static final String STATE_COMMITTED = "COMMITTED";

    private static class RollbackState {
        boolean committed;
        // 本次恢复新建的路径(原目标里不存在)，回滚/恢复时可以安全删除且可重复删除
        final List<String> created = new ArrayList<>();
        // 被本次恢复覆盖/删除的旧路径(旧文件保存在rollback目录)，恢复时从rollback移回
        final List<String> overwritten = new ArrayList<>();
        // 单个目录创建时用来去重
        final Set<String> createdSet = new HashSet<>();
        final Set<String> overwrittenSet = new HashSet<>();

        void addCreated(String rel) {
            if (createdSet.add(rel))
                created.add(rel);
        }

        void addOverwritten(String rel) {
            if (overwrittenSet.add(rel))
                overwritten.add(rel);
        }

        void removeCreated(String rel) {
            if (createdSet.remove(rel))
                created.remove(rel);
        }
    }

    public static void restore(File zipFile, File targetDir) throws IOException {
        // 必须先检查目标根目录本身是否是符号链接，再canonicalize
        if (Files.isSymbolicLink(targetDir.toPath())
                || Files.isSymbolicLink(targetDir.getAbsoluteFile().toPath())) {
            throw new IOException("refusing symbolic link target directory: " + targetDir);
        }
        File targetCanonical = targetDir.getAbsoluteFile().getCanonicalFile();
        // 上次恢复可能在中途崩溃: 必须在做任何校验/清理前先恢复遗留的rollback目录
        recoverExistingRollback(targetCanonical);

        if (!zipFile.exists()) {
            throw DbException.getInternalError("backup file not found: " + zipFile);
        }
        BackupManifest manifest = BackupManifest.read(zipFile);
        if (manifest.isIncremental()) {
            BackupManifest base = BackupManifest.readBase(zipFile);
            if (base == null) {
                throw DbException.getInternalError("incremental backup has no base manifest: " + zipFile);
            }
            if (base.isIncremental()) {
                throw DbException.getInternalError(
                        "incremental backup cannot be based on an incremental backup: " + zipFile);
            }
            if (!manifest.getBaseId().equals(base.getId())) {
                throw DbException.getInternalError(
                        "base manifest id mismatch, backup chain is broken: " + zipFile);
            }
            // 基准包必须已经完整恢复过
            verifyApplied(base, targetCanonical);
        }
        if (!Files.exists(targetCanonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(targetCanonical.toPath());
            forceDirectory(targetCanonical.getParentFile());
        }
        targetDir = targetCanonical;
        File tmpDir = internalDir(targetDir, TMP_DIR);
        File rollbackDir = internalDir(targetDir, ROLLBACK_DIR);
        deleteRecursive(tmpDir);
        if (Files.exists(rollbackDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            // recoverExistingRollback上面已经执行过，这里正常情况下不会再存在
            recoverExistingRollback(targetDir);
        }
        ensureDirectories(targetDir, tmpDir, null, null);
        try {
            extractAndVerify(zipFile, manifest, tmpDir);
            applyRestore(manifest, tmpDir, targetDir, rollbackDir);
        } catch (IOException | RuntimeException | Error e) {
            try {
                deleteRecursive(tmpDir);
            } catch (Throwable t) {
                e.addSuppressed(t);
            }
            throw e;
        }
        // 成功提交后清理临时目录和(已标记COMMITTED的)rollback目录；
        // 清理失败必须抛出去，并保留rollback目录/journal让下次恢复继续清理
        deleteRecursive(tmpDir);
        deleteRollbackDir(rollbackDir);
    }

    private static File internalDir(File targetDir, String name) throws IOException {
        if (!TMP_DIR.equals(name) && !ROLLBACK_DIR.equals(name)) {
            throw new IOException("invalid internal directory name: " + name);
        }
        File f = new File(targetDir, name);
        Path p = f.toPath();
        if (Files.isSymbolicLink(p)) {
            throw new IOException("refusing symbolic link as restore directory: " + f);
        }
        File canonical = f.getCanonicalFile();
        if (!isUnder(targetDir, canonical)) {
            throw new IOException("restore directory escapes target: " + f);
        }
        return canonical;
    }

    private static void recoverExistingRollback(File targetDir) throws IOException {
        if (Files.isSymbolicLink(targetDir.toPath())) {
            throw new IOException("refusing symbolic link target directory: " + targetDir);
        }
        File targetCanonical = targetDir.getAbsoluteFile().getCanonicalFile();
        if (Files.isSymbolicLink(targetCanonical.toPath())) {
            throw new IOException("refusing symbolic link target directory: " + targetDir);
        }
        Path targetPath = targetCanonical.toPath();
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        File rollbackDir = new File(targetCanonical, ROLLBACK_DIR);
        Path rollbackPath = rollbackDir.toPath();
        if (Files.isSymbolicLink(rollbackPath)) {
            // 遗留的.rollback只是符号链接时不能跟随它，直接删除链接本身(不递归目标)
            Files.deleteIfExists(rollbackPath);
            forceDirectory(targetCanonical);
            return;
        }
        if (!Files.exists(rollbackPath, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(rollbackPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("rollback path is not a directory: " + rollbackDir);
        }
        File rollbackCanonical = rollbackDir.getCanonicalFile();
        if (!isUnder(targetCanonical, rollbackCanonical)) {
            throw new IOException("rollback directory escapes target: " + rollbackDir);
        }
        RollbackState state = readState(rollbackCanonical);
        if (state.committed) {
            // 新内容已经完整提交，只差删除rollback目录
            deleteRollbackDir(rollbackCanonical);
            return;
        }
        // 兼容旧journal：如果CREATED里列出的路径在rollback里也有旧文件备份，
        // 说明它是被覆盖的旧路径而不是新建路径，先移到overwritten避免重复恢复时误删已恢复的旧文件
        boolean stateChanged = false;
        for (int i = state.created.size() - 1; i >= 0; i--) {
            String rel = state.created.get(i);
            File backup = new File(rollbackCanonical, rel);
            if (Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                state.created.remove(i);
                state.createdSet.remove(rel);
                state.addOverwritten(rel);
                stateChanged = true;
            }
        }
        if (stateChanged) {
            writeState(rollbackCanonical, state);
        }
        // 未提交: 先删除本次新建的文件/目录，再把被移走的旧文件恢复回去
        for (int i = state.created.size() - 1; i >= 0; i--) {
            File created = resolveUnderRoot(targetCanonical, state.created.get(i));
            deleteRecursive(created);
        }
        restoreRollback(rollbackCanonical, rollbackCanonical, targetCanonical);
        // 恢复完成后才删除journal；删除失败会抛异常保留目录供下次继续清理
        deleteRollbackDir(rollbackCanonical);
    }

    private static void extractAndVerify(File zipFile, BackupManifest manifest, File tmpDir)
            throws IOException {
        byte[] buff = new byte[8192];
        Set<String> extracted = new HashSet<>();
        try (ZipInputStream in = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                String name = e.getName();
                if (BackupManifest.FILE_NAME.equals(name) || BackupManifest.BASE_FILE_NAME.equals(name)) {
                    continue;
                }
                if (!isValidRestoreName(name)) {
                    throw DbException.getInternalError("invalid entry path in backup: " + name);
                }
                BackupManifest.Entry me = manifest.getEntry(name);
                if (me == null) {
                    throw DbException.getInternalError("entry not found in manifest: " + name);
                }
                if (!extracted.add(name)) {
                    throw DbException.getInternalError("duplicate entry in backup: " + name);
                }
                File f = resolveUnderRoot(tmpDir, name);
                File parent = f.getParentFile();
                if (parent != null) {
                    ensureDirectories(tmpDir, parent, null, null);
                }
                CRC32 crc = new CRC32();
                long size = 0;
                try (OutputStream out = Files.newOutputStream(f.toPath(), StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    int read;
                    while ((read = in.read(buff)) > 0) {
                        size += read;
                        if (size > me.size) {
                            throw DbException.getInternalError(
                                    "entry is corrupted, size exceeds manifest: " + name);
                        }
                        out.write(buff, 0, read);
                        crc.update(buff, 0, read);
                    }
                } catch (FileAlreadyExistsException ex) {
                    throw new IOException("duplicate or conflicting entry path: " + name, ex);
                }
                if (size != me.size || crc.getValue() != me.crc32) {
                    throw DbException.getInternalError("entry is corrupted, size or crc32 mismatch: " + name);
                }
            }
        }
        for (BackupManifest.Entry me : manifest.getEntries()) {
            if (!extracted.contains(me.name)) {
                throw DbException.getInternalError(
                        "entry declared in manifest is missing from backup: " + me.name);
            }
        }
    }

    private static void applyRestore(BackupManifest manifest, File tmpDir, File targetDir,
            File rollbackDir) throws IOException {
        ensureDirectories(targetDir, rollbackDir, null, null);
        RollbackState state = new RollbackState();
        writeState(rollbackDir, state);
        try {
            // 先按删除清单把基准包里有、现在已淘汰的旧chunk移到回滚目录
            for (String name : manifest.getDeleted()) {
                File f = resolveUnderRoot(targetDir, name);
                if (Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(f.toPath())) {
                        throw new IOException("refusing symbolic link listed in backup: " + name);
                    }
                    if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("can not delete directory listed in backup: " + name);
                    }
                    moveToRollback(targetDir, rollbackDir, f);
                    recordOverwritten(rollbackDir, state, name);
                }
            }
            moveAll(tmpDir, targetDir, targetDir, rollbackDir, state);
            state.committed = true;
            writeState(rollbackDir, state);
        } catch (IOException | RuntimeException e) {
            try {
                // 逆序清理本次新创建的文件/目录（在恢复旧文件之前）
                deleteCreated(targetDir, state.created);
                restoreRollback(rollbackDir, rollbackDir, targetDir);
                deleteRollbackDir(rollbackDir);
            } catch (Throwable t) {
                // 回滚失败时保留rollback目录和IN_PROGRESS状态，下次restore启动时可继续恢复
                e.addSuppressed(t);
            }
            throw e;
        }
    }

    private static void deleteCreated(File targetDir, List<String> createdRel) throws IOException {
        for (int i = createdRel.size() - 1; i >= 0; i--) {
            File f = resolveUnderRoot(targetDir, createdRel.get(i));
            deleteRecursive(f);
        }
    }

    private static void moveAll(File fromDir, File targetDir, File toDir, File rollbackDir,
            RollbackState state) throws IOException {
        File[] files = fromDir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (Files.isSymbolicLink(f.toPath())) {
                throw new IOException("refusing symbolic link in restore source: " + f);
            }
            String rel = targetDir.toPath().relativize(toDir.toPath()).toString()
                    .replace(File.separatorChar, '/');
            rel = rel.isEmpty() ? f.getName() : rel + "/" + f.getName();
            File to = resolveUnderRoot(targetDir, rel);
            if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(to.toPath())) {
                    throw new IOException("refusing symbolic link target directory: " + to);
                }
                if (Files.exists(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("can not overwrite file with directory: " + to);
                    }
                } else {
                    ensureDirectories(targetDir, to, rollbackDir, state);
                }
                moveAll(f, targetDir, to, rollbackDir, state);
            } else {
                File parent = to.getParentFile();
                if (parent != null) {
                    ensureDirectories(targetDir, parent, rollbackDir, state);
                }
                if (Files.isSymbolicLink(to.toPath())) {
                    throw new IOException("refusing symbolic link target file: " + to);
                }
                if (Files.exists(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("can not overwrite directory: " + to);
                    }
                    moveToRollback(targetDir, rollbackDir, to);
                    recordOverwritten(rollbackDir, state, rel);
                } else {
                    // 只有原目标不存在的才是新建路径，恢复/回滚时才能删除
                    recordCreated(rollbackDir, state, rel);
                }
                if (Files.isSymbolicLink(f.toPath())) {
                    throw new IOException("refusing symbolic link in restore source: " + f);
                }
                if (!f.renameTo(to)) {
                    throw new IOException("can not move: " + f);
                }
                forceDirectory(to.getParentFile());
                forceDirectory(f.getParentFile());
            }
        }
    }

    private static void moveToRollback(File root, File rollbackDir, File f) throws IOException {
        if (Files.isSymbolicLink(f.toPath())) {
            throw new IOException("refusing symbolic link in restore target: " + f);
        }
        String rel = root.toPath().relativize(f.toPath()).toString()
                .replace(File.separatorChar, '/');
        File rb = resolveUnderRoot(rollbackDir, rel);
        File parent = rb.getParentFile();
        if (parent != null) {
            ensureDirectories(rollbackDir, parent, null, null);
        }
        if (Files.isSymbolicLink(rb.toPath())) {
            throw new IOException("refusing symbolic link rollback entry: " + rb);
        }
        if (Files.exists(rb.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("duplicate rollback entry: " + rb);
        }
        if (!f.renameTo(rb)) {
            throw new IOException("can not move to rollback directory: " + f);
        }
        forceDirectory(rb.getParentFile());
        forceDirectory(f.getParentFile());
    }

    private static void restoreRollback(File rollbackDir, File targetDir) throws IOException {
        restoreRollback(rollbackDir, rollbackDir, targetDir);
    }

    private static void restoreRollback(File fromDir, File rollbackDir, File targetDir)
            throws IOException {
        File[] files = fromDir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (fromDir.equals(rollbackDir) && (STATE_FILE.equals(f.getName())
                    || STATE_TMP_FILE.equals(f.getName()))) {
                continue;
            }
            if (Files.isSymbolicLink(f.toPath())) {
                // 不跟随符号链接；删除链接本身，保证恢复可以继续且不会写到链接目标
                Files.deleteIfExists(f.toPath());
                forceDirectory(f.getParentFile());
                continue;
            }
            String rel = rollbackDir.toPath().relativize(f.toPath()).toString()
                    .replace(File.separatorChar, '/');
            File to = resolveUnderRoot(targetDir, rel);
            if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                ensureDirectories(targetDir, to, null, null);
                restoreRollback(f, rollbackDir, targetDir);
            } else {
                File parent = to.getParentFile();
                if (parent != null) {
                    ensureDirectories(targetDir, parent, null, null);
                }
                if (Files.isSymbolicLink(to.toPath())) {
                    Files.deleteIfExists(to.toPath());
                }
                if (Files.exists(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("can not restore file over directory: " + to);
                    }
                    if (!Files.deleteIfExists(to.toPath())) {
                        throw new IOException("can not overwrite during rollback: " + to);
                    }
                }
                if (!f.renameTo(to)) {
                    throw new IOException("can not restore file: " + f);
                }
                forceDirectory(to.getParentFile());
                forceDirectory(f.getParentFile());
            }
        }
    }

    private static void verifyApplied(BackupManifest base, File targetDir) throws IOException {
        byte[] buff = new byte[8192];
        for (BackupManifest.Entry e : base.getEntries()) {
            File f = resolveUnderRoot(targetDir, e.name);
            if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw DbException.getInternalError("backup chain is incomplete, missing: " + e.name);
            }
            if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw DbException.getInternalError("backup chain is broken, not a file: " + e.name);
            }
            CRC32 crc = new CRC32();
            long size = 0;
            try (InputStream in = Files.newInputStream(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                int read;
                while ((read = in.read(buff)) > 0) {
                    crc.update(buff, 0, read);
                    size += read;
                }
            }
            if (size != e.size || crc.getValue() != e.crc32) {
                throw DbException.getInternalError("backup chain is broken, file changed: " + e.name);
            }
        }
    }

    private static boolean isValidRestoreName(String name) {
        if (!BackupManifest.isValidEntryName(name)) {
            return false;
        }
        if (name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        String[] parts = name.split("/");
        if (parts.length == 0) {
            return false;
        }
        if (TMP_DIR.equals(parts[0]) || ROLLBACK_DIR.equals(parts[0])
                || STATE_FILE.equals(parts[0]) || STATE_TMP_FILE.equals(parts[0])) {
            return false;
        }
        return true;
    }

    private static File resolveUnderRoot(File root, String name) throws IOException {
        if (!isValidRestoreName(name)) {
            throw new IOException("invalid relative path in backup: " + name);
        }
        // 必须在canonicalize之前检查root本身是不是符号链接，canonicalize之后链接已被解析看不出来
        File rootAbs = root.getAbsoluteFile();
        if (Files.isSymbolicLink(rootAbs.toPath())) {
            throw new IOException("refusing symbolic link root directory: " + root);
        }
        File rootCanonical = rootAbs.getCanonicalFile();
        File current = rootCanonical;
        String[] parts = name.split("/");
        for (String part : parts) {
            current = new File(current, part);
            Path cp = current.toPath();
            if (Files.isSymbolicLink(cp)) {
                throw new IOException("symbolic link not allowed in path: " + current);
            }
        }
        File f = current.getCanonicalFile();
        if (!isUnder(rootCanonical, f)) {
            throw new IOException("path escapes target directory: " + name);
        }
        return f;
    }

    private static boolean isUnder(File rootCanonical, File f) {
        String rootPath = rootCanonical.getPath();
        String sep = File.separator;
        String prefix = rootPath.endsWith(sep) ? rootPath : rootPath + sep;
        return f.getPath().startsWith(prefix);
    }

    private static void ensureDirectories(File root, File dir, File rollbackDir,
            RollbackState state) throws IOException {
        if (dir == null) {
            return;
        }
        File rootAbs = root.getAbsoluteFile();
        if (Files.isSymbolicLink(rootAbs.toPath())) {
            throw new IOException("refusing symbolic link root directory: " + root);
        }
        File rootCanonical = rootAbs.getCanonicalFile();
        File dirAbs = dir.getAbsoluteFile();
        if (Files.isSymbolicLink(dirAbs.toPath())) {
            throw new IOException("refusing symbolic link directory: " + dir);
        }
        File dirCanonical = dirAbs.getCanonicalFile();
        if (!isUnder(rootCanonical, dirCanonical) && !rootCanonical.equals(dirCanonical)) {
            throw new IOException("directory escapes target: " + dir);
        }
        String relDir = rootCanonical.toPath().relativize(dirCanonical.toPath()).toString();
        if (relDir.isEmpty()) {
            return;
        }
        String[] parts = relDir.split(java.util.regex.Pattern.quote(File.separator));
        File current = rootCanonical;
        StringBuilder relBuff = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                continue;
            }
            if (relBuff.length() > 0) {
                relBuff.append('/');
            }
            relBuff.append(part);
            current = new File(current, part);
            Path cp = current.toPath();
            if (Files.isSymbolicLink(cp)) {
                throw new IOException("refusing symbolic link directory: " + current);
            }
            if (Files.exists(cp, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(cp, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("path exists and is not a directory: " + current);
                }
            } else {
                // 先写journal的CREATED意图，再真正创建目录：如果创建后、写journal前崩溃，
                // 恢复时CREATED里已有路径，可以删除这个半成品目录(删除不存在的路径是幂等的)
                boolean journaled = rollbackDir != null && state != null;
                if (journaled) {
                    recordCreated(rollbackDir, state, relBuff.toString());
                }
                boolean created = false;
                try {
                    Files.createDirectory(cp);
                    created = true;
                } catch (FileAlreadyExistsException e) {
                    if (Files.isSymbolicLink(cp)
                            || !Files.isDirectory(cp, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("can not create directory: " + current, e);
                    }
                    // 并发/竞态下目录已经由别人创建，不能记成本次新建(否则回滚会误删)
                    if (journaled) {
                        state.removeCreated(relBuff.toString());
                        writeState(rollbackDir, state);
                    }
                } catch (IOException e) {
                    if (journaled) {
                        try {
                            state.removeCreated(relBuff.toString());
                            writeState(rollbackDir, state);
                        } catch (Throwable ignore) {
                        }
                    }
                    throw e;
                }
                if (created) {
                    forceDirectory(current.getParentFile());
                }
            }
        }
    }

    private static File stateFile(File rollbackDir) throws IOException {
        File state = new File(rollbackDir, STATE_FILE);
        if (Files.isSymbolicLink(state.toPath())) {
            throw new IOException("refusing symbolic link restore state file: " + state);
        }
        return state;
    }

    private static File stateTmpFile(File rollbackDir) throws IOException {
        File tmp = new File(rollbackDir, STATE_FILE + ".tmp");
        if (Files.isSymbolicLink(tmp.toPath())) {
            throw new IOException("refusing symbolic link restore state temp file: " + tmp);
        }
        return tmp;
    }

    private static RollbackState readState(File rollbackDir) throws IOException {
        RollbackState state = new RollbackState();
        File f = stateFile(rollbackDir);
        if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return state;
        }
        if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("invalid restore state file: " + f);
        }
        List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line.startsWith(STATE_PREFIX)) {
                if (STATE_COMMITTED.equals(line.substring(STATE_PREFIX.length()))) {
                    state.committed = true;
                }
            } else if (line.startsWith(CREATED_PREFIX)) {
                String name = line.substring(CREATED_PREFIX.length());
                if (isValidRestoreName(name)) {
                    state.addCreated(name);
                }
            } else if (line.startsWith(OVERWRITTEN_PREFIX)) {
                String name = line.substring(OVERWRITTEN_PREFIX.length());
                if (isValidRestoreName(name)) {
                    state.addOverwritten(name);
                }
            }
        }
        return state;
    }

    private static void writeState(File rollbackDir, RollbackState state) throws IOException {
        File statePath = stateFile(rollbackDir);
        File tmp = stateTmpFile(rollbackDir);
        // state文件通过临时文件fsync+原子rename更新，避免崩溃留下半截journal
        StringBuilder buff = new StringBuilder();
        buff.append(STATE_PREFIX).append(state.committed ? STATE_COMMITTED : STATE_IN_PROGRESS)
                .append('\n');
        for (String rel : state.created) {
            buff.append(CREATED_PREFIX).append(rel).append('\n');
        }
        for (String rel : state.overwritten) {
            buff.append(OVERWRITTEN_PREFIX).append(rel).append('\n');
        }
        byte[] bytes = buff.toString().getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            channel.force(true);
        }
        try {
            Files.move(tmp.toPath(), statePath.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), statePath.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        forceDirectory(rollbackDir);
    }

    private static void forceDirectory(File dir) {
        if (dir == null)
            return;
        try (FileChannel channel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            // 某些平台不支持对目录fsync，best effort
        }
    }

    private static void recordCreated(File rollbackDir, RollbackState state, String rel)
            throws IOException {
        int size = state.created.size();
        state.addCreated(rel);
        if (state.created.size() != size) {
            writeState(rollbackDir, state);
        }
    }

    private static void recordOverwritten(File rollbackDir, RollbackState state, String rel)
            throws IOException {
        int size = state.overwritten.size();
        state.addOverwritten(rel);
        if (state.overwritten.size() != size) {
            writeState(rollbackDir, state);
        }
    }

    // 删除rollback目录时最后才删journal文件：如果清理中途失败，COMMITTED/IN_PROGRESS状态还在，
    // 下次恢复不会把残留的旧文件误当成需要回滚的内容
    private static void deleteRollbackDir(File rollbackDir) throws IOException {
        if (rollbackDir == null) {
            return;
        }
        Path p = rollbackDir.toPath();
        if (Files.isSymbolicLink(p)) {
            Files.deleteIfExists(p);
            return;
        }
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(p);
            return;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
            for (Path c : ds) {
                String name = c.getFileName().toString();
                if (STATE_FILE.equals(name) || STATE_TMP_FILE.equals(name)) {
                    continue;
                }
                deleteRecursive(c.toFile());
            }
        } catch (NoSuchFileException e) {
            // 已经被并发清理
        }
        Path tmpState = new File(rollbackDir, STATE_TMP_FILE).toPath();
        try {
            Files.deleteIfExists(tmpState);
        } catch (NoSuchFileException e) {
        }
        Path state = new File(rollbackDir, STATE_FILE).toPath();
        try {
            Files.deleteIfExists(state);
        } catch (NoSuchFileException e) {
        }
        try {
            Files.deleteIfExists(p);
        } catch (NoSuchFileException e) {
        }
        forceDirectory(rollbackDir.getParentFile());
    }

    private static void deleteRecursive(File f) throws IOException {
        if (f == null) {
            return;
        }
        Path p = f.toPath();
        if (Files.isSymbolicLink(p)) {
            // 只删除符号链接本身，不能递归进入链接目标
            Files.deleteIfExists(p);
            return;
        }
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path c : ds) {
                    deleteRecursive(c.toFile());
                }
            } catch (NoSuchFileException e) {
                // 并发/重复恢复时目录可能已经被删掉，best effort
            }
        }
        try {
            Files.deleteIfExists(p);
        } catch (NoSuchFileException e) {
            // 已经不存在，重复清理是幂等的
        }
        forceDirectory(f.getParentFile());
    }

}
