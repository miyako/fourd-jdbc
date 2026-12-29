/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.ResultSet;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransientException;
import org.junit.jupiter.api.Test;

class ErrorTest extends RecordedTest {
    private void fails(Class<? extends SQLException> type, String state, int code, String sql) throws SQLException {
        SQLException e = assertThrows(type, () -> run(sql), sql);
        assertEquals(state + " " + code, e.getSQLState() + " " + e.getErrorCode(), sql);
        assertTrue(e.getMessage().contains(String.valueOf(code)), e.getMessage());
    }

    @Test
    void classes() throws Exception {
        table("t_errors", "id INT PRIMARY KEY, n INT NOT NULL, t VARCHAR(5)");
        run("INSERT INTO t_errors (id, n) VALUES (1, 1)");
        fails(SQLSyntaxErrorException.class, "42000", 1301, "SELEC id FROM t_errors");
        fails(SQLSyntaxErrorException.class, "42S02", 1101, "SELECT id FROM t_missing");
        fails(SQLSyntaxErrorException.class, "42S22", 1102, "SELECT missing FROM t_errors");
        fails(SQLSyntaxErrorException.class, "42S01", 1136, "CREATE TABLE t_errors (id INT)");
        fails(SQLSyntaxErrorException.class, "42804", 1108, "SELECT id FROM t_errors WHERE id = 'x'");
        fails(SQLIntegrityConstraintViolationException.class, "23000", 1248, "INSERT INTO t_errors (id, n) VALUES (1, 1)");
        fails(SQLIntegrityConstraintViolationException.class, "23000", 1248, "INSERT INTO t_errors (id) VALUES (2)");
        fails(SQLDataException.class, "22007", 1503, "SELECT id FROM t_errors WHERE CAST('x' AS TIMESTAMP) IS NULL");
        run("DROP TABLE t_errors");
    }

    /** The server finds these while it sends rows. The connection and the transaction go on. */
    @Test
    void inTheRows() throws Exception {
        table("t_errors", "id INT PRIMARY KEY, n INT");
        run("INSERT INTO t_errors (id, n) VALUES (1, 1)");
        run("INSERT INTO t_errors (id, n) VALUES (2, 0)");
        db.setAutoCommit(false);
        run("INSERT INTO t_errors (id, n) VALUES (3, 1)");
        SQLException e = assertThrows(SQLException.class, () -> {
            try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT 10 / n FROM t_errors")) {
                while (r.next()) {
                    r.getInt(1);
                }
            }
        });
        assertEquals("22012 1113", e.getSQLState() + " " + e.getErrorCode(), e.toString());
        assertTrue(db.isValid(5));
        db.commit();
        db.setAutoCommit(true);
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM t_errors")) {
            assertTrue(r.next());
            assertEquals(3, r.getInt(1));
        }
        run("DROP TABLE t_errors");
    }

    @Test
    void lockedRecords() throws Exception {
        table("t_errors", "id INT PRIMARY KEY, n INT");
        run("INSERT INTO t_errors (id, n) VALUES (1, 1)");
        try (Connection other = open("")) {
            other.setAutoCommit(false);
            run(other, "UPDATE t_errors SET n = 2 WHERE id = 1");
            fails(SQLTransientException.class, "55006", 1221, "UPDATE t_errors SET n = 3 WHERE id = 1");
            other.rollback();
        }
        run("UPDATE t_errors SET n = 3 WHERE id = 1");
        run("DROP TABLE t_errors");
    }

    @Test
    void wrongPassword() {
        SQLException e = assertThrows(SQLInvalidAuthorizationSpecException.class,
                () -> DriverManager.getConnection(server.url(), "Nobody", "s3cret-word"));
        assertEquals("28000", e.getSQLState());
        assertTrue(!e.toString().contains("s3cret-word"));
    }
}
