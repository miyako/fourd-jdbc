/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A native connection. One thread at a time may use it; the others wait. {@link #cancel} and
 * {@link #abort} are for the threads that cannot wait.
 */
final class Session {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int LOGOUT_TIMEOUT = 5_000;

    /** What has to be freed. Apart from the session, so that the cleaner does not keep that alive. */
    private static final class Handle implements Runnable {
        /** Guarded by this object. The thread that holds the session's lock may use a copy. */
        private long address;

        synchronized long get() {
            return address;
        }

        synchronized void abort() {
            if (address != 0) {
                Native.abort(address);
            }
        }

        void close(boolean logOut) {
            long last;
            synchronized (this) {
                last = address;
                address = 0;
            }
            if (last != 0) {
                if (logOut) {
                    Native.setReadTimeout(last, LOGOUT_TIMEOUT);
                }
                Native.close(last, logOut);
            }
        }

        /** The connection was forgotten. A cleaner must not wait for a server, so there is no logout. */
        @Override
        public void run() {
            close(false);
        }
    }

    /** What an interrupted call was interrupted for. */
    private enum Interruption { NONE, CANCELLED, TIMED_OUT, ABORTED }

    private final ReentrantLock lock = new ReentrantLock();
    private final Handle handle = new Handle();
    private final Cleaner.Cleanable cleanable;
    final boolean encrypted;
    private volatile boolean closed;
    private volatile int readTimeout;

    /** The statement whose request is on its way. Both guarded by {@link #handle}. */
    private Object caller;
    private Interruption interruption = Interruption.NONE;

    Session(Settings settings) throws SQLException {
        long start = System.nanoTime();
        ByteBuffer reply;
        try (TrustedCertificates trusted = TrustedCertificates.of(settings)) {
            reply = open(Native.connect(utf8(settings.host), settings.port, utf8(settings.user),
                    utf8(settings.password), utf8(settings.imageTypes), settings.connectTimeout * 1000,
                    settings.readTimeout * 1000, settings.sslMode.ordinal(), utf8(trusted.path()), utf8(path(settings.sslCert)),
                    utf8(path(settings.sslKey)), utf8(settings.sslHostname)));
        }
        if (reply.get() != 0) {
            long code = reply.getLong();
            reply.get();
            String message = text(reply);
            if (code == 1105) { /* the number of an ambiguous alias, too */
                throw Errors.of("28000", 1105, "4D error 1105: " + message);
            }
            boolean late = System.nanoTime() - start >= settings.connectTimeout * 1_000_000_000L;
            throw Errors.of(late ? "HYT01" : "08001", code == -1 ? 0 : (int) code,
                    "Cannot connect to " + settings.host + ":" + settings.port + ": " + message);
        }
        synchronized (handle) {
            handle.address = reply.getLong();
        }
        encrypted = reply.get() != 0;
        readTimeout = settings.readTimeout * 1000;
        cleanable = CLEANER.register(this, handle);
    }

    private static String path(String file) {
        return file == null ? null : new java.io.File(file).getAbsolutePath();
    }

    private static byte[] utf8(String text) {
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    private static ByteBuffer open(byte[] reply) throws SQLException {
        if (reply == null) {
            throw Errors.of("HY001", "Not enough memory for the answer; a smaller pageSize may help");
        }
        return ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
    }

    static String text(ByteBuffer reply) {
        int length = reply.getInt();
        String text = new String(reply.array(), reply.position(), length, StandardCharsets.UTF_8);
        reply.position(reply.position() + length);
        return text;
    }

    private interface Request {
        byte[] send(long address);
    }

    /** Returns the answer, positioned after the status. */
    private ByteBuffer send(Object statement, int timeout, Request request) throws SQLException {
        lock.lock();
        try {
            long address = handle.get();
            if (closed || address == 0) {
                throw Errors.closed("connection");
            }
            Future<?> limit = null;
            synchronized (handle) {
                caller = statement == null ? this : statement;
                interruption = Interruption.NONE;
            }
            if (timeout > 0) {
                Object expected = statement == null ? this : statement;
                limit = Watchdog.after(timeout, () -> interrupt(expected, Interruption.TIMED_OUT));
            }
            byte[] bytes;
            Interruption reason;
            try {
                bytes = request.send(address);
            } finally {
                synchronized (handle) {
                    caller = null;
                    reason = interruption;
                }
                if (limit != null) {
                    limit.cancel(false);
                }
            }
            if (reason != Interruption.NONE) {
                /* Even if the answer made it: the socket is shut down. */
                release(false);
                throw reason == Interruption.TIMED_OUT
                        ? Errors.of("HYT00", "The time limit was exceeded; the connection had to be closed")
                        : reason == Interruption.CANCELLED
                        ? Errors.of("57014", "The statement was cancelled; the connection had to be closed")
                        : Errors.of("08003", "The connection was aborted");
            }
            ByteBuffer reply = open(bytes);
            if (reply.get() != 0) {
                throw error(reply);
            }
            return reply;
        } finally {
            lock.unlock();
        }
    }

    private static final int LOST = 1;
    private static final int TIMEOUT = 2;
    private static final int IN_ROWS = 4;

    private SQLException error(ByteBuffer reply) {
        long code = reply.getLong();
        int flags = reply.get();
        String message = text(reply);
        if ((flags & LOST) != 0) {
            release(false);
            if ((flags & TIMEOUT) != 0) {
                return Errors.of("HYT00", "No answer within the read timeout; the connection was closed: " + message);
            }
            if (code == -1) {
                return Errors.of("08S01", "The connection to the 4D SQL server was lost: " + message);
            }
        }
        SQLException e = Errors.server(code, message);
        return (flags & IN_ROWS) != 0 ? new RowError(e) : e;
    }

    /** Marks errors in the data of a row: they leave the server's transaction open. */
    static final class RowError extends java.sql.SQLDataException {
        private static final long serialVersionUID = 1;

        RowError(SQLException e) {
            super(e.getMessage(), e.getSQLState(), e.getErrorCode());
        }
    }

    ByteBuffer execute(Object statement, int timeout, String sql, byte[] parameters, int pageSize)
            throws SQLException {
        byte[] bytes = sql.getBytes(StandardCharsets.UTF_8);
        return send(statement, timeout, address -> Native.execute(address, bytes, parameters, pageSize));
    }

    ByteBuffer fetch(Object statement, int timeout, int result, int pageSize) throws SQLException {
        return send(statement, timeout, address -> Native.fetch(address, result, pageSize));
    }

    void closeResult(int result) throws SQLException {
        if (!closed) {
            send(null, 0, address -> Native.closeResult(address, result));
        }
    }

    /** Whether the connection is idle and the server has not hung up. */
    boolean isAlive() {
        lock.lock();
        try {
            long address = handle.get();
            return !closed && address != 0 && Native.isIdle(address);
        } finally {
            lock.unlock();
        }
    }

    int readTimeout() {
        return readTimeout;
    }

    void setReadTimeout(int milliseconds) throws SQLException {
        lock.lock();
        try {
            long address = handle.get();
            if (closed || address == 0) {
                throw Errors.closed("connection");
            }
            Native.setReadTimeout(address, milliseconds);
            readTimeout = milliseconds;
        } finally {
            lock.unlock();
        }
    }

    private void interrupt(Object statement, Interruption reason) {
        synchronized (handle) {
            if (caller != null && (statement == null || caller == statement) && interruption == Interruption.NONE) {
                interruption = reason;
                handle.abort();
            }
        }
    }

    /** Ends the request of this statement, and with it the connection. Does nothing if there is none. */
    void cancel(Object statement) {
        interrupt(statement, Interruption.CANCELLED);
    }

    /** Does not wait. {@link #close} has to follow. */
    void abort() {
        closed = true;
        synchronized (handle) {
            if (caller != null && interruption == Interruption.NONE) {
                interruption = Interruption.ABORTED;
            }
            handle.abort();
        }
    }

    boolean isClosed() {
        return closed;
    }

    void close() {
        lock.lock();
        try {
            release(!closed);
        } finally {
            lock.unlock();
        }
    }

    /** Closes the connection without a word to the server, which then rolls back. The lock must be held. */
    void drop() {
        release(false);
    }

    /** The lock must be held. */
    private void release(boolean logOut) {
        closed = true;
        handle.close(logOut);
        cleanable.clean();
    }

    void lock() {
        lock.lock();
    }

    void unlock() {
        lock.unlock();
    }
}
