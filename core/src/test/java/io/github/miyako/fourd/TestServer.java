/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.net.ServerSocketFactory;

/**
 * Stands between the tests and a 4D SQL server.
 *
 * <ul>
 * <li>Usually it plays a recording back. The client has to send exactly what it sent when recorded.
 * <li>{@code FOURD_TEST_URL=jdbc:fourd://127.0.0.1:19834/} sends the tests to that server instead.
 * <li>{@code FOURD_TEST_RECORD=1} in addition writes new recordings.
 * </ul>
 *
 * <p>A recording is text: C (client) and S (server) lines with C-style escapes, "--" between connections,
 * and "X" where the server hangs up by itself. Large ones are compressed.
 */
public final class TestServer implements Closeable {
    private static final int LARGE = 100_000;

    private final List<Closeable> open = Collections.synchronizedList(new ArrayList<>());
    private final List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
    private final List<String> complaints = Collections.synchronizedList(new ArrayList<>());
    private final String address;
    private final ServerSocket listener;
    private final Path recordTo;
    private final List<List<Step>> connections = new ArrayList<>();
    private int next;
    private volatile boolean closing;

    private static final class Step {
        final char kind;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();

        Step(char kind) {
            this.kind = kind;
        }
    }

    /** For a test with a recording of its own name. */
    public static TestServer of(String recording) throws IOException {
        String live = System.getenv("FOURD_TEST_URL");
        if (live == null || live.isEmpty()) {
            return replay(recording, ServerSocketFactory.getDefault());
        }
        URI uri = URI.create(live.substring("jdbc:fourd:".length()));
        return System.getenv("FOURD_TEST_RECORD") == null ? new TestServer(uri.getHost() + ":" + uri.getPort())
                : new TestServer(file(recording), uri.getHost(), uri.getPort());
    }

    public static boolean isLive() {
        return System.getenv("FOURD_TEST_URL") != null;
    }

    private static Path file(String recording) {
        return Paths.get(System.getProperty("recordings"), recording + ".txt");
    }

    private TestServer(String address) {
        this.address = address;
        this.listener = null;
        this.recordTo = null;
    }

    private TestServer(Path recordTo, String host, int port) throws IOException {
        this.recordTo = recordTo;
        listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        address = "127.0.0.1:" + listener.getLocalPort();
        open.add(listener);
        start(() -> {
            while (true) {
                Socket client = listener.accept();
                Socket server = new Socket(host, port);
                open.add(client);
                open.add(server);
                List<Step> steps = new ArrayList<>();
                connections.add(steps);
                start(() -> forward(client, server, 'C', steps));
                start(() -> forward(server, client, 'S', steps));
            }
        });
    }

    /** Plays a recording, inside TLS if the factory makes such sockets. */
    static TestServer replay(String recording, ServerSocketFactory factory) throws IOException {
        Path file = file(recording);
        Path compressed = file.resolveSibling(file.getFileName() + ".gz");
        String text;
        if (Files.exists(compressed)) {
            try (InputStream in = new GZIPInputStream(Files.newInputStream(compressed))) {
                text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            }
        } else {
            text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        }
        return new TestServer(read(text), factory);
    }

    /** Plays what is written in the test itself. */
    static TestServer script(String... lines) throws IOException {
        return new TestServer(read(String.join("\n", lines)), ServerSocketFactory.getDefault());
    }

    private TestServer(List<List<Step>> recorded, ServerSocketFactory factory) throws IOException {
        recordTo = null;
        connections.addAll(recorded);
        listener = factory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        address = "127.0.0.1:" + listener.getLocalPort();
        open.add(listener);
        start(() -> {
            while (true) {
                Socket client = listener.accept();
                open.add(client);
                start(() -> play(client));
            }
        });
    }

    public String address() {
        return address;
    }

    public String url() {
        return "jdbc:fourd://" + address + "/?connectTimeout=20&readTimeout=30";
    }

    private interface Work {
        void run() throws IOException;
    }

    private void start(Work work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (IOException e) {
                /* closed, by the client or by us */
            }
        }, "test-server");
        thread.setDaemon(true);
        threads.add(thread);
        thread.start();
    }

    private void forward(Socket from, Socket to, char kind, List<Step> steps) throws IOException {
        try (Socket in = from; Socket out = to) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.getInputStream().read(buffer)) > 0) {
                synchronized (steps) {
                    if (steps.isEmpty() || steps.get(steps.size() - 1).kind != kind) {
                        steps.add(new Step(kind));
                    }
                    steps.get(steps.size() - 1).data.write(buffer, 0, count);
                }
                out.getOutputStream().write(buffer, 0, count);
            }
        }
    }

    private void play(Socket socket) throws IOException {
        try (Socket client = socket) {
            if (client instanceof javax.net.ssl.SSLSocket) {
                /* A client that turns us down does not use up a conversation. */
                ((javax.net.ssl.SSLSocket) client).startHandshake();
            }
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            int first = in.read();
            if (first < 0) {
                return;
            }
            List<Step> steps;
            synchronized (connections) {
                if (next == connections.size()) {
                    complaints.add("one connection more than was recorded");
                    return;
                }
                steps = connections.get(next++);
            }
            boolean pending = true;
            for (Step step : steps) {
                byte[] data = step.data.toByteArray();
                if (step.kind == 'X') {
                    return;
                }
                if (step.kind == 'S') {
                    out.write(data);
                    out.flush();
                    continue;
                }
                byte[] seen = new byte[data.length];
                int have = 0;
                if (pending) {
                    seen[have++] = (byte) first;
                    pending = false;
                }
                while (have < data.length) {
                    int count = in.read(seen, have, data.length - have);
                    if (count < 0) {
                        if (have > 0) {
                            complain(seen, have, data);
                        }
                        return;
                    }
                    have += count;
                    if (!Arrays.equals(seen, 0, have, data, 0, have)) {
                        complain(seen, have, data);
                        return;
                    }
                }
            }
            /* Whatever comes now was not recorded. */
            int more = in.read();
            if (more >= 0) {
                complaints.add("the client goes on after the end of the recording, with '" + (char) more + "'");
            }
        }
    }

    private void complain(byte[] seen, int length, byte[] expected) {
        if (!closing) {
            complaints.add("the client sent\n  " + escape(Arrays.copyOf(seen, length)) + "\ninstead of\n  "
                    + escape(expected));
        }
    }

    /** Fails if the client did not keep to the recording. */
    @Override
    public void close() throws IOException {
        closing = true;
        if (recordTo != null) {
            /* The last answers may still be on their way. */
            for (Thread thread : new ArrayList<>(threads.subList(1, threads.size()))) {
                try {
                    thread.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        for (Closeable each : new ArrayList<>(open)) {
            each.close();
        }
        if (recordTo != null) {
            write();
        }
        if (!complaints.isEmpty()) {
            throw new AssertionError(String.join("\n", complaints));
        }
    }

    // ---- the format ----

    private void write() throws IOException {
        StringBuilder text = new StringBuilder();
        for (List<Step> steps : connections) {
            if (text.length() > 0) {
                text.append("--\n");
            }
            for (Step step : steps) {
                text.append(step.kind).append(' ').append(escape(step.data.toByteArray())).append('\n');
            }
        }
        Files.createDirectories(recordTo.getParent());
        Path compressed = recordTo.resolveSibling(recordTo.getFileName() + ".gz");
        Files.deleteIfExists(recordTo);
        Files.deleteIfExists(compressed);
        byte[] bytes = text.toString().getBytes(StandardCharsets.ISO_8859_1);
        if (bytes.length < LARGE) {
            Files.write(recordTo, bytes);
        } else {
            try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(compressed))) {
                out.write(bytes);
            }
        }
    }

    private static String escape(byte[] data) {
        StringBuilder text = new StringBuilder(data.length);
        for (byte b : data) {
            int c = b & 0xFF;
            if (c == '\\') {
                text.append("\\\\");
            } else if (c == '\r') {
                text.append("\\r");
            } else if (c == '\n') {
                text.append("\\n");
            } else if (c < 0x20 || c > 0x7E) {
                text.append('\\').append((char) ('0' + (c >> 6))).append((char) ('0' + (c >> 3 & 7)))
                        .append((char) ('0' + (c & 7)));
            } else {
                text.append((char) c);
            }
        }
        return text.toString();
    }

    private static List<List<Step>> read(String text) {
        List<List<Step>> connections = new ArrayList<>();
        connections.add(new ArrayList<>());
        for (String line : text.split("\r?\n")) {
            if (line.equals("--")) {
                connections.add(new ArrayList<>());
            } else if (!line.isEmpty() && line.charAt(0) != '#') {
                Step step = new Step(line.charAt(0));
                for (int i = 2; i < line.length(); i++) {
                    char c = line.charAt(i);
                    if (c != '\\') {
                        step.data.write(c);
                        continue;
                    }
                    c = line.charAt(++i);
                    if (c >= '0' && c <= '7') {
                        step.data.write(Integer.parseInt(line.substring(i, i + 3), 8));
                        i += 2;
                    } else {
                        step.data.write(c == 'r' ? '\r' : c == 'n' ? '\n' : c);
                    }
                }
                connections.get(connections.size() - 1).add(step);
            }
        }
        return connections;
    }
}
