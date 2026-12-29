/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.List;

/** Where a result set gets its rows from. */
interface Rows {
    /** Moves to the next row, or returns false if there is none. */
    boolean next() throws SQLException;

    /** A value of the current row, see {@link Values}. */
    Object get(int column) throws SQLException;

    /** Whether another row follows the current one. */
    boolean hasMore();

    void close() throws SQLException;

    /** Rows that are in memory. */
    final class InMemory implements Rows {
        private final List<Object[]> rows;
        private int current = -1;

        InMemory(List<Object[]> rows) {
            this.rows = rows;
        }

        @Override
        public boolean next() {
            return ++current < rows.size();
        }

        @Override
        public Object get(int column) {
            return rows.get(current)[column];
        }

        @Override
        public boolean hasMore() {
            return current + 1 < rows.size();
        }

        @Override
        public void close() {
        }
    }

    /** Fetches the page after the current one. */
    interface Fetcher {
        /** The answer starts with whether it is the last page. */
        ByteBuffer fetch(int rows) throws SQLException;

        void close() throws SQLException;

        int pageSize();
    }

    /** Rows from the server, one page at a time. */
    final class Paged implements Rows {
        private final Column[] columns;
        private final Fetcher fetcher;
        private final int[] offsets;
        private final long limit;
        private boolean open;
        private ByteBuffer page;
        private int rowsInPage;
        private long rowsSeen;

        /**
         * @param page the first page
         * @param open whether the server has more
         * @param limit the number of rows after which to stop
         */
        Paged(Column[] columns, ByteBuffer page, boolean open, long limit, Fetcher fetcher) {
            this.columns = columns;
            this.offsets = new int[columns.length];
            this.fetcher = fetcher;
            this.open = open;
            this.limit = limit;
            setPage(page);
        }

        private void setPage(ByteBuffer next) {
            page = next;
            rowsInPage = next.getInt();
        }

        @Override
        public boolean next() throws SQLException {
            if (rowsSeen >= limit) {
                rowsInPage = 0;
                close();
                return false;
            }
            if (rowsInPage == 0) {
                if (!open) {
                    return false;
                }
                ByteBuffer next;
                try {
                    next = fetcher.fetch((int) Math.min(fetcher.pageSize(), limit - rowsSeen));
                } catch (SQLException e) {
                    open = false; /* the native side has let go of it */
                    throw e;
                }
                open = next.get() == 0;
                setPage(next);
            }
            rowsInPage--;
            rowsSeen++;
            for (int i = 0; i < offsets.length; i++) {
                boolean isNull = page.get() == 0;
                offsets[i] = isNull ? -1 : page.position();
                if (!isNull) {
                    page.position(page.position() + size(columns[i].type));
                }
            }
            if (open && rowsInPage == 0 && rowsSeen >= limit) {
                close();
            }
            return true;
        }

        private int size(WireType type) {
            switch (type) {
                case BOOLEAN:
                case BYTE:
                case WORD:
                    return 2;
                case LONG:
                    return 4;
                case LONG8:
                case REAL:
                case TIME:
                case TIMESTAMP:
                case DURATION:
                    return 8;
                default:
                    return 4 + page.getInt(page.position());
            }
        }

        @Override
        public Object get(int column) throws SQLException {
            int at = offsets[column];
            if (at < 0) {
                return null;
            }
            switch (columns[column].type) {
                case BOOLEAN:
                    return page.getShort(at) != 0;
                case BYTE:
                case WORD:
                    return (int) page.getShort(at);
                case LONG:
                    return page.getInt(at);
                case LONG8:
                    return page.getLong(at);
                case REAL:
                    return page.getDouble(at);
                case TIME:
                case TIMESTAMP:
                    return Stamp.of(page.getShort(at), page.get(at + 2), page.get(at + 3), page.getInt(at + 4));
                case DURATION:
                    return new Span(page.getLong(at));
                case TEXT:
                case STRING: {
                    /* Not new String(..., UTF_16LE): that would replace unpaired surrogates. */
                    char[] text = new char[page.getInt(at) / 2];
                    ByteBuffer cell = page.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                    cell.position(at + 4);
                    cell.asCharBuffer().get(text);
                    return new String(text);
                }
                case BLOB:
                case IMAGE:
                case OBJECT:
                case JSON: {
                    byte[] bytes = new byte[page.getInt(at)];
                    System.arraycopy(page.array(), at + 4, bytes, 0, bytes.length);
                    return bytes;
                }
                default:
                    throw Errors.of("0A000", "Columns of 4D's type FLOAT are not supported; use CAST(field AS REAL)");
            }
        }

        @Override
        public boolean hasMore() {
            return rowsSeen < limit && (rowsInPage > 0 || open);
        }

        @Override
        public void close() throws SQLException {
            if (open) {
                open = false;
                fetcher.close();
            }
        }
    }
}
