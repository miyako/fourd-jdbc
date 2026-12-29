/*
 * fourd-jdbc - what differs between operating systems.
 *
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
#if defined(__linux__) && !defined(_GNU_SOURCE)
# define _GNU_SOURCE
#endif
#include "bridge.h"

#ifdef _WIN32
# include <windows.h>
#else
# include <dlfcn.h>
# include <poll.h>
# include <sys/time.h>
#endif

void socket_set_timeout(SOCKET s, unsigned int milliseconds)
{
#ifdef _WIN32
	DWORD timeout = milliseconds;
#else
	struct timeval timeout;

	timeout.tv_sec = (time_t)(milliseconds / 1000);
	timeout.tv_usec = (suseconds_t)(milliseconds % 1000 * 1000);
#endif
	setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout, sizeof(timeout));
	setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, (const char *)&timeout, sizeof(timeout));
}

SOCKET socket_duplicate(SOCKET s)
{
#ifdef _WIN32
	WSAPROTOCOL_INFOW info;

	if (WSADuplicateSocketW(s, GetCurrentProcessId(), &info) != 0) {
		return INVALID_SOCKET;
	}
	return WSASocketW(FROM_PROTOCOL_INFO, FROM_PROTOCOL_INFO, FROM_PROTOCOL_INFO, &info, 0, WSA_FLAG_OVERLAPPED);
#else
	return dup(s);
#endif
}

void socket_shut_down(SOCKET s)
{
	if (s == INVALID_SOCKET) {
		return;
	}
#ifdef _WIN32
	shutdown(s, SD_BOTH);
	CancelIoEx((HANDLE)s, NULL); /* a recv() that is already waiting */
#else
	shutdown(s, SHUT_RDWR);
#endif
}

int socket_is_readable(SOCKET s)
{
#ifdef _WIN32
	WSAPOLLFD p = {0};

	p.fd = s;
	p.events = POLLRDNORM;
	return WSAPoll(&p, 1, 0) != 0;
#else
	struct pollfd p = {0};

	p.fd = s;
	p.events = POLLIN;
	return poll(&p, 1, 0) != 0;
#endif
}

/* OpenSSL leaves clean-up functions with the threads that used it and with the
 * process. If the JVM unloaded this library together with its class loader,
 * they would run into unmapped memory. */
void library_stay_loaded(void)
{
#ifdef _WIN32
	HMODULE module;

	GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
		(LPCWSTR)(void *)&library_stay_loaded, &module);
#else
	Dl_info info;

	if (dladdr((void *)&library_stay_loaded, &info) && info.dli_fname) {
		(void)dlopen(info.dli_fname, RTLD_NOW | RTLD_NOLOAD | RTLD_NODELETE);
	}
#endif
}
