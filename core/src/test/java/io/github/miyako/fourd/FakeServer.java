/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Speaks 4D's protocol but has no database: for tests with many threads, whose order nobody can record,
 * and for servers that misbehave. The statement says what to do:
 *
 * <pre>
 * SELECT ROWS n    n rows of a number and a text
 * SELECT SLEEP ms  one row, later
 * SELECT HANG      no answer at all
 * SELECT DROP      hangs up
 * SELECT GARBAGE   something that is not the protocol
 * SELECT FAIL n    error n
 * </pre>
 *
 * UPDATE takes the same words, except for ROWS. Everything else has an update count of 1.
 */
public final class FakeServer implements Closeable {
    private final ServerSocket listener;
    private final Thread acceptor;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    public final AtomicInteger connections = new AtomicInteger();
    /** Results that were opened and not closed. */
    public final AtomicInteger openResults = new AtomicInteger();
    /** Takes all statements in the order they come, if there is one. */
    public volatile Queue<String> log;
    /** A statement that fails with error 1. */
    public volatile String failing;

    public FakeServer() throws IOException {
        listener = new ServerSocket(0, 200, InetAddress.getByName("127.0.0.1"));
        acceptor = start(() -> {
            while (true) {
                Socket client = listener.accept();
                client.setTcpNoDelay(true);
                connections.incrementAndGet();
                clients.add(client);
                start(() -> {
                    try (Socket socket = client) {
                        try {
                            serve(socket);
                        } finally {
                            if (gone(socket)) {
                                socket.setSoLinger(true, 0); // a reset, or its port stays taken for a minute
                            }
                        }
                    } finally {
                        clients.remove(client);
                    }
                });
            }
        });
    }

    /** The client has closed its side. */
    private static boolean gone(Socket socket) {
        try {
            socket.setSoTimeout(1);
            return socket.getInputStream().read() < 0;
        } catch (IOException e) {
            return false;
        }
    }

    public String url() {
        return "jdbc:fourd://127.0.0.1:" + listener.getLocalPort() + "/?connectTimeout=20";
    }

    private interface Work {
        void run() throws IOException;
    }

    private static Thread start(Work work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (IOException e) {
                /* closed */
            }
        }, "fake-server");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                throw new IOException("closed");
            }
            line.append((char) c);
        }
        return line.toString().trim();
    }

    private void serve(Socket client) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(client.getInputStream()));
        in.mark(1);
        if (in.read() == 0x16) {
            return; /* the client wants TLS */
        }
        in.reset();
        OutputStream out = client.getOutputStream();
        Map<Integer, Integer> results = new HashMap<>();
        int lastResult = 0;
        try {
            while (true) {
                String[] command = line(in).split(" ");
                Map<String, String> headers = new HashMap<>();
                for (String header = line(in); !header.isEmpty(); header = line(in)) {
                    int colon = header.indexOf(':');
                    headers.put(header.substring(0, colon).toUpperCase(Locale.ROOT), header.substring(colon + 1).trim());
                }
                ByteArrayOutputStream answer = new ByteArrayOutputStream();
                text(answer, command[0] + " OK\r\n");
                switch (command[1]) {
                    case "LOGIN":
                        text(answer, "Server-Version:13.0\r\nServer-Name:fake\r\nProtocol-Version:13.0\r\n"
                                + "Session-ID:1\r\nMessage:hello\r\n\r\n");
                        break;
                    case "EXECUTE-STATEMENT": {
                        for (String type : headers.getOrDefault("PARAMETER-TYPES", "").trim().split(" +")) {
                            skipParameter(in, type);
                        }
                        String sql = new String(Base64.getDecoder().decode(headers.get("STATEMENT-BASE64")),
                                StandardCharsets.UTF_8);
                        String[] words = sql.split("\\s+");
                        String action = words.length > 1 && words[0].matches("SELECT|UPDATE") ? words[1] : "";
                        Queue<String> to = log;
                        if (to != null) {
                            to.add(sql);
                        }
                        if (sql.equals(failing)) {
                            words = new String[] {"SELECT", action = "FAIL", "1"};
                        }
                        int rows = 1;
                        switch (action) {
                            case "HANG": in.read(); return;
                            case "DROP": return;
                            case "GARBAGE": text(out, "HTTP/1.1 400 Bad Request\r\n\r\n"); return;
                            case "SLEEP": sleep(Integer.parseInt(words[2])); break;
                            case "ROWS": rows = Integer.parseInt(words[2]); break;
                            case "FAIL":
                                text(out, command[0] + " ERROR\r\nError-Code:" + words[2]
                                        + "\r\nError-Component-Code:1\r\nError-Description:No.\r\n\r\n");
                                continue;
                            default:
                        }
                        results.put(++lastResult, rows);
                        openResults.incrementAndGet();
                        boolean select = words[0].equals("SELECT");
                        int sent = select ? Math.min(rows, Integer.parseInt(headers.get("FIRST-PAGE-SIZE"))) : 1;
                        text(answer, "Statement-ID:" + lastResult + "\r\nCommand-Count:1\r\nResult-Type:"
                                + (select ? "Result-Set" : "Update-Count") + " \r\nColumn-Count:" + (select ? 2 : 1)
                                + " \r\nRow-Count:" + rows + " \r\nColumn-Types:" + (select ? "VK_LONG VK_STRING" : "VK_LONG8")
                                + " \r\nColumn-Aliases-Base64:" + Base64.getEncoder().encodeToString(
                                        (select ? "[N] [T] " : "[Update Count] ").getBytes(StandardCharsets.UTF_8))
                                + "\r\nColumn-Updateability:" + (select ? "N N" : "") + "\r\nRow-Count-Sent:" + sent
                                + "\r\n\r\n");
                        if (select) {
                            rows(answer, 0, sent);
                        } else {
                            answer.write(new byte[] {1, 0, 0, 0, 0, 0, 0, 0});
                        }
                        break;
                    }
                    case "FETCH-RESULT": {
                        int first = Integer.parseInt(headers.get("FIRST-ROW-INDEX"));
                        int last = Integer.parseInt(headers.get("LAST-ROW-INDEX"));
                        text(answer, "\r\n");
                        rows(answer, first, last + 1);
                        break;
                    }
                    case "CLOSE-STATEMENT":
                        if (results.remove(Integer.parseInt(headers.get("STATEMENT-ID"))) != null) {
                            openResults.decrementAndGet();
                        }
                        text(answer, "\r\n");
                        break;
                    default:
                        text(answer, "\r\n");
                }
                out.write(answer.toByteArray());
                out.flush();
                if (command[1].equals("LOGOUT")) {
                    return;
                }
            }
        } finally {
            openResults.addAndGet(-results.size());
        }
    }

    private static void rows(ByteArrayOutputStream out, int from, int to) throws IOException {
        for (int i = from; i < to; i++) {
            byte[] text = ("row " + i).getBytes(StandardCharsets.UTF_16LE);
            out.write('1');
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(i).array());
            out.write('1');
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(-text.length / 2).array());
            out.write(text);
        }
    }

    private static void skipParameter(DataInputStream in, String type) throws IOException {
        if (type.isEmpty() || in.read() != '1') {
            return;
        }
        int size;
        switch (type) {
            case "VK_BOOLEAN": case "VK_BYTE": case "VK_WORD": size = 2; break;
            case "VK_LONG": size = 4; break;
            case "VK_STRING": case "VK_TEXT": size = -2 * Integer.reverseBytes(in.readInt()); break;
            case "VK_BLOB": size = Integer.reverseBytes(in.readInt()); break;
            default: size = 8;
        }
        in.readFully(new byte[size]);
    }

    private static void sleep(int milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void text(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() throws IOException {
        listener.close();
        try {
            acceptor.join(10_000); // on Linux it can still accept somebody for a moment
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Socket client : clients) {
            client.close();
        }
    }
}
