/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.Types;

/** The types of 4D's protocol. The numbers are those of the native library. */
enum WireType {
    UNKNOWN(Types.OTHER, "UNKNOWN", Object.class, 0),
    BOOLEAN(Types.BOOLEAN, "BOOLEAN", Boolean.class, 1),
    BYTE(Types.SMALLINT, "BYTE", Integer.class, 5),
    WORD(Types.SMALLINT, "SMALLINT", Integer.class, 5),
    LONG(Types.INTEGER, "INT", Integer.class, 10),
    LONG8(Types.BIGINT, "INT64", Long.class, 19),
    REAL(Types.DOUBLE, "REAL", Double.class, 15),
    FLOAT(Types.OTHER, "FLOAT", Object.class, 0),
    TIME(Types.DATE, "TIMESTAMP", java.sql.Date.class, 10),
    TIMESTAMP(Types.DATE, "TIMESTAMP", java.sql.Date.class, 10),
    DURATION(Types.TIME, "INTERVAL", java.sql.Time.class, 12),
    TEXT(Types.LONGVARCHAR, "TEXT", String.class, Integer.MAX_VALUE),
    STRING(Types.VARCHAR, "VARCHAR", String.class, Integer.MAX_VALUE),
    BLOB(Types.LONGVARBINARY, "BLOB", byte[].class, Integer.MAX_VALUE),
    IMAGE(Types.LONGVARBINARY, "PICTURE", byte[].class, Integer.MAX_VALUE),
    OBJECT(Types.LONGVARBINARY, "OBJECT", byte[].class, Integer.MAX_VALUE),
    /** Not on the wire: an object that is returned as text. */
    JSON(Types.LONGVARCHAR, "OBJECT", String.class, Integer.MAX_VALUE);

    private static final WireType[] ALL = values();

    final int jdbcType;
    /** As in CREATE TABLE. */
    final String sqlName;
    final Class<?> javaClass;
    final int precision;

    WireType(int jdbcType, String sqlName, Class<?> javaClass, int precision) {
        this.jdbcType = jdbcType;
        this.sqlName = sqlName;
        this.javaClass = javaClass;
        this.precision = precision;
    }

    static WireType of(int number) {
        return number > 0 && number < JSON.ordinal() ? ALL[number] : UNKNOWN;
    }

    boolean isNumber() {
        return this == BYTE || this == WORD || this == LONG || this == LONG8 || this == REAL;
    }

    /** For DATA_TYPE in 4D's system tables. */
    static WireType ofCatalogue(int dataType) {
        switch (dataType) {
            case 1: return BOOLEAN;
            case 2: return BYTE;
            case 3: return WORD;
            case 4: return LONG;
            case 5: return LONG8;
            case 6: return REAL;
            case 7: return FLOAT;
            case 8: return TIME;
            case 9: return DURATION;
            case 10:
            case 13: return STRING;
            case 12: return IMAGE;
            case 14: return TEXT;
            case 18: return BLOB;
            case 21: return OBJECT;
            default: return UNKNOWN;
        }
    }
}
