#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pty.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static void throw_io(JNIEnv *env, const char *operation, int error) {
    char message[256];
    snprintf(message, sizeof(message), "%s: %s", operation, strerror(error));
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type) (*env)->ThrowNew(env, type, message);
}

JNIEXPORT void JNICALL Java_com_dayu_crunner_NativeCompiler_openPty(
        JNIEnv *env, jclass type, jobjectArray arguments, jstring directory, jintArray result) {
    (void)type;
    jsize count = (*env)->GetArrayLength(env, arguments);
    char **argv = calloc((size_t)count + 1, sizeof(*argv));
    char *cwd = NULL;
    int master = -1, slave = -1, writer = -1;
    const char *operation = "allocate terminal arguments";
    int error = ENOMEM;
    if (!argv) goto done;
    for (jsize i = 0; i <= count; ++i) {
        jstring arg = i == count ? directory : (*env)->GetObjectArrayElement(env, arguments, i);
        if (!arg) goto done;
        const char *value = (*env)->GetStringUTFChars(env, arg, NULL);
        if (!value) goto done;
        char *copy = strdup(value);
        (*env)->ReleaseStringUTFChars(env, arg, value);
        if (i != count) (*env)->DeleteLocalRef(env, arg);
        if (!copy) goto done;
        if (i == count) cwd = copy;
        else argv[i] = copy;
    }

    operation = "open PTY";
    struct winsize size = {.ws_row = 24, .ws_col = 80};
    if (openpty(&master, &slave, NULL, NULL, &size) < 0) {
        error = errno;
        goto done;
    }
    if (fcntl(master, F_SETFD, FD_CLOEXEC) < 0 ||
        fcntl(slave, F_SETFD, FD_CLOEXEC) < 0 ||
        (writer = fcntl(master, F_DUPFD_CLOEXEC, 3)) < 0) {
        error = errno;
        goto done;
    }
    operation = "fork terminal process";
    pid_t pid = fork();
    if (pid < 0) {
        error = errno;
        goto done;
    }
    if (pid == 0) {
        /* No allocation or JVM calls between fork and exec. */
        close(master);
        close(writer);
        if (setpgid(0, 0) == 0 && chdir(cwd) == 0 &&
            dup2(slave, STDIN_FILENO) >= 0 && dup2(slave, STDOUT_FILENO) >= 0 &&
            dup2(slave, STDERR_FILENO) >= 0) {
            if (slave > STDERR_FILENO) close(slave);
            execve(argv[0], argv, environ);
            static const char message[] = "Could not execute the packaged compiler\n";
            (void)write(STDERR_FILENO, message, sizeof(message) - 1);
        }
        _exit(126);
    }
    (void)setpgid(pid, pid);
    jint values[] = {pid, master, writer};
    (*env)->SetIntArrayRegion(env, result, 0, 3, values);
    master = writer = -1;
    error = 0;

done:
    if (master >= 0) close(master);
    if (slave >= 0) close(slave);
    if (writer >= 0) close(writer);
    if (argv) for (jsize i = 0; i < count; ++i) free(argv[i]);
    free(argv);
    free(cwd);
    if (error && !(*env)->ExceptionCheck(env)) throw_io(env, operation, error);
}

JNIEXPORT jint JNICALL Java_com_dayu_crunner_NativeCompiler_readPty(
        JNIEnv *env, jclass type, jint fd, jbyteArray bytes, jint offset, jint length) {
    (void)type;
    jbyte buffer[4096];
    size_t size = (size_t)length < sizeof(buffer) ? (size_t)length : sizeof(buffer);
    ssize_t n;
    do { n = read(fd, buffer, size); } while (n < 0 && errno == EINTR);
    if (n == 0 || (n < 0 && errno == EIO)) return -1; /* Last slave closed. */
    if (n < 0) {
        throw_io(env, "read PTY", errno);
        return -1;
    }
    (*env)->SetByteArrayRegion(env, bytes, offset, (jsize)n, buffer);
    return (jint)n;
}

JNIEXPORT void JNICALL Java_com_dayu_crunner_NativeCompiler_stopPty(
        JNIEnv *env, jclass type, jint pid) {
    (void)env;
    (void)type;
    if (kill(-pid, SIGKILL) < 0) (void)kill(pid, SIGKILL);
}

JNIEXPORT jint JNICALL Java_com_dayu_crunner_NativeCompiler_waitPty(
        JNIEnv *env, jclass type, jint pid, jboolean reap) {
    (void)type;
    siginfo_t info = {0};
    int result;
    do { result = waitid(P_PID, (id_t)pid, &info, WEXITED | (reap ? 0 : WNOWAIT)); }
    while (result < 0 && errno == EINTR);
    if (result < 0) {
        throw_io(env, "wait for terminal process", errno);
        return -1;
    }
    return info.si_code == CLD_EXITED ? info.si_status : 128 + info.si_status;
}
