/*
 * fourd-jdbc - the functions behind io.github.miyako.fourd.Native.
 *
 * Everything returns one byte array, so that Java needs a single JNI call per
 * request and none per cell. It starts with 0, or with 1 and an error. Java
 * makes sure that only one thread at a time uses a connection; `abort` is the
 * exception and touches nothing but the duplicated socket.
 *
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
#include "bridge.h"

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#define NATIVE(name) JNIEXPORT JNICALL Java_io_github_miyako_fourd_Native_##name

typedef struct {
	FOURD *server;
	SOCKET abort_socket;
	unsigned int read_timeout;
	FOURD_RESULT **results; /* a result is known to Java by its index + 1 */
	int result_count;
} session;

/* ------------------------------------------------------------------------ */
/* Arrays                                                                   */
/* ------------------------------------------------------------------------ */

static char *read_text(JNIEnv *env, jbyteArray array)
{
	jsize length;
	char *text;

	if (!array) {
		return NULL;
	}
	length = (*env)->GetArrayLength(env, array);
	text = malloc((size_t)length + 1);
	if (text) {
		(*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *)text);
		text[length] = '\0';
	}
	return text;
}

static void forget_text(char *text)
{
	volatile char *p = text;

	while (p && *p) {
		*p++ = '\0';
	}
	free(text);
}

/* NULL, with an OutOfMemoryError pending or not, if there is no memory. */
static jbyteArray send_reply(JNIEnv *env, reply *r)
{
	jbyteArray array = NULL;

	if (!r->failed) {
		array = (*env)->NewByteArray(env, (jsize)r->length);
		if (array) {
			(*env)->SetByteArrayRegion(env, array, 0, (jsize)r->length, (const jbyte *)r->data);
		}
	}
	reply_free(r);
	return array;
}

static jbyteArray send_ok(JNIEnv *env)
{
	reply r = {0};

	reply_u8(&r, 0);
	return send_reply(env, &r);
}

/* ------------------------------------------------------------------------ */
/* Errors                                                                   */
/* ------------------------------------------------------------------------ */

/* Not ERROR_…: windows.h has an ERROR_TIMEOUT. */
enum { FLAG_LOST = 1, FLAG_TIMEOUT = 2, FLAG_IN_ROWS = 4 };

static int starts_with(const char *text, const char *start)
{
	return strncmp(text, start, strlen(start)) == 0;
}

static jbyteArray send_error(JNIEnv *env, int64_t code, int flags, const char *message)
{
	reply r = {0};

	reply_u8(&r, 1);
	reply_i64(&r, code);
	reply_u8(&r, (unsigned int)flags);
	reply_text(&r, message);
	return send_reply(env, &r);
}

static void clear_error(session *s)
{
	s->server->error_code = 0;
	s->server->error_string[0] = '\0';
}

static jbyteArray send_server_error(JNIEnv *env, session *s)
{
	int64_t code = s->server->error_code;
	const char *message = s->server->error_string;
	int flags = 0;

	/* -1 is the library's own number: network failures and malformed replies.
	 * After 3000 to 3014 the server takes the parameters it has not read for
	 * the next command; 3005, an unknown statement, is harmless. After an
	 * error in a cell the rest of the page is left unread. */
	if (code == -1 || !s->server->connected || (code >= 3000 && code <= 3014 && code != 3005)
			|| starts_with(message, "server reported an error for")) {
		flags |= FLAG_LOST;
		if (s->read_timeout > 0 && !socket_is_readable(s->abort_socket)) {
			flags |= FLAG_TIMEOUT;
		}
	} else if (starts_with(message, "4D SQL server failed to send row")) {
		flags |= FLAG_IN_ROWS;
	}
	return send_error(env, code, flags, message);
}

/* ------------------------------------------------------------------------ */
/* Results                                                                  */
/* ------------------------------------------------------------------------ */

static int keep_result(session *s, FOURD_RESULT *result)
{
	FOURD_RESULT **grown;
	int i;

	for (i = 0; i < s->result_count; i++) {
		if (!s->results[i]) {
			s->results[i] = result;
			return i + 1;
		}
	}
	grown = realloc(s->results, ((size_t)s->result_count * 2 + 8) * sizeof(*grown));
	if (!grown) {
		return 0;
	}
	s->results = grown;
	memset(grown + s->result_count, 0, ((size_t)s->result_count + 8) * sizeof(*grown));
	s->result_count = s->result_count * 2 + 8;
	s->results[i] = result;
	return i + 1;
}

static FOURD_RESULT *find_result(session *s, jint number)
{
	return number > 0 && number <= s->result_count ? s->results[number - 1] : NULL;
}

/* Frees the result and, if possible, tells the server. */
static int close_result(session *s, FOURD_RESULT *result)
{
	int status = FOURD_OK;

	if (result->id_statement != 0 && s->server->connected) {
		status = fourd_close_statement(result);
	}
	result->id_statement = 0; /* or the library may ask the server again */
	fourd_free_result(result);
	return status;
}

static int is_last_page(const FOURD_RESULT *result)
{
	return (uint64_t)result->first_row + result->row_count_sent >= result->row_count;
}

/* The number of rows, then for each cell 0 for NULL, or 1 and the value. */
static void write_page(reply *r, const FOURD_RESULT *result)
{
	size_t cells = (size_t)result->row_count_sent * result->row_type.nbColumn;
	size_t i;

	reply_i32(r, (int32_t)result->row_count_sent);
	for (i = 0; i < cells && !r->failed; i++) {
		const FOURD_ELEMENT *cell = &result->elmt[i];

		if (cell->null || !cell->pValue) {
			reply_u8(r, 0);
			continue;
		}
		reply_u8(r, 1);
		switch (cell->type) {
			case VK_BOOLEAN:
			case VK_BYTE:
			case VK_WORD:
				reply_bytes(r, cell->pValue, 2);
				break;
			case VK_LONG:
				reply_bytes(r, cell->pValue, 4);
				break;
			case VK_LONG8:
			case VK_DURATION:
			case VK_REAL:
				reply_bytes(r, cell->pValue, 8);
				break;
			case VK_TIME:
			case VK_TIMESTAMP: {
				const FOURD_TIMESTAMP *t = cell->pValue;

				reply_bytes(r, &t->year, 2);
				reply_u8(r, (unsigned char)t->mounth);
				reply_u8(r, (unsigned char)t->day);
				reply_i32(r, (int32_t)t->milli);
				break;
			}
			case VK_STRING:
			case VK_TEXT: {
				const FOURD_STRING *text = cell->pValue;

				reply_i32(r, text->length * 2);
				reply_bytes(r, text->data, (size_t)text->length * 2);
				break;
			}
			case VK_BLOB:
			case VK_IMAGE:
			case VK_BLOB_OBJ: {
				const FOURD_BLOB *blob = cell->pValue;

				reply_i32(r, blob->length);
				reply_bytes(r, blob->data, (size_t)blob->length);
				break;
			}
			default:
				reply_i32(r, 0); /* VK_FLOAT; Java refuses to read it */
		}
	}
}

/* ------------------------------------------------------------------------ */
/* Parameters                                                               */
/* ------------------------------------------------------------------------ */

typedef struct {
	const unsigned char *data;
	size_t left;
} parameters;

static const void *take(parameters *p, size_t length)
{
	const void *start = p->data;

	if (length > p->left) {
		return NULL;
	}
	p->data += length;
	p->left -= length;
	return start;
}

static int take_i32(parameters *p, int32_t *value)
{
	const void *bytes = take(p, sizeof(*value));

	if (bytes) {
		memcpy(value, bytes, sizeof(*value));
	}
	return bytes != NULL;
}

/* A sequence of types and values, laid out as in write_page(). */
static int bind_parameters(FOURD_STATEMENT *statement, parameters *p)
{
	unsigned int index = 0;

	while (p->left > 0) {
		union {
			FOURD_LONG8 align;
			unsigned char bytes[8];
			FOURD_TIMESTAMP timestamp;
			FOURD_STRING string;
			FOURD_BLOB blob;
		} value;
		const void *bytes;
		int32_t type, length;
		size_t size;

		if (!take_i32(p, &type)) {
			return 0;
		}
		switch (type) {
			case VK_STRING:
			case VK_BLOB:
				if (!take_i32(p, &length) || length < 0 || !(bytes = take(p, (size_t)length))) {
					return 0;
				}
				if (type == VK_STRING) {
					value.string.length = length / 2;
					value.string.data = (unsigned char *)bytes;
				} else {
					value.blob.length = length;
					value.blob.data = (void *)bytes;
				}
				break;
			case VK_TIMESTAMP:
				if (!(bytes = take(p, 8))) {
					return 0;
				}
				memcpy(&value.timestamp.year, bytes, 2);
				value.timestamp.mounth = ((const char *)bytes)[2];
				value.timestamp.day = ((const char *)bytes)[3];
				memcpy(&value.timestamp.milli, (const char *)bytes + 4, 4);
				break;
			default:
				size = type == VK_BOOLEAN ? 2 : type == VK_LONG ? 4
					: type == VK_LONG8 || type == VK_REAL || type == VK_DURATION ? 8 : 0;
				if (size == 0 || !(bytes = take(p, size))) {
					return 0;
				}
				memcpy(value.bytes, bytes, size);
		}
		if (fourd_bind_param(statement, index++, (FOURD_TYPE)type, &value) != FOURD_OK) {
			return 0;
		}
	}
	return 1;
}

/* ------------------------------------------------------------------------ */
/* Native methods                                                           */
/* ------------------------------------------------------------------------ */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
	(void)vm;
	(void)reserved;
	library_stay_loaded();
	return JNI_VERSION_1_8;
}

static void free_session(session *s, int log_out)
{
	int i;

	for (i = 0; i < s->result_count; i++) {
		if (s->results[i]) {
			s->results[i]->id_statement = 0; /* they end with the session */
			fourd_free_result(s->results[i]);
		}
	}
	free(s->results);
	if (s->server) {
		if (!log_out) {
			internals_disconnect(s->server);
		}
		fourd_free(s->server); /* logs out if still connected */
	}
	if (s->abort_socket != INVALID_SOCKET) {
		closesocket(s->abort_socket);
	}
	free(s);
}

jbyteArray NATIVE(connect)(JNIEnv *env, jclass class, jbyteArray host, jint port, jbyteArray user,
	jbyteArray password, jbyteArray image_types, jint connect_timeout, jint read_timeout, jint tls_mode,
	jbyteArray tls_ca, jbyteArray tls_cert, jbyteArray tls_key, jbyteArray tls_hostname)
{
	connect_settings settings = {0};
	jbyteArray answer;
	session *s = calloc(1, sizeof(*s));
	char *texts[8];

	(void)class;
	settings.host = texts[0] = read_text(env, host);
	settings.user = texts[1] = read_text(env, user);
	settings.password = texts[2] = read_text(env, password);
	settings.image_types = texts[3] = read_text(env, image_types);
	settings.tls_ca = texts[4] = read_text(env, tls_ca);
	settings.tls_cert = texts[5] = read_text(env, tls_cert);
	settings.tls_key = texts[6] = read_text(env, tls_key);
	settings.tls_hostname = texts[7] = read_text(env, tls_hostname);
	settings.port = (unsigned int)port;
	settings.connect_timeout_ms = (unsigned int)connect_timeout;
	settings.tls_mode = tls_mode;

	if (s) {
		s->abort_socket = INVALID_SOCKET;
		s->server = fourd_init();
	}
	if (!s || !s->server || !settings.host || !settings.user || !settings.password || !settings.image_types) {
		answer = send_error(env, 0, 0, "cannot initialize the 4D SQL client library");
	} else if (internals_connect(s->server, &settings) != FOURD_OK) {
		answer = send_error(env, s->server->error_code, FLAG_LOST, s->server->error_string);
	} else if ((s->abort_socket = socket_duplicate(s->server->socket)) == INVALID_SOCKET) {
		answer = send_error(env, 0, FLAG_LOST, "cannot duplicate the socket");
	} else {
		reply r = {0};

		s->read_timeout = (unsigned int)read_timeout;
		socket_set_timeout(s->server->socket, s->read_timeout);
		reply_u8(&r, 0);
		reply_i64(&r, (int64_t)(intptr_t)s);
		reply_u8(&r, fourd_is_tls_active(s->server) != 0);
		answer = send_reply(env, &r);
		if (answer) {
			s = NULL; /* Java's now */
		}
	}
	if (s) {
		free_session(s, 0);
	}
	for (port = 0; port < 8; port++) {
		forget_text(texts[port]);
	}
	return answer;
}

jbyteArray NATIVE(execute)(JNIEnv *env, jclass class, jlong handle, jbyteArray sql,
	jbyteArray parameter_bytes, jint page_size)
{
	session *s = (session *)(intptr_t)handle;
	char *text = read_text(env, sql);
	char *values = read_text(env, parameter_bytes);
	FOURD_STATEMENT *statement = text ? fourd_prepare_statement(s->server, text) : NULL;
	FOURD_RESULT *result = NULL;
	parameters p = {0};
	reply r = {0};
	int status = FOURD_OK;
	int bound;
	int i;

	(void)class;
	p.data = (const unsigned char *)values;
	p.left = values ? (size_t)(*env)->GetArrayLength(env, parameter_bytes) : 0;
	bound = statement && bind_parameters(statement, &p);
	if (bound) {
		internals_set_page_size(s->server, (unsigned int)page_size);
		clear_error(s);
		result = fourd_exec_statement(statement);
	}
	fourd_free_statement(statement);
	free(values);
	free(text);
	if (!bound) {
		return send_error(env, 0, 0, "not enough memory for the statement");
	}
	if (!result) {
		return send_server_error(env, s);
	}

	reply_u8(&r, 0);
	if (result->resultType != RESULT_SET) {
		reply_i32(&r, -1);
		reply_i64(&r, fourd_affected_rows(s->server));
		status = close_result(s, result);
	} else {
		int columns = fourd_num_columns(result);
		int whole = is_last_page(result);
		int32_t number;

		reply_i32(&r, 0); /* the number, see below */
		reply_i64(&r, fourd_num_rows(result));
		reply_i32(&r, columns);
		for (i = 0; i < columns; i++) {
			reply_i32(&r, (int32_t)fourd_get_column_type(result, (unsigned int)i));
			reply_text(&r, fourd_get_column_name(result, (unsigned int)i));
		}
		write_page(&r, result);
		number = whole || r.failed ? 0 : keep_result(s, result);
		if (number == 0) {
			r.failed = r.failed || !whole;
			status = close_result(s, result);
		}
		if (!r.failed) {
			memcpy(r.data + 1, &number, sizeof(number));
		}
	}
	if (status != FOURD_OK && s->server->error_code == -1) {
		reply_free(&r);
		return send_server_error(env, s);
	}
	return send_reply(env, &r);
}

jbyteArray NATIVE(fetch)(JNIEnv *env, jclass class, jlong handle, jint number, jint page_size)
{
	session *s = (session *)(intptr_t)handle;
	FOURD_RESULT *result = find_result(s, number);
	reply r = {0};
	int last;

	(void)class;
	if (!result) {
		return send_error(env, 0, 0, "the result is closed");
	}
	internals_set_page_size(s->server, (unsigned int)page_size);
	clear_error(s);
	/* Stepping past the last row in memory makes the library ask for more. */
	result->numRow = (int)(result->first_row + result->row_count_sent) - 1;
	if (fourd_next_row(result) != 1 || result->row_count_sent == 0) {
		s->results[number - 1] = NULL;
		if (s->server->error_code == 0) {
			fourd_free_result(result);
			return send_error(env, -1, FLAG_LOST, "the server sent fewer rows than it announced");
		}
		{
			jbyteArray answer = send_server_error(env, s);

			close_result(s, result);
			return answer;
		}
	}
	last = is_last_page(result);
	reply_u8(&r, 0);
	reply_u8(&r, (unsigned int)last);
	write_page(&r, result);
	if (last) {
		s->results[number - 1] = NULL;
		if (close_result(s, result) != FOURD_OK && s->server->error_code == -1) {
			reply_free(&r);
			return send_server_error(env, s);
		}
	}
	return send_reply(env, &r);
}

jbyteArray NATIVE(closeResult)(JNIEnv *env, jclass class, jlong handle, jint number)
{
	session *s = (session *)(intptr_t)handle;
	FOURD_RESULT *result = find_result(s, number);

	(void)class;
	if (result) {
		s->results[number - 1] = NULL;
		if (close_result(s, result) != FOURD_OK && s->server->error_code != 3005) {
			return send_server_error(env, s);
		}
	}
	return send_ok(env);
}

void NATIVE(setReadTimeout)(JNIEnv *env, jclass class, jlong handle, jint milliseconds)
{
	session *s = (session *)(intptr_t)handle;

	(void)env;
	(void)class;
	s->read_timeout = (unsigned int)milliseconds;
	if (s->server->connected) {
		socket_set_timeout(s->server->socket, s->read_timeout);
	}
}

/* The server only ever answers, so an idle connection has nothing to read. If
 * it does, it was closed or has lost its place. */
jboolean NATIVE(isIdle)(JNIEnv *env, jclass class, jlong handle)
{
	session *s = (session *)(intptr_t)handle;

	(void)env;
	(void)class;
	return s->server->connected && !socket_is_readable(s->server->socket) ? JNI_TRUE : JNI_FALSE;
}

void NATIVE(abort)(JNIEnv *env, jclass class, jlong handle)
{
	(void)env;
	(void)class;
	socket_shut_down(((session *)(intptr_t)handle)->abort_socket);
}

void NATIVE(close)(JNIEnv *env, jclass class, jlong handle, jboolean log_out)
{
	(void)env;
	(void)class;
	free_session((session *)(intptr_t)handle, log_out);
}

jbyteArray NATIVE(libraryVersion)(JNIEnv *env, jclass class)
{
	reply r = {0};
	const char *version = fourd_library_version();

	(void)class;
	reply_bytes(&r, version, strlen(version));
	return send_reply(env, &r);
}
