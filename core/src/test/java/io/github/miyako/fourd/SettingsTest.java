/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class SettingsTest {
    private static Settings parse(String url) throws SQLException {
        return Settings.parse(url, null);
    }

    private static void fails(String url) {
        SQLException e = assertThrows(SQLException.class, () -> parse(url), url);
        assertEquals("08001", e.getSQLState());
    }

    @Test
    void urls() throws Exception {
        Settings s = parse("jdbc:fourd://db.example.com:19813/?user=a%40b&password=p%26%3D%25+&sslmode=verify_full"
                + "&connectTimeout=5&readTimeout=6&pageSize=7&imageTypes=png%20jpg&objectsAsJson=true");
        assertEquals("db.example.com 19813 a@b p&=%+ 5 6 7 png jpg true", String.join(" ", s.host, "" + s.port, s.user,
                s.password, "" + s.connectTimeout, "" + s.readTimeout, "" + s.pageSize, s.imageTypes, "" + s.objectsAsJson));
        assertEquals("jdbc:fourd://db.example.com:19813/?sslmode=verify_full", s.url());
        assertEquals("localhost:19812", parse("jdbc:fourd://").host + ":" + parse("jdbc:fourd://").port);
        assertEquals("::1 99", parse("jdbc:fourd://[::1]:99").host + " " + parse("jdbc:fourd://[::1]:99").port);
        assertEquals("jdbc:fourd://[::1]:19812/", parse("jdbc:fourd://[::1]/").url());
        fails("jdbc:fourd:localhost");
        fails("jdbc:fourd://localhost:0");
        fails("jdbc:fourd://localhost:x");
        fails("jdbc:fourd://localhost/?sslmod=required");
        fails("jdbc:fourd://localhost/?sslmode=on");
        fails("jdbc:fourd://localhost/?pageSize=0");
        fails("jdbc:fourd://localhost/?user=%zz");
        fails("jdbc:fourd://me:secret@localhost/");
        fails("jdbc:fourd://localhost/?imageTypes=png%0D%0AX:1");
        assertFalse(assertThrows(SQLException.class, () -> parse("jdbc:fourd://me:secret@localhost/"))
                .getMessage().contains("secret"));
    }

    @Test
    void driver() throws Exception {
        FourdDriver driver = new FourdDriver();
        assertNull(driver.connect("jdbc:other://localhost", null));
        assertFalse(driver.acceptsURL("jdbc:other://localhost"));
        assertFalse(driver.jdbcCompliant());
        Properties properties = new Properties();
        properties.setProperty("pageSize", "20");
        properties.setProperty("unknown", "is ignored");
        properties.setProperty("password", "secret");
        DriverPropertyInfo[] all = driver.getPropertyInfo("jdbc:fourd://localhost/?pageSize=10", properties);
        assertEquals(Settings.NAMES.length, all.length);
        for (int i = 0; i < all.length; i++) {
            assertEquals(Settings.NAMES[i], all[i].name);
            assertTrue(all[i].description.length() > 5);
            assertFalse("secret".equals(all[i].value));
            if (all[i].name.equals("pageSize")) {
                assertEquals("20", all[i].value);
            }
        }
    }

    @Test
    void dataSource() throws Exception {
        try (FakeServer server = new FakeServer()) {
            FourdDataSource source = new FourdDataSource();
            source.setHost("127.0.0.1");
            source.setPort(Integer.parseInt(server.url().replaceAll(".*:(\\d+)/.*", "$1")));
            source.setUser("me");
            source.setPassword("secret");
            source.setPageSize(3);
            source.setConnectTimeout(9);
            try (Connection c = source.getConnection()) {
                assertEquals("me", c.getMetaData().getUserName());
                assertEquals(3, c.createStatement().getFetchSize());
            }
            try (Connection c = source.getConnection("you", "")) {
                assertEquals("you", c.getMetaData().getUserName());
            }
            assertFalse(source.toString().contains("secret"));
            assertThrows(IllegalArgumentException.class, () -> source.setSslmode("maybe"));
            source.setUrl(server.url());
            source.getConnection().close();
        }
    }
}
