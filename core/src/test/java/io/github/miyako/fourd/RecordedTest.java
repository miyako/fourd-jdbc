/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;

/** A test with a conversation of its own, see {@link TestServer}. */
abstract class RecordedTest {
    TestServer server;
    Connection db;

    @BeforeEach
    void connect(TestInfo test) throws Exception {
        server = TestServer.of(getClass().getSimpleName() + "/" + test.getTestMethod().get().getName());
        db = open("");
    }

    @AfterEach
    void disconnect() throws Exception {
        if (db != null) {
            db.close();
        }
        if (server != null) {
            server.close();
        }
    }

    Connection open(String options) throws SQLException {
        return DriverManager.getConnection(server.url() + options, "Designer", "");
    }

    static void run(Connection connection, String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    void run(String... statements) throws SQLException {
        run(db, statements);
    }

    void table(String name, String columns) throws SQLException {
        run("DROP TABLE IF EXISTS " + name, "CREATE TABLE " + name + " (" + columns + ")");
    }

    /** All rows: columns separated by a comma, rows by a semicolon. */
    static String all(ResultSet result) throws SQLException {
        StringBuilder text = new StringBuilder();
        int columns = result.getMetaData().getColumnCount();
        while (result.next()) {
            text.append(text.length() > 0 ? ";" : "");
            for (int i = 1; i <= columns; i++) {
                text.append(i > 1 ? "," : "").append(result.getString(i));
            }
        }
        result.close();
        return text.toString();
    }

    static String query(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            return all(statement.executeQuery(sql));
        }
    }

    String query(String sql) throws SQLException {
        return query(db, sql);
    }
}
