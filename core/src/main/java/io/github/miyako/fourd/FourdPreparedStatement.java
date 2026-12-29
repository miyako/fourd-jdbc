/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;

/** 4D has no way to prepare a statement, so each execution sends the text and the parameters. */
final class FourdPreparedStatement extends FourdStatement implements PreparedStatement {
    private final Sql sql;
    private Object[] parameters;
    private final List<Object[]> batch = new ArrayList<>();
    private Column[] columns;

    FourdPreparedStatement(FourdConnection connection, String text) throws SQLException {
        super(connection);
        sql = parse(text);
        parameters = new Object[sql.parameterCount()];
    }

    @Override
    void checkDirect() throws SQLException {
        throw Errors.of("HY000", "A prepared statement cannot execute another statement");
    }

    private Object[] complete() throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            if (parameters[i] == null) {
                throw Errors.of("07002", "Parameter " + (i + 1) + " of " + parameters.length + " has no value");
            }
        }
        return parameters;
    }

    @Override
    public synchronized ResultSet executeQuery() throws SQLException {
        checkOpen();
        return runQuery(sql, complete());
    }

    @Override
    public int executeUpdate() throws SQLException {
        return toInt(executeLargeUpdate());
    }

    @Override
    public synchronized long executeLargeUpdate() throws SQLException {
        checkOpen();
        return runUpdate(sql, complete());
    }

    @Override
    public synchronized boolean execute() throws SQLException {
        checkOpen();
        return run(sql, complete());
    }

    @Override
    public synchronized void addBatch() throws SQLException {
        checkOpen();
        batch.add(complete().clone());
    }

    @Override
    public synchronized void clearBatch() throws SQLException {
        checkOpen();
        batch.clear();
    }

    @Override
    public synchronized long[] executeLargeBatch() throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>(batch);
        batch.clear();
        return runBatch(rows.size(), i -> runUpdate(sql, rows.get(i)));
    }

    /** Known before the execution only for a SELECT without parameters; otherwise null. */
    @Override
    public synchronized ResultSetMetaData getMetaData() throws SQLException {
        checkOpen();
        ResultSet current = getResultSet();
        if (current != null && !current.isClosed()) {
            return current.getMetaData();
        }
        if (columns == null) {
            if (!sql.verb().equals("SELECT") || sql.parameterCount() > 0 || sql.contains("LIMIT")
                    || sql.contains("OFFSET") || sql.contains("UPDATE")) {
                return null;
            }
            columns = connection.describe(sql);
        }
        return new FourdResultSetMetaData(columns);
    }

    @Override
    public ParameterMetaData getParameterMetaData() throws SQLException {
        checkOpen();
        return new FourdResultSetMetaData.Parameters(sql.parameterCount());
    }

    // ---- parameters ----

    private synchronized void put(int index, Object value) throws SQLException {
        checkOpen();
        if (index < 1 || index > parameters.length) {
            throw Errors.of("07009", "There is no parameter " + index + "; the statement has " + parameters.length);
        }
        parameters[index - 1] = value;
    }

    private void bind(int index, Object value) throws SQLException {
        put(index, Values.toParameter(value, null));
    }

    @Override
    public synchronized void clearParameters() throws SQLException {
        checkOpen();
        Arrays.fill(parameters, null);
    }

    @Override
    public void setNull(int index, int type) throws SQLException {
        put(index, Parameter.NULL);
    }

    @Override
    public void setNull(int index, int type, String typeName) throws SQLException {
        put(index, Parameter.NULL);
    }

    @Override
    public void setBoolean(int index, boolean value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setByte(int index, byte value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setShort(int index, short value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setInt(int index, int value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setLong(int index, long value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setFloat(int index, float value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setDouble(int index, double value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setBigDecimal(int index, BigDecimal value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setString(int index, String value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setNString(int index, String value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setBytes(int index, byte[] value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setDate(int index, Date value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setDate(int index, Date value, Calendar calendar) throws SQLException {
        put(index, Values.toParameter(value, calendar));
    }

    @Override
    public void setTime(int index, Time value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setTime(int index, Time value, Calendar calendar) throws SQLException {
        put(index, Values.toParameter(value, calendar));
    }

    @Override
    public void setTimestamp(int index, Timestamp value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setTimestamp(int index, Timestamp value, Calendar calendar) throws SQLException {
        put(index, Values.toParameter(value, calendar));
    }

    @Override
    public void setURL(int index, URL value) throws SQLException {
        bind(index, value == null ? null : value.toString());
    }

    @Override
    public void setObject(int index, Object value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setObject(int index, Object value, int type) throws SQLException {
        put(index, Values.toParameter(value, type));
    }

    /** The scale applies to NUMERIC and DECIMAL, as JDBC has it. */
    @Override
    public void setObject(int index, Object value, int type, int scale) throws SQLException {
        Object scaled = value;
        if (value instanceof BigDecimal && (type == java.sql.Types.NUMERIC || type == java.sql.Types.DECIMAL)) {
            scaled = ((BigDecimal) value).setScale(scale, java.math.RoundingMode.HALF_UP);
        }
        setObject(index, scaled, type);
    }

    private static int number(SQLType type) throws SQLException {
        Integer number = type == null ? null : type.getVendorTypeNumber();
        if (number == null) {
            throw Errors.of("HY004", "Unknown type " + type);
        }
        return number;
    }

    @Override
    public void setObject(int index, Object value, SQLType type) throws SQLException {
        setObject(index, value, number(type));
    }

    @Override
    public void setObject(int index, Object value, SQLType type, int scale) throws SQLException {
        setObject(index, value, number(type), scale);
    }

    private static long checked(long length) throws SQLException {
        if (length < 0) {
            throw Errors.of("HY090", "Negative length");
        }
        return length;
    }

    @Override
    public void setBinaryStream(int index, InputStream value) throws SQLException {
        put(index, Values.read(value, -1));
    }

    @Override
    public void setBinaryStream(int index, InputStream value, int length) throws SQLException {
        put(index, Values.read(value, checked(length)));
    }

    @Override
    public void setBinaryStream(int index, InputStream value, long length) throws SQLException {
        put(index, Values.read(value, checked(length)));
    }

    @Override
    public void setBlob(int index, Blob value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setBlob(int index, InputStream value) throws SQLException {
        setBinaryStream(index, value);
    }

    @Override
    public void setBlob(int index, InputStream value, long length) throws SQLException {
        setBinaryStream(index, value, length);
    }

    private static Reader ascii(InputStream value) {
        return value == null ? null : new InputStreamReader(value, StandardCharsets.US_ASCII);
    }

    @Override
    public void setAsciiStream(int index, InputStream value) throws SQLException {
        put(index, Values.read(ascii(value), -1));
    }

    @Override
    public void setAsciiStream(int index, InputStream value, int length) throws SQLException {
        put(index, Values.read(ascii(value), checked(length)));
    }

    @Override
    public void setAsciiStream(int index, InputStream value, long length) throws SQLException {
        put(index, Values.read(ascii(value), checked(length)));
    }

    /** UTF-8, with a length in bytes. */
    @Override
    @Deprecated
    public void setUnicodeStream(int index, InputStream value, int length) throws SQLException {
        Object bytes = Values.read(value, checked(length));
        put(index, bytes instanceof byte[] ? new String((byte[]) bytes, StandardCharsets.UTF_8) : bytes);
    }

    @Override
    public void setCharacterStream(int index, Reader value) throws SQLException {
        put(index, Values.read(value, -1));
    }

    @Override
    public void setCharacterStream(int index, Reader value, int length) throws SQLException {
        put(index, Values.read(value, checked(length)));
    }

    @Override
    public void setCharacterStream(int index, Reader value, long length) throws SQLException {
        put(index, Values.read(value, checked(length)));
    }

    @Override
    public void setNCharacterStream(int index, Reader value) throws SQLException {
        setCharacterStream(index, value);
    }

    @Override
    public void setNCharacterStream(int index, Reader value, long length) throws SQLException {
        setCharacterStream(index, value, length);
    }

    @Override
    public void setClob(int index, Clob value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setClob(int index, Reader value) throws SQLException {
        setCharacterStream(index, value);
    }

    @Override
    public void setClob(int index, Reader value, long length) throws SQLException {
        setCharacterStream(index, value, length);
    }

    @Override
    public void setNClob(int index, NClob value) throws SQLException {
        bind(index, value);
    }

    @Override
    public void setNClob(int index, Reader value) throws SQLException {
        setCharacterStream(index, value);
    }

    @Override
    public void setNClob(int index, Reader value, long length) throws SQLException {
        setCharacterStream(index, value, length);
    }

    @Override
    public void setRef(int index, Ref value) throws SQLException {
        throw Errors.unsupported("REF");
    }

    @Override
    public void setArray(int index, Array value) throws SQLException {
        throw Errors.unsupported("ARRAY");
    }

    @Override
    public void setRowId(int index, RowId value) throws SQLException {
        throw Errors.unsupported("ROWID");
    }

    @Override
    public void setSQLXML(int index, SQLXML value) throws SQLException {
        throw Errors.unsupported("SQLXML");
    }
}
