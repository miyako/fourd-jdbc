/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;

/** Parameters in the form the native library reads. The values are those of {@link Values#toParameter}. */
final class Parameter {
    static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "NULL";
        }
    };

    private Parameter() {
    }

    static byte[] encode(Object[] values) throws SQLException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object value : values) {
            if (value == NULL) {
                continue;
            }
            byte[] payload;
            WireType type;
            if (value instanceof String) {
                String text = (String) value;
                type = WireType.STRING;
                if (text.length() > Integer.MAX_VALUE / 2 - 64) {
                    throw Errors.of("22001", "A text parameter is too long");
                }
                payload = new byte[4 + text.length() * 2];
                little(payload).putInt(text.length() * 2).asCharBuffer().put(text);
            } else if (value instanceof byte[]) {
                byte[] bytes = (byte[]) value;
                type = WireType.BLOB;
                if (bytes.length > Integer.MAX_VALUE - 64) {
                    throw Errors.of("22001", "A binary parameter is too long");
                }
                payload = new byte[4 + bytes.length];
                little(payload).putInt(bytes.length).put(bytes);
            } else if (value instanceof Boolean) {
                type = WireType.BOOLEAN;
                payload = new byte[2];
                little(payload).putShort((short) ((Boolean) value ? 1 : 0));
            } else if (value instanceof Integer) {
                type = WireType.LONG;
                payload = new byte[4];
                little(payload).putInt((Integer) value);
            } else if (value instanceof Long) {
                type = WireType.LONG8;
                payload = new byte[8];
                little(payload).putLong((Long) value);
            } else if (value instanceof Double) {
                type = WireType.REAL;
                payload = new byte[8];
                little(payload).putDouble((Double) value);
            } else if (value instanceof Stamp) {
                Stamp stamp = (Stamp) value;
                int year = stamp.date.getYear();
                if (year < 0 || year > Short.MAX_VALUE) {
                    throw Errors.of("22008", "4D has no dates in the year " + year);
                }
                type = WireType.TIMESTAMP;
                payload = new byte[8];
                little(payload).putShort((short) year).put((byte) stamp.date.getMonthValue())
                        .put((byte) stamp.date.getDayOfMonth()).putInt(stamp.milliseconds);
            } else if (value instanceof Span) {
                type = WireType.DURATION;
                payload = new byte[8];
                little(payload).putLong(((Span) value).milliseconds);
            } else {
                throw new IllegalStateException(value.getClass().getName());
            }
            byte[] number = new byte[4];
            little(number).putInt(type.ordinal());
            out.write(number, 0, 4);
            out.write(payload, 0, payload.length);
        }
        return out.toByteArray();
    }

    private static ByteBuffer little(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
}
