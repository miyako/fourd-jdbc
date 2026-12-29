/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.TimeZone;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TypesTest extends RecordedTest {
    private static final String COLUMNS = "id INT PRIMARY KEY, flag BOOLEAN, tiny BYTE, small SMALLINT, big INT64, "
            + "amount REAL, code VARCHAR(20), body TEXT, uid UUID, born TIMESTAMP, span INTERVAL, raw BLOB";

    @Test
    void literalsComeBack() throws Exception {
        table("t_types", COLUMNS);
        run("INSERT INTO t_types (id, flag, tiny, small, big, amount, code, body, uid, born, span, raw) VALUES (-5, TRUE, "
                + "7, 32000, 9007199254740993, 0.1, 'abc', 'long text', '00112233445566778899AABBCCDDEEFF', "
                + "{d '2024-02-29'}, {t '08:30:15'}, X'00FF10')");
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT * FROM t_types")) {
            assertTrue(r.next());
            assertEquals(-5, r.getObject("ID"));
            assertEquals(true, r.getObject("flag"));
            assertEquals(7, r.getObject("tiny"));
            assertEquals(32000, r.getObject("SMALL"));
            assertEquals(9007199254740993L, r.getObject("big"));
            assertEquals(0.1, r.getObject("amount"));
            assertEquals("abc", r.getObject("code"));
            assertEquals("long text", r.getObject("body"));
            assertEquals("00112233445566778899AABBCCDDEEFF", r.getObject("uid"));
            assertEquals(Date.valueOf("2024-02-29"), r.getObject("born"));
            assertEquals(Time.valueOf("08:30:15"), r.getObject("span"));
            assertArrayEquals(new byte[] {0, -1, 16}, (byte[]) r.getObject("raw"));

            assertEquals(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"), r.getObject("uid", UUID.class));
            assertEquals(LocalDate.of(2024, 2, 29), r.getObject("born", LocalDate.class));
            assertEquals(LocalDateTime.of(2024, 2, 29, 0, 0), r.getObject("born", LocalDateTime.class));
            assertEquals(LocalTime.of(8, 30, 15), r.getObject("span", LocalTime.class));
            assertEquals(Duration.ofSeconds(30615), r.getObject("span", Duration.class));
            assertEquals(BigInteger.valueOf(9007199254740993L), r.getObject("big", BigInteger.class));
            assertEquals(new BigDecimal("0.1"), r.getObject("amount", BigDecimal.class));
            assertEquals((short) 32000, r.getObject("small", Short.class));
            assertEquals(0.1f, r.getObject("amount", Float.class));
            assertEquals(3, r.getObject("raw", Blob.class).length());
            assertArrayEquals(new byte[] {0, -1, 16}, r.getObject("raw", InputStream.class).readAllBytes());

            assertEquals("2024-02-29", r.getString("born"));
            assertEquals("08:30:15", r.getString("span"));
            assertEquals("0.1", r.getString("amount"));
            assertEquals("true", r.getString("flag"));
            assertEquals(1, r.getInt("flag"));
            assertThrows(SQLDataException.class, () -> r.getInt("big"));
            assertThrows(SQLDataException.class, () -> r.getByte("small"));
            assertThrows(SQLDataException.class, () -> r.getInt("code"));
            assertThrows(SQLDataException.class, () -> r.getDate("code"));

            ResultSetMetaData m = r.getMetaData();
            int[] types = {Types.INTEGER, Types.BOOLEAN, Types.SMALLINT, Types.SMALLINT, Types.BIGINT, Types.DOUBLE,
                Types.VARCHAR, Types.LONGVARCHAR, Types.VARCHAR, Types.DATE, Types.TIME, Types.LONGVARBINARY};
            assertEquals(types.length, m.getColumnCount());
            for (int i = 0; i < types.length; i++) {
                assertEquals(types[i], m.getColumnType(i + 1), m.getColumnLabel(i + 1));
                assertTrue(Class.forName(m.getColumnClassName(i + 1)).isInstance(r.getObject(i + 1)));
            }
            assertFalse(r.next());
        }
        run("DROP TABLE t_types");
    }

    @Test
    void parametersComeBack() throws Exception {
        table("t_types", COLUMNS);
        try (PreparedStatement p = db.prepareStatement("INSERT INTO t_types (id, flag, tiny, small, big, amount, code, "
                + "body, uid, born, span, raw) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            p.setInt(1, 1);
            p.setBoolean(2, false);
            p.setByte(3, (byte) -7);
            p.setShort(4, (short) -32768);
            p.setLong(5, Long.MIN_VALUE);
            p.setDouble(6, -1.7976931348623157e308);
            p.setString(7, "\u00e9\u65e5\ud83d\ude00'\"\\");
            p.setString(8, "x");
            p.setObject(9, UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"));
            p.setDate(10, Date.valueOf("1999-12-31"));
            p.setTime(11, Time.valueOf("23:59:59"));
            p.setBytes(12, new byte[] {0});
            assertEquals(1, p.executeUpdate());

            p.setObject(1, 2L);
            p.setObject(2, "true", JDBCType.BOOLEAN);
            p.setObject(3, "8", Types.TINYINT);
            p.setObject(4, new BigDecimal("12"));
            p.setBigDecimal(5, new BigDecimal("123456789012"));
            p.setBigDecimal(6, new BigDecimal("12.5"));
            p.setCharacterStream(7, new StringReader("stream"), 6);
            p.setClob(8, new StringReader("clob"));
            p.setString(9, "00112233445566778899AABBCCDDEE00");
            p.setObject(10, LocalDate.of(2000, 1, 1));
            p.setObject(11, Duration.ofHours(30).plusMillis(250));
            p.setBinaryStream(12, new ByteArrayInputStream(new byte[] {1, 2, 3}));
            assertEquals(1, p.executeUpdate());

            p.clearParameters();
            p.setInt(1, 3);
            for (int i = 2; i <= 12; i++) {
                p.setNull(i, Types.NULL);
            }
            assertEquals(1, p.executeUpdate());
        }
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT * FROM t_types ORDER BY id")) {
            assertTrue(r.next());
            assertFalse(r.getBoolean("flag"));
            assertFalse(r.wasNull());
            assertEquals(-7, r.getByte("tiny"));
            assertEquals(-32768, r.getShort("small"));
            assertEquals(Long.MIN_VALUE, r.getLong("big"));
            assertEquals(-1.7976931348623157e308, r.getDouble("amount"));
            assertEquals("\u00e9\u65e5\ud83d\ude00'\"\\", r.getString("code"));
            assertEquals("1999-12-31", r.getString("born"));
            assertEquals(LocalTime.of(23, 59, 59), r.getObject("span", LocalTime.class));

            assertTrue(r.next());
            assertEquals("2,true,8,12,123456789012,12.5,stream,clob,00112233445566778899AABBCCDDEE00,2000-01-01",
                    row(r, 10));
            assertEquals(Duration.ofHours(30).plusMillis(250), r.getObject("span", Duration.class));
            assertEquals("30:00:00.250", r.getString("span"));
            assertThrows(SQLDataException.class, () -> r.getTime("span"));
            assertThrows(SQLDataException.class, () -> r.getObject("span"));
            assertEquals("010203", r.getString("raw").toLowerCase());

            assertTrue(r.next());
            for (int i = 2; i <= 12; i++) {
                assertNull(r.getObject(i), r.getMetaData().getColumnLabel(i));
                assertTrue(r.wasNull());
                assertNull(r.getString(i));
            }
            assertEquals(0, r.getInt("small"));
            assertTrue(r.wasNull());
            assertNull(r.getDate("born"));
            assertNull(r.getBlob("raw"));
        }
        run("DROP TABLE t_types");
    }

    private static String row(ResultSet r, int columns) throws SQLException {
        String[] values = new String[columns];
        for (int i = 0; i < columns; i++) {
            values[i] = r.getString(i + 1);
        }
        return String.join(",", values);
    }

    /** The midnight of this day did not exist in Brazil. */
    @Test
    void datesDoNotPassThroughATimeZone() throws Exception {
        TimeZone before = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"));
        try {
            table("t_types", COLUMNS);
            try (PreparedStatement p = db.prepareStatement("INSERT INTO t_types (id, born) VALUES (?, ?)")) {
                p.setInt(1, 1);
                p.setDate(2, Date.valueOf("2018-11-04"));
                p.executeUpdate();
                p.setInt(1, 2);
                p.setDate(2, new Date(0), java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")));
                p.executeUpdate();
            }
            try (Statement s = db.createStatement();
                    ResultSet r = s.executeQuery("SELECT born FROM t_types ORDER BY id")) {
                r.next();
                assertEquals("2018-11-04", r.getString(1));
                assertEquals(LocalDate.of(2018, 11, 4), r.getDate(1).toLocalDate());
                assertEquals(LocalDate.of(2018, 11, 4), r.getObject(1, LocalDate.class));
                r.next();
                assertEquals("1970-01-01", r.getString(1));
                assertEquals(0, r.getTimestamp(1, java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))).getTime());
            }
            run("DROP TABLE t_types");
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void timestampsKeepTheirTime() throws Exception {
        table("t_types", COLUMNS);
        try (PreparedStatement p = db.prepareStatement("INSERT INTO t_types (id, born) VALUES (1, ?)")) {
            p.setTimestamp(1, Timestamp.valueOf("2024-02-29 13:14:15.678"));
            p.executeUpdate();
        }
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT born FROM t_types")) {
            r.next();
            assertEquals("2024-02-29 13:14:15.678", r.getTimestamp(1).toString());
            assertEquals("2024-02-29", r.getDate(1).toString());
        }
        run("DROP TABLE t_types");
    }

    /** An empty VARCHAR stays what it is, but 4D itself makes empty TEXT and BLOB values NULL. */
    @Test
    void emptyValues() throws Exception {
        table("t_types", COLUMNS);
        try (PreparedStatement p = db.prepareStatement("INSERT INTO t_types (id, small, amount, code, body, raw) "
                + "VALUES (1, 0, ?, ?, ?, ?)")) {
            p.setDouble(1, 0);
            p.setString(2, "");
            p.setString(3, "");
            p.setBytes(4, new byte[0]);
            p.executeUpdate();
        }
        try (Statement s = db.createStatement();
                ResultSet r = s.executeQuery("SELECT small, amount, code, body, raw FROM t_types")) {
            r.next();
            assertEquals(0, r.getInt(1));
            assertFalse(r.wasNull());
            assertEquals(0.0, r.getObject(2));
            assertEquals("", r.getString(3));
            assertNull(r.getString(4));
            assertNull(r.getBytes(5));
        }
        run("DROP TABLE t_types");
    }

    @Test
    void largeValues() throws Exception {
        byte[] bytes = new byte[1024 * 1024 + 1];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 31 >> 7);
        }
        char[] characters = new char[300_000];
        Arrays.fill(characters, '\u65e5');
        String text = new String(characters);
        table("t_types", COLUMNS);
        try (PreparedStatement p = db.prepareStatement("INSERT INTO t_types (id, body, raw) VALUES (1, ?, ?)")) {
            p.setString(1, text);
            p.setBlob(2, new ByteArrayInputStream(bytes));
            p.executeUpdate();
        }
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT body, raw FROM t_types")) {
            r.next();
            assertEquals(text, r.getString(1));
            Clob clob = r.getClob(1);
            assertEquals(text.length(), clob.length());
            assertArrayEquals(bytes, r.getBytes(2));
            assertArrayEquals(bytes, r.getBinaryStream(2).readAllBytes());
        }
        run("DROP TABLE t_types");
    }

    /** From the fixture, as SQL cannot write either. */
    @Test
    void picturesAndObjects() throws Exception {
        try (Statement s = db.createStatement();
                ResultSet r = s.executeQuery("SELECT photo, extra FROM Types WHERE ID = 1")) {
            r.next();
            assertEquals("\u0089PNG", new String(Arrays.copyOf(r.getBytes(1), 4), StandardCharsets.ISO_8859_1));
            assertEquals(Types.LONGVARBINARY, r.getMetaData().getColumnType(2));
            assertEquals("OBJECT", r.getMetaData().getColumnTypeName(2));
            assertTrue(r.getObject(2) instanceof byte[]);
        }
        try (Connection json = open("&objectsAsJson=true"); Statement s = json.createStatement();
                ResultSet r = s.executeQuery("SELECT extra, CAST(extra AS VARCHAR), label FROM Types ORDER BY ID")) {
            assertEquals(Types.LONGVARCHAR, r.getMetaData().getColumnType(1));
            r.next();
            assertEquals("{\"rank\":1,\"name\":\"seed\"}", r.getString(1));
            assertEquals(r.getString(2), r.getObject(1));
            assertTrue(r.getBytes(1).length > 0);
            r.next();
            assertEquals("object", r.getString(3));
            assertEquals(r.getString(2), r.getString(1));
            r.next();
            assertEquals(r.getString(2), r.getString(1));
        }
    }

    @Test
    void picturesInOtherFormats() throws Exception {
        try (Connection jpeg = open("&imageTypes=jpg"); Statement s = jpeg.createStatement();
                ResultSet r = s.executeQuery("SELECT photo FROM Types WHERE ID = 1")) {
            r.next();
            byte[] photo = r.getBytes(1);
            assertTrue(photo == null || (photo[0] & 0xFF) == 0xFF && (photo[1] & 0xFF) == 0xD8);
        }
    }
}
