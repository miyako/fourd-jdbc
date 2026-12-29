/*
 * fourd-jdbc - the one file that uses SQLlib_4D's private header.
 *
 * The public API cannot say which picture formats are wanted, change the page
 * size of an open connection, or drop a connection without a logout. It also
 * connects with select(), which writes past the end of its fd_set if the
 * process has 1024 or more files open.
 *
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
#include "bridge.h"
#include "fourd_int.h"

static char *copy_text(const char *text)
{
	size_t size = strlen(text) + 1;
	char *copy = malloc(size);

	return copy ? memcpy(copy, text, size) : NULL;
}

static int open_socket(FOURD *cnx, const connect_settings *s)
{
	char message[512];

	cnx->socket = socket_connect(s->host, s->port, s->connect_timeout_ms, message, sizeof(message));
	cnx->connected = cnx->socket != INVALID_SOCKET;
	if (!cnx->connected) {
		fourd_set_error(cnx, -1, message);
		return FOURD_ERROR;
	}
	socket_set_timeout(cnx->socket, s->connect_timeout_ms);
	return FOURD_OK;
}

/* What fourd_connect_ex() does, with the picture formats of our choice and a
 * time limit on the login. */
int internals_connect(FOURD *cnx, const connect_settings *s)
{
	FOURD_INTERNAL *internal = fourd_internal(cnx);
	int status;

	internal->port = s->port;
	internal->host = copy_text(s->host);
	internal->tls_hostname = s->tls_hostname ? copy_text(s->tls_hostname) : NULL;
	if (!internal->host || (s->tls_hostname && !internal->tls_hostname)) {
		fourd_set_error(cnx, -1, "out of memory");
		return FOURD_ERROR;
	}
	snprintf(internal->protocol_version, sizeof(internal->protocol_version), "13.0");
	internal->options.protocol_version = internal->protocol_version;
	internal->options.connect_timeout_ms = s->connect_timeout_ms;
	internal->options.tls_mode = (FOURD_TLS_MODE)s->tls_mode;
	internal->options.tls_ca_file = s->tls_ca;
	internal->options.tls_cert_file = s->tls_cert;
	internal->options.tls_key_file = s->tls_key;
	internal->options.tls_hostname = internal->tls_hostname;

	status = open_socket(cnx, s);
	if (status == FOURD_OK && s->tls_mode != FOURD_TLS_DISABLED) {
		status = fourd_tls_start(cnx, (FOURD_TLS_MODE)s->tls_mode);
		if (status != FOURD_OK && s->tls_mode == FOURD_TLS_PREFERRED) {
			fourd_socket_disconnect(cnx);
			fourd_set_error(cnx, 0, "");
			status = open_socket(cnx, s);
		}
		if (status == FOURD_OK) {
			socket_set_timeout(cnx->socket, s->connect_timeout_ms); /* the handshake took it off */
		}
	}
	if (status == FOURD_OK) {
		status = fourd_protocol_login(cnx, s->user, s->password, s->image_types);
	}
	if (status != FOURD_OK) {
		fourd_socket_disconnect(cnx);
	}
	/* These belong to the caller. */
	internal->options.tls_ca_file = NULL;
	internal->options.tls_cert_file = NULL;
	internal->options.tls_key_file = NULL;
	return status;
}

void internals_set_page_size(FOURD *cnx, unsigned int rows)
{
	fourd_internal(cnx)->options.fetch_page_size = rows;
}

void internals_disconnect(FOURD *cnx)
{
	if (cnx->connected) {
		fourd_socket_disconnect(cnx);
	}
}
