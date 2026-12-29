/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.SQLException;
import java.time.LocalTime;

/** A 4D time: any number of milliseconds, also more than a day or less than nothing. */
final class Span {
    private static final long DAY = 86_400_000;
    final long milliseconds;

    Span(long milliseconds) {
        this.milliseconds = milliseconds;
    }

    LocalTime time() throws SQLException {
        if (milliseconds < 0 || milliseconds >= DAY) {
            throw Errors.of("22008", "The time " + this
                    + " is not a time of day; read it as text or as java.time.Duration");
        }
        return LocalTime.ofNanoOfDay(milliseconds * 1_000_000);
    }

    @Override
    public String toString() {
        long ms = Math.abs(milliseconds);
        String text = String.format("%s%02d:%02d:%02d", milliseconds < 0 ? "-" : "", ms / 3_600_000,
                ms / 60_000 % 60, ms / 1000 % 60);
        return ms % 1000 == 0 ? text : text + String.format(".%03d", ms % 1000);
    }
}
