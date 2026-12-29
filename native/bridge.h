/*
 * fourd-jdbc - the C side of a connection.
 *
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
#ifndef FOURD_JDBC_BRIDGE_H
#define FOURD_JDBC_BRIDGE_H

#include "fourd.h"

#include <stddef.h>
#include <stdint.h>

/* ---- reply.c: what is handed to Java, little endian ---- */
typedef struct {
	unsigned char *data;
	size_t length;
	size_t capacity;
	int failed; /* out of memory, or more than a Java array can hold */
} reply;

void reply_bytes(reply *r, const void *data, size_t length);
void reply_u8(reply *r, unsigned int value);
void reply_i32(reply *r, int32_t value);
void reply_i64(reply *r, int64_t value);
void reply_text(reply *r, const char *text);
void reply_reset(reply *r);
void reply_free(reply *r);

/* ---- internals.c: everything that needs the library's private header ---- */
typedef struct {
	const char *host;
	unsigned int port;
	const char *user;
	const char *password;
	const char *image_types;
	unsigned int connect_timeout_ms;
	int tls_mode;
	const char *tls_ca;
	const char *tls_cert;
	const char *tls_key;
	const char *tls_hostname;
} connect_settings;

int internals_connect(FOURD *cnx, const connect_settings *settings);
void internals_set_page_size(FOURD *cnx, unsigned int rows);
void internals_disconnect(FOURD *cnx);

/* ---- socket.c ---- */
/* Connects within the time limit, all addresses of the host together. Returns
 * INVALID_SOCKET and a message on failure. */
SOCKET socket_connect(const char *host, unsigned int port, unsigned int milliseconds, char *message, size_t size);
void socket_set_timeout(SOCKET s, unsigned int milliseconds);
/* A second handle for the same connection, so that another thread can end the
 * connection without knowing whether the library has closed its own handle. */
SOCKET socket_duplicate(SOCKET s);
void socket_shut_down(SOCKET s);
/* Something can be read, be it data or the end of the stream. */
int socket_is_readable(SOCKET s);
/* On macOS and Linux nothing unloads us; see there. */
void library_stay_loaded(void);

#endif
