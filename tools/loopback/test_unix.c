/* Stands in for a speech server on Linux and macOS; test.sh runs it with ot-net loaded.
 *   serve          asks for listeners on every interface and checks where they really are
 *   hold           the same, then stays
 *   parent         starts `hold` from a thread that ends at once, checks that it stays, prints its pid
 *                  and is then killed without a chance to tidy up */
#include <arpa/inet.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(ok) do { if (!(ok)) { fprintf(stderr, "failed line %d: %s\n", __LINE__, strerror(errno)); exit(1); } } while (0)

static void serve4(const char *asked) {
    struct sockaddr_in at = {0};
    socklen_t len = sizeof(at);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(fd >= 0);
    at.sin_family = AF_INET;
    CHECK(inet_pton(AF_INET, asked, &at.sin_addr) == 1);
    CHECK(bind(fd, (struct sockaddr *)&at, sizeof(at)) == 0);
    CHECK(listen(fd, 1) == 0);
    CHECK(getsockname(fd, (struct sockaddr *)&at, &len) == 0);
    CHECK(at.sin_addr.s_addr == htonl(INADDR_LOOPBACK) && at.sin_port != 0);
}

static void serve6(void) {
    struct sockaddr_in6 at = {0};
    socklen_t len = sizeof(at);
    int fd = socket(AF_INET6, SOCK_STREAM, 0);
    if (fd < 0 && errno == EAFNOSUPPORT && !getenv("NEED_IPV6")) { puts("IPv6 NOT RUN: this system has none"); return; }
    CHECK(fd >= 0);
    at.sin6_family = AF_INET6;
    CHECK(bind(fd, (struct sockaddr *)&at, sizeof(at)) == 0);
    CHECK(listen(fd, 1) == 0);
    CHECK(getsockname(fd, (struct sockaddr *)&at, &len) == 0);
    CHECK(IN6_IS_ADDR_LOOPBACK(&at.sin6_addr) && at.sin6_port != 0);
}

static void serve(void) {
    struct sockaddr other = {.sa_family = AF_UNIX};
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(getenv("LD_PRELOAD") == NULL);
    serve4("0.0.0.0");
    serve4("192.0.2.1");
    serve6();
    CHECK(bind(fd, NULL, 0) == -1 && errno == EFAULT);
    CHECK(bind(fd, &other, sizeof(other)) == -1 && errno == EAFNOSUPPORT);
    puts("listeners confined to loopback");
    fflush(stdout);
}

static char *self;
static pid_t child;

static void *start(void *unused) {
    (void)unused;
    child = fork();
    if (child == 0) {
        execl(self, self, "hold", (char *)NULL);
        _exit(127);
    }
    return NULL;
}

int main(int argc, char **argv) {
    CHECK(argc == 2);
    self = argv[0];
    if (strcmp(argv[1], "parent") == 0) {
        const char *name = getenv("OT_NET_VARIABLE"), *lib = getenv("OT_NET");
        pthread_t thread;
        CHECK(name && lib && setenv(name, lib, 1) == 0);
        CHECK(pthread_create(&thread, NULL, start, NULL) == 0 && pthread_join(thread, NULL) == 0 && child > 0);
        sleep(1);
        CHECK(waitpid(child, NULL, WNOHANG) == 0);
        printf("%d\n", (int)child);
        fflush(stdout);
        raise(SIGKILL);
    }
    serve();
    if (strcmp(argv[1], "hold") == 0) for (;;) pause();
    return 0;
}
