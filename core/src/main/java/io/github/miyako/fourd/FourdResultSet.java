/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** A result that is read once, from the first row to the last. */
final class FourdResultSet extends ReadOnlyResultSet {
    private enum Position { BEFORE, ON_ROW, AFTER }

    private final FourdConnection connection;
    /** Null for the results of DatabaseMetaData. */
    private final FourdStatement statement;
    private final Column[] columns;
    /** Null if all rows are in memory. */
    private final FourdConnection.Pages pages;
    private final Rows rows;
    private final boolean empty;
    private Map<String, Integer> columnsByLabel;
    private Position position = Position.BEFORE;
    private long row;
    private boolean wasNull;
    private int fetchSize;
    private boolean closed;

    FourdResultSet(FourdConnection connection, FourdStatement statement, Column[] columns, Rows rows, int fetchSize,
            FourdConnection.Pages pages) {
        this.connection = connection;
        this.statement = statement;
        this.columns = columns;
        this.rows = rows;
        this.empty = !rows.hasMore();
        this.fetchSize = fetchSize;
        this.pages = pages;
    }

    private void checkOpen() throws SQLException {
        if (isClosed()) {
            throw Errors.closed("result");
        }
    }

    private int column(int number) throws SQLException {
        if (number < 1 || number > columns.length) {
            throw Errors.of("07009", "There is no column " + number + "; the result has " + columns.length);
        }
        return number - 1;
    }

    @Override
    public synchronized int findColumn(String label) throws SQLException {
        checkOpen();
        if (columnsByLabel == null) {
            columnsByLabel = new HashMap<>();
            for (int i = columns.length; i-- > 0;) { /* the first of several wins */
                columnsByLabel.put(columns[i].label.toLowerCase(Locale.ROOT), i + 1);
            }
        }
        Integer number = label == null ? null : columnsByLabel.get(label.toLowerCase(Locale.ROOT));
        if (number == null) {
            throw Errors.of("42S22", "The result has no column " + label);
        }
        return number;
    }

    /** The value, or null for NULL. */
    private Object value(int number) throws SQLException {
        checkOpen();
        int column = column(number);
        if (position != Position.ON_ROW) {
            throw Errors.of("24000", position == Position.BEFORE ? "Call next() first" : "There are no more rows");
        }
        Object value = rows.get(column);
        wasNull = value == null;
        return value != null && columns[column].type == WireType.JSON ? ObjectDecoder.toJson((byte[]) value) : value;
    }

    /** For 4D's own format even if the column is returned as JSON. */
    private Object rawValue(int number) throws SQLException {
        checkOpen();
        if (columns[column(number)].type == WireType.JSON && position == Position.ON_ROW) {
            Object value = rows.get(number - 1);
            wasNull = value == null;
            return value;
        }
        return value(number);
    }

    @Override
    public synchronized boolean next() throws SQLException {
        checkOpen();
        if (position == Position.AFTER) {
            return false;
        }
        boolean more;
        try {
            more = rows.next();
        } catch (SQLException e) {
            position = Position.AFTER;
            throw e;
        }
        position = more ? Position.ON_ROW : Position.AFTER;
        row = more ? row + 1 : 0;
        return more;
    }

    @Override
    public void close() throws SQLException {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            rows.close();
        }
        if (statement != null) {
            statement.resultClosed(this);
        }
    }

    @Override
    public boolean isClosed() {
        return closed || connection.isClosed();
    }

    @Override
    public boolean wasNull() throws SQLException {
        checkOpen();
        return wasNull;
    }

    // ---- values ----

    @Override
    public synchronized String getString(int column) throws SQLException {
        Object value = value(column);
        if (value == null) {
            return null;
        }
        String text = Values.toText(value);
        int limit = statement == null ? 0 : statement.getMaxFieldSize();
        return limit > 0 && text.length() > limit && columns[column - 1].type.javaClass == String.class
                ? text.substring(0, limit) : text;
    }

    @Override
    public synchronized boolean getBoolean(int column) throws SQLException {
        Object value = value(column);
        return value != null && Values.toBoolean(value);
    }

    private long number(int column, long min, long max) throws SQLException {
        Object value = value(column);
        return value == null ? 0 : Values.toLong(value, min, max);
    }

    @Override
    public synchronized byte getByte(int column) throws SQLException {
        return (byte) number(column, Byte.MIN_VALUE, Byte.MAX_VALUE);
    }

    @Override
    public synchronized short getShort(int column) throws SQLException {
        return (short) number(column, Short.MIN_VALUE, Short.MAX_VALUE);
    }

    @Override
    public synchronized int getInt(int column) throws SQLException {
        return (int) number(column, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    @Override
    public synchronized long getLong(int column) throws SQLException {
        return number(column, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    @Override
    public synchronized float getFloat(int column) throws SQLException {
        Object value = value(column);
        return value == null ? 0 : Values.toFloat(value);
    }

    @Override
    public synchronized double getDouble(int column) throws SQLException {
        Object value = value(column);
        return value == null ? 0 : Values.toDouble(value);
    }

    @Override
    public synchronized BigDecimal getBigDecimal(int column) throws SQLException {
        Object value = value(column);
        return value == null ? null : Values.toDecimal(value);
    }

    @Override
    @Deprecated
    public BigDecimal getBigDecimal(int column, int scale) throws SQLException {
        BigDecimal value = getBigDecimal(column);
        return value == null ? null : value.setScale(scale, RoundingMode.HALF_UP);
    }

    @Override
    public synchronized byte[] getBytes(int column) throws SQLException {
        Object value = rawValue(column);
        if (value == null) {
            return null;
        }
        byte[] bytes = Values.toBytes(value);
        int limit = statement == null ? 0 : statement.getMaxFieldSize();
        return limit > 0 && bytes.length > limit ? Arrays.copyOf(bytes, limit) : bytes;
    }

    @Override
    public Date getDate(int column) throws SQLException {
        return getDate(column, null);
    }

    @Override
    public synchronized Date getDate(int column, Calendar calendar) throws SQLException {
        Object value = value(column);
        return value == null ? null : Values.toDate(value, calendar);
    }

    @Override
    public Time getTime(int column) throws SQLException {
        return getTime(column, null);
    }

    @Override
    public synchronized Time getTime(int column, Calendar calendar) throws SQLException {
        Object value = value(column);
        return value == null ? null : Values.toTime(value, calendar);
    }

    @Override
    public Timestamp getTimestamp(int column) throws SQLException {
        return getTimestamp(column, null);
    }

    @Override
    public synchronized Timestamp getTimestamp(int column, Calendar calendar) throws SQLException {
        Object value = value(column);
        return value == null ? null : Values.toTimestamp(value, calendar);
    }

    @Override
    public synchronized Object getObject(int column) throws SQLException {
        Object value = value(column);
        return value == null ? null : Values.toObject(value, columns[column - 1].type);
    }

    @Override
    public synchronized <T> T getObject(int column, Class<T> type) throws SQLException {
        if (type == null) {
            throw Errors.of("HY000", "The class is null");
        }
        Object value = type == byte[].class || type == InputStream.class || type == Blob.class
                ? rawValue(column) : value(column);
        return value == null ? null : Values.toObject(value, columns[column - 1].type, type);
    }

    /** 4D has no user-defined types, so the map has nothing to say. */
    @Override
    public Object getObject(int column, Map<String, Class<?>> map) throws SQLException {
        return getObject(column);
    }

    @Override
    public InputStream getBinaryStream(int column) throws SQLException {
        byte[] bytes = getBytes(column);
        return bytes == null ? null : new ByteArrayInputStream(bytes);
    }

    @Override
    public Blob getBlob(int column) throws SQLException {
        byte[] bytes = getBytes(column);
        return bytes == null ? null : new MemoryBlob(bytes);
    }

    @Override
    public Clob getClob(int column) throws SQLException {
        return getNClob(column);
    }

    @Override
    public NClob getNClob(int column) throws SQLException {
        String text = getString(column);
        return text == null ? null : new MemoryClob(text);
    }

    @Override
    public Reader getCharacterStream(int column) throws SQLException {
        String text = getString(column);
        return text == null ? null : new StringReader(text);
    }

    @Override
    public Reader getNCharacterStream(int column) throws SQLException {
        return getCharacterStream(column);
    }

    @Override
    public String getNString(int column) throws SQLException {
        return getString(column);
    }

    @Override
    public InputStream getAsciiStream(int column) throws SQLException {
        String text = getString(column);
        return text == null ? null : new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    @Deprecated
    public InputStream getUnicodeStream(int column) throws SQLException {
        String text = getString(column);
        return text == null ? null : new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public URL getURL(int column) throws SQLException {
        String text = getString(column);
        try {
            return text == null ? null : new URL(text);
        } catch (MalformedURLException e) {
            throw Errors.of("22018", "Not a URL: " + text);
        }
    }

    @Override
    public Ref getRef(int column) throws SQLException {
        throw Errors.unsupported("REF");
    }

    @Override
    public Array getArray(int column) throws SQLException {
        throw Errors.unsupported("ARRAY");
    }

    @Override
    public RowId getRowId(int column) throws SQLException {
        throw Errors.unsupported("ROWID");
    }

    @Override
    public SQLXML getSQLXML(int column) throws SQLException {
        throw Errors.unsupported("SQLXML");
    }

    // ---- the same by label ----

    @Override
    public String getString(String label) throws SQLException {
        return getString(findColumn(label));
    }

    @Override
    public boolean getBoolean(String label) throws SQLException {
        return getBoolean(findColumn(label));
    }

    @Override
    public byte getByte(String label) throws SQLException {
        return getByte(findColumn(label));
    }

    @Override
    public short getShort(String label) throws SQLException {
        return getShort(findColumn(label));
    }

    @Override
    public int getInt(String label) throws SQLException {
        return getInt(findColumn(label));
    }

    @Override
    public long getLong(String label) throws SQLException {
        return getLong(findColumn(label));
    }

    @Override
    public float getFloat(String label) throws SQLException {
        return getFloat(findColumn(label));
    }

    @Override
    public double getDouble(String label) throws SQLException {
        return getDouble(findColumn(label));
    }

    @Override
    @Deprecated
    public BigDecimal getBigDecimal(String label, int scale) throws SQLException {
        return getBigDecimal(findColumn(label), scale);
    }

    @Override
    public byte[] getBytes(String label) throws SQLException {
        return getBytes(findColumn(label));
    }

    @Override
    public Date getDate(String label) throws SQLException {
        return getDate(findColumn(label));
    }

    @Override
    public Time getTime(String label) throws SQLException {
        return getTime(findColumn(label));
    }

    @Override
    public Timestamp getTimestamp(String label) throws SQLException {
        return getTimestamp(findColumn(label));
    }

    @Override
    public InputStream getAsciiStream(String label) throws SQLException {
        return getAsciiStream(findColumn(label));
    }

    @Override
    @Deprecated
    public InputStream getUnicodeStream(String label) throws SQLException {
        return getUnicodeStream(findColumn(label));
    }

    @Override
    public InputStream getBinaryStream(String label) throws SQLException {
        return getBinaryStream(findColumn(label));
    }

    @Override
    public Object getObject(String label) throws SQLException {
        return getObject(findColumn(label));
    }

    @Override
    public Reader getCharacterStream(String label) throws SQLException {
        return getCharacterStream(findColumn(label));
    }

    @Override
    public BigDecimal getBigDecimal(String label) throws SQLException {
        return getBigDecimal(findColumn(label));
    }

    @Override
    public Object getObject(String label, Map<String, Class<?>> map) throws SQLException {
        return getObject(findColumn(label), map);
    }

    @Override
    public Ref getRef(String label) throws SQLException {
        return getRef(findColumn(label));
    }

    @Override
    public Blob getBlob(String label) throws SQLException {
        return getBlob(findColumn(label));
    }

    @Override
    public Clob getClob(String label) throws SQLException {
        return getClob(findColumn(label));
    }

    @Override
    public Array getArray(String label) throws SQLException {
        return getArray(findColumn(label));
    }

    @Override
    public Date getDate(String label, Calendar calendar) throws SQLException {
        return getDate(findColumn(label), calendar);
    }

    @Override
    public Time getTime(String label, Calendar calendar) throws SQLException {
        return getTime(findColumn(label), calendar);
    }

    @Override
    public Timestamp getTimestamp(String label, Calendar calendar) throws SQLException {
        return getTimestamp(findColumn(label), calendar);
    }

    @Override
    public URL getURL(String label) throws SQLException {
        return getURL(findColumn(label));
    }

    @Override
    public RowId getRowId(String label) throws SQLException {
        return getRowId(findColumn(label));
    }

    @Override
    public NClob getNClob(String label) throws SQLException {
        return getNClob(findColumn(label));
    }

    @Override
    public SQLXML getSQLXML(String label) throws SQLException {
        return getSQLXML(findColumn(label));
    }

    @Override
    public String getNString(String label) throws SQLException {
        return getNString(findColumn(label));
    }

    @Override
    public Reader getNCharacterStream(String label) throws SQLException {
        return getNCharacterStream(findColumn(label));
    }

    @Override
    public <T> T getObject(String label, Class<T> type) throws SQLException {
        return getObject(findColumn(label), type);
    }

    // ---- position ----

    @Override
    public boolean isBeforeFirst() throws SQLException {
        checkOpen();
        return position == Position.BEFORE && !empty;
    }

    @Override
    public boolean isAfterLast() throws SQLException {
        checkOpen();
        return position == Position.AFTER && !empty;
    }

    @Override
    public boolean isFirst() throws SQLException {
        checkOpen();
        return position == Position.ON_ROW && row == 1;
    }

    @Override
    public boolean isLast() throws SQLException {
        checkOpen();
        return position == Position.ON_ROW && !rows.hasMore();
    }

    @Override
    public int getRow() throws SQLException {
        checkOpen();
        return (int) Math.min(row, Integer.MAX_VALUE);
    }

    private static SQLException forwardOnly() {
        return Errors.of("HY106", "The result can only be read forwards, with next()");
    }

    @Override
    public void beforeFirst() throws SQLException {
        throw forwardOnly();
    }

    @Override
    public void afterLast() throws SQLException {
        throw forwardOnly();
    }

    @Override
    public boolean first() throws SQLException {
        throw forwardOnly();
    }

    @Override
    public boolean last() throws SQLException {
        throw forwardOnly();
    }

    @Override
    public boolean absolute(int to) throws SQLException {
        throw forwardOnly();
    }

    @Override
    public boolean relative(int by) throws SQLException {
        throw forwardOnly();
    }

    @Override
    public boolean previous() throws SQLException {
        throw forwardOnly();
    }

    @Override
    public void refreshRow() throws SQLException {
        throw Errors.unsupported("refreshRow");
    }

    @Override
    public boolean rowUpdated() {
        return false;
    }

    @Override
    public boolean rowInserted() {
        return false;
    }

    @Override
    public boolean rowDeleted() {
        return false;
    }

    // ---- the rest ----

    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        checkOpen();
        return new FourdResultSetMetaData(columns);
    }

    @Override
    public Statement getStatement() throws SQLException {
        checkOpen();
        return statement;
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        checkOpen();
        if (direction != FETCH_FORWARD) {
            throw forwardOnly();
        }
    }

    @Override
    public int getFetchDirection() throws SQLException {
        checkOpen();
        return FETCH_FORWARD;
    }

    @Override
    public void setFetchSize(int size) throws SQLException {
        checkOpen();
        if (size < 0) {
            throw Errors.of("HY000", "Negative fetch size");
        }
        fetchSize = size > 0 ? size : connection.settings().pageSize;
        if (pages != null) {
            pages.setSize(fetchSize);
        }
    }

    @Override
    public int getFetchSize() throws SQLException {
        checkOpen();
        return fetchSize;
    }

    @Override
    public int getType() throws SQLException {
        checkOpen();
        return TYPE_FORWARD_ONLY;
    }

    @Override
    public int getConcurrency() throws SQLException {
        checkOpen();
        return CONCUR_READ_ONLY;
    }

    @Override
    public int getHoldability() throws SQLException {
        checkOpen();
        return HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public String getCursorName() throws SQLException {
        throw Errors.unsupported("getCursorName");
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
