/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransactionRollbackException;
import java.sql.Statement;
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
        run("ROLLBACK TRANSACTION");
        assertEquals("1;3", ids());
        run("DROP TABLE t_accounts");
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
