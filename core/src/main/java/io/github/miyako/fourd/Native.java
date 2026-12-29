/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

/**
 * The C functions, see {@code native/jni.c}. Each takes a handle that must be alive; {@link Session}
 * takes care of that. The arrays they return start with 0, or with 1 and an error.
 */
final class Native {
    static {
        NativeLibrary.load();
    }

    private Native() {
    }

    /** Text is UTF-8. */
    static native byte[] connect(byte[] host, int port, byte[] user, byte[] password, byte[] imageTypes,
            int connectTimeout, int readTimeout, int tlsMode, byte[] tlsCa, byte[] tlsCert, byte[] tlsKey,
            byte[] tlsHostname);

    static native byte[] execute(long session, byte[] sql, byte[] parameters, int pageSize);

    static native byte[] fetch(long session, int result, int pageSize);

    static native byte[] closeResult(long session, int result);

    static native void setReadTimeout(long session, int milliseconds);

    static native boolean isIdle(long session);

    /** The only function that may be called while another thread uses the session. */
    static native void abort(long session);

    static native void close(long session, boolean logOut);

    static native byte[] libraryVersion();
}
