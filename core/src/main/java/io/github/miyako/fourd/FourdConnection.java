/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.nio.ByteBuffer;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.ClientInfoStatus;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Struct;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;

/** A connection to the SQL server of 4D. Threads may share it; their requests are sent one after the other. */
final class FourdConnection implements Connection {
    /** For the system tables, whose rows are short. */
    private static final int OWN_PAGE_SIZE = 1000;

    private final Settings settings;
    private final Session session;

    /* All guarded by the session's lock. */
    private boolean autoCommit = true;
    /** The number of transactions within each other. More than one takes a START TRANSACTION by hand. */
    private int transactions;
    /**
     * 4D ends the transaction when a statement fails, and would commit whatever follows at once. So nothing
     * may follow until the program has noticed: this many transactions are gone that it has yet to end.
     */
    private int undone;

    private volatile boolean readOnly;
    private volatile SQLWarning warnings;

    FourdConnection(Settings settings) throws SQLException {
        this.settings = settings;
        this.session = new Session(settings);
    }

    Settings settings() {
        return settings;
    }

    Session session() {
        return session;
    }

    private void checkOpen() throws SQLException {
        if (session.isClosed()) {
            throw Errors.closed("connection");
        }
    }

    // ---- statements ----

    /** Executes a statement of the program, within its transaction. */
    Answer execute(FourdStatement statement, int timeout, Sql sql, Object[] parameters, int pageSize)
            throws SQLException {
        String text = sql.with(parameters);
        byte[] encoded = Parameter.encode(parameters);
        String verb = sql.verb();
        session.lock();
        try {
            checkOpen();
            if (undone > 0) {
                if (verb.equals("ROLLBACK")) {
                    undone--;
                    return Answer.NOTHING;
                }
                if (verb.equals("COMMIT")) {
                    undone--;
                    throw rolledBack();
                }
                throw Errors.of("25P02", "4D has rolled back the transaction because a statement failed; "
                        + (autoCommit ? "execute ROLLBACK TRANSACTION for each one that was started"
                        : "call rollback()") + " to go on");
            }
            boolean ends = verb.equals("COMMIT") || verb.equals("ROLLBACK");
            if (!autoCommit && transactions == 0) {
                if (ends) {
                    return Answer.NOTHING;
                }
                if (!verb.equals("START")) {
                    begin(statement, timeout);
                }
            }
            if (autoCommit && transactions == 0 && sql.changesSeveralRows()) {
                return allOrNothing(statement, timeout, text, encoded, pageSize);
            }
            Answer answer;
            try {
                answer = new Answer(session.execute(statement, timeout, text, encoded, pageSize));
            } catch (SQLException e) {
                failed(e);
                throw e;
            }
            if (verb.equals("START")) {
                transactions++;
            } else if (ends && transactions > 0) {
                transactions--;
            }
            return answer;
        } finally {
            session.unlock();
        }
    }

    /**
     * Outside of a transaction 4D keeps the rows that a statement has changed before it fails. If the connection
     * is lost on the way, or closed by a time limit, the server rolls back.
     */
    private Answer allOrNothing(Object statement, int timeout, String text, byte[] parameters, int pageSize)
            throws SQLException {
        session.execute(statement, timeout, "START TRANSACTION", new byte[0], 1);
        try {
            Answer answer = new Answer(session.execute(statement, timeout, text, parameters, pageSize));
            session.execute(statement, timeout, "COMMIT TRANSACTION", new byte[0], 1);
            return answer;
        } catch (SQLException e) {
            undo(statement, timeout, e);
            throw e;
        }
    }

    private void begin(Object statement, int timeout) throws SQLException {
        session.execute(statement, timeout, "START TRANSACTION", new byte[0], 1);
        transactions = 1;
    }

    /** To be called after each error while the session's lock is held. */
    void failed(SQLException error) {
        if (transactions == 0 || error instanceof Session.RowError || session.isClosed()) {
            return;
        }
        /* The innermost is gone already. One ROLLBACK too many does no harm. */
        int open = transactions;
        transactions = 0;
        undone = open;
        for (int i = 0; i < open; i++) {
            undo(null, 0, error);
        }
    }

    /**
     * Sends a ROLLBACK because of the error. If the server refuses it, the transaction may still be open, and
     * whatever follows would be lost in it, so the connection is closed.
     */
    private void undo(Object statement, int timeout, SQLException error) {
        if (session.isClosed()) {
            return;
        }
        try {
            session.execute(statement, timeout, "ROLLBACK TRANSACTION", new byte[0], 1);
        } catch (SQLException e) {
            error.addSuppressed(e);
            session.drop();
        }
    }

    private static SQLException rolledBack() {
        return Errors.of("40000", "Nothing was committed: 4D has rolled back the transaction because a statement failed");
    }

    /** Runs a query of the driver itself, which does not start a transaction. */
    List<Object[]> query(int timeout, String sql, Object... parameters) throws SQLException {
        session.lock();
        try {
            checkOpen();
            Answer answer;
            try {
                answer = new Answer(session.execute(null, timeout, sql, Parameter.encode(parameters), OWN_PAGE_SIZE));
            } catch (SQLException e) {
                failed(e);
                throw e;
            }
            List<Object[]> rows = new ArrayList<>();
            Rows source = answer.rows(Long.MAX_VALUE, new Pages(null, answer.result, OWN_PAGE_SIZE));
            while (source.next()) {
                Object[] row = new Object[answer.columns.length];
                for (int i = 0; i < row.length; i++) {
                    row[i] = source.get(i);
                }
                rows.add(row);
            }
            return rows;
        } finally {
            session.unlock();
        }
    }

    /** The columns of a SELECT that has no LIMIT and no parameters. */
    Column[] describe(Sql sql) throws SQLException {
        session.lock();
        try {
            checkOpen();
            /* A line of its own, in case the statement ends with a comment. */
            Answer answer = new Answer(session.execute(null, 0, sql.text + "\nLIMIT 0", new byte[0], 1));
            answer.rows(0, new Pages(null, answer.result, 1)).close();
            return answer.columns(settings.objectsAsJson);
        } catch (SQLException e) {
            failed(e);
            throw e;
        } finally {
            session.unlock();
        }
    }

    /** The answer to a statement. */
    static final class Answer {
        static final Answer NOTHING = new Answer();

        final Column[] columns;
        /** The server's number for the rest of the rows, or 0 if all are here. */
        final int result;
        final long updateCount;
        private final ByteBuffer page;

        private Answer() {
            columns = null;
            result = 0;
            updateCount = 0;
            page = null;
        }

        Answer(ByteBuffer reply) {
            result = reply.getInt();
            if (result < 0) {
                columns = null;
                updateCount = Math.max(0, reply.getLong());
                page = null;
                return;
            }
            updateCount = -1;
            reply.getLong();
            columns = new Column[reply.getInt()];
            for (int i = 0; i < columns.length; i++) {
                WireType type = WireType.of(reply.getInt());
                columns[i] = new Column(Session.text(reply), type);
            }
            page = reply;
        }

        boolean hasRows() {
            return columns != null;
        }

        Column[] columns(boolean objectsAsJson) {
            if (objectsAsJson) {
                for (int i = 0; i < columns.length; i++) {
                    if (columns[i].type == WireType.OBJECT) {
                        columns[i] = new Column(columns[i].label, WireType.JSON);
                    }
                }
            }
            return columns;
        }

        Rows rows(long limit, Pages pages) throws SQLException {
            Rows.Paged rows = new Rows.Paged(columns, page, result > 0, limit, pages);
            if (!rows.hasMore()) {
                rows.close();
            }
            return rows;
        }
    }

    /** The rest of a result. */
    final class Pages implements Rows.Fetcher {
        private final FourdStatement statement;
        private final int result;
        private volatile int size;

        Pages(FourdStatement statement, int result, int size) {
            this.statement = statement;
            this.result = result;
            this.size = size;
        }

        void setSize(int rows) {
            size = rows;
        }

        @Override
        public int pageSize() {
            return size;
        }

        @Override
        public ByteBuffer fetch(int rows) throws SQLException {
            session.lock();
            try {
                return session.fetch(statement, statement == null ? 0 : statement.timeout(), result, rows);
            } catch (SQLException e) {
                failed(e);
                throw e;
            } finally {
                session.unlock();
            }
        }

        @Override
        public void close() throws SQLException {
            session.closeResult(result);
        }
    }

    @Override
    public Statement createStatement() throws SQLException {
        checkOpen();
        return new FourdStatement(this);
    }

    @Override
    public Statement createStatement(int type, int concurrency) throws SQLException {
        checkResult(type, concurrency, ResultSet.HOLD_CURSORS_OVER_COMMIT);
        return createStatement();
    }

    @Override
    public Statement createStatement(int type, int concurrency, int holdability) throws SQLException {
        checkResult(type, concurrency, holdability);
        return createStatement();
    }

    @Override
    public PreparedStatement prepareStatement(String sql) throws SQLException {
        checkOpen();
        return new FourdPreparedStatement(this, sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int type, int concurrency) throws SQLException {
        checkResult(type, concurrency, ResultSet.HOLD_CURSORS_OVER_COMMIT);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int type, int concurrency, int holdability)
            throws SQLException {
        checkResult(type, concurrency, holdability);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int generatedKeys) throws SQLException {
        checkKeys(generatedKeys);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, int[] keys) throws SQLException {
        checkKeys(keys == null || keys.length == 0 ? Statement.NO_GENERATED_KEYS : Statement.RETURN_GENERATED_KEYS);
        return prepareStatement(sql);
    }

    @Override
    public PreparedStatement prepareStatement(String sql, String[] keys) throws SQLException {
        checkKeys(keys == null || keys.length == 0 ? Statement.NO_GENERATED_KEYS : Statement.RETURN_GENERATED_KEYS);
        return prepareStatement(sql);
    }

    static void checkKeys(int generatedKeys) throws SQLException {
        if (generatedKeys == Statement.RETURN_GENERATED_KEYS) {
            throw Errors.of("0A000", "4D does not tell which keys it has generated");
        }
        if (generatedKeys != Statement.NO_GENERATED_KEYS) {
            throw Errors.of("HY092", "Invalid value for generated keys: " + generatedKeys);
        }
    }

    private static void checkResult(int type, int concurrency, int holdability) throws SQLException {
        if (type != ResultSet.TYPE_FORWARD_ONLY) {
            throw Errors.unsupported("A scrollable result");
        }
        if (concurrency != ResultSet.CONCUR_READ_ONLY) {
            throw Errors.unsupported("An updatable result");
        }
        checkHoldability(holdability);
    }

    private static void checkHoldability(int holdability) throws SQLException {
        if (holdability != ResultSet.HOLD_CURSORS_OVER_COMMIT) {
            throw Errors.unsupported("Closing results at the end of a transaction");
        }
    }

    @Override
    public CallableStatement prepareCall(String sql) throws SQLException {
        throw Errors.unsupported("CallableStatement");
    }

    @Override
    public CallableStatement prepareCall(String sql, int type, int concurrency) throws SQLException {
        return prepareCall(sql);
    }

    @Override
    public CallableStatement prepareCall(String sql, int type, int concurrency, int holdability) throws SQLException {
        return prepareCall(sql);
    }

    @Override
    public String nativeSQL(String sql) throws SQLException {
        checkOpen();
        return Sql.of(sql, true).text;
    }

    // ---- transactions ----

    @Override
    public void setAutoCommit(boolean on) throws SQLException {
        session.lock();
        try {
            checkOpen();
            if (on != autoCommit) {
                if (transactions > 0 || undone > 0) {
                    end(true);
                }
                autoCommit = on;
            }
        } finally {
            session.unlock();
        }
    }

    @Override
    public boolean getAutoCommit() throws SQLException {
        session.lock();
        try {
            checkOpen();
            return autoCommit;
        } finally {
            session.unlock();
        }
    }

    @Override
    public void commit() throws SQLException {
        end("commit()");
    }

    @Override
    public void rollback() throws SQLException {
        end("rollback()");
    }

    private void end(String method) throws SQLException {
        session.lock();
        try {
            checkOpen();
            if (autoCommit) {
                throw Errors.of("25000", method + " needs setAutoCommit(false)");
            }
            end(method.equals("commit()"));
        } finally {
            session.unlock();
        }
    }

    private void end(boolean commit) throws SQLException {
        if (undone > 0) {
            undone = 0;
            if (commit) {
                throw rolledBack();
            }
            return;
        }
        while (transactions > 0) {
            try {
                session.execute(null, 0, commit ? "COMMIT TRANSACTION" : "ROLLBACK TRANSACTION", new byte[0], 1);
            } catch (SQLException e) {
                failed(e);
                undone = 0; /* this exception is the notice */
                throw e;
            }
            transactions--;
        }
    }

    @Override
    public void setTransactionIsolation(int level) throws SQLException {
        checkOpen();
        if (level != TRANSACTION_READ_COMMITTED) {
            throw Errors.of("0A000", "4D has only the isolation level READ COMMITTED");
        }
    }

    @Override
    public int getTransactionIsolation() throws SQLException {
        checkOpen();
        return TRANSACTION_READ_COMMITTED;
    }

    @Override
    public void setHoldability(int holdability) throws SQLException {
        checkOpen();
        checkHoldability(holdability);
    }

    @Override
    public int getHoldability() throws SQLException {
        checkOpen();
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public Savepoint setSavepoint() throws SQLException {
        throw Errors.unsupported("A savepoint");
    }

    @Override
    public Savepoint setSavepoint(String name) throws SQLException {
        return setSavepoint();
    }

    @Override
    public void rollback(Savepoint savepoint) throws SQLException {
        throw Errors.unsupported("A savepoint");
    }

    @Override
    public void releaseSavepoint(Savepoint savepoint) throws SQLException {
        throw Errors.unsupported("A savepoint");
    }

    // ---- life ----

    /** The server rolls back what was not committed. */
    @Override
    public void close() {
        if (!session.isClosed()) {
            session.close();
        }
    }

    @Override
    public boolean isClosed() {
        return session.isClosed();
    }

    @Override
    public boolean isValid(int seconds) throws SQLException {
        if (seconds < 0) {
            throw Errors.of("HY000", "Negative timeout");
        }
        if (!session.isAlive()) {
            return false;
        }
        try {
            query(milliseconds(seconds), "SELECT TABLE_NAME FROM _USER_TABLES LIMIT 0");
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    static int milliseconds(int seconds) {
        return (int) Math.min(seconds * 1000L, Integer.MAX_VALUE);
    }

    @Override
    public void abort(Executor executor) throws SQLException {
        if (executor == null) {
            throw Errors.of("HY000", "The executor is null");
        }
        session.abort();
        executor.execute(session::close);
    }

    /** The executor is not needed: the socket has a timeout of its own. */
    @Override
    public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
        if (milliseconds < 0) {
            throw Errors.of("HY000", "Negative timeout");
        }
        session.setReadTimeout(milliseconds);
    }

    @Override
    public int getNetworkTimeout() throws SQLException {
        checkOpen();
        return session.readTimeout();
    }

    // ---- the rest ----

    @Override
    public DatabaseMetaData getMetaData() throws SQLException {
        checkOpen();
        return new FourdDatabaseMetaData(this);
    }

    /** A hint, says JDBC. 4D has no use for it. */
    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {
        checkOpen();
        this.readOnly = readOnly;
    }

    @Override
    public boolean isReadOnly() throws SQLException {
        checkOpen();
        return readOnly;
    }

    /** A 4D server has one database, so this does nothing. */
    @Override
    public void setCatalog(String catalog) throws SQLException {
        checkOpen();
    }

    @Override
    public String getCatalog() throws SQLException {
        checkOpen();
        return null;
    }

    /** Does nothing, see {@link FourdDatabaseMetaData#supportsSchemasInDataManipulation}. */
    @Override
    public void setSchema(String schema) throws SQLException {
        checkOpen();
    }

    @Override
    public String getSchema() throws SQLException {
        checkOpen();
        return null;
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        checkOpen();
        return warnings;
    }

    @Override
    public void clearWarnings() throws SQLException {
        checkOpen();
        warnings = null;
    }

    @Override
    public Map<String, Class<?>> getTypeMap() throws SQLException {
        checkOpen();
        return Collections.emptyMap();
    }

    @Override
    public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
        checkOpen();
        if (map != null && !map.isEmpty()) {
            throw Errors.unsupported("A type map");
        }
    }

    @Override
    public Clob createClob() throws SQLException {
        return createNClob();
    }

    @Override
    public NClob createNClob() throws SQLException {
        checkOpen();
        return new MemoryClob("");
    }

    @Override
    public Blob createBlob() throws SQLException {
        checkOpen();
        return new MemoryBlob(new byte[0]);
    }

    @Override
    public SQLXML createSQLXML() throws SQLException {
        throw Errors.unsupported("SQLXML");
    }

    @Override
    public Array createArrayOf(String type, Object[] elements) throws SQLException {
        throw Errors.unsupported("ARRAY");
    }

    @Override
    public Struct createStruct(String type, Object[] attributes) throws SQLException {
        throw Errors.unsupported("STRUCT");
    }

    @Override
    public void setClientInfo(String name, String value) throws SQLClientInfoException {
        if (session.isClosed()) {
            throw new SQLClientInfoException("The connection is closed", "08003",
                    Collections.singletonMap(name, ClientInfoStatus.REASON_UNKNOWN));
        }
        SQLWarning warning = new SQLWarning("4D has no client info property " + name, "01000");
        SQLWarning first = warnings;
        if (first == null) {
            warnings = warning;
        } else {
            first.setNextWarning(warning);
        }
    }

    @Override
    public void setClientInfo(Properties properties) throws SQLClientInfoException {
        for (String name : properties.stringPropertyNames()) {
            setClientInfo(name, properties.getProperty(name));
        }
    }

    @Override
    public String getClientInfo(String name) throws SQLException {
        checkOpen();
        return null;
    }

    @Override
    public Properties getClientInfo() throws SQLException {
        checkOpen();
        return new Properties();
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

    @Override
    public String toString() {
        return "FourdConnection[" + settings.url() + (isClosed() ? ", closed]" : "]");
    }
}
