/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every sslmode against a good, a wrong and an expired certificate. The conversation is TlsTest/query. */
class TlsTest {
    private static final String PASSWORD = "changeit";
    @TempDir
    static Path directory;

    /** keytool comes with every JDK. */
    private static void keytool(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(Arrays.asList(
                Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(), "-storepass", PASSWORD));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), String.join(" ", command) + "\n" + output);
    }

    private static void authority(String name) throws Exception {
        keytool("-genkeypair", "-keystore", name + ".p12", "-storetype", "PKCS12", "-alias", name, "-keyalg", "EC",
                "-dname", "CN=" + name, "-ext", "bc:c=ca:true", "-validity", "30");
        keytool("-exportcert", "-rfc", "-keystore", name + ".p12", "-alias", name, "-file", name + ".pem");
    }

    private static void certificate(String name, String authority, String start, String days) throws Exception {
        keytool("-genkeypair", "-keystore", name + ".p12", "-storetype", "PKCS12", "-alias", name, "-keyalg", "EC",
                "-dname", "CN=sql.example.test");
        keytool("-certreq", "-keystore", name + ".p12", "-alias", name, "-file", name + ".csr");
        keytool("-gencert", "-rfc", "-keystore", authority + ".p12", "-alias", authority, "-infile", name + ".csr",
                "-outfile", name + ".pem", "-ext", "san=dns:sql.example.test", "-startdate", start, "-validity", days);
        keytool("-importcert", "-noprompt", "-keystore", name + ".p12", "-alias", "ca", "-file", authority + ".pem");
        keytool("-importcert", "-noprompt", "-keystore", name + ".p12", "-alias", name, "-file", name + ".pem");
    }

    @BeforeAll
    static void createCertificates() throws Exception {
        authority("ca");
        authority("stranger");
        certificate("good", "ca", "-1d", "30");
        certificate("expired", "ca", "-10d", "5");
        certificate("client", "ca", "-1d", "30");
    }

    private static KeyStore keyStore(String name) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(directory.resolve(name + ".p12"))) {
            store.load(in, PASSWORD.toCharArray());
        }
        return store;
    }

    /** Without TLS. This is the one that is recorded. */
    @Test
    void query() throws Exception {
        try (TestServer server = TestServer.of("TlsTest/query")) {
            ask(server, "&sslmode=disabled");
        }
    }

    private static TestServer server(String certificate, boolean clientCertificate) throws Exception {
        assumeFalse(TestServer.isLive());
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore(certificate), PASSWORD.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("ca", keyStore("ca").getCertificate("ca"));
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return TestServer.replay("TlsTest/query", new javax.net.ServerSocketFactory() {
            @Override
            public ServerSocket createServerSocket(int port, int backlog, java.net.InetAddress address) throws IOException {
                SSLServerSocket socket = (SSLServerSocket) context.getServerSocketFactory()
                        .createServerSocket(port, backlog, address);
                socket.setNeedClientAuth(clientCertificate);
                return socket;
            }

            @Override
            public ServerSocket createServerSocket(int port) throws IOException {
                return createServerSocket(port, 50, null);
            }

            @Override
            public ServerSocket createServerSocket(int port, int backlog) throws IOException {
                return createServerSocket(port, backlog, null);
            }
        });
    }

    private static void ask(TestServer server, String options) throws SQLException {
        try (Connection db = DriverManager.getConnection(server.url() + options, "Designer", "");
                Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT label FROM Types WHERE ID = 1")) {
            assertTrue(r.next());
            assertEquals("seed", r.getString(1));
        }
    }

    private static void works(String certificate, String options) throws Exception {
        try (TestServer server = server(certificate, false)) {
            ask(server, options);
        }
    }

    private static void fails(String certificate, String options) throws Exception {
        try (TestServer server = server(certificate, false)) {
            SQLException e = assertThrows(SQLException.class, () -> ask(server, options), options);
            assertEquals("08001", e.getSQLState(), e.toString());
        }
    }

    private static String file(String name) {
        return directory.resolve(name).toString().replace("%", "%25").replace("&", "%26").replace("+", "%2B");
    }

    @Test
    void withoutVerification() throws Exception {
        works("good", "&sslmode=required");
        works("good", "&sslmode=preferred");
        works("expired", "&sslmode=required");
    }

    @Test
    void verification() throws Exception {
        String ca = "&sslca=" + file("ca.pem");
        works("good", "&sslmode=verify_ca" + ca);
        works("good", "&sslmode=verify_full&sslhostname=sql.example.test" + ca);
        fails("good", "&sslmode=verify_full&sslhostname=other.example.test" + ca);
        fails("good", "&sslmode=verify_full" + ca); /* the certificate does not name 127.0.0.1 */
        for (String mode : new String[] {"verify_ca", "verify_full&sslhostname=sql.example.test"}) {
            fails("good", "&sslmode=" + mode + "&sslca=" + file("stranger.pem"));
            fails("good", "&sslmode=" + mode + "&sslca=" + file("missing.pem"));
            fails("good", "&sslmode=" + mode); /* those that Java trusts do not include ours */
            fails("expired", "&sslmode=" + mode + ca);
        }
    }

    @Test
    void theTrustStoreOfJava() throws Exception {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("ca", keyStore("ca").getCertificate("ca"));
        Path file = directory.resolve("trust.p12");
        try (java.io.OutputStream out = Files.newOutputStream(file)) {
            trusted.store(out, PASSWORD.toCharArray());
        }
        String[] names = {"javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword", "javax.net.ssl.trustStoreType"};
        String[] values = {file.toString(), PASSWORD, "PKCS12"};
        try {
            for (int i = 0; i < names.length; i++) {
                System.setProperty(names[i], values[i]);
            }
            works("good", "&sslmode=verify_full&sslhostname=sql.example.test");
        } finally {
            for (String name : names) {
                System.clearProperty(name);
            }
        }
    }

    @Test
    void clientCertificate() throws Exception {
        Path key = directory.resolve("client-key.pem");
        Files.write(key, Arrays.asList("-----BEGIN PRIVATE KEY-----",
                Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(
                        keyStore("client").getKey("client", PASSWORD.toCharArray()).getEncoded()),
                "-----END PRIVATE KEY-----"));
        try (TestServer server = server("good", true)) {
            ask(server, "&sslmode=required&sslcert=" + file("client.pem") + "&sslkey=" + file("client-key.pem"));
        }
    }

    @Test
    void aServerWithoutTls() throws Exception {
        try (FakeServer server = new FakeServer()) {
            for (String mode : new String[] {"required", "verify_ca", "verify_full"}) {
                SQLException e = assertThrows(SQLException.class,
                        () -> DriverManager.getConnection(server.url() + "&sslmode=" + mode));
                assertEquals("08001", e.getSQLState(), e.toString());
            }
            DriverManager.getConnection(server.url() + "&sslmode=preferred").close();
        }
    }
}
