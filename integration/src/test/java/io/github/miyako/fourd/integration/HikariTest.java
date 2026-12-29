/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.miyako.fourd.FakeServer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(120)
class HikariTest {
    @Test
    void manyThreadsShareAPool() throws Exception {
        try (FakeServer server = new FakeServer()) {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(server.url());
            config.setUsername("Designer");
            config.setPassword("");
            config.setMaximumPoolSize(4);
            config.setAutoCommit(false);
            try (HikariDataSource pool = new HikariDataSource(config)) {
                ExecutorService threads = Executors.newFixedThreadPool(12);
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 300; i++) {
                    int rows = i;
                    results.add(threads.submit(() -> count(pool, rows)));
                }
                for (int i = 0; i < 300; i++) {
                    assertEquals(i, results.get(i).get());
                }
                threads.shutdown();
                assertTrue(server.connections.get() <= 6, server.connections + " connections");

                /* The pool replaces a connection that is lost. */
                try (Connection c = pool.getConnection()) {
                    assertThrows(SQLException.class, () -> c.createStatement().executeQuery("SELECT DROP"));
                }
                assertEquals(5, count(pool, 5));
            }
            assertEquals(0, server.openResults.get());
        }
    }

    private static int count(HikariDataSource pool, int rows) throws SQLException {
        try (Connection c = pool.getConnection();
                PreparedStatement p = c.prepareStatement("SELECT ROWS " + rows)) {
            int n = 0;
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    n++;
                }
            }
            c.commit();
            return n;
        }
    }
}
