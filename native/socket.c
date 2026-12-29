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

#include <stdio.h>
#include <string.h>

#ifdef _WIN32
# include <windows.h>
# include <ws2tcpip.h>
# define LAST_ERROR() WSAGetLastError()
# define IN_PROGRESS(e) ((e) == WSAEWOULDBLOCK || (e) == WSAEINPROGRESS)
# define TIMED_OUT WSAETIMEDOUT
#else
# include <dlfcn.h>
# include <errno.h>
# include <fcntl.h>
# include <netdb.h>
# include <netinet/in.h>
# include <netinet/tcp.h>
# include <poll.h>
# include <sys/socket.h>
# include <sys/time.h>
# include <time.h>
# include <unistd.h>
# define LAST_ERROR() errno
# define IN_PROGRESS(e) ((e) == EINPROGRESS || (e) == EINTR)
# define TIMED_OUT ETIMEDOUT
#endif

static int64_t now_ms(void)
{
#ifdef _WIN32
	return (int64_t)GetTickCount64();
#else
	struct timespec t;

	clock_gettime(CLOCK_MONOTONIC, &t);
	return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
#endif
}

static int set_blocking(SOCKET s, int blocking)
{
#ifdef _WIN32
	u_long mode = !blocking;

	return ioctlsocket(s, FIONBIO, &mode) == 0;
#else
	int flags = fcntl(s, F_GETFL, 0);

	return flags >= 0 && fcntl(s, F_SETFL, blocking ? flags & ~O_NONBLOCK : flags | O_NONBLOCK) == 0;
#endif
}

/* Waits for the end of a connect(): 0, or the error. */
static int wait_connected(SOCKET s, int64_t deadline)
{
	int error = 0;
	socklen_t size = sizeof(error);
	int ready;

#ifdef _WIN32
	/* WSAPoll() of older versions does not report a refused connection. An
	 * fd_set is a list here, so the value of the handle does not matter. */
	fd_set writable, failed;
	struct timeval t;
	int64_t left = deadline - now_ms();

	if (left < 0) {
		left = 0;
	}
	FD_ZERO(&writable);
	FD_ZERO(&failed);
	FD_SET(s, &writable);
	FD_SET(s, &failed);
	t.tv_sec = (long)(left / 1000);
	t.tv_usec = (long)(left % 1000 * 1000);
	ready = select(0, NULL, &writable, &failed, &t);
#else
	do {
		struct pollfd p = {0};
		int64_t left = deadline - now_ms();

		p.fd = s;
		p.events = POLLOUT;
		ready = poll(&p, 1, left < 0 ? 0 : left > 1000000000 ? 1000000000 : (int)left);
	} while (ready < 0 && errno == EINTR);
#endif
	if (ready == 0) {
		return TIMED_OUT;
	}
	if (ready < 0 || getsockopt(s, SOL_SOCKET, SO_ERROR, (char *)&error, &size) != 0) {
		return LAST_ERROR();
	}
	return error;
}

SOCKET socket_connect(const char *host, unsigned int port, unsigned int milliseconds, char *message, size_t size)
{
	struct addrinfo hints = {0}, *addresses = NULL, *a;
	int64_t deadline = now_ms() + milliseconds + 1; /* now_ms() rounds down */
	char service[16];
	int error;

	hints.ai_family = AF_UNSPEC;
	hints.ai_socktype = SOCK_STREAM;
	hints.ai_protocol = IPPROTO_TCP;
	snprintf(service, sizeof(service), "%u", port);
	error = getaddrinfo(host, service, &hints, &addresses);
	if (error != 0) {
#ifdef _WIN32
		snprintf(message, size, "cannot resolve %s (error %d)", host, error);
#else
		snprintf(message, size, "cannot resolve %s: %s", host, gai_strerror(error));
#endif
		return INVALID_SOCKET;
	}
	for (a = addresses; a; a = a->ai_next) {
		SOCKET s = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
		int one = 1;

		if (s == INVALID_SOCKET) {
			error = LAST_ERROR();
			continue;
		}
#ifndef _WIN32
		fcntl(s, F_SETFD, FD_CLOEXEC);
#endif
		error = set_blocking(s, 0) ? 0 : LAST_ERROR();
		if (!error && connect(s, a->ai_addr, (socklen_t)a->ai_addrlen) != 0) {
			error = LAST_ERROR();
			if (IN_PROGRESS(error)) {
				error = wait_connected(s, deadline);
			}
		}
		if (!error && !set_blocking(s, 1)) {
			error = LAST_ERROR();
		}
		if (!error) {
			setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof(one));
			freeaddrinfo(addresses);
			return s;
		}
		closesocket(s);
	}
	freeaddrinfo(addresses);
	if (error == TIMED_OUT) {
		snprintf(message, size, "cannot connect to %s:%u in time (socket error 10060)", host, port);
	} else {
		snprintf(message, size, "cannot connect to %s:%u (socket error %d)", host, port, error);
	}
	return INVALID_SOCKET;
}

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
