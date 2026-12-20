/*
 * Copyright Lealone Database Group.
 * Licensed under the Server Side Public License, v 1.
 * Initial Developer: zhh
 */
package com.lealone.net;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import com.lealone.common.exceptions.DbException;
import com.lealone.common.logging.Logger;
import com.lealone.common.logging.LoggerFactory;
import com.lealone.db.api.ErrorCode;
import com.lealone.db.scheduler.SchedulerThread;
import com.lealone.db.session.Session;
import com.lealone.server.protocol.AckAsyncCallback;

/**
 * An async tcp client connection.
 */
public class TcpClientConnection extends TransferConnection {

    public enum CancelOutcome {
        /** Cancellation won before the packet encode was claimed. */
        CANCELLED,
        /** The packet encode was already claimed by sendDirect(); it may still be written. */
        ENCODING,
        /** The packet was already encoded and is waiting for its ack. */
        ENCODED,
        /** No pending callback/encode state was found for the packet id. */
        NONE
    }

    private static final Logger logger = LoggerFactory.getLogger(TcpClientConnection.class);

    private final Map<Integer, Session> sessions = new ConcurrentHashMap<>();
    private final Map<Integer, AckAsyncCallback<?, ?>> callbackMap = new ConcurrentHashMap<>();
    // packetId -> sessionId and sessionId -> packetIds, both guarded by callbackLock.
    // Used by session cleanup to fail/detach every pending ack callback belonging
    // to the closing session without touching callbacks of sibling sessions on a
    // shared connection.
    private final Map<Integer, Integer> callbackSessionMap = new HashMap<>();
    private final Map<Integer, Set<Integer>> sessionCallbackIds = new HashMap<>();
    // Both maps are guarded by callbackLock.
    // checkingCallbacks: callbacks temporarily claimed by checkTimeout() while its
    // timeout predicate is evaluated outside callbackLock.
    // inFlightCallbacks: callbacks claimed by a completion path and currently being
    // completed outside callbackLock, so failAsyncCallback() cannot complete them twice.
    private final Map<Integer, TimeoutCheck> checkingCallbacks = new HashMap<>();
    private final Map<Integer, AckAsyncCallback<?, ?>> inFlightCallbacks = new HashMap<>();
    // Packet ids whose callback was failed/cancelled before addAsyncCallback() ran.
    // Guarded by callbackLock; bounded so a timeout whose callback never arrives
    // cannot grow the map without limit. Consumed by addAsyncCallback().
    // cancelledCallbacks holds cancellations for real pending/issued packet ids;
    // speculativeCancelledCallbacks holds pre-cancellations for unknown synthetic
    // ids so they can never evict a real pending cancellation.
    private static final int MAX_CANCELLED_CALLBACKS = 1024;
    private final Map<Integer, Throwable> cancelledCallbacks = new LinkedHashMap<Integer, Throwable>(
            16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Throwable> eldest) {
            return size() > MAX_CANCELLED_CALLBACKS;
        }
    };
    private static final int MAX_SPECULATIVE_CANCELLED_CALLBACKS = 1024;
    private final Map<Integer, Throwable> speculativeCancelledCallbacks = new LinkedHashMap<Integer, Throwable>(
            16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Throwable> eldest) {
            return size() > MAX_SPECULATIVE_CANCELLED_CALLBACKS;
        }
    };
    // Packets whose sendDirect() is between packetId publication and callback
    // registration. Guarded by callbackLock.
    private final Set<Integer> pendingSendPackets = new HashSet<>();
    // Packets whose sendDirect() has atomically claimed permission to encode and
    // whose bytes have not yet been fully flushed. Guarded by callbackLock.
    // A concurrent timeout cancellation observes ENCODING/ENCODED and must
    // isolate the connection instead of pretending the packet was cancelled.
    private final Set<Integer> encodingPackets = new HashSet<>();
    // Packets that were successfully encoded and are waiting for their ack.
    // Guarded by callbackLock.
    private final Set<Integer> encodedPackets = new HashSet<>();
    // Bounded history of packet ids that were encoded on the wire. Unlike
    // encodedPackets this is not removed when a timeout/response claims or
    // completes the callback: a caller that times out afterwards must still be
    // told the packet may have reached the server.
    private static final int MAX_POSSIBLY_ENCODED_PACKETS = 4096;
    private final Set<Integer> possiblyEncodedPackets = new LinkedHashSet<Integer>() {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean add(Integer packetId) {
            boolean added = super.add(packetId);
            while (size() > MAX_POSSIBLY_ENCODED_PACKETS) {
                Iterator<Integer> it = iterator();
                if (!it.hasNext())
                    break;
                it.next();
                it.remove();
            }
            return added;
        }
    };
    // Recently completed/removed packet ids: stale fail/remove calls for them
    // must not be remembered as pre-cancellations. Bounded LRU, cleared on close.
    private static final int MAX_COMPLETED_CALLBACKS = 4096;
    private final Map<Integer, Boolean> completedCallbacks = new LinkedHashMap<Integer, Boolean>(
            16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> eldest) {
            return size() > MAX_COMPLETED_CALLBACKS;
        }
    };
    private final Object callbackLock = new Object();
    private final ReentrantLock fallbackWriteLock = new ReentrantLock();
    private volatile ReentrantLock writeLock = fallbackWriteLock;
    private final AtomicInteger nextId = new AtomicInteger(0);
    private final NetClient netClient;
    private boolean closeNetClientOnClose;
    private volatile boolean closing;
    private int reservedSessions;
    private final int maxSharedSize;
    private final boolean shared;

    public ReentrantLock getWriteLock() {
        return writeLock;
    }

    // Closing ClientSession instances on a scheduler/event-loop thread can wait
    // for the scheduler to run tasks that the scheduler thread itself is blocking
    // (for example a client thread waiting for a register task holds a session
    // state transition). Defer only the session.close() fan-out; connection
    // state, channel close and callback failures stay synchronous in close().
    private static final ExecutorService SESSION_CLOSE_EXECUTOR = Executors
            .newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Lealone-TcpClientSessionClose");
                t.setDaemon(true);
                return t;
            });

    private volatile Throwable pendingException;

    private static final class TimeoutCheck {
        final int packetId;
        final AckAsyncCallback<?, ?> callback;
        final CountDownLatch decided = new CountDownLatch(1);
        Throwable failure;
        boolean failureAsDbException;
        boolean removed;

        TimeoutCheck(int packetId, AckAsyncCallback<?, ?> callback) {
            this.packetId = packetId;
            this.callback = callback;
        }
    }

    private static final class ClaimedFailure {
        final int packetId;
        final AckAsyncCallback<?, ?> callback;
        final Throwable failure;
        final boolean asDbException;

        ClaimedFailure(int packetId, AckAsyncCallback<?, ?> callback, Throwable failure,
                boolean asDbException) {
            this.packetId = packetId;
            this.callback = callback;
            this.failure = failure;
            this.asDbException = asDbException;
        }
    }

    public TcpClientConnection(WritableChannel writableChannel, NetClient netClient, int maxSharedSize,
            boolean shared, NetBuffer inBuffer, NetBuffer outBuffer) {
        super(writableChannel, false, inBuffer, outBuffer);
        this.netClient = netClient;
        this.maxSharedSize = maxSharedSize;
        this.shared = shared;
        this.writeLock = outBuffer != null ? outBuffer.getWriteLock() : fallbackWriteLock;
    }

    @Override
    public TransferOutputStream resetTransferOutputStream(NetBuffer outBuffer) {
        TransferOutputStream stream = super.resetTransferOutputStream(outBuffer);
        writeLock = outBuffer != null ? outBuffer.getWriteLock() : fallbackWriteLock;
        return stream;
    }

    public int getNextId() {
        return nextId.incrementAndGet();
    }

    public int getCurrentId() {
        return nextId.get();
    }

    @Override
    public void addAsyncCallback(int packetId, AckAsyncCallback<?, ?> ac) {
        addAsyncCallback(-1, packetId, ac);
    }

    public void addAsyncCallback(int sessionId, int packetId, AckAsyncCallback<?, ?> ac) {
        Throwable cancelledFailure = null;
        synchronized (callbackLock) {
            // Serialize with removeSession()/close() so a session cleanup cannot
            // remove the session between the membership check and callback put.
            synchronized (this) {
                if (isClosed()) {
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "connection closed");
                }
                if (sessionId >= 0 && !sessions.containsKey(sessionId)) {
                    throw DbException.get(ErrorCode.CONNECTION_BROKEN_1, "session closed");
                }
                cancelledFailure = cancelledCallbacks.remove(packetId);
                if (cancelledFailure == null)
                    cancelledFailure = speculativeCancelledCallbacks.remove(packetId);
                pendingSendPackets.remove(packetId);
                if (cancelledFailure == null) {
                    removeCallbackMetaLocked(packetId);
                    callbackMap.put(packetId, ac);
                    if (sessionId >= 0) {
                        callbackSessionMap.put(packetId, sessionId);
                        Set<Integer> ids = sessionCallbackIds.get(sessionId);
                        if (ids == null) {
                            ids = new LinkedHashSet<>();
                            sessionCallbackIds.put(sessionId, ids);
                        }
                        ids.add(packetId);
                    }
                } else {
                    removeCallbackMetaLocked(packetId);
                    markCallbackCompletedLocked(packetId);
                }
            }
        }
        if (cancelledFailure != null && ac != null && ac.getAsyncResult() == null) {
            // The request timed out (or was cancelled) before its callback was
            // registered; fail the callback immediately without registering it.
            // sendDirect() observes the completed callback and skips encoding the
            // packet so a cancelled COMMIT/ROLLBACK is never written late.
            ac.setAsyncResult(cancelledFailure);
        }
    }

    private void removeCallbackMetaLocked(int packetId) {
        Integer sessionId = callbackSessionMap.remove(packetId);
        if (sessionId != null) {
            Set<Integer> ids = sessionCallbackIds.get(sessionId);
            if (ids != null) {
                ids.remove(packetId);
                if (ids.isEmpty())
                    sessionCallbackIds.remove(sessionId);
            }
        }
    }

    public void markCallbackPendingRegistration(int packetId) {
        synchronized (callbackLock) {
            if (completedCallbacks.containsKey(packetId))
                return;
            pendingSendPackets.add(packetId);
            // Promote a pre-cancellation that arrived just before the mark so it
            // cannot be evicted as an unknown/synthetic id.
            Throwable speculative = speculativeCancelledCallbacks.remove(packetId);
            if (speculative != null) {
                cancelledCallbacks.remove(packetId);
                cancelledCallbacks.put(packetId, speculative);
            }
        }
    }

    public void clearCallbackPendingRegistration(int packetId) {
        synchronized (callbackLock) {
            pendingSendPackets.remove(packetId);
        }
    }

    /**
     * Forget a pre-registration cancellation for a packet id whose send task
     * abandoned sending before encoding (so it will never call
     * addAsyncCallback). Without this, the abandoned real id stays in
     * cancelledCallbacks forever and its bounded LRU can evict cancellations
     * for genuinely pending callbacks. The id is marked completed so a late
     * stale fail/remove for it cannot be remembered as a real cancellation.
     */
    public void discardCancelledCallback(int packetId) {
        if (packetId <= 0)
            return;
        synchronized (callbackLock) {
            if (callbackMap.containsKey(packetId) || checkingCallbacks.containsKey(packetId)
                    || inFlightCallbacks.containsKey(packetId))
                return;
            pendingSendPackets.remove(packetId);
            removeCallbackMetaLocked(packetId);
            cancelledCallbacks.remove(packetId);
            speculativeCancelledCallbacks.remove(packetId);
            completedCallbacks.put(packetId, Boolean.TRUE);
        }
    }

    private void markCallbackCompletedLocked(int packetId) {
        if (packetId <= 0)
            return;
        cancelledCallbacks.remove(packetId);
        speculativeCancelledCallbacks.remove(packetId);
        encodedPackets.remove(packetId);
        completedCallbacks.put(packetId, Boolean.TRUE);
    }

    /**
     * Atomically claim permission to encode packetId and register the visible
     * cancellation check in the same critical section as a concurrent
     * cancellation. Returns false when the packet must not be encoded (already
     * cancelled, callback completed or removed). When false, the caller must
     * fail its send without touching the output stream.
     */
    public boolean beginPacketEncode(int packetId, AckAsyncCallback<?, ?> ac,
            AtomicBoolean cancelFlag) {
        synchronized (callbackLock) {
            if (cancelFlag != null && cancelFlag.get()) {
                if (ac != null) {
                    if (callbackMap.get(packetId) == ac) {
                        callbackMap.remove(packetId);
                        removeCallbackMetaLocked(packetId);
                    }
                    markCallbackCompletedLocked(packetId);
                }
                return false;
            }
            if (ac != null) {
                TimeoutCheck check = checkingCallbacks.get(packetId);
                if (check != null && check.callback == ac)
                    return false;
                if (ac.getAsyncResult() != null || callbackMap.get(packetId) != ac) {
                    if (callbackMap.get(packetId) == ac) {
                        callbackMap.remove(packetId);
                        removeCallbackMetaLocked(packetId);
                    }
                    markCallbackCompletedLocked(packetId);
                    return false;
                }
            }
            encodingPackets.add(packetId);
            return true;
        }
    }

    /**
     * Finish the encode claim started by beginPacketEncode(). When the policy
     * successfully encoded the packet and the callback is still registered, the
     * packet is marked encoded so a later cancellation reports ENCODED instead
     * of silently cancelling something the server may already execute.
     */
    public void finishPacketEncode(int packetId, boolean encoded, AckAsyncCallback<?, ?> ac) {
        synchronized (callbackLock) {
            encodingPackets.remove(packetId);
            if (encoded) {
                possiblyEncodedPackets.add(Integer.valueOf(packetId));
                if (ac != null && callbackMap.get(packetId) == ac
                        && ac.getAsyncResult() == null) {
                    encodedPackets.add(packetId);
                }
            }
        }
    }

    /**
     * Cancel a pending callback for a timed-out caller. The caller's cancel flag
     * is published before callbackLock is released so an encode decision can
     * never observe "not cancelled" after this method returns ENCODED/ENCODING.
     */
    public CancelOutcome cancelAsyncCallback(int packetId, Throwable e,
            AtomicBoolean cancelFlag) {
        ClaimedFailure failure = null;
        CancelOutcome outcome;
        synchronized (callbackLock) {
            if (cancelFlag != null)
                cancelFlag.set(true);
            boolean encoding = encodingPackets.contains(packetId);
            boolean encoded = encodedPackets.contains(packetId)
                    || possiblyEncodedPackets.contains(Integer.valueOf(packetId))
                    || inFlightCallbacks.containsKey(packetId);
            if (encoding)
                outcome = CancelOutcome.ENCODING;
            else if (encoded)
                outcome = CancelOutcome.ENCODED;
            else
                outcome = CancelOutcome.CANCELLED;
            AckAsyncCallback<?, ?> ac = callbackMap.remove(packetId);
            removeCallbackMetaLocked(packetId);
            if (ac == null) {
                TimeoutCheck check = checkingCallbacks.get(packetId);
                if (check != null) {
                    if (check.failure == null) {
                        check.failure = e;
                        check.failureAsDbException = false;
                    }
                    return outcome;
                }
                if (outcome == CancelOutcome.CANCELLED
                        && !inFlightCallbacks.containsKey(packetId)) {
                    recordCancelledCallbackLocked(packetId, e);
                }
            } else {
                markCallbackCompletedLocked(packetId);
                if (inFlightCallbacks.get(packetId) != ac && ac.getAsyncResult() == null) {
                    inFlightCallbacks.put(packetId, ac);
                    failure = new ClaimedFailure(packetId, ac, e, false);
                }
            }
        }
        if (failure != null)
            completeFailure(failure);
        return outcome;
    }

    public void removeAsyncCallback(int packetId) {
        synchronized (callbackLock) {
            Map<Integer, AckAsyncCallback<?, ?>> map = callbackMap;
            AckAsyncCallback<?, ?> removed = map != null ? map.remove(packetId) : null;
            removeCallbackMetaLocked(packetId);
            TimeoutCheck check = checkingCallbacks.get(packetId);
            if (check != null) {
                check.removed = true;
            } else if (removed != null) {
                markCallbackCompletedLocked(packetId);
            } else if (!inFlightCallbacks.containsKey(packetId)) {
                recordCancelledCallbackLocked(packetId, DbException.get(
                        ErrorCode.CONNECTION_BROKEN_1, "callback removed before registration"));
            }
        }
    }

    private void recordCancelledCallbackLocked(int packetId, Throwable failure) {
        if (completedCallbacks.containsKey(packetId))
            return;
        Throwable f = failure != null ? failure : DbException.get(
                ErrorCode.CONNECTION_BROKEN_1, "callback cancelled before registration");
        boolean realPending = pendingSendPackets.contains(packetId)
                || (packetId > 0 && packetId <= nextId.get());
        if (realPending) {
            speculativeCancelledCallbacks.remove(packetId);
            cancelledCallbacks.remove(packetId);
            cancelledCallbacks.put(packetId, f);
        } else {
            speculativeCancelledCallbacks.remove(packetId);
            speculativeCancelledCallbacks.put(packetId, f);
        }
    }

    /**
     * Atomically claim and fail the exact callback if it has not completed yet.
     */
    public void failAsyncCallback(int packetId, AckAsyncCallback<?, ?> ac, Throwable e) {
        boolean claimed = false;
        synchronized (callbackLock) {
            Map<Integer, AckAsyncCallback<?, ?>> map = callbackMap;
            if (map != null && map.remove(packetId, ac)) {
                removeCallbackMetaLocked(packetId);
                markCallbackCompletedLocked(packetId);
                if (inFlightCallbacks.get(packetId) == ac || ac.getAsyncResult() != null)
                    return;
                inFlightCallbacks.put(packetId, ac);
                claimed = true;
            } else {
                TimeoutCheck check = checkingCallbacks.get(packetId);
                if (check != null && check.callback == ac) {
                    if (check.failure == null) {
                        check.failure = e;
                        check.failureAsDbException = false;
                    }
                    return;
                }
                if (inFlightCallbacks.get(packetId) == ac)
                    return;
                if (ac.getAsyncResult() != null)
                    return;
                // The callback never reached callbackMap (for example addAsyncCallback
                // rejected the connection as closed) or was removed explicitly; no other
                // completion path owns it, so fail it here.
                markCallbackCompletedLocked(packetId);
                inFlightCallbacks.put(packetId, ac);
                claimed = true;
            }
        }
        if (claimed) {
            try {
                ac.setAsyncResult(e);
            } finally {
                synchronized (callbackLock) {
                    inFlightCallbacks.remove(packetId, ac);
                }
            }
        }
    }

    /**
     * Atomically remove and fail the pending callback registered for packetId
     * (regardless of which exact callback instance is registered).
     */
    public void failAsyncCallback(int packetId, Throwable e) {
        cancelAsyncCallback(packetId, e, null);
    }

    public void failAsyncCallback(int packetId, Throwable e, AtomicBoolean cancelFlag) {
        cancelAsyncCallback(packetId, e, cancelFlag);
    }

    /**
     * Fail every pending ack callback owned by sessionId with failure. Called by
     * ClientSession cleanup after the session has been detached, so shared
     * connections only fail the closing session's requests and late responses
     * find no matching callback.
     */
    public void failAsyncCallbacksForSession(int sessionId, Throwable failure) {
        if (failure == null)
            failure = DbException.get(ErrorCode.CONNECTION_BROKEN_1, "session closed");
        List<ClaimedFailure> claimedFailures = new ArrayList<>();
        synchronized (callbackLock) {
            Set<Integer> ids = sessionCallbackIds.remove(sessionId);
            if (ids == null || ids.isEmpty())
                return;
            for (Integer packetId : ids) {
                callbackSessionMap.remove(packetId);
                AckAsyncCallback<?, ?> callback = callbackMap.remove(packetId);
                if (callback == null) {
                    TimeoutCheck check = checkingCallbacks.get(packetId);
                    if (check != null && check.failure == null) {
                        check.failure = failure;
                        check.failureAsDbException = true;
                    }
                    continue;
                }
                markCallbackCompletedLocked(packetId);
                if (inFlightCallbacks.get(packetId) == callback
                        || callback.getAsyncResult() != null)
                    continue;
                inFlightCallbacks.put(packetId, callback);
                claimedFailures.add(new ClaimedFailure(packetId, callback, failure, true));
            }
        }
        for (ClaimedFailure f : claimedFailures) {
            try {
                completeFailure(f);
            } catch (Throwable t) {
                logger.warn("Failed to fail pending callback for closed session", t);
            }
        }
    }

    public void setCloseNetClientOnClose(boolean closeNetClientOnClose) {
        this.closeNetClientOnClose = closeNetClientOnClose;
    }

    public void markClosing() {
        closing = true;
    }

    @Override
    public boolean isClosing() {
        return closing;
    }

    public void close() {
        closing = true;
        synchronized (this) {
            if (isClosed())
                return;
            // Set closed before invoking session.close(): ClientSession.closeQuarantined
            // calls back into TcpClientConnection.close(), and reentrant close must be a no-op.
            closed = true;
        }
        Throwable failure = null;
        // Never recycle the input buffer here: for NIO connections it is the
        // scheduler-wide shared inputBuffer owned/recycled by NioEventLoop.read,
        // and close() may run inside handleResponse() while that read loop is
        // still parsing packets (or concurrently from another thread). BIO
        // connections own a dedicated buffer that is recycled by their read path
        // and otherwise left for GC.
        // 如果还有回调未处理需要设置异常，避免等待回调结果的线程一直死等。
        // Claim all callbacks under callbackLock, then complete them outside the lock.
        List<ClaimedFailure> claimedFailures = new ArrayList<>();
        synchronized (callbackLock) {
            cancelledCallbacks.clear();
            speculativeCancelledCallbacks.clear();
            pendingSendPackets.clear();
            completedCallbacks.clear();
            encodingPackets.clear();
            encodedPackets.clear();
            possiblyEncodedPackets.clear();
            Map<Integer, AckAsyncCallback<?, ?>> callbacks = callbackMap;
            boolean hasCallbacks = callbacks != null && !callbacks.isEmpty();
            boolean hasChecking = !checkingCallbacks.isEmpty();
            if (hasCallbacks || hasChecking) {
                DbException e;
                Throwable pending = pendingException;
                pendingException = null;
                if (pending != null) {
                    e = DbException.convert(pending);
                } else {
                    e = DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                            "unexpected status " + Session.STATUS_CLOSED);
                }
                if (hasCallbacks) {
                    for (Integer packetId : new ArrayList<>(callbacks.keySet())) {
                        // Remove before failing so a concurrent response/timeout thread
                        // cannot complete the same callback as well.
                    AckAsyncCallback<?, ?> callback = callbacks.remove(packetId);
                    if (callback == null || inFlightCallbacks.get(packetId) == callback
                            || callback.getAsyncResult() != null)
                        continue;
                    markCallbackCompletedLocked(packetId);
                    inFlightCallbacks.put(packetId, callback);
                        claimedFailures.add(new ClaimedFailure(packetId, callback, e, true));
                    }
                }
                for (TimeoutCheck check : new ArrayList<>(checkingCallbacks.values())) {
                    // A timeout check owns this callback outside callbackLock; it will
                    // observe the failure after its check and complete it exactly once.
                    if (check.failure == null) {
                        check.failure = e;
                        check.failureAsDbException = true;
                    }
                }
                callbackSessionMap.clear();
                sessionCallbackIds.clear();
            }
        }
        for (ClaimedFailure f : claimedFailures) {
            try {
                completeFailure(f);
            } catch (Throwable t) {
                if (failure == null)
                    failure = t;
                else if (failure != t)
                    failure.addSuppressed(t);
            }
        }
        try {
            super.close();
        } catch (Throwable e) {
            if (failure == null)
                failure = e;
            else if (failure != e)
                failure.addSuppressed(e);
        }

        List<Session> sessionList = null;
        Map<Integer, Session> sessionMap = sessions;
        if (sessionMap != null) {
            synchronized (this) {
                sessionList = new ArrayList<>(sessionMap.values());
                sessionMap.clear();
            }
        }
        if (sessionList != null) {
            boolean deferSessionClose = SchedulerThread.isScheduler();
            if (!deferSessionClose) {
                NetEventLoop eventLoop = getWritableChannel() != null
                        ? getWritableChannel().getEventLoop()
                        : null;
                deferSessionClose = eventLoop != null && eventLoop.isEventLoopThread();
            }
            if (deferSessionClose && !sessionList.isEmpty()) {
                final List<Session> toClose = sessionList;
                try {
                    SESSION_CLOSE_EXECUTOR.execute(() -> closeSessions(toClose));
                } catch (Throwable t) {
                    closeSessions(sessionList);
                }
            } else {
                closeSessions(sessionList);
            }
        }

        // 如果关闭了不能再调用，关闭NetClient时也会关闭连接，重复调用会导致ConcurrentModificationException
        try {
            if (netClient != null && !netClient.isClosed()) {
                netClient.removeConnection(this);
                if (closeNetClientOnClose) {
                    // Only connections created by a Bio-only NetClient own that
                    // NetClient; NIO/exclusive connections share the scheduler's.
                    netClient.close();
                }
            }
        } catch (Throwable e) {
            if (failure == null)
                failure = e;
            else if (failure != e)
                failure.addSuppressed(e);
        }
        if (failure != null)
            logger.warn("Failed to close client connection", failure);
    }

    private Session getSession(int sessionId) {
        Map<Integer, Session> map = sessions;
        return map == null ? null : map.get(sessionId);
    }

    public boolean addSession(int sessionId, Session session) {
        Map<Integer, Session> map = sessions;
        if (map == null)
            return false;
        // Serialize with close() so a session cannot be added after close has
        // snapshotted and cleared the session map.
        synchronized (this) {
            if (isClosed() || closing)
                return false;
            if (reservedSessions > 0) {
                reservedSessions--;
            }
            map.put(sessionId, session);
            return true;
        }
    }

    @Override
    public boolean tryReserveForReuse(boolean exclusive) {
        // Observe candidate load outside the connection lock (also lets
        // instrumentation observe selection before the atomic revalidation).
        getSharedSize();
        synchronized (this) {
            if (isClosed() || closing) {
                return false;
            }
            if (exclusive) {
                if (maxSharedSize != 1 || sessions.size() + reservedSessions != 0) {
                    return false;
                }
            } else {
                if (maxSharedSize == 1) {
                    return false;
                }
                if (maxSharedSize > 0 && sessions.size() + reservedSessions >= maxSharedSize) {
                    return false;
                }
            }
            reservedSessions++;
            return true;
        }
    }

    @Override
    public void releaseReservedSessionSlot() {
        synchronized (this) {
            if (reservedSessions > 0) {
                reservedSessions--;
            }
        }
    }

    public Session markClosingAndRemoveSession(int sessionId) {
        Map<Integer, Session> map = sessions;
        synchronized (this) {
            closing = true;
            return map == null ? null : map.remove(sessionId);
        }
    }

    public Session removeSession(int sessionId) {
        Map<Integer, Session> map = sessions;
        if (map == null)
            return null;
        Session session;
        // Serialize with addAsyncCallback(sessionId, ...) and close() so no
        // callback for this session can be registered after removal returns.
        synchronized (this) {
            session = map.remove(sessionId);
        }
        // 不在这里删除连接，这会导致很多问题
        // if (netClient != null && sessions.isEmpty()) {
        // netClient.removeConnection(inetSocketAddress);
        // }
        return session;
    }

    @Override
    protected void handleResponse(TransferInputStream in, int packetId, int status) throws IOException {
        checkClosed();
        DbException e = null;
        if (status == Session.STATUS_OK) {
            // ok
        } else if (status == Session.STATUS_ERROR) {
            e = parseError(in);
        } else if (status == Session.STATUS_CLOSED) {
            in = null;
        } else if (status == Session.STATUS_RUN_MODE_CHANGED) {
            onRunModeChanged(in);
            return;
        } else if (status == Session.STATUS_REPLICATING) {
            // ok
        } else {
            e = DbException.get(ErrorCode.CONNECTION_BROKEN_1, "unexpected status " + status);
        }

        // Atomically claim the callback for every response status, including
        // STATUS_REPLICATING: duplicate/late responses must be first-wins and
        // cannot complete handlers a second time. The handler itself runs outside
        // callbackLock so it may re-enter addAsyncCallback/close/etc.
        AckAsyncCallback<?, ?> ac = claimResponseCallback(packetId);
        if (ac != null) {
            try {
                if (e != null)
                    ac.setAsyncResult(e);
                else
                    ac.handleAckPacket(in);
            } finally {
                synchronized (callbackLock) {
                    inFlightCallbacks.remove(packetId, ac);
                }
            }
            return;
        }
        String msg = "Async callback is null, may be a bug! packetId = " + packetId;
        if (e != null) {
            logger.warn(msg, e);
        } else {
            logger.warn(msg);
        }
    }

    private void onRunModeChanged(TransferInputStream in) throws IOException {
        int sessionId = in.readInt();
        Session session = getSession(sessionId);
        if (session == null) {
            logger.warn("RunModeChanged, but client session not found, sessionId: {}", sessionId);
            return;
        }
        String newTargetNodes = in.readString();
        String deadNodes = in.readString();
        String writableNodes = in.readString();
        session.runModeChanged(newTargetNodes, deadNodes, writableNodes);
    }

    @Override
    public void handleException(Exception e) {
        if (e != null)
            pendingException = e;
        if (netClient != null)
            netClient.removeConnection(this);
    }

    private static void closeSessions(List<Session> sessionList) {
        for (Session s : sessionList) {
            try {
                s.close();
            } catch (Exception e) { // 忽略异常
            }
        }
    }

    public Throwable getPendingException() {
        return pendingException;
    }

    @Override
    public void checkTimeout(long currentTime) {
        // 处于阻塞io状态下时不需要调度器检查，否则会有java.util.ConcurrentModificationException
        if (getWritableChannel().isBio())
            return;
        Map<Integer, AckAsyncCallback<?, ?>> callbacks = callbackMap;
        if (callbacks == null || callbacks.isEmpty())
            return;
        List<Integer> packetIds = new ArrayList<>(callbacks.keySet());
        for (Integer packetId : packetIds) {
            TimeoutCheck check;
            synchronized (callbackLock) {
                if (checkingCallbacks.containsKey(packetId))
                    continue;
                // Claim the exact callback instance before releasing the lock so a
                // concurrent response/close either waits for the decision or wins
                // before this callback is claimed.
                AckAsyncCallback<?, ?> ac = callbacks.remove(packetId);
                if (ac == null)
                    continue;
                if (ac.getAsyncResult() != null) {
                    removeCallbackMetaLocked(packetId);
                    markCallbackCompletedLocked(packetId);
                    continue;
                }
                check = new TimeoutCheck(packetId, ac);
                checkingCallbacks.put(packetId, check);
            }
            runTimeoutCheck(check, currentTime);
        }
    }

    private AckAsyncCallback<?, ?> claimResponseCallback(int packetId) {
        boolean interrupted = false;
        try {
            while (true) {
                TimeoutCheck check;
                synchronized (callbackLock) {
                    Map<Integer, AckAsyncCallback<?, ?>> callbacks = callbackMap;
                    AckAsyncCallback<?, ?> ac = callbacks == null ? null
                            : callbacks.remove(packetId);
                    if (ac != null) {
                        removeCallbackMetaLocked(packetId);
                        markCallbackCompletedLocked(packetId);
                        if (ac.getAsyncResult() != null)
                            return null;
                        inFlightCallbacks.put(packetId, ac);
                        return ac;
                    }
                    if (inFlightCallbacks.containsKey(packetId))
                        return null;
                    check = checkingCallbacks.get(packetId);
                    if (check == null)
                        return null;
                }
                try {
                    // Wait for checkTimeout() to decide whether this callback timed out.
                    // If it did not, the callback is reinserted and we retry and claim it.
                    // An interrupt must not silently drop the response: keep waiting for
                    // the decision (clearing the interrupt while blocked) and retry, then
                    // restore the interrupt status before returning.
                    check.decided.await();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private void runTimeoutCheck(TimeoutCheck check, long currentTime) {
        AckAsyncCallback<?, ?> ac = check.callback;
        Throwable handlerError = null;
        ClaimedFailure failure = null;
        try {
            try {
                // ac.checkTimeout() both tests the timeout and completes the callback,
                // so it must never run while callbackLock is held: its handler may
                // re-enter this connection (close/addAsyncCallback/etc.).
                ac.checkTimeout(currentTime);
            } catch (Throwable t) {
                handlerError = t;
            }
            boolean completed = ac.getAsyncResult() != null;
            synchronized (callbackLock) {
                checkingCallbacks.remove(check.packetId, check);
                if (!completed) {
                    if (check.failure != null) {
                        removeCallbackMetaLocked(check.packetId);
                        markCallbackCompletedLocked(check.packetId);
                        inFlightCallbacks.put(check.packetId, ac);
                        failure = new ClaimedFailure(check.packetId, ac, check.failure,
                                check.failureAsDbException);
                    } else if (handlerError != null) {
                        removeCallbackMetaLocked(check.packetId);
                        markCallbackCompletedLocked(check.packetId);
                        inFlightCallbacks.put(check.packetId, ac);
                        failure = new ClaimedFailure(check.packetId, ac, handlerError, false);
                    } else if (check.removed) {
                        // Explicitly removed by removeAsyncCallback: leave uncompleted.
                        removeCallbackMetaLocked(check.packetId);
                        markCallbackCompletedLocked(check.packetId);
                    } else if (isClosed()) {
                        removeCallbackMetaLocked(check.packetId);
                        markCallbackCompletedLocked(check.packetId);
                        inFlightCallbacks.put(check.packetId, ac);
                        failure = new ClaimedFailure(check.packetId, ac,
                                DbException.get(ErrorCode.CONNECTION_BROKEN_1,
                                        "connection closed"),
                                true);
                    } else if (!callbackMap.containsKey(check.packetId)) {
                        // Not timed out: reinsert so a late response can still claim it.
                        callbackMap.put(check.packetId, ac);
                    }
                } else {
                    removeCallbackMetaLocked(check.packetId);
                    markCallbackCompletedLocked(check.packetId);
                }
            }
            // Release response waiters before running any failure callback outside
            // callbackLock: a blocking callback must not stall a concurrent response.
            check.decided.countDown();
            if (failure != null) {
                completeFailure(failure);
                failure = null;
            }
        } finally {
            ClaimedFailure unexpected = null;
            synchronized (callbackLock) {
                if (checkingCallbacks.remove(check.packetId, check)
                        && ac.getAsyncResult() == null
                        && inFlightCallbacks.get(check.packetId) != ac) {
                    removeCallbackMetaLocked(check.packetId);
                    markCallbackCompletedLocked(check.packetId);
                    inFlightCallbacks.put(check.packetId, ac);
                    unexpected = new ClaimedFailure(check.packetId, ac,
                            DbException.get(ErrorCode.CONNECTION_BROKEN_1, "timeout check aborted"),
                            true);
                }
            }
            check.decided.countDown();
            if (unexpected != null) {
                try {
                    completeFailure(unexpected);
                } catch (Throwable ignored) {
                }
            }
        }
        if (handlerError != null)
            rethrow(handlerError);
    }

    private void completeFailure(ClaimedFailure f) {
        try {
            if (f.asDbException) {
                DbException e = f.failure instanceof DbException ? (DbException) f.failure
                        : DbException.convert(f.failure);
                f.callback.setDbException(e, true);
            } else {
                f.callback.setAsyncResult(f.failure);
            }
        } finally {
            synchronized (callbackLock) {
                inFlightCallbacks.remove(f.packetId, f.callback);
            }
        }
    }

    private static void rethrow(Throwable t) {
        if (t instanceof RuntimeException)
            throw (RuntimeException) t;
        if (t instanceof Error)
            throw (Error) t;
        throw DbException.convert(t);
    }

    @Override
    public boolean isShared() {
        return shared;
    }

    @Override
    public int getSharedSize() {
        Map<Integer, Session> map = sessions;
        return map == null ? 0 : map.size();
    }

    @Override
    public int getMaxSharedSize() {
        return maxSharedSize;
    }
}
