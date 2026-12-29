/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.SQLException;

/** A text in memory; 4D sends them whole. Changes do not reach the database by themselves. */
final class MemoryClob implements NClob {
    private String text;

    MemoryClob(String text) {
        this.text = text;
    }

    private String text() throws SQLException {
        if (text == null) {
            throw Errors.closed("CLOB");
        }
        return text;
    }

    @Override
    public synchronized long length() throws SQLException {
        return text().length();
    }

    @Override
    public synchronized String getSubString(long position, int length) throws SQLException {
        int start = MemoryBlob.offset(position, text().length());
        if (length < 0) {
            throw Errors.of("HY090", "Negative length");
        }
        return text.substring(start, start + Math.min(length, text.length() - start));
    }

    @Override
    public synchronized Reader getCharacterStream() throws SQLException {
        return new StringReader(text());
    }

    @Override
    public Reader getCharacterStream(long position, long length) throws SQLException {
        return new StringReader(getSubString(position, (int) Math.min(length, Integer.MAX_VALUE)));
    }

    @Override
    public synchronized InputStream getAsciiStream() throws SQLException {
        return new ByteArrayInputStream(text().getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public synchronized long position(String pattern, long start) throws SQLException {
        int found = text().indexOf(pattern, MemoryBlob.offset(start, text.length()));
        return found < 0 ? -1 : found + 1;
    }

    @Override
    public long position(Clob pattern, long start) throws SQLException {
        return position(pattern.getSubString(1, (int) pattern.length()), start);
    }

    @Override
    public int setString(long position, String value) throws SQLException {
        return setString(position, value, 0, value.length());
    }

    @Override
    public synchronized int setString(long position, String value, int offset, int length) throws SQLException {
        int start = MemoryBlob.offset(position, text().length());
        text = text.substring(0, start) + value.substring(offset, offset + length)
                + text.substring(Math.min(text.length(), start + length));
        return length;
    }

    @Override
    public OutputStream setAsciiStream(long position) throws SQLException {
        throw Errors.unsupported("setAsciiStream");
    }

    @Override
    public Writer setCharacterStream(long position) throws SQLException {
        MemoryBlob.offset(position, length());
        return new StringWriter() {
            @Override
            public void close() throws java.io.IOException {
                try {
                    setString(position, toString());
                } catch (SQLException e) {
                    throw new java.io.IOException(e);
                }
            }
        };
    }

    @Override
    public synchronized void truncate(long length) throws SQLException {
        if (length < 0 || length > text().length()) {
            throw Errors.of("HY090", "Cannot shorten " + text.length() + " characters to " + length);
        }
        text = text.substring(0, (int) length);
    }

    @Override
    public synchronized void free() {
        text = null;
    }
}
