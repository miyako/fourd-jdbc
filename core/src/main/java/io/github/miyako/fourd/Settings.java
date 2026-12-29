/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;

/** What a connection needs to know, from the URL and the properties. The properties win. */
final class Settings {
    static final String PREFIX = "jdbc:fourd:";
    static final int DEFAULT_PORT = 19812;

    String host = "localhost";
    int port = DEFAULT_PORT;
    String user = "";
    String password = "";
    /** Seconds; 0 until it is decided. */
    int connectTimeout;
    int readTimeout;
    int pageSize = 100;
    String imageTypes = "";
    SslMode sslMode = SslMode.DISABLED;
    String sslCa;
    String sslCert;
    String sslKey;
    String sslHostname;
    boolean objectsAsJson;

    static final String[] NAMES = {"user", "password", "connectTimeout", "readTimeout", "pageSize", "imageTypes",
        "sslmode", "sslca", "sslcert", "sslkey", "sslhostname", "objectsAsJson"};

    static boolean accepts(String url) {
        return url != null && url.startsWith(PREFIX);
    }

    static Settings parse(String url, Properties properties) throws SQLException {
        Settings settings = new Settings();
        settings.readUrl(url);
        if (properties != null) {
            for (String name : NAMES) {
                String value = properties.getProperty(name);
                if (value != null) {
                    settings.set(name, value);
                }
            }
        }
        settings.finish();
        return settings;
    }

    void finish() {
        if (connectTimeout == 0) {
            int preferred = java.sql.DriverManager.getLoginTimeout();
            connectTimeout = preferred > 0 ? Math.min(preferred, Integer.MAX_VALUE / 1000) : 30;
        }
    }

    private static SQLException invalid(String message) {
        return Errors.of("08001", message);
    }

    private void readUrl(String url) throws SQLException {
        String rest = url.substring(PREFIX.length());
        if (!rest.startsWith("//")) {
            throw invalid("Expected jdbc:fourd://host[:port]/[?key=value&...]");
        }
        rest = rest.substring(2);
        int question = rest.indexOf('?');
        String options = question < 0 ? "" : rest.substring(question + 1);
        String address = question < 0 ? rest : rest.substring(0, question);
        /* A path would name a database; a 4D server has only one. */
        int slash = address.indexOf('/');
        address = slash < 0 ? address : address.substring(0, slash);
        if (address.indexOf('@') >= 0) {
            throw invalid("The user name does not belong in front of the host; use the user and password settings");
        }
        int colon = address.lastIndexOf(':');
        if (address.startsWith("[")) {
            int end = address.indexOf(']');
            if (end < 0 || end + 1 < address.length() && address.charAt(end + 1) != ':') {
                throw invalid("Invalid IPv6 address in the URL");
            }
            host = address.substring(1, end);
            colon = end + 1 < address.length() ? end + 1 : -1;
        } else if (colon >= 0) {
            host = address.substring(0, colon);
        } else {
            host = address;
        }
        host = decode(host);
        if (host.isEmpty()) {
            host = "localhost";
        }
        if (colon >= 0) {
            port = number("port", address.substring(colon + 1), 1, 65535);
        }
        for (String option : options.split("&")) {
            if (option.isEmpty()) {
                continue;
            }
            int equals = option.indexOf('=');
            String name = equals < 0 ? option : option.substring(0, equals);
            /* A misspelt sslmode must not go unnoticed. */
            if (!set(decode(name), equals < 0 ? "" : decode(option.substring(equals + 1)))) {
                throw invalid("Unknown setting in the URL: " + name);
            }
        }
    }

    /** Percent encoding. A plus sign is a plus sign, as in URIs. */
    private static String decode(String text) throws SQLException {
        if (text.indexOf('%') < 0) {
            return text;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] in = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < in.length; i++) {
            if (in[i] != '%') {
                bytes.write(in[i]);
                continue;
            }
            int high = i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
            int low = i + 2 < in.length ? Character.digit(in[i + 2], 16) : -1;
            if (high < 0 || low < 0) {
                throw invalid("Invalid percent encoding in the URL; write % as %25");
            }
            bytes.write(high * 16 + low);
            i += 2;
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int number(String name, String text, int min, int max) throws SQLException {
        try {
            int value = Integer.parseInt(text.trim());
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException e) {
            /* below */
        }
        throw invalid("Invalid " + name + ": expected a number from " + min + " to " + max);
    }

    private static String orNull(String text) {
        return text.isEmpty() ? null : text;
    }

    /** Returns false if there is no such setting. */
    boolean set(String name, String value) throws SQLException {
        if (value.indexOf('\0') >= 0) {
            throw invalid("Invalid " + name + ": it contains a NUL character");
        }
        switch (name) {
            case "user": user = value; break;
            case "password": password = value; break;
            case "connectTimeout": connectTimeout = number(name, value, 1, Integer.MAX_VALUE / 1000); break;
            case "readTimeout": readTimeout = number(name, value, 0, Integer.MAX_VALUE / 1000); break;
            case "pageSize": pageSize = number(name, value, 1, Integer.MAX_VALUE); break;
            case "imageTypes":
                if (!value.matches("[A-Za-z0-9 .+/-]*")) { /* it goes into a header of the login */
                    throw invalid("Invalid imageTypes: expected names separated by spaces, such as \"png jpg\"");
                }
                imageTypes = value;
                break;
            case "sslmode":
                sslMode = SslMode.of(value);
                if (sslMode == null) {
                    throw invalid("Invalid sslmode: expected disabled, preferred, required, verify_ca or verify_full");
                }
                break;
            case "sslca": sslCa = orNull(value); break;
            case "sslcert": sslCert = orNull(value); break;
            case "sslkey": sslKey = orNull(value); break;
            case "sslhostname": sslHostname = orNull(value); break;
            case "objectsAsJson":
                if (!value.isEmpty() && !value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
                    throw invalid("Invalid objectsAsJson: expected true or false");
                }
                objectsAsJson = !value.equalsIgnoreCase("false");
                break;
            default:
                return false;
        }
        return true;
    }

    /** Without user, password and files. */
    String url() {
        StringBuilder url = new StringBuilder(PREFIX).append("//")
                .append(host.indexOf(':') >= 0 ? "[" + host + "]" : host).append(':').append(port).append('/');
        if (sslMode != SslMode.DISABLED) {
            url.append("?sslmode=").append(sslMode);
        }
        return url.toString();
    }

    DriverPropertyInfo[] describe() {
        String[][] all = {
            {"user", user, "4D user name"},
            {"password", null, "Password. It travels unencrypted unless sslmode says otherwise"},
            {"connectTimeout", connectTimeout == 0 ? "30" : "" + connectTimeout, "Seconds to wait for connection, TLS handshake and login, each"},
            {"readTimeout", "" + readTimeout, "Seconds to wait for an answer; 0 waits for ever"},
            {"pageSize", "" + pageSize, "Rows fetched at a time, unless Statement.setFetchSize says otherwise"},
            {"imageTypes", imageTypes, "Formats wanted for pictures, such as \"png jpg\". Empty: as they are stored"},
            {"sslmode", sslMode.toString(), "Encryption. Only verify_full proves that the server is the right one"},
            {"sslca", sslCa, "PEM file of trusted certificate authorities. Empty: those the JVM trusts"},
            {"sslcert", sslCert, "PEM file of a client certificate"},
            {"sslkey", sslKey, "PEM file of its key. Empty: in the file of the certificate"},
            {"sslhostname", sslHostname, "Name to expect in the server's certificate. Empty: the host"},
            {"objectsAsJson", "" + objectsAsJson, "Return 4D objects as JSON text instead of 4D's binary format"},
        };
        DriverPropertyInfo[] result = new DriverPropertyInfo[all.length];
        for (int i = 0; i < all.length; i++) {
            result[i] = new DriverPropertyInfo(all[i][0], all[i][1]);
            result[i].description = all[i][2];
            if (all[i][0].equals("sslmode")) {
                result[i].choices = new String[] {"disabled", "preferred", "required", "verify_ca", "verify_full"};
            } else if (all[i][0].equals("objectsAsJson")) {
                result[i].choices = new String[] {"false", "true"};
            }
        }
        return result;
    }
}
