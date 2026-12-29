/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.BatchUpdateException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLSyntaxErrorException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

class StatementTest extends RecordedTest {
    private void numbers(int count) throws SQLException {
        table("t_numbers", "n INT PRIMARY KEY, t VARCHAR(20)");
        try (PreparedStatement p = db.prepareStatement("INSERT INTO t_numbers (n, t) VALUES (?, ?)")) {
            for (int i = 1; i <= count; i++) {
                p.setInt(1, i);
                p.setString(2, "row " + i);
                p.addBatch();
            }
            assertEquals(count, p.executeBatch().length);
        }
    }

    @Test
    void resultsOverSeveralPages() throws Exception {
        numbers(10);
        try (Statement s = db.createStatement()) {
            s.setFetchSize(3);
            ResultSet r = s.executeQuery("SELECT n, t FROM t_numbers ORDER BY n");
            assertTrue(r.isBeforeFirst());
            for (int i = 1; i <= 10; i++) {
                assertTrue(r.next());
                assertEquals(i, r.getInt(1));
                assertEquals("row " + i, r.getString("T"));
                assertEquals(i, r.getRow());
                assertEquals(i == 1, r.isFirst());
                assertEquals(i == 10, r.isLast());
            }
            assertFalse(r.next());
            assertTrue(r.isAfterLast());
            assertFalse(r.next());
            assertThrows(SQLException.class, () -> r.getInt(1));

            s.setMaxRows(5);
            assertEquals("1;2;3;4;5", all(s.executeQuery("SELECT n FROM t_numbers ORDER BY n")));
            s.setMaxRows(2);
            assertEquals("1;2", all(s.executeQuery("SELECT n FROM t_numbers ORDER BY n")));
            s.setMaxRows(0);
            /* A result that is left half read. */
            assertTrue(s.executeQuery("SELECT n FROM t_numbers").next());
            assertEquals("10", all(s.executeQuery("SELECT COUNT(*) FROM t_numbers")));
        }
        run("DROP TABLE t_numbers");
    }

    @Test
    void severalOpenResults() throws Exception {
        numbers(7);
        try (Statement a = db.createStatement(); Statement b = db.createStatement()) {
            a.setFetchSize(2);
            b.setFetchSize(3);
            ResultSet up = a.executeQuery("SELECT n FROM t_numbers ORDER BY n");
            ResultSet down = b.executeQuery("SELECT n FROM t_numbers ORDER BY n DESC");
            for (int i = 1; i <= 7; i++) {
                assertTrue(up.next());
                assertTrue(down.next());
                assertEquals(8, up.getInt(1) + down.getInt(1));
            }
            assertFalse(up.next());
            assertFalse(down.next());
        }
        run("DROP TABLE t_numbers");
    }

    @Test
    void whatAStatementReturns() throws Exception {
        numbers(3);
        try (Statement s = db.createStatement()) {
            assertTrue(s.execute("SELECT n FROM t_numbers"));
            ResultSet first = s.getResultSet();
            assertNotNull(first);
            assertSame(s, first.getStatement());
            assertEquals(-1, s.getUpdateCount());
            assertFalse(s.getMoreResults());
            assertTrue(first.isClosed());
            assertFalse(s.execute("UPDATE t_numbers SET t = 'x' WHERE n > 1"));
            assertEquals(2, s.getUpdateCount());
            assertNull(s.getResultSet());
            assertFalse(s.getMoreResults());
            assertEquals(-1, s.getUpdateCount());
            assertEquals(0, s.executeUpdate("DELETE FROM t_numbers WHERE n = 99"));
            assertEquals(1, s.executeLargeUpdate("DELETE FROM t_numbers WHERE n = 3"));
            assertThrows(SQLSyntaxErrorException.class, () -> s.executeUpdate("SELECT n FROM t_numbers"));
            assertThrows(SQLSyntaxErrorException.class, () -> s.executeQuery("DELETE FROM t_numbers WHERE n = 99"));
            assertThrows(SQLFeatureNotSupportedException.class,
                    () -> s.executeUpdate("DELETE FROM t_numbers", Statement.RETURN_GENERATED_KEYS));
            assertThrows(SQLFeatureNotSupportedException.class, s::getGeneratedKeys);
            assertThrows(SQLFeatureNotSupportedException.class,
                    () -> s.execute("SELECT n FROM t_numbers; DELETE FROM t_numbers"));
            assertEquals("1;2", all(s.executeQuery("SELECT n FROM t_numbers ORDER BY n;")));

            s.closeOnCompletion();
            ResultSet last = s.executeQuery("SELECT n FROM t_numbers");
            last.close();
            assertTrue(s.isClosed());
        }
        run("DROP TABLE t_numbers");
        try (Statement s = db.createStatement()) {
            assertEquals(0, s.executeUpdate("CREATE TABLE IF NOT EXISTS t_numbers (n INT)"));
            assertEquals(0, s.executeUpdate("DROP TABLE t_numbers"));
        }
    }

    @Test
    void batchesStopAtTheFirstError() throws Exception {
        numbers(1);
        try (Statement s = db.createStatement()) {
            s.addBatch("INSERT INTO t_numbers (n) VALUES (2)");
            s.addBatch("INSERT INTO t_numbers (n) VALUES (1)");
            s.addBatch("INSERT INTO t_numbers (n) VALUES (3)");
            BatchUpdateException e = assertThrows(BatchUpdateException.class, s::executeBatch);
            assertArrayEquals(new int[] {1}, e.getUpdateCounts());
            assertEquals(1248, e.getErrorCode());
            assertEquals(0, s.executeBatch().length);
        }
        assertEquals("1;2", query("SELECT n FROM t_numbers ORDER BY n"));
        run("DROP TABLE t_numbers");
    }

    @Test
    void preparedStatements() throws Exception {
        numbers(5);
        try (PreparedStatement p = db.prepareStatement(
                "SELECT n FROM t_numbers WHERE \"n\" > ? AND t <> '?' /* ? */ AND n < ? ORDER BY n LIMIT ? -- ?")) {
            assertEquals(3, p.getParameterMetaData().getParameterCount());
            assertNull(p.getMetaData());
            p.setInt(1, 1);
            p.setInt(2, 5);
            assertEquals("07002", assertThrows(SQLException.class, p::executeQuery).getSQLState());
            p.setInt(3, 2);
            assertEquals("2;3", all(p.executeQuery()));
            p.setInt(1, 3);
            assertEquals("4", all(p.executeQuery()));
            assertThrows(SQLException.class, () -> p.setInt(4, 1));
            assertThrows(SQLException.class, () -> p.setInt(0, 1));
            assertThrows(SQLException.class, () -> p.executeQuery("SELECT n FROM t_numbers"));
        }
        try (PreparedStatement p = db.prepareStatement("SELECT n, t AS \"The text\" FROM t_numbers -- all")) {
            assertEquals("The text", p.getMetaData().getColumnLabel(2));
            assertEquals(2, p.getMetaData().getColumnCount());
            ResultSet r = p.executeQuery();
            assertTrue(r.next());
            assertEquals("row 1", r.getString("the TEXT"));
            assertThrows(SQLException.class, () -> r.getString("other"));
            assertThrows(SQLException.class, () -> r.getString(3));
        }
        run("DROP TABLE t_numbers");
    }

    @Test
    void escapesAndQuotes() throws Exception {
        table("\"t order\"", "id INT PRIMARY KEY, \"order date\" TIMESTAMP, \"time\" INTERVAL, \"name\" VARCHAR(20)");
        run("INSERT INTO \"t order\" (id, \"order date\", \"time\", \"name\") VALUES "
                + "(1, {d '2024-02-29'}, {t '08:30:00'}, 'a_b'), (2, {ts '2024-03-01 00:00:00'}, {t '09:00:00'}, 'axb')");
        assertEquals("1", query("SELECT id FROM \"t order\" WHERE \"order date\" = {d '2024-02-29'}"));
        assertEquals("2", query("SELECT id FROM \"t order\" WHERE \"time\" > {t '08:45:00'}"));
        assertEquals("1", query("SELECT id FROM \"t order\" WHERE \"name\" LIKE 'a\\_b' {escape '\\'}"));
        assertEquals("A_B", query("SELECT {fn UCASE(\"name\")} FROM \"t order\" WHERE id = 1"));
        assertEquals("3", query("SELECT {fn CONVERT({fn LENGTH(\"name\")}, SQL_VARCHAR)} FROM \"t order\" WHERE id = 1"));
        assertEquals("1,1", query("SELECT a.id, b.id FROM {oj \"t order\" a LEFT OUTER JOIN \"t order\" b "
                + "ON b.id = a.id} WHERE a.id = 1"));
        assertEquals("1;2", query("SELECT * FROM (SELECT id FROM \"t order\" ORDER BY id) q"));
        run("DROP TABLE \"t order\"");
    }
}
