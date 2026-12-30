/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Time limits, lost connections and the end of things, against a server that does as it is told. */
@Timeout(60)
class ConnectionTest {
    private FakeServer server;
    private Connection db;

    @BeforeEach
    void connect() throws Exception {
        server = new FakeServer();
        db = DriverManager.getConnection(server.url());
    }

    @AfterEach
    void disconnect() throws Exception {
        db.close();
        server.close();
    }

    private static void later(int milliseconds, Statement cancel) {
        CompletableFuture.delayedExecutor(milliseconds, TimeUnit.MILLISECONDS).execute(() -> {
            try {
                cancel.cancel();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void queryTimeout() throws Exception {
        try (Statement s = db.createStatement()) {
            s.setQueryTimeout(1);
            assertTrue(s.executeQuery("SELECT SLEEP 100").next());
            long start = System.nanoTime();
            SQLException e = assertThrows(SQLTimeoutException.class, () -> s.executeQuery("SELECT HANG"));
            assertEquals("HYT00", e.getSQLState());
            long seconds = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(seconds >= 900 && seconds < 10_000, seconds + " ms");
        }
        assertTrue(db.isClosed());
        assertFalse(db.isValid(1));
    }

    @Test
    void cancel() throws Exception {
        try (Statement s = db.createStatement(); Statement other = db.createStatement()) {
            s.cancel(); /* nothing to cancel */
            assertTrue(s.executeQuery("SELECT ROWS 1").next());
            later(300, other); /* not the one that is running */
            assertTrue(s.executeQuery("SELECT SLEEP 800").next());
            later(300, s);
            SQLException e = assertThrows(SQLException.class, () -> s.executeQuery("SELECT HANG"));
            assertEquals("57014", e.getSQLState());
            assertTrue(db.isClosed());
        }
    }

    @Test
    void networkTimeout() throws Exception {
        assertEquals(0, db.getNetworkTimeout());
        db.setNetworkTimeout(Runnable::run, 500);
        assertEquals(500, db.getNetworkTimeout());
        SQLException e = assertThrows(SQLTimeoutException.class, () -> db.createStatement().executeQuery("SELECT HANG"));
        assertEquals("HYT00", e.getSQLState());
        assertTrue(db.isClosed());
        try (Connection other = DriverManager.getConnection(server.url() + "&readTimeout=1")) {
            assertThrows(SQLTimeoutException.class, () -> other.createStatement().executeQuery("SELECT HANG"));
        }
    }

    @Test
    void abortWakesAWaitingThread() throws Exception {
        CompletableFuture<SQLException> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                db.createStatement().executeQuery("SELECT HANG");
                return null;
            } catch (SQLException e) {
                return e;
            }
        });
        Thread.sleep(500);
        db.abort(Runnable::run);
        assertTrue(db.isClosed());
        SQLException e = waiting.get(10, TimeUnit.SECONDS);
        assertNotNull(e);
        assertEquals("08003", e.getSQLState());
        db.abort(Runnable::run);
    }

    @Test
    void theServerHangsUp() throws Exception {
        try (Statement s = db.createStatement()) {
            SQLException e = assertThrows(SQLNonTransientConnectionException.class, () -> s.executeQuery("SELECT DROP"));
            assertEquals("08S01", e.getSQLState());
            assertTrue(db.isClosed());
            assertThrows(SQLNonTransientConnectionException.class, () -> db.createStatement());
        }
        try (Connection other = DriverManager.getConnection(server.url())) {
            assertTrue(other.isValid(5));
            server.close();
            Thread.sleep(200);
            assertFalse(other.isValid(5));
        }
    }

    @Test
    void garbage() throws Exception {
        SQLException e = assertThrows(SQLException.class, () -> db.createStatement().executeQuery("SELECT GARBAGE"));
        assertTrue(e.getSQLState().startsWith("08"), e.toString());
        assertTrue(db.isClosed());
    }

    @Test
    void nobodyThere() throws Exception {
        server.close();
        SQLException e = assertThrows(SQLException.class, () -> DriverManager.getConnection(server.url()));
        assertTrue(e.getSQLState().equals("08001") || e.getSQLState().equals("HYT01"), e.toString());
    }

    /** select() could not cope with a descriptor beyond 1023. */
    @Test
    void manyOpenFiles() throws Exception {
        java.util.List<java.io.InputStream> files = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 1100; i++) {
                files.add(new java.io.FileInputStream(System.getProperty("driver.jar")));
            }
            try (Connection c = DriverManager.getConnection(server.url());
                    ResultSet r = c.createStatement().executeQuery("SELECT ROWS 3")) {
                assertTrue(r.next());
            }
        } finally {
            for (java.io.InputStream file : files) {
                file.close();
            }
        }
    }

    @Test
    void aServerThatNeverAnswersTheLogin() throws Exception {
        try (java.net.ServerSocket silent = new java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            long start = System.nanoTime();
            SQLException e = assertThrows(SQLException.class, () -> DriverManager.getConnection(
                    "jdbc:fourd://127.0.0.1:" + silent.getLocalPort() + "/?connectTimeout=1"));
            assertEquals("HYT01", e.getSQLState(), e.toString());
            assertTrue(System.nanoTime() - start < 15_000_000_000L);
        }
    }

    @Test
    void closedObjects() throws Exception {
        PreparedStatement p = db.prepareStatement("SELECT ROWS 500");
        p.setFetchSize(10);
        ResultSet r = p.executeQuery();
        assertTrue(r.next());
        assertEquals(1, server.openResults.get());
        p.close();
        p.close();
        assertTrue(r.isClosed());
        assertEquals("HY010", assertThrows(SQLException.class, r::next).getSQLState());
        assertThrows(SQLException.class, () -> r.getInt(1));
        assertThrows(SQLException.class, p::executeQuery);
        assertThrows(SQLException.class, () -> p.setInt(1, 1));
        assertEquals(0, server.openResults.get());

        Statement s = db.createStatement();
        ResultSet open = s.executeQuery("SELECT ROWS 500");
        db.close();
        db.close();
        assertTrue(s.isClosed());
        assertTrue(open.isClosed());
        assertThrows(SQLException.class, open::next);
        open.close();
        s.close();
        assertFalse(db.isValid(1));
        assertThrows(SQLException.class, () -> db.getMetaData());
        assertThrows(SQLException.class, () -> db.prepareStatement("SELECT ROWS 1"));
    }

    @Test
    void largePages() throws Exception {
        try (Statement s = db.createStatement()) {
            for (int size : new int[] {1, 7, 100, 5000}) {
                s.setFetchSize(size);
                ResultSet r = s.executeQuery("SELECT ROWS 1000");
                int n = 0;
                while (r.next()) {
                    assertEquals(n, r.getInt(1));
                    assertEquals("row " + n++, r.getString(2));
                }
                assertEquals(1000, n);
            }
        }
        assertEquals(0, server.openResults.get());
    }

    /** 4D's empty date, 0-0-0. SQL cannot write one, so this conversation is made up. */
    @Test
    void emptyDatesAreNull() throws Exception {
        String login = "C 001 LOGIN\\r\\nUSER-NAME-BASE64:\\r\\nUSER-PASSWORD-BASE64:\\r\\nPREFERRED-IMAGE-TYPES:\\r\\n"
                + "REPLY-WITH-BASE64-TEXT:Y\\r\\nPROTOCOL-VERSION:13.0\\r\\n\\r\\n";
        String query = java.util.Base64.getEncoder().encodeToString("SELECT d FROM t".getBytes());
        String label = java.util.Base64.getEncoder().encodeToString("[d] ".getBytes());
        try (TestServer script = TestServer.script(login, "S 001 OK\\r\\nSession-ID:1\\r\\n\\r\\n",
                "C 002 EXECUTE-STATEMENT\\r\\nSTATEMENT-BASE64:" + query
                + "\\r\\nOutput-Mode:release\\r\\nFIRST-PAGE-SIZE:100\\r\\n\\r\\n",
                "S 002 OK\\r\\nStatement-ID:1\\r\\nCommand-Count:1\\r\\nResult-Type:Result-Set \\r\\nColumn-Count:1 \\r\\n"
                + "Row-Count:1 \\r\\nColumn-Types:VK_TIME \\r\\nColumn-Aliases-Base64:" + label
                + "\\r\\nColumn-Updateability: N\\r\\nRow-Count-Sent:1\\r\\n\\r\\n1\\000\\000\\000\\000\\000\\000\\000\\000",
                "C 003 CLOSE-STATEMENT\\r\\nSTATEMENT-ID:1\\r\\n\\r\\n", "S 003 OK\\r\\n\\r\\n",
                "C 004 LOGOUT\\r\\n\\r\\n", "S 004 OK\\r\\n\\r\\n");
                Connection c = DriverManager.getConnection(script.url());
                ResultSet r = c.createStatement().executeQuery("SELECT d FROM t")) {
            assertTrue(r.next());
            assertNull(r.getDate(1));
            assertTrue(r.wasNull());
            assertNull(r.getObject(1));
        }
    }

    @Test
    void smallThings() throws Exception {
        assertNull(db.getCatalog());
        assertNull(db.getSchema());
        assertNull(db.getWarnings());
        db.setClientInfo("ApplicationName", "test");
        assertNotNull(db.getWarnings());
        db.clearWarnings();
        assertNull(db.getWarnings());
        db.setReadOnly(true);
        assertTrue(db.isReadOnly());
        assertInstanceOf(Connection.class, db.unwrap(Connection.class));
        assertThrows(SQLException.class, () -> db.unwrap(String.class));
        assertEquals("SELECT [a b] FROM t", db.nativeSQL("SELECT \"a b\" FROM t"));
        assertFalse(db.toString().contains("password"));
        try (Statement s = db.createStatement()) {
            s.addBatch("X 1");
            s.addBatch("SELECT ROWS 1");
            assertThrows(BatchUpdateException.class, s::executeBatch);
            assertEquals("'it''s'", s.enquoteLiteral("it's"));
        }
    }

    /** The server saw these statements; the list starts anew. */
    private void saw(String... statements) {
        assertEquals(Arrays.asList(statements), new ArrayList<>(server.log));
        server.log.clear();
    }

    private static final String START = "START TRANSACTION";
    private static final String COMMIT = "COMMIT TRANSACTION";
    private static final String ROLLBACK = "ROLLBACK TRANSACTION";

    /** With auto-commit, statements that may fail halfway get a transaction of their own. */
    @Test
    void ownTransactions() throws Exception {
        server.log = new ConcurrentLinkedQueue<>();
        try (Statement s = db.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE t"));
            saw(START, "UPDATE t", COMMIT);
            s.executeUpdate("INSERT INTO t (a) VALUES (1)");
            s.executeQuery("SELECT ROWS 1").close();
            saw("INSERT INTO t (a) VALUES (1)", "SELECT ROWS 1");
            s.addBatch("DELETE FROM t");
            s.addBatch("UPDATE FAIL 1113");
            s.addBatch("DELETE FROM u");
            assertEquals(1, assertThrows(BatchUpdateException.class, s::executeBatch).getUpdateCounts().length);
            saw(START, "DELETE FROM t", COMMIT, START, "UPDATE FAIL 1113", ROLLBACK);

            /* Whatever fails, the first error is reported, and nothing stays open. */
            server.failing = COMMIT;
            assertEquals(1, assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE t")).getErrorCode());
            saw(START, "UPDATE t", COMMIT, ROLLBACK);
            server.failing = START;
            assertEquals(1, assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE t")).getErrorCode());
            saw(START);
            server.failing = null;

            /* None within another one. */
            s.execute(START);
            s.executeUpdate("UPDATE t");
            s.execute(COMMIT);
            saw(START, "UPDATE t", COMMIT);
            db.setAutoCommit(false);
            s.executeUpdate("UPDATE t");
            s.executeUpdate("UPDATE t");
            db.commit();
            saw(START, "UPDATE t", "UPDATE t", COMMIT);
        }
    }

    /** The transaction may still be open, and would swallow whatever follows. Only the end of the connection helps. */
    @Test
    void refusedRollback() throws Exception {
        server.log = new ConcurrentLinkedQueue<>();
        server.failing = ROLLBACK;
        for (String mode : new String[] {"own", "by hand", "nested", "auto-commit off", "rollback()"}) {
            try (Connection c = DriverManager.getConnection(server.url()); Statement s = c.createStatement()) {
                int expected = 1113;
                if (mode.equals("by hand") || mode.equals("nested")) {
                    s.execute(START);
                    if (mode.equals("nested")) {
                        s.execute(START);
                    }
                } else if (!mode.equals("own")) {
                    c.setAutoCommit(false);
                }
                SQLException e;
                if (mode.equals("rollback()")) {
                    s.executeUpdate("UPDATE t");
                    e = assertThrows(SQLException.class, c::rollback, mode);
                    expected = 1;
                } else {
                    e = assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE FAIL 1113"), mode);
                }
                assertEquals(expected, e.getErrorCode(), mode);
                assertEquals(1, e.getSuppressed().length, mode);
                assertTrue(c.isClosed(), mode);
                server.log.clear();
                assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO t (a) VALUES (1)"), mode);
                assertThrows(SQLNonTransientConnectionException.class, c::createStatement, mode);
                saw();
            }
        }
    }

    /** The connection is gone, and the transaction with it. */
    @Test
    void interruptedOwnTransactions() throws Exception {
        server.log = new ConcurrentLinkedQueue<>();
        try (Statement s = db.createStatement()) {
            s.setQueryTimeout(1);
            assertThrows(SQLTimeoutException.class, () -> s.executeUpdate("UPDATE HANG"));
        }
        assertTrue(db.isClosed());
        saw(START, "UPDATE HANG");
        try (Connection other = DriverManager.getConnection(server.url()); Statement s = other.createStatement()) {
            later(300, s);
            assertEquals("57014", assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE HANG")).getSQLState());
            assertTrue(other.isClosed());
        }
        saw(START, "UPDATE HANG");
        try (Connection other = DriverManager.getConnection(server.url()); Statement s = other.createStatement()) {
            assertEquals("08S01", assertThrows(SQLException.class, () -> s.executeUpdate("UPDATE DROP")).getSQLState());
            assertTrue(other.isClosed());
        }
        saw(START, "UPDATE DROP");
    }
}
