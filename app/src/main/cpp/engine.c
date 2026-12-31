/*
 * Small native launcher for Pocket Twin (MIT).
 * The child runs the NDK-built QEMU executable installed beside this launcher.
 * A parent-death signal prevents a guest from becoming an orphan if Android
 * terminates the foreground-service process. No shell is used.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc < 3) return 64;
    char *end = NULL;
    long parent = strtol(argv[1], &end, 10);
    if (parent <= 1 || !end || *end || parent != getppid()) return 65;
    if (prctl(PR_SET_PDEATHSIG, SIGTERM, 0, 0, 0) < 0 || parent != getppid()) return 66;
    execv(argv[2], argv + 2);
    perror("Pocket Twin native engine");
    return errno == ENOENT ? 127 : 126;
}
