/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.sql.SQLException;
import java.util.Base64;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The certificate authorities for a connection: the file in {@code sslca}, or those the JVM trusts, written
 * to a file for OpenSSL.
 */
final class TrustedCertificates implements AutoCloseable {
    private final String path;
    private final Path temporary;

    private TrustedCertificates(String path, Path temporary) {
        this.path = path;
        this.temporary = temporary;
    }

    static TrustedCertificates of(Settings settings) throws SQLException {
        if (settings.sslMode != SslMode.VERIFY_CA && settings.sslMode != SslMode.VERIFY_FULL) {
            return new TrustedCertificates(null, null);
        }
        if (settings.sslCa != null) {
            return new TrustedCertificates(new File(settings.sslCa).getAbsolutePath(), null);
        }
        Path file = null;
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            file = Files.createTempFile("fourd-jdbc-ca", ".pem");
            Base64.Encoder encoder = Base64.getMimeEncoder(64, new byte[] {'\n'});
            try (Writer out = Files.newBufferedWriter(file, StandardCharsets.US_ASCII)) {
                for (TrustManager manager : factory.getTrustManagers()) {
                    if (manager instanceof X509TrustManager) {
                        for (X509Certificate certificate : ((X509TrustManager) manager).getAcceptedIssuers()) {
                            out.write("-----BEGIN CERTIFICATE-----\n" + encoder.encodeToString(certificate.getEncoded())
                                    + "\n-----END CERTIFICATE-----\n");
                        }
                    }
                }
            }
            return new TrustedCertificates(file.toString(), file);
        } catch (GeneralSecurityException | IOException e) {
            delete(file);
            throw (SQLException) Errors.of("08001", "Cannot read the certificates that this JVM trusts; name a file with sslca")
                    .initCause(e);
        }
    }

    String path() {
        return path;
    }

    @Override
    public void close() {
        delete(temporary);
    }

    private static void delete(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                file.toFile().deleteOnExit();
            }
        }
    }
}
