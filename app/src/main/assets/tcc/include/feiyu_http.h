#ifndef FEIYU_HTTP_H
#define FEIYU_HTTP_H

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

typedef struct {
    const char *name;
    const char *value;
} feiyu_http_header;

typedef struct {
    const char *method;
    const char *url;
    const feiyu_http_header *headers;
    size_t header_count;
    const void *body;
    size_t body_size;
    unsigned timeout_ms;
    const char *ca_pem; /* PEM certificate contents, or NULL for Android system trust. */
} feiyu_http_options;

typedef size_t (*feiyu_http_write_fn)(const void *, size_t, void *);

enum {
    FEIYU_HTTP_OK = 0,
    FEIYU_HTTP_ARGUMENT = -1,
    FEIYU_HTTP_BRIDGE = -2,
    FEIYU_HTTP_TLS = -3,
    FEIYU_HTTP_TIMEOUT = -4,
    FEIYU_HTTP_NETWORK = -5,
    FEIYU_HTTP_LIMIT = -6,
    FEIYU_HTTP_WRITE = -7
};

static inline const char *feiyu_http_strerror(int result) {
    switch (result) {
    case FEIYU_HTTP_OK: return "OK";
    case FEIYU_HTTP_ARGUMENT: return "Invalid HTTPS request";
    case FEIYU_HTTP_BRIDGE: return "C HTTPS bridge unavailable or interrupted";
    case FEIYU_HTTP_TLS: return "HTTPS certificate or TLS validation failed";
    case FEIYU_HTTP_TIMEOUT: return "HTTPS request timed out";
    case FEIYU_HTTP_NETWORK: return "HTTPS connection failed";
    case FEIYU_HTTP_LIMIT: return "HTTPS request or response exceeded its size limit";
    case FEIYU_HTTP_WRITE: return "HTTPS response callback stopped the transfer";
    default: return "Unknown HTTPS error";
    }
}

#ifdef __FEIYU_HTTP_SOCKET

static inline int64_t feiyu_http_monotonic_ms(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static inline int feiyu_http_wait(int fd, short events, int64_t deadline) {
    struct pollfd descriptor = {fd, events, 0};
    for (;;) {
        int64_t now = feiyu_http_monotonic_ms();
        if (now < 0) return FEIYU_HTTP_BRIDGE;
        if (now >= deadline) return FEIYU_HTTP_TIMEOUT;
        int ready = poll(&descriptor, 1, (int)(deadline - now));
        if (ready > 0) return FEIYU_HTTP_OK;
        if (ready == 0) return FEIYU_HTTP_TIMEOUT;
        if (errno != EINTR) return FEIYU_HTTP_BRIDGE;
    }
}

static inline int feiyu_http_send(int fd, const void *value, size_t size, int64_t deadline) {
    const unsigned char *bytes = value;
    while (size != 0) {
        int result = feiyu_http_wait(fd, POLLOUT, deadline);
        if (result != 0) return result;
        ssize_t count = send(fd, bytes, size, MSG_NOSIGNAL);
        if (count < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (count <= 0) return FEIYU_HTTP_BRIDGE;
        bytes += count;
        size -= (size_t)count;
    }
    return FEIYU_HTTP_OK;
}

static inline int feiyu_http_receive(int fd, void *value, size_t size, int64_t deadline) {
    unsigned char *bytes = value;
    while (size != 0) {
        int result = feiyu_http_wait(fd, POLLIN, deadline);
        if (result != 0) return result;
        ssize_t count = recv(fd, bytes, size, 0);
        if (count < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (count <= 0) return FEIYU_HTTP_BRIDGE;
        bytes += count;
        size -= (size_t)count;
    }
    return FEIYU_HTTP_OK;
}

static inline int feiyu_http_send_int(int fd, uint32_t value, int64_t deadline) {
    unsigned char bytes[4] = {value >> 24, value >> 16, value >> 8, value};
    return feiyu_http_send(fd, bytes, sizeof(bytes), deadline);
}

static inline int feiyu_http_receive_int(int fd, int *value, int64_t deadline) {
    unsigned char bytes[4];
    int result = feiyu_http_receive(fd, bytes, sizeof(bytes), deadline);
    if (result != 0) return result;
    uint32_t bits = (uint32_t)bytes[0] << 24 | (uint32_t)bytes[1] << 16 |
                    (uint32_t)bytes[2] << 8 | (uint32_t)bytes[3];
    *value = bits <= INT_MAX ? (int)bits : -1 - (int)(UINT32_MAX - bits);
    return FEIYU_HTTP_OK;
}

static inline int feiyu_http_send_bytes(int fd, const void *value, size_t size, int64_t deadline) {
    int result = feiyu_http_send_int(fd, (uint32_t)size, deadline);
    return result != 0 ? result : feiyu_http_send(fd, value, size, deadline);
}

static inline int feiyu_http_send_request(int fd, const feiyu_http_options *options,
                                          int method, unsigned timeout_ms, int64_t deadline) {
    int result = feiyu_http_send_int(fd, 0x46485931, deadline);
    if (result == 0) result = feiyu_http_send_bytes(fd, options->url, strlen(options->url), deadline);
    if (result == 0) result = feiyu_http_send_int(fd, method, deadline);
    if (result == 0) result = feiyu_http_send_int(fd, timeout_ms, deadline);
    size_t ca_size = options->ca_pem == NULL ? 0 : strlen(options->ca_pem);
    if (result == 0) result = feiyu_http_send_bytes(fd, options->ca_pem, ca_size, deadline);
    if (result == 0) result = feiyu_http_send_int(fd, (uint32_t)options->header_count, deadline);
    for (size_t index = 0; result == 0 && index < options->header_count; ++index) {
        const feiyu_http_header *header = options->headers + index;
        result = feiyu_http_send_bytes(fd, header->name, strlen(header->name), deadline);
        if (result == 0) result = feiyu_http_send_bytes(fd, header->value, strlen(header->value), deadline);
    }
    if (result == 0) result = feiyu_http_send_bytes(fd, options->body, options->body_size, deadline);
    return result;
}

static inline int feiyu_http_receive_response(int fd, feiyu_http_write_fn write_body,
                                              void *userdata, int *http_status, int64_t deadline) {
    int status;
    int result = feiyu_http_receive_int(fd, &status, deadline);
    if (result != 0) return result;
    if (status < 0) return status;
    if (status < 100 || status > 599) return FEIYU_HTTP_BRIDGE;
    if (http_status != NULL) *http_status = status;
    unsigned char buffer[16384];
    for (;;) {
        int length;
        result = feiyu_http_receive_int(fd, &length, deadline);
        if (result != 0) return result;
        if (length <= 0) return length;
        if ((size_t)length > sizeof(buffer)) return FEIYU_HTTP_BRIDGE;
        result = feiyu_http_receive(fd, buffer, (size_t)length, deadline);
        if (result != 0) return result;
        if (write_body != NULL && write_body(buffer, (size_t)length, userdata) != (size_t)length) {
            return FEIYU_HTTP_WRITE;
        }
    }
}

#endif

static inline int feiyu_http_request(const feiyu_http_options *options, feiyu_http_write_fn write_body,
                                     void *userdata, int *http_status) {
    if (http_status != NULL) *http_status = 0;
#ifndef __FEIYU_HTTP_SOCKET
    (void)options;
    (void)write_body;
    (void)userdata;
    return FEIYU_HTTP_BRIDGE;
#else
    if (options == NULL || options->method == NULL || options->url == NULL ||
            (options->body == NULL && options->body_size != 0) ||
            (options->headers == NULL && options->header_count != 0)) return FEIYU_HTTP_ARGUMENT;
    int method;
    if (strcmp(options->method, "GET") == 0 && options->body_size == 0) method = 1;
    else if (strcmp(options->method, "POST") == 0) method = 2;
    else return FEIYU_HTTP_ARGUMENT;

    unsigned timeout_ms = options->timeout_ms == 0 ? 30000 : options->timeout_ms;
    if (timeout_ms > 120000) return FEIYU_HTTP_ARGUMENT;
    if (strnlen(options->url, 4097) > 4096 || options->header_count > 32 ||
            options->body_size > 4 * 1024 * 1024 ||
            (options->ca_pem != NULL && strnlen(options->ca_pem, 131073) > 131072)) {
        return FEIYU_HTTP_LIMIT;
    }
    for (size_t index = 0; index < options->header_count; ++index) {
        const feiyu_http_header *header = options->headers + index;
        if (header->name == NULL || header->value == NULL) return FEIYU_HTTP_ARGUMENT;
        if (strnlen(header->name, 129) > 128 || strnlen(header->value, 8193) > 8192) {
            return FEIYU_HTTP_LIMIT;
        }
    }

    struct sockaddr_un address = {0};
    const char name[] = __FEIYU_HTTP_SOCKET;
    if (sizeof(name) > sizeof(address.sun_path)) return FEIYU_HTTP_BRIDGE;
    address.sun_family = AF_UNIX;
    memcpy(address.sun_path + 1, name, sizeof(name) - 1);
    socklen_t address_size = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + sizeof(name));

    int64_t start = feiyu_http_monotonic_ms();
    if (start < 0) return FEIYU_HTTP_BRIDGE;
    int64_t deadline = start + timeout_ms;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return FEIYU_HTTP_BRIDGE;
    int result = FEIYU_HTTP_BRIDGE;
    if (connect(fd, (struct sockaddr *)&address, address_size) == 0) result = FEIYU_HTTP_OK;
    else if (errno == EINPROGRESS || errno == EINTR) {
        result = feiyu_http_wait(fd, POLLOUT, deadline);
        if (result == 0) {
            int error = 0;
            socklen_t error_size = sizeof(error);
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &error_size) != 0 || error != 0) {
                result = FEIYU_HTTP_BRIDGE;
            }
        }
    }
    if (result == 0) result = feiyu_http_send_request(fd, options, method, timeout_ms, deadline);
    if (result == 0) result = feiyu_http_receive_response(fd, write_body, userdata, http_status, deadline);
    close(fd);
    return result;
#endif
}

#endif
