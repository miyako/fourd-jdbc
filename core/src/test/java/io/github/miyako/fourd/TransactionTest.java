/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransactionRollbackException;
import java.sql.Statement;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class TransactionTest extends RecordedTest {
    private void prepare() throws SQLException {
        table("t_accounts", "id INT PRIMARY KEY, amount INT");
        /* 4D 21 leaves a table unreadable whose first record ever is rolled back. */
        run("INSERT INTO t_accounts (id, amount) VALUES (1, 100)");
    }

    private String ids() throws SQLException {
        return query("SELECT id FROM t_accounts ORDER BY id");
    }

    @Test
    void commitAndRollback() throws Exception {
        prepare();
        db.setAutoCommit(false);
        run("INSERT INTO t_accounts (id, amount) VALUES (2, 1)");
        try (Connection other = open("")) {
            assertEquals("1", query(other, "SELECT id FROM t_accounts ORDER BY id"));
            db.commit();
            assertEquals("1;2", query(other, "SELECT id FROM t_accounts ORDER BY id"));
        }
        run("INSERT INTO t_accounts (id, amount) VALUES (3, 1)");
        db.rollback();
        assertEquals("1;2", ids());
        db.rollback();
        run("INSERT INTO t_accounts (id, amount) VALUES (4, 1)");
        db.setAutoCommit(true); /* commits */
        assertThrows(SQLException.class, db::commit);
        assertThrows(SQLException.class, db::rollback);
        assertEquals("1;2;4", ids());
        run("DROP TABLE t_accounts");
    }

    /** 4D ends the transaction on an error and would commit whatever follows. */
    @Test
    void nothingRunsAfterAFailure() throws Exception {
        prepare();
        db.setAutoCommit(false);
        run("INSERT INTO t_accounts (id, amount) VALUES (2, 1)");
        assertThrows(SQLException.class, () -> run("INSERT INTO t_accounts (id, amount) VALUES (1, 1)"));
        assertEquals("25P02", assertThrows(SQLException.class,
                () -> run("INSERT INTO t_accounts (id, amount) VALUES (3, 1)")).getSQLState());
        assertThrows(SQLTransactionRollbackException.class, db::commit);
        assertEquals("1", ids());
        assertThrows(SQLException.class, () -> run("SELECT nothing FROM t_accounts"));
        db.rollback();
        run("INSERT INTO t_accounts (id, amount) VALUES (4, 1)");
        db.commit();
        db.setAutoCommit(true);
        assertEquals("1;4", ids());
        run("DROP TABLE t_accounts");
    }

    @Test
    void transactionsByHand() throws Exception {
        prepare();
        run("START TRANSACTION", "INSERT INTO t_accounts (id, amount) VALUES (2, 1)", "ROLLBACK TRANSACTION");
        run("START TRANSACTION", "INSERT INTO t_accounts (id, amount) VALUES (3, 1)", "COMMIT TRANSACTION");
        run("START TRANSACTION", "INSERT INTO t_accounts (id, amount) VALUES (5, 1)", "START TRANSACTION");
        assertThrows(SQLException.class, () -> run("SELECT nothing FROM t_accounts"));
        assertEquals("25P02", assertThrows(SQLException.class, this::ids).getSQLState());
        run("ROLLBACK TRANSACTION", "ROLLBACK TRANSACTION");
        assertEquals("1;3", ids());
        run("DROP TABLE t_accounts");
    }

    private static final String DUPLICATE = "INSERT INTO t_accounts (id, amount) VALUES (1, 1)";
    /** 4D ends the transaction after the first of these, but not after the second. */
    private static final String[] FAILURES = {DUPLICATE, "SELEC"};

    private static String insert(int id) {
        return "INSERT INTO t_accounts (id, amount) VALUES (" + id + ", 1)";
    }

    private void refused(String state, String sql) {
        assertEquals(state, assertThrows(SQLException.class, () -> run(sql), sql).getSQLState(), sql);
    }

    /** In auto-commit mode, where the program has only SQL to end them. */
    @Test
    void failuresInTransactionsByHand() throws Exception {
        prepare();
        for (String failure : FAILURES) {
            run("/* by hand */ start transaction", insert(2));
            assertThrows(SQLException.class, () -> run(failure));
            refused("25P02", insert(3));
            run("ROLLBACK");
            assertEquals("1", ids());

            run("START TRANSACTION", insert(2));
            assertThrows(SQLException.class, () -> run(failure));
            refused("25P02", insert(3));
            refused("40000", "COMMIT TRANSACTION");
            assertEquals("1", ids());
        }
        run("DROP TABLE t_accounts");
    }

    /** The program still believes in the outer transaction when it has rolled back the inner one. */
    @Test
    void failuresInNestedTransactions() throws Exception {
        prepare();
        for (String failure : FAILURES) {
            for (String end : new String[] {"ROLLBACK TRANSACTION", "COMMIT TRANSACTION"}) {
                run("START TRANSACTION", insert(2), "START TRANSACTION", insert(3));
                assertThrows(SQLException.class, () -> run(failure));
                refused("25P02", insert(4));
                if (end.startsWith("COMMIT")) {
                    refused("40000", end);
                } else {
                    run(end);
                }
                refused("25P02", insert(5));
                refused("25P02", "START TRANSACTION");
                if (end.startsWith("COMMIT")) {
                    refused("40000", end);
                } else {
                    run(end);
                }
                assertEquals("1", ids());
            }
        }
        /* The same within the transaction that the driver has started. */
        db.setAutoCommit(false);
        run(insert(2), "START TRANSACTION", insert(3));
        refused("23000", DUPLICATE);
        run("ROLLBACK TRANSACTION");
        refused("25P02", insert(4));
        assertThrows(SQLTransactionRollbackException.class, db::commit);
        run(insert(6), "START TRANSACTION", insert(7));
        refused("23000", DUPLICATE);
        db.rollback(); /* both */
        run("START TRANSACTION", insert(8), "COMMIT TRANSACTION");
        db.setAutoCommit(true);
        assertEquals("1;8", ids());
        run("DROP TABLE t_accounts");
    }

    /** The only work so far was done, and committed, in the inner one. */
    @Test
    void workOfTheInnerTransaction() throws Exception {
        prepare();
        run("START TRANSACTION", "START TRANSACTION", insert(2), "COMMIT TRANSACTION");
        refused("23000", DUPLICATE);
        refused("25P02", insert(3));
        refused("40000", "COMMIT TRANSACTION");
        assertEquals("1", ids());
        run("START TRANSACTION", "START TRANSACTION", insert(2), "COMMIT TRANSACTION", "COMMIT TRANSACTION");
        assertEquals("1;2", ids());
        run("DROP TABLE t_accounts");
    }

    private String values() throws SQLException {
        return query("SELECT v FROM t_all ORDER BY id");
    }

    /** Outside of a transaction 4D keeps the rows it has changed before the error. */
    @Test
    void allRowsOrNone() throws Exception {
        table("t_all", "id INT PRIMARY KEY, n INT, v INT");
        int[] n = {1, 2, 0, 5};
        for (int i = 0; i < n.length; i++) {
            run("INSERT INTO t_all (id, n, v) VALUES (" + (i + 1) + ", " + n[i] + ", 7)");
        }
        refused("22012", "UPDATE t_all SET v = 100 / n");
        assertEquals("7;7;7;7", values());
        try (PreparedStatement p = db.prepareStatement("/* all */ update t_all SET v = ? / n WHERE id < ?")) {
            p.setInt(1, 100);
            p.setInt(2, 9);
            assertEquals(1113, assertThrows(SQLException.class, p::executeUpdate).getErrorCode());
            assertEquals("7;7;7;7", values());
            p.setInt(2, 3);
            assertEquals(2, p.executeUpdate());
            assertEquals("100;50;7;7", values());
        }

        table("t_copy", "id INT PRIMARY KEY");
        assertThrows(SQLException.class, () -> run("INSERT INTO t_copy (id) SELECT v FROM t_all"));
        assertEquals("", query("SELECT id FROM t_copy"));
        run("INSERT INTO t_copy (id) VALUES (3)");
        assertThrows(SQLException.class, () -> run("INSERT INTO t_copy (id) SELECT id FROM t_all"));
        assertThrows(SQLException.class, () -> run("INSERT INTO t_copy (id) VALUES (1), (2), (3), (4)"));
        assertEquals("3", query("SELECT id FROM t_copy ORDER BY id"));
        assertThrows(SQLException.class, () -> run("DELETE FROM t_all WHERE 100 / n > 1"));
        assertEquals("100;50;7;7", values());

        /* Done means stored, for everybody. */
        try (Connection other = open(""); Statement s = db.createStatement()) {
            assertEquals(3, s.executeUpdate("INSERT INTO t_copy (id) SELECT id FROM t_all WHERE id <> 3"));
            assertEquals("1;2;3;4", query(other, "SELECT id FROM t_copy ORDER BY id"));
            assertEquals(2, s.executeUpdate("DELETE FROM t_copy WHERE id > 2"));
            assertEquals("1;2", query(other, "SELECT id FROM t_copy ORDER BY id"));
        }
        assertTrue(db.getAutoCommit());
        run("DROP TABLE t_copy", "DROP TABLE t_all");
    }

    /** With auto-commit each statement of a batch is on its own. */
    @Test
    void batchesWithAutoCommit() throws Exception {
        table("t_all", "id INT PRIMARY KEY, n INT, v INT");
        run("INSERT INTO t_all (id, n, v) VALUES (1, 1, 7)", "INSERT INTO t_all (id, n, v) VALUES (2, 0, 7)");
        try (PreparedStatement p = db.prepareStatement("UPDATE t_all SET v = ? / (n + ?)")) {
            for (int[] row : new int[][] {{100, 1}, {200, 0}, {300, 1}}) {
                p.setInt(1, row[0]);
                p.setInt(2, row[1]);
                p.addBatch();
            }
            BatchUpdateException e = assertThrows(BatchUpdateException.class, p::executeBatch);
            assertEquals("[2]", Arrays.toString(e.getUpdateCounts()));
            assertEquals(1113, e.getErrorCode());
        }
        assertEquals("50;100", values());
        run("DROP TABLE t_all");
    }

    @Test
    void closingRollsBack() throws Exception {
        prepare();
        try (Connection other = open("")) {
            other.setAutoCommit(false);
            run(other, "INSERT INTO t_accounts (id, amount) VALUES (2, 1)");
        }
        assertEquals("1", ids());
        run("DROP TABLE t_accounts");
    }

    @Test
    void resultsOutliveTheirTransaction() throws Exception {
        prepare();
        run("INSERT INTO t_accounts (id, amount) VALUES (2, 1), (3, 1), (4, 1)");
        db.setAutoCommit(false);
        for (boolean commit : new boolean[] {true, false}) {
            try (Statement s = db.createStatement()) {
                s.setFetchSize(1);
                ResultSet r = s.executeQuery("SELECT id FROM t_accounts ORDER BY id");
                assertTrue(r.next());
                run("UPDATE t_accounts SET amount = 7 WHERE id = 1");
                if (commit) {
                    db.commit();
                } else {
                    db.rollback();
                }
                assertEquals("2;3;4", all(r));
            }
        }
        db.commit();
        db.setAutoCommit(true);
        run("DROP TABLE t_accounts");
    }

    @Test
    void whatThereIsNot() throws Exception {
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, db.getTransactionIsolation());
        db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertThrows(SQLFeatureNotSupportedException.class,
                () -> db.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE));
        assertThrows(SQLFeatureNotSupportedException.class, db::setSavepoint);
        assertFalse(db.getMetaData().supportsSavepoints());
        assertThrows(SQLFeatureNotSupportedException.class, () -> db.prepareCall("{call x}"));
        assertThrows(SQLFeatureNotSupportedException.class,
                () -> db.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY));
        assertThrows(SQLFeatureNotSupportedException.class,
                () -> db.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE));
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT ID FROM Types")) {
            assertThrows(SQLFeatureNotSupportedException.class, () -> r.updateInt(1, 1));
            assertThrows(SQLException.class, r::previous);
        }
    }
}
