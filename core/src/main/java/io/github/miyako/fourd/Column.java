/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

/** A column of a result. */
final class Column {
    final String label;
    final WireType type;

    Column(String label, WireType type) {
        this.label = label;
        this.type = type;
    }

    static Column[] of(Object... labelsAndTypes) {
        Column[] columns = new Column[labelsAndTypes.length / 2];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = new Column((String) labelsAndTypes[i * 2], (WireType) labelsAndTypes[i * 2 + 1]);
        }
        return columns;
    }
}
