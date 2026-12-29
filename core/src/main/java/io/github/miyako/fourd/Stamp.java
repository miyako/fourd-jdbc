/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/** A 4D date with its time of day in milliseconds, which is normally 0. */
final class Stamp {
    final LocalDate date;
    final int milliseconds;

    Stamp(LocalDate date, int milliseconds) {
        this.date = date;
        this.milliseconds = milliseconds;
    }

    /** Null for 4D's empty date, and for what is no date at all. */
    static Stamp of(int year, int month, int day, int milliseconds) {
        try {
            return new Stamp(LocalDate.of(year, month, day), milliseconds);
        } catch (DateTimeException e) {
            return null;
        }
    }

    static Stamp of(LocalDateTime time) {
        return new Stamp(time.toLocalDate(), (int) (time.toLocalTime().toNanoOfDay() / 1_000_000));
    }

    LocalDateTime dateTime() {
        return date.atStartOfDay().plusNanos(milliseconds * 1_000_000L);
    }

    LocalTime time() {
        return dateTime().toLocalTime();
    }

    @Override
    public String toString() {
        return milliseconds == 0 ? date.toString() : date + " " + new Span(milliseconds);
    }
}
