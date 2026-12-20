/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.client;

import java.io.InputStream;
import java.io.Reader;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.lealone.common.util.IOUtils;
import com.lealone.common.util.TempFileDeleter;
import com.lealone.db.DataHandler;
import com.lealone.db.value.Value;
import com.lealone.db.value.ValueLob;
import com.lealone.storage.fs.FileStorage;
import com.lealone.storage.lob.LobStorage;

/**
 * Creates independent snapshots of LOB parameter values so an async command can
 * still be executed after the caller replaces or closes the original parameter.
 */
public final class ClientLobSnapshot {

    private ClientLobSnapshot() {
    }

    // Marks LOBs created by this helper so a second snapshot pass (JDBC layer then
    // client command layer) reuses the existing copy instead of duplicating it.
    private static final class SnapshotDataHandler implements DataHandler {

        private final DataHandler delegate;

        SnapshotDataHandler(DataHandler delegate) {
            this.delegate = delegate;
        }

        @Override
        public String getDatabasePath() {
            return delegate.getDatabasePath();
        }

        @Override
        public FileStorage openFile(String name, String mode, boolean mustExist) {
            return delegate.openFile(name, mode, mustExist);
        }

        @Override
        public TempFileDeleter getTempFileDeleter() {
            return delegate.getTempFileDeleter();
        }

        @Override
        public void checkPowerOff() throws com.lealone.common.exceptions.DbException {
            delegate.checkPowerOff();
        }

        @Override
        public void checkWritingAllowed() throws com.lealone.common.exceptions.DbException {
            delegate.checkWritingAllowed();
        }

        @Override
        public int getMaxLengthInplaceLob() {
            return delegate.getMaxLengthInplaceLob();
        }

        @Override
        public String getLobCompressionAlgorithm(int type) {
            return delegate.getLobCompressionAlgorithm(type);
        }

        @Override
        public LobStorage getLobStorage() {
            return delegate.getLobStorage();
        }

        @Override
        public boolean isTableLobStorage() {
            return delegate.isTableLobStorage();
        }
    }

    private static final class WeakKey extends WeakReference<Value> {
        private final int hash;

        WeakKey(Value referent, ReferenceQueue<Value> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj)
                return true;
            if (!(obj instanceof WeakKey))
                return false;
            Value value = get();
            return value != null && value == ((WeakKey) obj).get();
        }
    }

    /**
     * Owns the temporary LOB files created while snapshotting parameters.
     * Original parameter LOBs are only weakly referenced so the owner never keeps
     * them alive (and never closes them); only snapshots created by this owner are
     * tracked and closed, each shared snapshot exactly once.
     */
    public static final class Snapshots implements AutoCloseable {

        private final Map<WeakKey, Value> cache = new HashMap<>();
        private final ReferenceQueue<Value> queue = new ReferenceQueue<>();
        private final List<Value> snapshots = new ArrayList<>();
        private boolean closed;

        public synchronized Value[] snapshotValues(Value[] values, DataHandler dataHandler) {
            if (closed)
                throw new IllegalStateException("LOB snapshots already closed");
            if (values == null)
                return null;
            purgeCache();
            Value[] copy = values;
            for (int i = 0; i < values.length; i++) {
                Value value = values[i];
                if (value == null)
                    continue;
                Value snapshot = null;
                if (isLob(value)) {
                    snapshot = cache.get(new WeakKey(value, null));
                }
                if (snapshot == null) {
                    snapshot = snapshotValue0(value, dataHandler);
                    if (snapshot != value) {
                        cache.put(new WeakKey(value, queue), snapshot);
                        snapshots.add(snapshot);
                    }
                }
                if (snapshot != value) {
                    if (copy == values)
                        copy = values.clone();
                    copy[i] = snapshot;
                }
            }
            return copy;
        }

        private void purgeCache() {
            java.lang.ref.Reference<? extends Value> ref;
            while ((ref = queue.poll()) != null) {
                cache.remove(ref);
            }
        }

        @Override
        public synchronized void close() {
            if (closed)
                return;
            closed = true;
            cache.clear();
            IdentityHashMap<Value, Boolean> closedValues = new IdentityHashMap<>();
            for (int i = 0, size = snapshots.size(); i < size; i++) {
                Value value = snapshots.get(i);
                if (value != null && closedValues.put(value, Boolean.TRUE) == null) {
                    try {
                        value.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            snapshots.clear();
        }
    }

    private static boolean isLob(Value value) {
        int type = value.getType();
        return (type == Value.BLOB || type == Value.CLOB) && value instanceof ValueLob;
    }

    public static Value[] snapshotValues(Value[] values, DataHandler dataHandler) {
        return snapshotValues(values, dataHandler, null);
    }

    public static Value[] snapshotValues(Value[] values, DataHandler dataHandler,
            IdentityHashMap<Value, Value> copies) {
        if (values == null)
            return null;
        IdentityHashMap<Value, Value> seen = copies;
        Value[] copy = values;
        for (int i = 0; i < values.length; i++) {
            Value value = values[i];
            if (value == null)
                continue;
            Value snapshot;
            if (seen != null && seen.containsKey(value)) {
                snapshot = seen.get(value);
            } else {
                snapshot = snapshotValue0(value, dataHandler);
                if (snapshot != value) {
                    if (seen == null)
                        seen = new IdentityHashMap<>();
                    seen.put(value, snapshot);
                }
            }
            if (snapshot != value) {
                if (copy == values)
                    copy = values.clone();
                copy[i] = snapshot;
            }
        }
        return copy;
    }

    public static Value snapshotValue(Value value, DataHandler dataHandler) {
        return snapshotValue0(value, dataHandler);
    }

    private static Value snapshotValue0(Value value, DataHandler dataHandler) {
        if (value == null)
            return null;
        int type = value.getType();
        if (type != Value.BLOB && type != Value.CLOB)
            return value;
        if (!(value instanceof ValueLob))
            return value;
        ValueLob lob = (ValueLob) value;
        // In-memory LOBs are immutable for our purposes and close() does not free them;
        // a snapshot created by this helper is already independent.
        if (lob.getSmall() != null || lob.getHandler() instanceof SnapshotDataHandler)
            return value;
        DataHandler handler = dataHandler != null ? dataHandler : lob.getHandler();
        if (handler == null)
            return value;
        DataHandler snapshotHandler = handler instanceof SnapshotDataHandler ? handler
                : new SnapshotDataHandler(handler);
        try {
            if (type == Value.BLOB) {
                InputStream in = lob.getInputStream();
                try {
                    return ValueLob.createTempBlob(in, lob.getPrecision(), snapshotHandler);
                } finally {
                    IOUtils.closeSilently(in);
                }
            } else {
                Reader reader = lob.getReader();
                try {
                    return ValueLob.createTempClob(reader, lob.getPrecision(), snapshotHandler);
                } finally {
                    IOUtils.closeSilently(reader);
                }
            }
        } catch (RuntimeException e) {
            // Keep the original value so execution reports the original error path.
            return value;
        }
    }
}
