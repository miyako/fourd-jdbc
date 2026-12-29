/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Connections to one 4D server. The properties are those of the URL; see the README. It does not pool: put a
 * connection pool on top.
 */
public class FourdDataSource implements DataSource {
    private String host = "localhost";
    private int port = Settings.DEFAULT_PORT;
    private final Properties properties = new Properties();
    private String url;
    private PrintWriter logWriter;

    /** A data source for {@code localhost:19812}. */
    public FourdDataSource() {
    }

    private void set(String name, String value) {
        try {
            new Settings().set(name, value == null ? "" : value);
        } catch (SQLException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        if (value == null) {
            properties.remove(name);
        } else {
            properties.setProperty(name, value);
        }
    }

    private String get(String name) {
        return properties.getProperty(name);
    }

    private int get(String name, int otherwise) {
        String value = properties.getProperty(name);
        return value == null ? otherwise : Integer.parseInt(value);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return new FourdConnection(settings(properties));
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Properties own = new Properties();
        own.putAll(properties);
        own.setProperty("user", username == null ? "" : username);
        own.setProperty("password", password == null ? "" : password);
        return new FourdConnection(settings(own));
    }

    private Settings settings(Properties own) throws SQLException {
        if (url != null) {
            return Settings.parse(url, own);
        }
        Settings settings = Settings.parse("jdbc:fourd://localhost/", own);
        settings.host = host;
        settings.port = port;
        return settings;
    }

    /** @return the URL, if one was set */
    public String getUrl() {
        return url;
    }

    /** @param url a JDBC URL that takes the place of host and port; the other properties win over its settings */
    public void setUrl(String url) {
        if (url != null && !Settings.accepts(url)) {
            throw new IllegalArgumentException("Expected a URL that starts with " + Settings.PREFIX);
        }
        this.url = url;
    }

    /** @return the host name */
    public String getHost() {
        return host;
    }

    /** @param host name or address of the server */
    public void setHost(String host) {
        this.host = host == null || host.isEmpty() ? "localhost" : host;
    }

    /** @return the port */
    public int getPort() {
        return port;
    }

    /** @param port the port of 4D's SQL server */
    public void setPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }
        this.port = port;
    }

    /** @return the user name */
    public String getUser() {
        return get("user");
    }

    /** @param user the user name */
    public void setUser(String user) {
        set("user", user);
    }

    /** @param password the password */
    public void setPassword(String password) {
        set("password", password);
    }

    /** @return seconds */
    public int getConnectTimeout() {
        return get("connectTimeout", 30);
    }

    /** @param seconds time limit for connecting */
    public void setConnectTimeout(int seconds) {
        set("connectTimeout", Integer.toString(seconds));
    }

    /** @return seconds, 0 for none */
    public int getReadTimeout() {
        return get("readTimeout", 0);
    }

    /** @param seconds time limit for each answer, 0 for none */
    public void setReadTimeout(int seconds) {
        set("readTimeout", Integer.toString(seconds));
    }

    /** @return rows fetched at a time */
    public int getPageSize() {
        return get("pageSize", 100);
    }

    /** @param rows rows fetched at a time */
    public void setPageSize(int rows) {
        set("pageSize", Integer.toString(rows));
    }

    /** @return the formats wanted for pictures */
    public String getImageTypes() {
        return get("imageTypes");
    }

    /** @param types formats wanted for pictures, separated by spaces */
    public void setImageTypes(String types) {
        set("imageTypes", types);
    }

    /** @return the encryption mode */
    public String getSslmode() {
        return properties.getProperty("sslmode", "disabled");
    }

    /** @param mode {@code disabled, preferred, required, verify_ca} or {@code verify_full} */
    public void setSslmode(String mode) {
        set("sslmode", mode == null ? "disabled" : mode);
    }

    /** @return the PEM file of trusted authorities */
    public String getSslca() {
        return get("sslca");
    }

    /** @param file PEM file of trusted authorities */
    public void setSslca(String file) {
        set("sslca", file);
    }

    /** @return the PEM file of the client certificate */
    public String getSslcert() {
        return get("sslcert");
    }

    /** @param file PEM file of a client certificate */
    public void setSslcert(String file) {
        set("sslcert", file);
    }

    /** @return the PEM file of the client's key */
    public String getSslkey() {
        return get("sslkey");
    }

    /** @param file PEM file of the client's key */
    public void setSslkey(String file) {
        set("sslkey", file);
    }

    /** @return the name expected in the server's certificate */
    public String getSslhostname() {
        return get("sslhostname");
    }

    /** @param name the name to expect in the server's certificate */
    public void setSslhostname(String name) {
        set("sslhostname", name);
    }

    /** @return whether objects are returned as JSON */
    public boolean isObjectsAsJson() {
        return Boolean.parseBoolean(get("objectsAsJson"));
    }

    /** @param json whether to return objects as JSON */
    public void setObjectsAsJson(boolean json) {
        set("objectsAsJson", Boolean.toString(json));
    }

    @Override
    public PrintWriter getLogWriter() {
        return logWriter;
    }

    /** Kept, but nothing is written to it. */
    @Override
    public void setLogWriter(PrintWriter out) {
        logWriter = out;
    }

    @Override
    public void setLoginTimeout(int seconds) {
        if (seconds > 0) {
            setConnectTimeout(seconds);
        } else {
            properties.remove("connectTimeout");
        }
    }

    @Override
    public int getLoginTimeout() {
        return getConnectTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException("The 4D driver does not log", "0A000");
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw Errors.of("HY000", "Not a wrapper for " + type.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type.isInstance(this);
    }
}
