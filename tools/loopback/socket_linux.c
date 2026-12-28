/* The Linux twin of socket_macos.c. The pinned sherpa-onnx servers have no bind-address flag (they
 * listen on 0.0.0.0) and do not end with OpenTalk. OpenTalk starts them with LD_PRELOAD pointing at
 * this library: the loader finds this bind() before libc's, so every listener is confined to
 * loopback, and a watcher thread ends the server when OpenTalk is gone. OpenTalk refuses a server
 * that does not print OT_READY before anything else.
 *
 * LD_PRELOAD is split at spaces and colons and knows no escapes. For a folder that may contain one,
 * start the server with the library's folder as working directory and LD_PRELOAD=./ot-net.so. */
#define _GNU_SOURCE
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#define OT_READY "ot-net: loopback only\n"

__attribute__((visibility("default"))) int bind(int fd, const struct sockaddr *address, socklen_t length) {
    if (!address || length < sizeof(address->sa_family)) {
        errno = EFAULT;
        return -1;
    }
    if (address->sa_family == AF_INET && length >= sizeof(struct sockaddr_in)) {
        struct sockaddr_in local;
        memcpy(&local, address, sizeof(local));
        local.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        return (int)syscall(SYS_bind, fd, &local, sizeof(local));
    }
    if (address->sa_family == AF_INET6 && length >= sizeof(struct sockaddr_in6)) {
        struct sockaddr_in6 local;
        memcpy(&local, address, sizeof(local));
        local.sin6_addr = in6addr_loopback;
        local.sin6_scope_id = 0;
        return (int)syscall(SYS_bind, fd, &local, sizeof(local));
    }
    errno = EAFNOSUPPORT;
    return -1;
}

/* Not PR_SET_PDEATHSIG: that fires when the thread that forked ends, and OpenTalk forks on pool threads. */
static void *ot_watch(void *arg) {
    pid_t parent = (pid_t)(intptr_t)arg;
    int fd = (int)syscall(SYS_pidfd_open, parent, 0); /* Linux 5.3 or newer */
    struct pollfd end = {fd, POLLIN, 0};
    /* getppid: the pid could have been reused between ot_start and here */
    if (fd >= 0 && getppid() == parent) {
        while (poll(&end, 1, -1) < 0 && errno == EINTR) {}
    } else {
        /* Already gone (the loop ends at once), or it cannot be watched: poll instead. */
        while (getppid() == parent) sleep(1);
    }
    _exit(0);
}

__attribute__((constructor)) static void ot_start(void) {
    pid_t parent = getppid();
    pthread_t thread;
    unsetenv("LD_PRELOAD"); /* not for a program the server may start */
    if (parent <= 1 || pthread_create(&thread, NULL, ot_watch, (void *)(intptr_t)parent) != 0) _exit(1);
    pthread_detach(thread);
    if (write(STDERR_FILENO, OT_READY, sizeof(OT_READY) - 1) < 0) _exit(1);
}
