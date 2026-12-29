/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

class LoaderTest {
    private static final Path JAR = Paths.get(System.getProperty("driver.jar"));

    /** As in Tomcat or DBeaver. */
    @Test
    void twoClassLoaders() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("fourd.native.path") == null,
                "the JVM loads one file in one class loader only");
        try (FakeServer server = new FakeServer()) {
            Class<?> last = null;
            for (int i = 0; i < 3; i++) {
                try (URLClassLoader loader = new URLClassLoader(new URL[] {JAR.toUri().toURL()},
                        ClassLoader.getPlatformClassLoader())) {
                    Driver driver = ServiceLoader.load(Driver.class, loader).stream()
                            .filter(p -> p.type().getClassLoader() == loader).findFirst().orElseThrow().get();
                    assertNotSame(last, driver.getClass());
                    last = driver.getClass();
                    try (Connection c = driver.connect(server.url(), new Properties());
                            ResultSet r = c.createStatement().executeQuery("SELECT ROWS 3")) {
                        assertTrue(r.next());
                    }
                }
            }
        }
    }

    @Test
    void module() {
        ModuleDescriptor module = ModuleFinder.of(JAR).find("io.github.miyako.fourd.jdbc").orElseThrow().descriptor();
        assertEquals("[io.github.miyako.fourd]", module.exports().stream().map(ModuleDescriptor.Exports::source)
                .collect(java.util.stream.Collectors.toList()).toString());
    }

    @Test
    void contents() throws Exception {
        try (JarFile jar = new JarFile(JAR.toFile())) {
            assertEquals("ALL-UNNAMED", jar.getManifest().getMainAttributes().getValue("Enable-Native-Access"));
            try (InputStream notices = jar.getInputStream(jar.getEntry("META-INF/THIRD_PARTY_NOTICES.md"))) {
                assertTrue(new String(notices.readAllBytes()).contains("OpenSSL"));
            }
            assertTrue(jar.stream().anyMatch(e -> e.getName().endsWith(".sha256")));
        }
    }
}
