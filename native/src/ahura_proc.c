/*
 * ahura_proc.c - process spawning for the Ahura Mini Runtime executor.
 *
 * One fork+exec helper that:
 *   - starts the child in a new session and process group (setsid), so that
 *     cancel/timeout can signal the whole command tree with kill(-pid, sig),
 *   - connects stdin to /dev/null and returns pipes for stdout and stderr separately,
 *   - reports exec/chdir failures back to the caller through a CLOEXEC pipe.
 *
 * Only async-signal-safe calls are made between fork() and execve().
 *
 * The same file is compiled twice:
 *   - as libahura_proc.so (JNI) for Android arm64-v8a and for the host JVM tests,
 *   - nothing else. See native/CMakeLists.txt and scripts/build-runtime.sh.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

/* ---------- helpers shared by JNI and the optional standalone test ---------- */

struct ahura_spawn_result {
    pid_t pid;
    int out_fd;
    int err_fd;
    int err_no;
};

static int make_pipe_cloexec(int fds[2]) {
    if (pipe(fds) != 0) return -1;
    if (fcntl(fds[0], F_SETFD, FD_CLOEXEC) != 0 || fcntl(fds[1], F_SETFD, FD_CLOEXEC) != 0) {
        int e = errno;
        close(fds[0]);
        close(fds[1]);
        errno = e;
        return -1;
    }
    return 0;
}

/*
 * Spawn path with argv/envp in cwd. All inputs are plain C strings that stay
 * valid for the duration of the call. Returns 0 on success.
 */
static int ahura_spawn_core(const char *path, char *const argv[], char *const envp[],
                            const char *cwd, struct ahura_spawn_result *res) {
    int out_pipe[2] = {-1, -1};
    int err_pipe[2] = {-1, -1};
    int exec_pipe[2] = {-1, -1};
    int devnull = -1;
    int rc = -1;

    res->pid = -1;
    res->out_fd = -1;
    res->err_fd = -1;
    res->err_no = 0;

    devnull = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (devnull < 0) { res->err_no = errno; goto done; }
    if (make_pipe_cloexec(out_pipe) != 0 || make_pipe_cloexec(err_pipe) != 0 ||
        make_pipe_cloexec(exec_pipe) != 0) {
        res->err_no = errno;
        goto done;
    }

    pid_t pid = fork();
    if (pid < 0) {
        res->err_no = errno;
        goto done;
    }

    if (pid == 0) {
        /* ---- child: async-signal-safe calls only ---- */
        close(exec_pipe[0]);
        close(out_pipe[0]);
        close(err_pipe[0]);

        /* New session + process group: pgid == pid, so kill(-pid, sig) hits the tree. */
        setsid();

        dup2(devnull, STDIN_FILENO);
        dup2(out_pipe[1], STDOUT_FILENO);
        dup2(err_pipe[1], STDERR_FILENO);
        if (out_pipe[1] > STDERR_FILENO) close(out_pipe[1]);
        if (err_pipe[1] > STDERR_FILENO) close(err_pipe[1]);
        if (devnull > STDERR_FILENO) close(devnull);

        /* The JVM ignores SIGPIPE; shell pipelines expect the default action. */
        signal(SIGPIPE, SIG_DFL);
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK, &empty, NULL);

        int child_err = 0;
        if (chdir(cwd) != 0) {
            child_err = errno;
        } else {
            execve(path, argv, envp);
            child_err = errno;
        }
        /* Report the failure to the parent, then leave. */
        ssize_t ignored = write(exec_pipe[1], &child_err, sizeof(child_err));
        (void)ignored;
        _exit(127);
    }

    /* ---- parent ---- */
    close(exec_pipe[1]);
    close(out_pipe[1]);
    close(err_pipe[1]);
    exec_pipe[1] = -1;
    out_pipe[1] = -1;
    err_pipe[1] = -1;

    int child_err = 0;
    ssize_t n;
    do {
        n = read(exec_pipe[0], &child_err, sizeof(child_err));
    } while (n < 0 && errno == EINTR);

    if (n > 0) {
        /* exec or chdir failed in the child. Reap it and report errno. */
        int status;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) { }
        res->err_no = child_err != 0 ? child_err : ENOEXEC;
        goto done;
    }

    res->pid = pid;
    res->out_fd = out_pipe[0];
    res->err_fd = err_pipe[0];
    out_pipe[0] = -1;
    err_pipe[0] = -1;
    rc = 0;

done:
    if (devnull >= 0) close(devnull);
    if (out_pipe[0] >= 0) close(out_pipe[0]);
    if (out_pipe[1] >= 0) close(out_pipe[1]);
    if (err_pipe[0] >= 0) close(err_pipe[0]);
    if (err_pipe[1] >= 0) close(err_pipe[1]);
    if (exec_pipe[0] >= 0) close(exec_pipe[0]);
    if (exec_pipe[1] >= 0) close(exec_pipe[1]);
    return rc;
}

/* ---------- JNI glue: com.ahura.miniruntime.executor.NativeProcess ---------- */

static char **to_c_strings(JNIEnv *env, jobjectArray array, int *out_count) {
    *out_count = 0;
    if (array == NULL) return NULL;
    jsize len = (*env)->GetArrayLength(env, array);
    char **result = (char **)calloc((size_t)len + 1, sizeof(char *));
    if (result == NULL) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        if (s == NULL) { result[i] = NULL; continue; }
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        if (utf == NULL) { result[i] = NULL; continue; }
        result[i] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    *out_count = len;
    return result;
}

static void free_c_strings(char **strings, int count) {
    if (strings == NULL) return;
    for (int i = 0; i < count; i++) free(strings[i]);
    free(strings);
}

/*
 * Object[] spawn(String executablePath, String[] argv, String[] envp, String cwd)
 *
 * Returns [Integer pid, FileDescriptor stdoutRead, FileDescriptor stderrRead].
 * argv[0] is the program name the child sees (for BusyBox: "busybox", "sh", "ls", ...).
 * Throws java.io.IOException when the process cannot be started.
 */
JNIEXPORT jobjectArray JNICALL
Java_com_ahura_miniruntime_executor_NativeProcess_spawn(JNIEnv *env, jclass cls,
                                                        jstring jpath, jobjectArray jargv,
                                                        jobjectArray jenvp, jstring jcwd) {
    (void)cls;
    jobjectArray result = NULL;
    char **argv = NULL, **envp = NULL;
    int argc = 0, envc = 0;
    char *path = NULL, *cwd = NULL;

    const char *path_utf = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *cwd_utf = (*env)->GetStringUTFChars(env, jcwd, NULL);
    if (path_utf == NULL || cwd_utf == NULL) goto cleanup;
    path = strdup(path_utf);
    cwd = strdup(cwd_utf);
    (*env)->ReleaseStringUTFChars(env, jpath, path_utf);
    (*env)->ReleaseStringUTFChars(env, jcwd, cwd_utf);

    argv = to_c_strings(env, jargv, &argc);
    envp = to_c_strings(env, jenvp, &envc);
    if (path == NULL || cwd == NULL || argv == NULL || envp == NULL || argc < 1) {
        goto cleanup;
    }

    struct ahura_spawn_result res;
    int rc = ahura_spawn_core(path, argv, envp, cwd, &res);
    if (rc != 0) {
        char msg[256];
        snprintf(msg, sizeof(msg), "cannot start process: %s", strerror(res.err_no));
        jclass ioe = (*env)->FindClass(env, "java/io/IOException");
        if (ioe != NULL) (*env)->ThrowNew(env, ioe, msg);
        goto cleanup;
    }

    /* From here the child is alive and res.out_fd/res.err_fd are owned by this call.
       On any later failure we must close the fds and kill+reap the child, otherwise we
       leak descriptors and leave a zombie/runaway process. */
    #define FAIL_SPAWN()                                                              \
        do {                                                                          \
            if (res.out_fd >= 0) close(res.out_fd);                                   \
            if (res.err_fd >= 0) close(res.err_fd);                                   \
            if (res.pid > 0) { kill(-res.pid, SIGKILL);                               \
                               int _st; while (waitpid(res.pid, &_st, 0) < 0 && errno == EINTR) {} } \
            goto cleanup;                                                             \
        } while (0)

    jclass int_class = (*env)->FindClass(env, "java/lang/Integer");
    jclass fd_class = (*env)->FindClass(env, "java/io/FileDescriptor");
    if (int_class == NULL || fd_class == NULL) FAIL_SPAWN(); /* exception pending */

    jmethodID int_value_of = (*env)->GetStaticMethodID(env, int_class, "valueOf", "(I)Ljava/lang/Integer;");
    jmethodID fd_ctor = (*env)->GetMethodID(env, fd_class, "<init>", "()V");
    jfieldID fd_field = (*env)->GetFieldID(env, fd_class, "fd", "I");
    if (int_value_of == NULL || fd_ctor == NULL || fd_field == NULL) FAIL_SPAWN();

    jobject pid_obj = (*env)->CallStaticObjectMethod(env, int_class, int_value_of, (jint)res.pid);
    jobject out_fd = (*env)->NewObject(env, fd_class, fd_ctor);
    jobject err_fd = (*env)->NewObject(env, fd_class, fd_ctor);
    if (pid_obj == NULL || out_fd == NULL || err_fd == NULL) FAIL_SPAWN();
    (*env)->SetIntField(env, out_fd, fd_field, res.out_fd);
    (*env)->SetIntField(env, err_fd, fd_field, res.err_fd);

    jclass object_class = (*env)->FindClass(env, "java/lang/Object");
    result = (*env)->NewObjectArray(env, 3, object_class, NULL);
    if (result == NULL) FAIL_SPAWN();
    (*env)->SetObjectArrayElement(env, result, 0, pid_obj);
    (*env)->SetObjectArrayElement(env, result, 1, out_fd);
    (*env)->SetObjectArrayElement(env, result, 2, err_fd);

    #undef FAIL_SPAWN

cleanup:
    free(path);
    free(cwd);
    free_c_strings(argv, argc);
    free_c_strings(envp, envc);
    return result;
}

/*
 * int waitFor(int pid) - blocks until the direct child exits.
 * Returns the exit code (0..255) or 128 + signal number. Returns -errno on waitpid failure.
 */
JNIEXPORT jint JNICALL
Java_com_ahura_miniruntime_executor_NativeProcess_waitFor(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -errno;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

/*
 * int killGroup(int pid, int signal) - signal the whole process group started by spawn().
 * Returns 0 on success, -errno otherwise.
 */
JNIEXPORT jint JNICALL
Java_com_ahura_miniruntime_executor_NativeProcess_killGroup(JNIEnv *env, jclass cls, jint pid, jint sig) {
    (void)env; (void)cls;
    if (pid <= 0) return -EINVAL;
    if (kill(-(pid_t)pid, sig) != 0) return -errno;
    return 0;
}
