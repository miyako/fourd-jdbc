/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One daemon thread for all time limits. It ends when idle, so that it does not hold on to a class loader. */
final class Watchdog {
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "fourd-jdbc-timeouts");
        thread.setDaemon(true);
        thread.setContextClassLoader(null);
        return thread;
    });

    static {
        TIMER.setKeepAliveTime(5, TimeUnit.SECONDS);
        TIMER.allowCoreThreadTimeOut(true);
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private Watchdog() {
    }

    static Future<?> after(long milliseconds, Runnable action) {
        return TIMER.schedule(action, milliseconds, TimeUnit.MILLISECONDS);
    }
}
