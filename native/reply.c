/*
 * fourd-jdbc - a growing buffer.
 *
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
#include "bridge.h"

#include <stdlib.h>
#include <string.h>

#define LARGEST_ARRAY ((size_t)INT32_MAX - 16)

void reply_bytes(reply *r, const void *data, size_t length)
{
	if (r->failed || length == 0) {
		return;
	}
	if (length > LARGEST_ARRAY - r->length) {
		r->failed = 1;
		return;
	}
	if (r->length + length > r->capacity) {
		size_t capacity = r->capacity ? r->capacity : 1024;
		unsigned char *grown;

		while (capacity < r->length + length) {
			capacity *= 2;
		}
		grown = realloc(r->data, capacity);
		if (!grown) {
			r->failed = 1;
			return;
		}
		r->data = grown;
		r->capacity = capacity;
	}
	memcpy(r->data + r->length, data, length);
	r->length += length;
}

/* Every supported platform is little endian, like the protocol. */
void reply_u8(reply *r, unsigned int value)
{
	unsigned char byte = (unsigned char)value;

	reply_bytes(r, &byte, 1);
}

void reply_i32(reply *r, int32_t value)
{
	reply_bytes(r, &value, sizeof(value));
}

void reply_i64(reply *r, int64_t value)
{
	reply_bytes(r, &value, sizeof(value));
}

void reply_text(reply *r, const char *text)
{
	size_t length = strlen(text);

	reply_i32(r, (int32_t)length);
	reply_bytes(r, text, length);
}

void reply_reset(reply *r)
{
	r->length = 0;
	r->failed = 0;
}

void reply_free(reply *r)
{
	free(r->data);
	memset(r, 0, sizeof(*r));
}
