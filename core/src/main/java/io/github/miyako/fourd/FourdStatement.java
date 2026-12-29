/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** A statement, and what the last execution brought. */
class FourdStatement implements Statement {
    static final Object[] NO_PARAMETERS = {};
    private static final List<String> CHANGES_ROWS = Arrays.asList("INSERT", "UPDATE", "DELETE");

    final FourdConnection connection;
    private boolean escapes = true;
    private volatile boolean closeOnCompletion;
    private boolean poolable;
    private volatile boolean closed;
    private int fetchSize;
    /** Not guarded by this object: results ask for it while they are locked themselves. */
    private volatile int maxFieldSize;
    private long maxRows;
    private volatile int queryTimeout;
    private FourdResultSet result;
    private FourdConnection.Pages pages;
    private long updateCount = -1;
    private final List<Sql> batch = new ArrayList<>();

    FourdStatement(FourdConnection connection) {
        this.connection = connection;
    }

    final void checkOpen() throws SQLException {
        if (closed) {
            throw Errors.closed("statement");
        }
        if (connection.isClosed()) {
            throw Errors.closed("connection");
        }
    }

    /** Milliseconds, or 0. */
    final int timeout() {
        return FourdConnection.milliseconds(queryTimeout);
    }

    final Sql parse(String sql) throws SQLException {
        return Sql.of(sql, escapes);
    }

    // ---- execution ----

    final synchronized boolean run(Sql sql, Object[] parameters) throws SQLException {
        checkOpen();
        closeResult();
        int size = fetchSize > 0 ? fetchSize : connection.settings().pageSize;
        int first = maxRows > 0 ? (int) Math.min(size, maxRows) : size;
        FourdConnection.Answer answer = connection.execute(this, timeout(), sql, parameters, first);
        if (!answer.hasRows()) {
            /* For CREATE TABLE and the like the server says 1. */
            updateCount = CHANGES_ROWS.contains(sql.verb()) ? answer.updateCount : 0;
            return false;
        }
        pages = connection.new Pages(this, answer.result, size);
        Column[] columns = answer.columns(connection.settings().objectsAsJson);
        result = new FourdResultSet(connection, this, columns,
                answer.rows(maxRows > 0 ? maxRows : Long.MAX_VALUE, pages), size, pages);
        return true;
    }

    final synchronized ResultSet runQuery(Sql sql, Object[] parameters) throws SQLException {
        if (!run(sql, parameters)) {
            updateCount = -1;
            throw Errors.of("07005", "The statement has been executed, but it returned no result; use execute or executeUpdate");
        }
        return result;
    }

    final synchronized long runUpdate(Sql sql, Object[] parameters) throws SQLException {
        /* Before it is executed, as JDBC does not say that it was. */
        if (sql.verb().equals("SELECT")) {
            throw Errors.of("07005", "The statement returns a result; use executeQuery");
        }
        if (run(sql, parameters)) {
            closeResult();
            throw Errors.of("07005", "The statement returns a result; use executeQuery");
        }
        return updateCount;
    }

    interface Execution {
        long run(int index) throws SQLException;
    }

    /** Stops at the first failure. */
    final long[] runBatch(int size, Execution execution) throws SQLException {
        long[] counts = new long[size];
        for (int i = 0; i < size; i++) {
            try {
                counts[i] = execution.run(i);
            } catch (SQLException e) {
                BatchUpdateException failure = new BatchUpdateException(e.getMessage(), e.getSQLState(),
                        e.getErrorCode(), Arrays.copyOf(counts, i), e);
                failure.setNextException(e);
                throw failure;
            }
        }
        return counts;
    }

    static int[] toInts(long[] counts) {
        return Arrays.stream(counts).mapToInt(FourdStatement::toInt).toArray();
    }

    static int toInt(long count) {
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    void checkDirect() throws SQLException {
        /* PreparedStatement has none of the methods that take a statement. */
    }

    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        checkDirect();
        return runQuery(parse(sql), NO_PARAMETERS);
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        return toInt(executeLargeUpdate(sql));
    }

    @Override
    public long executeLargeUpdate(String sql) throws SQLException {
        checkDirect();
        return runUpdate(parse(sql), NO_PARAMETERS);
    }

    @Override
    public boolean execute(String sql) throws SQLException {
        checkDirect();
        return run(parse(sql), NO_PARAMETERS);
    }

    private static int keys(int count) {
        return count == 0 ? NO_GENERATED_KEYS : RETURN_GENERATED_KEYS;
    }

    @Override
    public int executeUpdate(String sql, int generatedKeys) throws SQLException {
        FourdConnection.checkKeys(generatedKeys);
        return executeUpdate(sql);
    }

    @Override
    public int executeUpdate(String sql, int[] columns) throws SQLException {
        return executeUpdate(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public int executeUpdate(String sql, String[] columns) throws SQLException {
        return executeUpdate(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public long executeLargeUpdate(String sql, int generatedKeys) throws SQLException {
        FourdConnection.checkKeys(generatedKeys);
        return executeLargeUpdate(sql);
    }

    @Override
    public long executeLargeUpdate(String sql, int[] columns) throws SQLException {
        return executeLargeUpdate(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public long executeLargeUpdate(String sql, String[] columns) throws SQLException {
        return executeLargeUpdate(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public boolean execute(String sql, int generatedKeys) throws SQLException {
        FourdConnection.checkKeys(generatedKeys);
        return execute(sql);
    }

    @Override
    public boolean execute(String sql, int[] columns) throws SQLException {
        return execute(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public boolean execute(String sql, String[] columns) throws SQLException {
        return execute(sql, keys(columns == null ? 0 : columns.length));
    }

    @Override
    public synchronized void addBatch(String sql) throws SQLException {
        checkDirect();
        checkOpen();
        batch.add(parse(sql));
    }

    @Override
    public synchronized void clearBatch() throws SQLException {
        checkOpen();
        batch.clear();
    }

    @Override
    public int[] executeBatch() throws SQLException {
        return toInts(executeLargeBatch());
    }

    @Override
    public synchronized long[] executeLargeBatch() throws SQLException {
        checkOpen();
        List<Sql> statements = new ArrayList<>(batch);
        batch.clear();
        return runBatch(statements.size(), i -> runUpdate(statements.get(i), NO_PARAMETERS));
    }

    /** Not synchronized: another thread is waiting for the server. */
    @Override
    public void cancel() throws SQLException {
        if (closed) {
            throw Errors.closed("statement");
        }
        connection.session().cancel(this);
    }

    // ---- results ----

    private void closeResult() throws SQLException {
        FourdResultSet last = result;
        result = null;
        pages = null;
        updateCount = -1;
        if (last != null) {
            last.close();
        }
    }

    /** Called by the result, whoever closed it. */
    final void resultClosed(FourdResultSet which) throws SQLException {
        /* Without this check run() would close the statement before it executes it again. */
        if (closeOnCompletion && which == result) {
            close();
        }
    }

    @Override
    public synchronized ResultSet getResultSet() throws SQLException {
        checkOpen();
        return result;
    }

    @Override
    public int getUpdateCount() throws SQLException {
        long count = getLargeUpdateCount();
        return count < 0 ? -1 : toInt(count);
    }

    @Override
    public synchronized long getLargeUpdateCount() throws SQLException {
        checkOpen();
        return updateCount;
    }

    /** 4D runs one statement at a time, so there never are. */
    @Override
    public boolean getMoreResults() throws SQLException {
        return getMoreResults(CLOSE_CURRENT_RESULT);
    }

    @Override
    public synchronized boolean getMoreResults(int current) throws SQLException {
        checkOpen();
        if (current == KEEP_CURRENT_RESULT) {
            throw Errors.unsupported("Keeping a result open next to another one of the same statement");
        }
        if (current != CLOSE_CURRENT_RESULT && current != CLOSE_ALL_RESULTS) {
            throw Errors.of("HY000", "Invalid value " + current);
        }
        closeResult();
        return false;
    }

    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        throw Errors.of("0A000", "4D does not tell which keys it has generated");
    }

    @Override
    public synchronized void close() throws SQLException {
        if (!closed) {
            closed = true;
            closeResult();
        }
    }

    @Override
    public boolean isClosed() {
        return closed || connection.isClosed();
    }

    // ---- settings ----

    @Override
    public int getMaxFieldSize() {
        return maxFieldSize;
    }

    /** Limits text (in characters) and binary data (in bytes). */
    @Override
    public void setMaxFieldSize(int size) throws SQLException {
        checkOpen();
        checkNotNegative(size);
        maxFieldSize = size;
    }

    private static void checkNotNegative(long number) throws SQLException {
        if (number < 0) {
            throw Errors.of("HY000", "Negative value " + number);
        }
    }

    @Override
    public int getMaxRows() throws SQLException {
        return toInt(getLargeMaxRows());
    }

    @Override
    public void setMaxRows(int rows) throws SQLException {
        setLargeMaxRows(rows);
    }

    @Override
    public synchronized long getLargeMaxRows() throws SQLException {
        checkOpen();
        return maxRows;
    }

    @Override
    public synchronized void setLargeMaxRows(long rows) throws SQLException {
        checkOpen();
        checkNotNegative(rows);
        maxRows = rows;
    }

    @Override
    public synchronized void setEscapeProcessing(boolean on) throws SQLException {
        checkOpen();
        escapes = on;
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        checkOpen();
        return queryTimeout;
    }

    /** Applies to the execution and to each page fetched later. */
    @Override
    public void setQueryTimeout(int seconds) throws SQLException {
        checkOpen();
        checkNotNegative(seconds);
        queryTimeout = seconds;
    }

    @Override
    public synchronized void setFetchSize(int rows) throws SQLException {
        checkOpen();
        checkNotNegative(rows);
        fetchSize = rows;
    }

    @Override
    public synchronized int getFetchSize() throws SQLException {
        checkOpen();
        return fetchSize > 0 ? fetchSize : connection.settings().pageSize;
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        checkOpen();
        if (direction != ResultSet.FETCH_FORWARD && direction != ResultSet.FETCH_REVERSE
                && direction != ResultSet.FETCH_UNKNOWN) {
            throw Errors.of("HY000", "Invalid value " + direction); /* the valid ones are hints */
        }
    }

    @Override
    public int getFetchDirection() throws SQLException {
        checkOpen();
        return ResultSet.FETCH_FORWARD;
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        checkOpen();
        return ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public int getResultSetType() throws SQLException {
        checkOpen();
        return ResultSet.TYPE_FORWARD_ONLY;
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        checkOpen();
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public void setCursorName(String name) throws SQLException {
        throw Errors.unsupported("setCursorName");
    }

    @Override
    public Connection getConnection() throws SQLException {
        checkOpen();
        return connection;
    }

    @Override
    public synchronized void setPoolable(boolean poolable) throws SQLException {
        checkOpen();
        this.poolable = poolable;
    }

    @Override
    public synchronized boolean isPoolable() throws SQLException {
        checkOpen();
        return poolable;
    }

    @Override
    public synchronized void closeOnCompletion() throws SQLException {
        checkOpen();
        closeOnCompletion = true;
    }

    @Override
    public synchronized boolean isCloseOnCompletion() throws SQLException {
        checkOpen();
        return closeOnCompletion;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        checkOpen();
        return null;
    }

    @Override
    public void clearWarnings() throws SQLException {
        checkOpen();
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw Errors.of("HY000", "Not a wrapper for " + type.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type.isInstance(this);
    }
}
