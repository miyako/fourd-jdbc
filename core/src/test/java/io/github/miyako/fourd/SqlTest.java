/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

class SqlTest {
    private static void becomes(String expected, String jdbc) throws SQLException {
        assertEquals(expected, Sql.of(jdbc, true).text);
    }

    private static void fails(String state, String jdbc) {
        assertEquals(state, assertThrows(SQLException.class, () -> Sql.of(jdbc, true), jdbc).getSQLState());
    }

    @Test
    void quotes() throws SQLException {
        becomes("SELECT [a b], [c\"d] FROM [t]", "SELECT \"a b\", \"c\"\"d\" FROM [t]");
        becomes("SELECT 'a \"b\" {d ?}' -- \"x\" {\n, [\"y\"] /* \"z\" */", "SELECT 'a \"b\" {d ?}' -- \"x\" {\n, [\"y\"] /* \"z\" */");
        becomes("SELECT 'it''s \"x\"', [y]", "SELECT 'it''s \"x\"', \"y\"");
        fails("42000", "SELECT \"a");
        fails("42000", "SELECT \"\"");
        fails("42000", "SELECT \"a]b\"");
        fails("42000", null);
    }

    @Test
    void escapes() throws SQLException {
        becomes("{d '2024-02-29'}", "{d '2024-02-29'}");
        becomes("CAST('08:30:00' AS INTERVAL)", "{t '08:30:00'}");
        becomes("{ts '2024-02-29 08:30:00'}", "{ts '2024-02-29 08:30:00'}");
        becomes("UPPER(CONCAT([a], LOWER('}')))", "{fn UCASE(CONCAT(\"a\", {fn LCASE('}')}))}");
        becomes("CAST(a AS INT)", "{fn CONVERT(a, SQL_INTEGER)}");
        becomes("CAST(a AS REAL)", "{fn CONVERT(a, DOUBLE)}");
        becomes("x LIKE 'a' ESCAPE '\\'", "x LIKE 'a' {escape '\\'}");
        becomes("{oj [a] LEFT OUTER JOIN b ON a.x = b.x}", "{oj \"a\" LEFT OUTER JOIN b ON a.x = b.x}");
        becomes("LIMIT 5", "{limit 5}");
        becomes("{fn method(1) AS INT}", "{fn method(1) AS INT}");
        fails("0A000", "{call x}");
        fails("42000", "{d '2024-02-29'");
        fails("42000", "{what 1}");
        assertEquals("{t 'x'} [a]", Sql.of("{t 'x'} \"a\"", false).text);
    }

    @Test
    void placeholders() throws SQLException {
        Sql sql = Sql.of("SELECT ?, '?', [?], \"?\" /* ? */ FROM t WHERE a = ? -- ?", true);
        assertEquals(2, sql.parameterCount());
        assertEquals("SELECT NULL, '?', [?], [?] /* ? */ FROM t WHERE a = ? -- ?",
                sql.with(new Object[] {Parameter.NULL, 1}));
    }

    @Test
    void oneStatement() throws SQLException {
        becomes("SELECT 1 ", "SELECT 1 ;");
        fails("0A000", "SELECT 1; SELECT 2");
        becomes("SELECT ';'", "SELECT ';'; -- done");
        assertEquals("SELECT", Sql.of(" /* a */ -- b\n select 1", true).verb());
        assertEquals("", Sql.of("  ", true).verb());
    }

    @Test
    void derivedTables() throws SQLException {
        becomes("SELECT a FROM t WHERE (x = ')')", "SELECT * FROM (SELECT a FROM t WHERE (x = ')')) AS q");
        becomes("SELECT a FROM t", "select * from ( SELECT a FROM t) \"q\"");
        becomes("SELECT * FROM (SELECT a FROM t) q WHERE a = 1", "SELECT * FROM (SELECT a FROM t) q WHERE a = 1");
    }

    private static void several(boolean expected, String... statements) throws SQLException {
        for (String sql : statements) {
            assertEquals(expected, Sql.of(sql, true).changesSeveralRows(), sql);
        }
    }

    @Test
    void statementsThatMayFailHalfway() throws SQLException {
        several(true, "UPDATE t SET a = 1", " /* a */ -- b\n delete from t", "insert into t (a) select a from u",
                "INSERT INTO t (a, b) (SELECT a, b FROM u)", "INSERT INTO t (a, b) VALUES (?, ?), (?, ?)",
                "INSERT INTO t VALUES (f(1, 2)) /* , */ , (3)");
        several(false, "SELECT a, b FROM t", "INSERT INTO t (a, b) VALUES (?, f(1, 2))", "CREATE TABLE t (a INT, b INT)",
                "INSERT INTO \"select\" (a, [select, b]) VALUES ('select', '), (') -- select, a",
                "INSERT INTO t (selected) VALUES (1);", "START TRANSACTION", "");
    }
}
