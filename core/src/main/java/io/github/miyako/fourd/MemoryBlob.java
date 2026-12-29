/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.sql.Blob;
import java.sql.SQLException;
import java.util.Arrays;

/** A BLOB in memory; 4D sends them whole. Changes do not reach the database by themselves. */
final class MemoryBlob implements Blob {
    private byte[] data;

    MemoryBlob(byte[] data) {
        this.data = data;
    }

    private byte[] data() throws SQLException {
        if (data == null) {
            throw Errors.closed("BLOB");
        }
        return data;
    }

    static int offset(long position, long length) throws SQLException {
        if (position < 1 || position > length + 1) {
            throw Errors.of("HY090", "Position " + position + " is outside of 1 to " + (length + 1));
        }
        return (int) (position - 1);
    }

    @Override
    public synchronized long length() throws SQLException {
        return data().length;
    }

    @Override
    public synchronized byte[] getBytes(long position, int length) throws SQLException {
        int start = offset(position, data().length);
        if (length < 0) {
            throw Errors.of("HY090", "Negative length");
        }
        return Arrays.copyOfRange(data, start, start + Math.min(length, data.length - start));
    }

    @Override
    public synchronized InputStream getBinaryStream() throws SQLException {
        return new ByteArrayInputStream(data());
    }

    @Override
    public InputStream getBinaryStream(long position, long length) throws SQLException {
        return new ByteArrayInputStream(getBytes(position, (int) Math.min(length, Integer.MAX_VALUE)));
    }

    @Override
    public synchronized long position(byte[] pattern, long start) throws SQLException {
        for (int i = offset(start, data().length); i <= data.length - pattern.length; i++) {
            if (Arrays.equals(data, i, i + pattern.length, pattern, 0, pattern.length)) {
                return i + 1;
            }
        }
        return -1;
    }

    @Override
    public long position(Blob pattern, long start) throws SQLException {
        return position(pattern.getBytes(1, (int) pattern.length()), start);
    }

    @Override
    public int setBytes(long position, byte[] bytes) throws SQLException {
        return setBytes(position, bytes, 0, bytes.length);
    }

    @Override
    public synchronized int setBytes(long position, byte[] bytes, int offset, int length) throws SQLException {
        int start = offset(position, data().length);
        byte[] changed = Arrays.copyOf(data, Math.max(data.length, start + length));
        System.arraycopy(bytes, offset, changed, start, length);
        data = changed;
        return length;
    }

    @Override
    public OutputStream setBinaryStream(long position) throws SQLException {
        offset(position, length());
        return new ByteArrayOutputStream() {
            @Override
            public void close() throws java.io.IOException {
                try {
                    setBytes(position, toByteArray());
                } catch (SQLException e) {
                    throw new java.io.IOException(e);
                }
            }
        };
    }

    @Override
    public synchronized void truncate(long length) throws SQLException {
        if (length < 0 || length > data().length) {
            throw Errors.of("HY090", "Cannot shorten " + data.length + " bytes to " + length);
        }
        data = Arrays.copyOf(data, (int) length);
    }

    @Override
    public synchronized void free() {
        data = null;
    }
}
