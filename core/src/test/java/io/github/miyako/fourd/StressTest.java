/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Threads that take each other's objects away. Whatever happens has to be an SQLException. */
@Timeout(180)
class StressTest {
    private static final int THREADS = 8;
    private static final int SECONDS = Integer.getInteger("stress.seconds", 8);

    private interface Action {
        void run(Random random) throws Exception;
    }

    private static void hammer(Action action) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(SECONDS);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            Random random = new Random(i);
            Thread thread = new Thread(() -> {
                while (System.nanoTime() < end && failure.get() == null) {
                    try {
                        action.run(random);
                    } catch (SQLException e) {
                        if (e.getSQLState() == null) {
                            failure.set(e);
                        }
                    } catch (Throwable e) {
                        failure.set(e);
                    }
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(SECONDS + 60));
            if (thread.isAlive()) {
                StringBuilder where = new StringBuilder("a thread hangs:");
                for (StackTraceElement line : thread.getStackTrace()) {
                    where.append("\n  ").append(line);
                }
                throw new AssertionError(where);
            }
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    @Test
    void sharedAndClosedObjects() throws Exception {
        try (FakeServer server = new FakeServer()) {
            AtomicReference<Connection> connection = new AtomicReference<>(DriverManager.getConnection(server.url()));
            AtomicReference<PreparedStatement> statement = new AtomicReference<>();
            AtomicReference<ResultSet> result = new AtomicReference<>();
            AtomicInteger rows = new AtomicInteger();
            hammer(random -> {
                Connection c = connection.get();
                PreparedStatement p = statement.get();
                ResultSet r = result.get();
                int what = random.nextInt(1000);
                if (c.isClosed() || what < 3) {
                    Thread.sleep(5); /* not hundreds of connections at once */
                    Connection fresh = DriverManager.getConnection(server.url());
                    Connection old = connection.getAndSet(fresh);
                    if (random.nextBoolean()) {
                        old.close();
                    } else {
                        old.abort(Runnable::run);
                    }
                } else if (p == null || what < 60) {
                    PreparedStatement fresh = c.prepareStatement("SELECT ROWS " + random.nextInt(200));
                    fresh.setFetchSize(1 + random.nextInt(20));
                    PreparedStatement old = statement.getAndSet(fresh);
                    if (old != null) {
                        old.close();
                    }
                } else if (r == null || what < 200) {
                    result.set(p.executeQuery());
                } else if (what < 205) {
                    p.cancel();
                } else if (what < 215) {
                    r.close();
                } else if (what < 220) {
                    c.setAutoCommit(random.nextBoolean());
                } else if (what < 225) {
                    c.isValid(5);
                } else if (what < 230) {
                    p.setQueryTimeout(1);
                } else if (r.next()) {
                    r.getInt(1);
                    r.getString(2);
                    r.getObject(1 + random.nextInt(2));
                    rows.incrementAndGet();
                }
            });
            connection.get().close();
            assertTrue(rows.get() > 1000, rows + " rows");
        }
    }

    /** Connections that nobody closes are cleaned up by the collector, while others are at work. */
    @Test
    void forgottenConnections() throws Exception {
        try (FakeServer server = new FakeServer()) {
            hammer(random -> {
                Connection c = DriverManager.getConnection(server.url());
                Statement s = c.createStatement();
                s.setFetchSize(5);
                ResultSet r = s.executeQuery("SELECT ROWS 20");
                r.next();
                assertEquals(0, r.getInt(1));
                if (random.nextInt(4) == 0) {
                    c.close();
                }
                if (random.nextInt(200) == 0) {
                    System.gc();
                }
                Thread.sleep(20); /* or the system runs out of ports */
            });
        }
    }

    /** Once the JVM has warmed up, some thousand queries do not make the process grow. In a process of its own, with a small heap. */
    @Test
    void memoryIsStable() throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx48m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", // the JVM itself takes megabytes otherwise
                "-cp", System.getProperty("java.class.path")));
        String library = System.getProperty("fourd.native.path");
        if (library != null) {
            command.add("-Dfourd.native.path=" + library);
        }
        command.add(MemoryLoop.class.getName());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        long[] kilobytes = output.lines().filter(line -> line.startsWith("KB "))
                .mapToLong(line -> Long.parseLong(line.substring(3))).toArray();
        assertEquals(MemoryLoop.ROUNDS, kilobytes.length, output);
        if (System.getenv("LD_PRELOAD") != null) {
            return; // AddressSanitizer keeps freed memory; the size is checked in the runs without it
        }
        assertTrue(kilobytes[kilobytes.length - 1] - kilobytes[2] < 5_000, output);
    }
}
