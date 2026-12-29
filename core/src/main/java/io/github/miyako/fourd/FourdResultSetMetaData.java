/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.ParameterMetaData;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;

/** What 4D says about the columns of a result: their names and types, and nothing else. */
final class FourdResultSetMetaData implements ResultSetMetaData {
    private final Column[] columns;

    FourdResultSetMetaData(Column[] columns) {
        this.columns = columns;
    }

    private Column column(int number) throws SQLException {
        if (number < 1 || number > columns.length) {
            throw Errors.of("07009", "There is no column " + number + "; the result has " + columns.length);
        }
        return columns[number - 1];
    }

    @Override
    public int getColumnCount() {
        return columns.length;
    }

    @Override
    public String getColumnLabel(int column) throws SQLException {
        return column(column).label;
    }

    /** 4D does not tell the name behind an alias. */
    @Override
    public String getColumnName(int column) throws SQLException {
        return column(column).label;
    }

    @Override
    public int getColumnType(int column) throws SQLException {
        return column(column).type.jdbcType;
    }

    @Override
    public String getColumnTypeName(int column) throws SQLException {
        return column(column).type.sqlName;
    }

    @Override
    public String getColumnClassName(int column) throws SQLException {
        return column(column).type.javaClass.getName();
    }

    @Override
    public int getPrecision(int column) throws SQLException {
        return column(column).type.precision;
    }

    @Override
    public int getScale(int column) throws SQLException {
        column(column);
        return 0;
    }

    @Override
    public int getColumnDisplaySize(int column) throws SQLException {
        WireType type = column(column).type;
        switch (type) {
            case BOOLEAN: return 5;
            case BYTE:
            case WORD: return 6;
            case LONG: return 11;
            case LONG8: return 20;
            case REAL: return 24;
            case TIME:
            case TIMESTAMP: return 23;
            case DURATION: return 16;
            default: return Integer.MAX_VALUE;
        }
    }

    @Override
    public boolean isSigned(int column) throws SQLException {
        return column(column).type.isNumber();
    }

    @Override
    public int isNullable(int column) throws SQLException {
        column(column);
        return columnNullableUnknown;
    }

    @Override
    public boolean isCaseSensitive(int column) throws SQLException {
        return column(column).type.javaClass == String.class;
    }

    @Override
    public boolean isSearchable(int column) throws SQLException {
        int type = column(column).type.jdbcType;
        return type != Types.LONGVARBINARY && type != Types.OTHER;
    }

    @Override
    public boolean isAutoIncrement(int column) throws SQLException {
        column(column);
        return false;
    }

    @Override
    public boolean isCurrency(int column) throws SQLException {
        column(column);
        return false;
    }

    @Override
    public boolean isReadOnly(int column) throws SQLException {
        column(column);
        return true;
    }

    @Override
    public boolean isWritable(int column) throws SQLException {
        column(column);
        return false;
    }

    @Override
    public boolean isDefinitelyWritable(int column) throws SQLException {
        column(column);
        return false;
    }

    @Override
    public String getSchemaName(int column) throws SQLException {
        column(column);
        return "";
    }

    @Override
    public String getTableName(int column) throws SQLException {
        column(column);
        return "";
    }

    @Override
    public String getCatalogName(int column) throws SQLException {
        column(column);
        return "";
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

    /** 4D looks at the parameters only when it executes the statement, so all that is known is their number. */
    static final class Parameters implements ParameterMetaData {
        private final int count;

        Parameters(int count) {
            this.count = count;
        }

        private SQLException unknown(int parameter) {
            return parameter < 1 || parameter > count
                    ? Errors.of("07009", "There is no parameter " + parameter + "; the statement has " + count)
                    : Errors.of("0A000", "4D does not describe parameters");
        }

        @Override
        public int getParameterCount() {
            return count;
        }

        @Override
        public int isNullable(int parameter) throws SQLException {
            if (parameter < 1 || parameter > count) {
                throw unknown(parameter);
            }
            return parameterNullableUnknown;
        }

        @Override
        public int getParameterMode(int parameter) throws SQLException {
            if (parameter < 1 || parameter > count) {
                throw unknown(parameter);
            }
            return parameterModeIn;
        }

        @Override
        public boolean isSigned(int parameter) throws SQLException {
            throw unknown(parameter);
        }

        @Override
        public int getPrecision(int parameter) throws SQLException {
            throw unknown(parameter);
        }

        @Override
        public int getScale(int parameter) throws SQLException {
            throw unknown(parameter);
        }

        @Override
        public int getParameterType(int parameter) throws SQLException {
            throw unknown(parameter);
        }

        @Override
        public String getParameterTypeName(int parameter) throws SQLException {
            throw unknown(parameter);
        }

        @Override
        public String getParameterClassName(int parameter) throws SQLException {
            throw unknown(parameter);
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
}
