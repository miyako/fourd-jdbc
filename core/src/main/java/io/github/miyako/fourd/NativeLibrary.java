/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Finds and loads the native library. The one in the JAR is unpacked into a new directory that only the
 * user can enter. Each class loader gets its own copy, as the JVM refuses to load one file twice.
 */
final class NativeLibrary {
    private static final String PATH_PROPERTY = "fourd.native.path";
    private static final String PREFIX = "fourd-jdbc-";
    private static final long ONE_HOUR = 3_600_000;

    private NativeLibrary() {
    }

    static void load() {
        String path = System.getProperty(PATH_PROPERTY);
        if (path != null && !path.isEmpty()) {
            File file = new File(path);
            System.load((file.isDirectory() ? new File(file, fileName(system())) : file).getAbsolutePath());
            return;
        }
        String system = system();
        String platform = system + "-" + architecture();
        String resource = "native/" + platform + "/" + fileName(system);
        try (InputStream library = NativeLibrary.class.getResourceAsStream(resource);
                InputStream digest = NativeLibrary.class.getResourceAsStream(resource + ".sha256")) {
            if (library == null || digest == null) {
                throw new UnsatisfiedLinkError("fourd-jdbc has no native library for " + platform
                        + "; build one and name it with -D" + PATH_PROPERTY);
            }
            unpackAndLoad(library, new String(digest.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim(),
                    fileName(system), system.equals("windows"));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot unpack the native library of fourd-jdbc into "
                    + System.getProperty("java.io.tmpdir"), e);
        }
    }

    private static void unpackAndLoad(InputStream library, String expected, String fileName, boolean windows)
            throws IOException {
        if (windows) {
            removeLeftovers();
        }
        Path directory = Files.createTempDirectory(PREFIX);
        int dot = fileName.lastIndexOf('.');
        Path file = directory.resolve(fileName.substring(0, dot) + "-" + expected + fileName.substring(dot));
        try {
            Files.copy(library, file);
            if (!sha256(file).equals(expected)) {
                throw new IOException("the unpacked library " + file + " is damaged");
            }
            System.load(file.toString());
        } finally {
            if (windows) {
                file.toFile().deleteOnExit(); /* rarely works, as the DLL is still loaded; see removeLeftovers */
            } else {
                Files.deleteIfExists(file);
                Files.deleteIfExists(directory);
            }
        }
    }

    /** A loaded DLL cannot be deleted, so the next process clears up. DLLs in use resist. */
    private static void removeLeftovers() {
        long limit = System.currentTimeMillis() - ONE_HOUR;
        try (DirectoryStream<Path> found = Files.newDirectoryStream(
                Paths.get(System.getProperty("java.io.tmpdir")), PREFIX + "*")) {
            for (Path directory : found) {
                if (Files.getLastModifiedTime(directory).toMillis() > limit) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "fourd_jdbc-*.dll")) {
                    for (Path file : files) {
                        Files.delete(file);
                    }
                    Files.delete(directory);
                } catch (IOException inUse) {
                    /* next time */
                }
            }
        } catch (IOException | RuntimeException e) {
            /* only tidiness */
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String system() {
        String name = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        return name.startsWith("mac") ? "osx" : name.startsWith("windows") ? "windows"
                : name.startsWith("linux") ? "linux" : name.replaceAll("[^a-z0-9]", "");
    }

    private static String architecture() {
        String name = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        return name.equals("amd64") || name.equals("x64") ? "x86_64" : name.equals("arm64") ? "aarch64" : name;
    }

    private static String fileName(String system) {
        return system.equals("windows") ? "fourd_jdbc.dll"
                : system.equals("osx") ? "libfourd_jdbc.dylib" : "libfourd_jdbc.so";
    }
}
