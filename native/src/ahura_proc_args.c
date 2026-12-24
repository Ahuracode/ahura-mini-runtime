/*
 * ahura_proc_args.c - optional command-line front end that exercises
 * ahura_spawn_core() without a JVM. Used by scripts/test-host.sh and by
 * native/test/proc_test.c. Not shipped in the APK.
 */
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

struct ahura_spawn_result {
    pid_t pid;
    int out_fd;
    int err_fd;
    int err_no;
};

int ahura_spawn_core(const char *path, char *const argv[], char *const envp[],
                     const char *cwd, struct ahura_spawn_result *res);

/* Usage: ahura_proc_cmd <cwd> <path> [argv0] [args...] */
int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: %s <cwd> <path> [argv0] [args...]\n", argv[0]);
        return 2;
    }
    extern char **environ;
    char *child_argv[64];
    int n = 0;
    child_argv[n++] = (char *)(argc > 3 ? argv[3] : argv[2]);
    for (int i = 4; i < argc && n < 63; i++) child_argv[n++] = argv[i];
    child_argv[n] = NULL;

    struct ahura_spawn_result res;
    if (ahura_spawn_core(argv[2], child_argv, environ, argv[1], &res) != 0) {
        fprintf(stderr, "spawn failed: %s\n", strerror(res.err_no));
        return 125;
    }
    char buf[4096];
    ssize_t r;
    while ((r = read(res.out_fd, buf, sizeof(buf))) > 0) fwrite(buf, 1, (size_t)r, stdout);
    while ((r = read(res.err_fd, buf, sizeof(buf))) > 0) fwrite(buf, 1, (size_t)r, stderr);
    close(res.out_fd);
    close(res.err_fd);
    int status = 0;
    while (waitpid(res.pid, &status, 0) < 0 && errno == EINTR) { }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}
