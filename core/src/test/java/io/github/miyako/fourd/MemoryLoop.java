/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Started by {@link StressTest}. Prints the size of the process after each round of queries. */
final class MemoryLoop {
    static final int ROUNDS = 5;

    private MemoryLoop() {
    }

    public static void main(String[] arguments) throws Exception {
        try (FakeServer server = new FakeServer(); Connection c = DriverManager.getConnection(server.url())) {
            for (int round = 0; round < ROUNDS; round++) {
                for (int i = 0; i < 2000; i++) {
                    query(c, i);
                    if (i % 10 == 0) {
                        DriverManager.getConnection(server.url()).close();
                    }
                }
                System.gc();
                System.out.println("KB " + kilobytes());
            }
        }
    }

    private static void query(Connection c, int i) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT ROWS 200 ? ?")) {
            p.setString(1, "text " + i);
            p.setBytes(2, new byte[5000]);
            p.setFetchSize(150);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    r.getString(2);
                }
            }
        }
        try (Statement s = c.createStatement()) {
            s.executeQuery("SELECT FAIL 1301");
            throw new AssertionError("no error");
        } catch (SQLException e) {
            if (e.getErrorCode() != 1301) {
                throw e;
            }
        }
    }

    /** Resident memory, or 0 on Windows, where only the queries themselves are tested. */
    private static long kilobytes() throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            return 0;
        }
        if (Files.exists(Paths.get("/proc/self/status"))) {
            return Files.readAllLines(Paths.get("/proc/self/status")).stream().filter(l -> l.startsWith("VmRSS"))
                    .mapToLong(l -> Long.parseLong(l.replaceAll("\\D", ""))).findFirst().orElseThrow();
        }
        Process ps = new ProcessBuilder("ps", "-o", "rss=", "-p", String.valueOf(ProcessHandle.current().pid())).start();
        return Long.parseLong(new String(ps.getInputStream().readAllBytes()).trim());
    }
}
