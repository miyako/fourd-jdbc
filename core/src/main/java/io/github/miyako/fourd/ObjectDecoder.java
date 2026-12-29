/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.math.BigDecimal;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.time.LocalDate;

/**
 * Reads the binary form in which 4D sends the values of object fields and writes it as JSON, like
 * {@code CAST(field AS VARCHAR)} does. The format is not documented; it was found by comparing the two.
 */
final class ObjectDecoder {
    private static final int END = 0xFFFF;
    /** Stands in for the length of a key: a picture, BLOB or the like takes the place of the properties. */
    private static final int EMBEDDED = 0xFFFD;
    private static final int PICTURE = 0x70696374; /* "pict", little endian */
    private static final int BLOB = 0x4A426C62; /* "blBJ" */
    private static final long DAY = 86_400_000;
    /** The day in which 4D counts 1970-01-01. */
    private static final long EPOCH = 2_440_587;
    private static final int DEEPEST = 1000;

    private final ByteBuffer in;
    private final StringBuilder out = new StringBuilder();

    private ObjectDecoder(byte[] object) {
        in = ByteBuffer.wrap(object).order(ByteOrder.LITTLE_ENDIAN);
    }

    static String toJson(byte[] object) throws SQLException {
        ObjectDecoder decoder = new ObjectDecoder(object);
        try {
            decoder.value(0);
            if (!decoder.in.hasRemaining()) {
                return decoder.out.toString();
            }
        } catch (BufferUnderflowException | IllegalArgumentException | java.time.DateTimeException e) {
            /* below */
        }
        throw Errors.data("Cannot turn this 4D object into JSON; use CAST(field AS VARCHAR) in the statement,"
                + " or getBytes for 4D's own format");
    }

    private void value(int depth) {
        if (depth > DEEPEST) {
            throw new IllegalArgumentException("too deep");
        }
        int type = in.get();
        switch (type) {
            case 0: out.append("null"); break;
            case 1: out.append("false"); break;
            case 2: out.append("true"); break;
            case 3: quote(text(in.getInt())); break;
            case 4: number(in.getDouble()); break;
            case 5: object(depth); break;
            case 6: collection(depth); break;
            case 8: date(in.getLong()); break;
            default: throw new IllegalArgumentException("type " + type);
        }
    }

    private void object(int depth) {
        int length = in.getShort() & 0xFFFF;
        if (length == EMBEDDED) {
            embedded();
            return;
        }
        out.append('{');
        for (boolean first = true; length != END; first = false) {
            if (!first) {
                out.append(',');
            }
            quote(text(length));
            out.append(':');
            value(depth + 1);
            length = in.getShort() & 0xFFFF;
        }
        out.append('}');
    }

    private void embedded() {
        int kind = in.getInt();
        long size = in.getLong();
        if (size < 0 || size > in.remaining()) {
            throw new IllegalArgumentException("size");
        }
        if (kind == PICTURE) {
            quote("[object Picture]");
        } else if (kind == BLOB) {
            out.append("{\"size\":").append(size).append('}');
        } else {
            throw new IllegalArgumentException("kind");
        }
        in.position(in.position() + (int) size);
    }

    private void collection(int depth) {
        int count = in.getInt();
        if (count < 0 || count > in.remaining()) {
            throw new IllegalArgumentException("count");
        }
        out.append('[');
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                out.append(',');
            }
            value(depth + 1);
        }
        out.append(']');
    }

    private void date(long value) {
        LocalDate day = LocalDate.ofEpochDay(Math.floorDiv(value, DAY) - EPOCH);
        long ms = Math.floorMod(value, DAY);
        quote(String.format("%sT%02d:%02d:%02d.%03dZ", day, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000));
    }

    private void number(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            out.append("null"); /* JSON has no such numbers */
        } else if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            out.append((long) value);
        } else {
            /* as 4D writes it: at least two digits in the exponent */
            out.append(new BigDecimal(Double.toString(value)).stripTrailingZeros().toString()
                    .replaceFirst("E([+-])(\\d)$", "E$10$2"));
        }
    }

    private String text(int length) {
        if (length < 0 || length > in.remaining() / 2) {
            throw new IllegalArgumentException("length");
        }
        char[] text = new char[length];
        in.asCharBuffer().get(text);
        in.position(in.position() + length * 2);
        return new String(text);
    }

    private void quote(String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < ' ') {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }
}
