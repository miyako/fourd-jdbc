/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.util.Locale;

/** In the order of the native library's constants. */
enum SslMode {
    DISABLED, PREFERRED, REQUIRED, VERIFY_CA, VERIFY_FULL;

    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Null if there is no such mode. Accepts libpq's names as well. */
    static SslMode of(String text) {
        String name = text.toUpperCase(Locale.ROOT).replace('-', '_');
        switch (name) {
            case "DISABLE": return DISABLED;
            case "PREFER": return PREFERRED;
            case "REQUIRE": return REQUIRED;
            default:
                for (SslMode mode : values()) {
                    if (mode.name().equals(name)) {
                        return mode;
                    }
                }
                return null;
        }
    }
}
