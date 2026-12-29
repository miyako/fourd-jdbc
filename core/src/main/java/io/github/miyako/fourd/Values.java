/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.SQLException;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.UUID;

/**
 * Conversions as in tables B-3 to B-6 of the JDBC specification. Inside the driver a value is a Boolean,
 * Integer, Long, Double, {@link Stamp}, {@link Span}, String or byte[], and NULL is null.
 */
final class Values {
    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    private Values() {
    }

    private static SQLException cannot(Object value, String type) {
        return Errors.of("22018", "Cannot convert " + describe(value) + " to " + type);
    }

    private static String describe(Object value) {
        if (value instanceof byte[]) {
            return "binary data";
        }
        String text = value.toString();
        return value.getClass().getSimpleName().replace("Stamp", "date").replace("Span", "time")
                + " " + (text.length() > 50 ? text.substring(0, 50) + "..." : text);
    }

    // ---- numbers ----

    static BigDecimal toDecimal(Object value) throws SQLException {
        if (value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double) {
            double number = (Double) value;
            if (Double.isNaN(number) || Double.isInfinite(number)) {
                throw Errors.of("22003", number + " has no decimal form");
            }
            return BigDecimal.valueOf(number);
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (value instanceof String) {
            try {
                return new BigDecimal(((String) value).trim());
            } catch (NumberFormatException e) {
                throw cannot(value, "a number");
            }
        }
        throw cannot(value, "a number");
    }

    /** Fractions are cut off, as in Java. */
    static long toLong(Object value, long min, long max) throws SQLException {
        long number;
        if (value instanceof Integer || value instanceof Long) {
            number = ((Number) value).longValue();
        } else {
            BigDecimal decimal = toDecimal(value).setScale(0, RoundingMode.DOWN);
            if (decimal.compareTo(LONG_MIN) < 0 || decimal.compareTo(LONG_MAX) > 0) {
                throw range(value);
            }
            number = decimal.longValue();
        }
        if (number < min || number > max) {
            throw range(value);
        }
        return number;
    }

    private static SQLException range(Object value) {
        return Errors.of("22003", describe(value) + " does not fit into the requested type");
    }

    static double toDouble(Object value) throws SQLException {
        if (value instanceof Double || value instanceof Integer || value instanceof Long) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof String) {
            try {
                return Double.parseDouble(((String) value).trim());
            } catch (NumberFormatException e) {
                throw cannot(value, "a number");
            }
        }
        return toDecimal(value).doubleValue();
    }

    static float toFloat(Object value) throws SQLException {
        double number = toDouble(value);
        float result = (float) number;
        if (Float.isInfinite(result) && !Double.isInfinite(number)) {
            throw range(value);
        }
        return result;
    }

    static boolean toBoolean(Object value) throws SQLException {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0;
        }
        if (value instanceof String) {
            switch (((String) value).trim().toLowerCase(java.util.Locale.ROOT)) {
                case "1": case "true": case "t": case "yes": case "y": case "on": return true;
                case "0": case "false": case "f": case "no": case "n": case "off": return false;
                default:
            }
        }
        throw cannot(value, "a boolean");
    }

    // ---- text and bytes ----

    static String toText(Object value) {
        if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            char[] hex = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                hex[i * 2] = "0123456789ABCDEF".charAt(bytes[i] >> 4 & 15);
                hex[i * 2 + 1] = "0123456789ABCDEF".charAt(bytes[i] & 15);
            }
            return new String(hex);
        }
        return value.toString();
    }

    static byte[] toBytes(Object value) throws SQLException {
        if (value instanceof byte[]) {
            return (byte[]) value;
        }
        throw cannot(value, "bytes");
    }

    // ---- dates and times ----

    static Stamp toStamp(Object value) throws SQLException {
        if (value instanceof Stamp) {
            return (Stamp) value;
        }
        if (value instanceof String) {
            return parseStamp((String) value);
        }
        throw cannot(value, "a date");
    }

    private static Stamp parseStamp(String value) throws SQLException {
        String text = value.trim();
        try {
            if (text.length() == 10) {
                return new Stamp(LocalDate.parse(text), 0);
            }
            return Stamp.of(LocalDateTime.parse(text.replace(' ', 'T')));
        } catch (DateTimeException e) {
            throw cannot(value, "a date");
        }
    }

    static Span toSpan(Object value) throws SQLException {
        if (value instanceof Span) {
            return (Span) value;
        }
        if (value instanceof Stamp) {
            return new Span(((Stamp) value).milliseconds);
        }
        if (value instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(-?)(\\d{1,9}):([0-5]?\\d)(?::([0-5]?\\d)(?:\\.(\\d{1,9}))?)?").matcher(((String) value).trim());
            if (m.matches()) {
                long ms = Long.parseLong(m.group(2)) * 3_600_000 + Long.parseLong(m.group(3)) * 60_000
                        + (m.group(4) == null ? 0 : Long.parseLong(m.group(4)) * 1000)
                        + (m.group(5) == null ? 0 : Long.parseLong((m.group(5) + "00").substring(0, 3)));
                return new Span(m.group(1).isEmpty() ? ms : -ms);
            }
        }
        throw cannot(value, "a time");
    }

    static java.sql.Date toDate(Object value, Calendar calendar) throws SQLException {
        LocalDate date = toStamp(value).date;
        return calendar == null ? java.sql.Date.valueOf(date)
                : new java.sql.Date(milliseconds(date.atStartOfDay(), calendar));
    }

    static java.sql.Time toTime(Object value, Calendar calendar) throws SQLException {
        LocalTime time = toSpan(value).time();
        return new java.sql.Time(milliseconds(LocalDate.of(1970, 1, 1).atTime(time), calendar));
    }

    static java.sql.Timestamp toTimestamp(Object value, Calendar calendar) throws SQLException {
        LocalDateTime time = value instanceof Span ? LocalDate.of(1970, 1, 1).atTime(((Span) value).time())
                : toStamp(value).dateTime();
        if (calendar == null) {
            return java.sql.Timestamp.valueOf(time);
        }
        return new java.sql.Timestamp(milliseconds(time, calendar));
    }

    private static long milliseconds(LocalDateTime time, Calendar calendar) {
        ZoneId zone = calendar == null ? ZoneId.systemDefault() : calendar.getTimeZone().toZoneId();
        if (time.getYear() < 1583) { /* java.sql counts in the calendar of its time */
            Calendar julian = calendar == null ? Calendar.getInstance() : (Calendar) calendar.clone();
            julian.clear();
            julian.set(time.getYear(), time.getMonthValue() - 1, time.getDayOfMonth(), time.getHour(),
                    time.getMinute(), time.getSecond());
            return julian.getTimeInMillis() + time.getNano() / 1_000_000;
        }
        return time.atZone(zone).toInstant().toEpochMilli();
    }

    /** What the clocks of the calendar's time zone, or of this JVM's, show at that moment. */
    private static LocalDateTime local(java.util.Date moment, Calendar calendar) {
        if (calendar == null) {
            return moment instanceof java.sql.Timestamp ? ((java.sql.Timestamp) moment).toLocalDateTime()
                    : new java.sql.Timestamp(moment.getTime()).toLocalDateTime();
        }
        Calendar own = (Calendar) calendar.clone();
        own.setTimeInMillis(moment.getTime());
        return LocalDateTime.of(own.get(Calendar.YEAR), own.get(Calendar.MONTH) + 1, own.get(Calendar.DAY_OF_MONTH),
                own.get(Calendar.HOUR_OF_DAY), own.get(Calendar.MINUTE), own.get(Calendar.SECOND),
                own.get(Calendar.MILLISECOND) * 1_000_000);
    }

    // ---- objects ----

    /** What {@code getObject} returns for a column of this type. */
    static Object toObject(Object value, WireType type) throws SQLException {
        if (value instanceof Stamp) {
            return toDate(value, null);
        }
        return value instanceof Span ? toTime(value, null) : value;
    }

    static <T> T toObject(Object value, WireType wire, Class<T> type) throws SQLException {
        Object result;
        if (type == String.class) {
            result = toText(value);
        } else if (type == Boolean.class) {
            result = toBoolean(value);
        } else if (type == Byte.class) {
            result = (byte) toLong(value, Byte.MIN_VALUE, Byte.MAX_VALUE);
        } else if (type == Short.class) {
            result = (short) toLong(value, Short.MIN_VALUE, Short.MAX_VALUE);
        } else if (type == Integer.class) {
            result = (int) toLong(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
        } else if (type == Long.class) {
            result = toLong(value, Long.MIN_VALUE, Long.MAX_VALUE);
        } else if (type == Float.class) {
            result = toFloat(value);
        } else if (type == Double.class) {
            result = toDouble(value);
        } else if (type == BigDecimal.class) {
            result = toDecimal(value);
        } else if (type == BigInteger.class) {
            result = toDecimal(value).toBigInteger();
        } else if (type == byte[].class) {
            result = toBytes(value);
        } else if (type == Blob.class) {
            result = new MemoryBlob(toBytes(value));
        } else if (type == InputStream.class) {
            result = new ByteArrayInputStream(toBytes(value));
        } else if (type == Clob.class || type == NClob.class) {
            result = new MemoryClob(toText(value));
        } else if (type == java.sql.Date.class) {
            result = toDate(value, null);
        } else if (type == java.sql.Time.class) {
            result = toTime(value, null);
        } else if (type == java.sql.Timestamp.class || type == java.util.Date.class) {
            result = toTimestamp(value, null);
        } else if (type == LocalDate.class) {
            result = toStamp(value).date;
        } else if (type == LocalDateTime.class) {
            result = toStamp(value).dateTime();
        } else if (type == LocalTime.class) {
            result = toSpan(value).time();
        } else if (type == Duration.class) {
            result = Duration.ofMillis(toSpan(value).milliseconds);
        } else if (type == UUID.class) {
            result = toUuid(value);
        } else if (type == Object.class) {
            result = toObject(value, wire);
        } else {
            throw Errors.of("0A000", "Conversion to " + type.getName() + " is not supported");
        }
        return type.cast(result);
    }

    /** 4D writes UUIDs without hyphens. */
    private static UUID toUuid(Object value) throws SQLException {
        if (value instanceof String) {
            String text = ((String) value).replace("-", "");
            if (text.matches("[0-9A-Fa-f]{32}")) {
                return new UUID(Long.parseUnsignedLong(text.substring(0, 16), 16),
                        Long.parseUnsignedLong(text.substring(16), 16));
            }
        }
        throw cannot(value, "a UUID");
    }

    // ---- parameters ----

    /** From anything a program may pass to {@code setObject} to one of the driver's own values. */
    static Object toParameter(Object value, Calendar calendar) throws SQLException {
        if (value == null) {
            return Parameter.NULL;
        }
        if (value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof Double || value instanceof byte[]) {
            return value;
        }
        if (value instanceof Byte || value instanceof Short) {
            return ((Number) value).intValue();
        }
        if (value instanceof Float) {
            return ((Float) value).doubleValue();
        }
        if (value instanceof BigInteger) {
            return whole(new BigDecimal((BigInteger) value));
        }
        if (value instanceof BigDecimal) {
            BigDecimal decimal = (BigDecimal) value;
            return decimal.signum() == 0 || decimal.stripTrailingZeros().scale() <= 0 ? whole(decimal)
                    : (Object) decimal.doubleValue();
        }
        if (value instanceof Character) {
            return value.toString();
        }
        if (value instanceof UUID) {
            return value.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        }
        if (value instanceof java.sql.Date) {
            return calendar == null ? new Stamp(((java.sql.Date) value).toLocalDate(), 0)
                    : new Stamp(local((java.sql.Date) value, calendar).toLocalDate(), 0);
        }
        if (value instanceof java.sql.Time) {
            return new Span(Stamp.of(local((java.sql.Time) value, calendar)).milliseconds);
        }
        if (value instanceof java.util.Date) {
            return Stamp.of(local((java.util.Date) value, calendar));
        }
        if (value instanceof Calendar) {
            return Stamp.of(local(((Calendar) value).getTime(), (Calendar) value));
        }
        if (value instanceof LocalDate) {
            return new Stamp((LocalDate) value, 0);
        }
        if (value instanceof LocalDateTime) {
            return Stamp.of((LocalDateTime) value);
        }
        if (value instanceof LocalTime) {
            return new Span(((LocalTime) value).toNanoOfDay() / 1_000_000);
        }
        if (value instanceof Duration) {
            return new Span(((Duration) value).toMillis());
        }
        if (value instanceof Blob) {
            return read(((Blob) value).getBinaryStream(), -1);
        }
        if (value instanceof Clob) {
            return read(((Clob) value).getCharacterStream(), -1);
        }
        if (value instanceof InputStream) {
            return read((InputStream) value, -1);
        }
        if (value instanceof Reader) {
            return read((Reader) value, -1);
        }
        throw Errors.of("0A000", "Parameters of type " + value.getClass().getName() + " are not supported");
    }

    /** 4D has no decimals. Whole numbers go as integers as far as those reach. */
    private static Object whole(BigDecimal value) {
        return value.compareTo(LONG_MIN) >= 0 && value.compareTo(LONG_MAX) <= 0
                ? (Object) value.longValue() : (Object) value.doubleValue();
    }

    static Object toParameter(Object value, int jdbcType) throws SQLException {
        Object own = toParameter(value, null);
        if (own == Parameter.NULL) {
            return own;
        }
        switch (jdbcType) {
            case Types.BIT:
            case Types.BOOLEAN:
                return toBoolean(own);
            case Types.TINYINT:
                return (int) toLong(own, Byte.MIN_VALUE, Byte.MAX_VALUE);
            case Types.SMALLINT:
                return (int) toLong(own, Short.MIN_VALUE, Short.MAX_VALUE);
            case Types.INTEGER:
                return (int) toLong(own, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case Types.BIGINT:
                return toLong(own, Long.MIN_VALUE, Long.MAX_VALUE);
            case Types.REAL:
            case Types.FLOAT:
            case Types.DOUBLE:
                return toDouble(own);
            case Types.NUMERIC:
            case Types.DECIMAL:
                return toParameter(toDecimal(own), null);
            case Types.CHAR:
            case Types.VARCHAR:
            case Types.LONGVARCHAR:
            case Types.NCHAR:
            case Types.NVARCHAR:
            case Types.LONGNVARCHAR:
            case Types.CLOB:
            case Types.NCLOB:
                return toText(own);
            case Types.DATE:
                return new Stamp(toStamp(own).date, 0);
            case Types.TIMESTAMP:
                return own instanceof Span ? Stamp.of(LocalDate.EPOCH.atTime(((Span) own).time())) : toStamp(own);
            case Types.TIME:
                return toSpan(own);
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
            case Types.BLOB:
                return toBytes(own);
            case Types.OTHER:
            case Types.JAVA_OBJECT:
                return own;
            default:
                throw Errors.of("0A000", "Parameters of JDBC type " + jdbcType + " are not supported");
        }
    }

    /** A length of -1 means up to the end. */
    static Object read(InputStream in, long length) throws SQLException {
        if (in == null) {
            return Parameter.NULL;
        }
        checkLength(length);
        try {
            byte[] bytes = length < 0 ? in.readAllBytes() : in.readNBytes((int) length);
            if (length >= 0 && bytes.length != length) {
                throw Errors.of("22026", "The stream has " + bytes.length + " bytes instead of " + length);
            }
            return bytes;
        } catch (IOException e) {
            throw unreadable(e);
        }
    }

    static Object read(Reader in, long length) throws SQLException {
        if (in == null) {
            return Parameter.NULL;
        }
        checkLength(length);
        try {
            StringBuilder text = new StringBuilder();
            char[] buffer = new char[8192];
            while (length < 0 || text.length() < length) {
                int count = in.read(buffer, 0, length < 0 ? buffer.length
                        : (int) Math.min(buffer.length, length - text.length()));
                if (count < 0) {
                    break;
                }
                text.append(buffer, 0, count);
            }
            if (length >= 0 && text.length() != length) {
                throw Errors.of("22026", "The stream has " + text.length() + " characters instead of " + length);
            }
            return text.toString();
        } catch (IOException e) {
            throw unreadable(e);
        }
    }

    private static void checkLength(long length) throws SQLException {
        if (length > Integer.MAX_VALUE - 64) {
            throw Errors.of("22001", "A parameter of " + length + " bytes is too long");
        }
    }

    private static SQLException unreadable(IOException e) {
        return (SQLException) Errors.of("HY000", "Cannot read the stream of a parameter: " + e.getMessage()).initCause(e);
    }
}
