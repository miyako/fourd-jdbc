/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */

/** The JDBC driver for 4D. */
module io.github.miyako.fourd.jdbc {
    requires transitive java.sql;

    exports io.github.miyako.fourd;

    provides java.sql.Driver with io.github.miyako.fourd.FourdDriver;
}
