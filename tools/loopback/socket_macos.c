/* The pinned sherpa-onnx servers have no bind-address flag (they listen on 0.0.0.0) and do not
 * end with OpenTalk. OpenTalk starts them with DYLD_INSERT_LIBRARIES pointing at this library:
 * dyld redirects their bind() here, so every listener is confined to loopback, and a watcher
 * thread ends the server when OpenTalk is gone (macOS has no job objects). OpenTalk refuses a
 * server that does not print OT_READY before anything else. */
#include <errno.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <unistd.h>

#define OT_READY "ot-net: loopback only\n"

static int ot_bind(int fd, const struct sockaddr *address, socklen_t length) {
    if (!address || length < offsetof(struct sockaddr, sa_data)) {
        errno = EFAULT;
        return -1;
    }
    if (address->sa_family == AF_INET && length >= sizeof(struct sockaddr_in)) {
        struct sockaddr_in local;
        memcpy(&local, address, sizeof(local));
        local.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        return bind(fd, (const struct sockaddr *)&local, sizeof(local));
    }
    if (address->sa_family == AF_INET6 && length >= sizeof(struct sockaddr_in6)) {
        struct sockaddr_in6 local;
        memcpy(&local, address, sizeof(local));
        local.sin6_addr = in6addr_loopback;
        local.sin6_scope_id = 0;
        return bind(fd, (const struct sockaddr *)&local, sizeof(local));
    }
    errno = EAFNOSUPPORT;
    return -1;
}

/* dyld applies this table to every image except this one, so the calls above reach the kernel. */
__attribute__((used, section("__DATA,__interpose"))) static const struct {
    const void *replacement;
    const void *replacee;
} ot_interpose[] = {{(const void *)ot_bind, (const void *)bind}};

static void *ot_watch(void *arg) {
    pid_t parent = (pid_t)(intptr_t)arg;
    struct kevent event;
    int queue = kqueue();
    EV_SET(&event, parent, EVFILT_PROC, EV_ADD, NOTE_EXIT, 0, NULL);
    /* getppid: the pid could have been reused between ot_start and the registration */
    if (queue >= 0 && kevent(queue, &event, 1, NULL, 0, NULL) == 0 && getppid() == parent) {
        while (kevent(queue, NULL, 0, &event, 1, NULL) < 0 && errno == EINTR) {}
    } else {
        /* Already gone (the loop ends at once), or it cannot be watched: poll instead. */
        while (getppid() == parent) sleep(1);
    }
    _exit(0);
}

__attribute__((constructor)) static void ot_start(void) {
    pid_t parent = getppid();
    pthread_t thread;
    if (parent <= 1 || pthread_create(&thread, NULL, ot_watch, (void *)(intptr_t)parent) != 0) _exit(1);
    pthread_detach(thread);
    if (write(STDERR_FILENO, OT_READY, sizeof(OT_READY) - 1) < 0) _exit(1);
}
