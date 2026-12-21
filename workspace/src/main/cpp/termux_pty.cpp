#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define LOG_TAG "RikkaTermuxJni"

// 这里刻意不用 std::vector 等 C++ 标准库设施：libtermux.so 要打进所有 ABI，
// 不能让它依赖 libc++ 运行时（不同构建环境的 NDK 默认 STL 不一致，一旦链成
// c++_shared 而 APK 里没带，dlopen 就会失败）。
static char *EMPTY_ENVP[1] = {nullptr};

static char *copy_java_string(JNIEnv *env, jstring value) {
    if (value == nullptr) return nullptr;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return nullptr;
    char *copy = strdup(chars);
    env->ReleaseStringUTFChars(value, chars);
    return copy;
}

// items 按 calloc 分配，长度 count + 1，最后一项固定为 NULL，可直接当 argv / envp 用。
typedef struct {
    char **items;
    size_t count;
} string_list;

static string_list copy_java_string_array(JNIEnv *env, jobjectArray values) {
    string_list result = {nullptr, 0};
    if (values == nullptr) return result;
    const jsize length = env->GetArrayLength(values);
    if (length <= 0) return result;
    result.items = static_cast<char **>(calloc(static_cast<size_t>(length) + 1, sizeof(char *)));
    if (result.items == nullptr) return result;
    for (jsize i = 0; i < length; i++) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        result.items[i] = copy_java_string(env, value);
        env->DeleteLocalRef(value);
    }
    result.count = static_cast<size_t>(length);
    return result;
}

static void free_string_list(string_list *list) {
    if (list->items != nullptr) {
        for (size_t i = 0; i < list->count; i++) {
            free(list->items[i]);
        }
        free(list->items);
    }
    list->items = nullptr;
    list->count = 0;
}

static int open_pty_master(char *slave_name, size_t slave_name_size) {
    const int master = posix_openpt(O_RDWR | O_CLOEXEC);
    if (master < 0) return -1;
    if (grantpt(master) != 0 || unlockpt(master) != 0 || ptsname_r(master, slave_name, slave_name_size) != 0) {
        close(master);
        return -1;
    }
    return master;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_createSubprocess(
        JNIEnv *env,
        jclass,
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processId,
        jint rows,
        jint columns) {
    char slave_name[128] = {};
    const int master = open_pty_master(slave_name, sizeof(slave_name));
    if (master < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open pty failed: %s", strerror(errno));
        return -1;
    }

    char *command = copy_java_string(env, cmd);
    char *working_dir = copy_java_string(env, cwd);
    string_list java_args = copy_java_string_array(env, args);
    string_list java_env = copy_java_string_array(env, envVars);

    // argv = [command, args..., nullptr]
    char **argv = static_cast<char **>(calloc(java_args.count + 2, sizeof(char *)));
    if (argv == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "out of memory");
        close(master);
        free(command);
        free(working_dir);
        free_string_list(&java_args);
        free_string_list(&java_env);
        return -1;
    }
    argv[0] = command;
    for (size_t i = 0; i < java_args.count; i++) {
        argv[i + 1] = java_args.items[i];
    }

    char **envp = java_env.items != nullptr ? java_env.items : EMPTY_ENVP;

    const pid_t pid = fork();
    if (pid < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "fork failed: %s", strerror(errno));
        close(master);
        free(argv);
        free(command);
        free(working_dir);
        free_string_list(&java_args);
        free_string_list(&java_env);
        return -1;
    }

    if (pid == 0) {
        setsid();
        const int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);

        winsize size = {};
        size.ws_row = static_cast<unsigned short>(rows);
        size.ws_col = static_cast<unsigned short>(columns);
        ioctl(slave, TIOCSWINSZ, &size);

        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close(master);

        if (working_dir != nullptr && working_dir[0] != '\0') {
            chdir(working_dir);
        }

        execve(command, argv, envp);
        _exit(127);
    }

    if (processId != nullptr) {
        jint process_ids[1] = {static_cast<jint>(pid)};
        env->SetIntArrayRegion(processId, 0, 1, process_ids);
    }

    free(argv);
    free(command);
    free(working_dir);
    free_string_list(&java_args);
    free_string_list(&java_env);
    return master;
}

extern "C" JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv *, jclass, jint fd, jint rows, jint columns) {
    winsize size = {};
    size.ws_row = static_cast<unsigned short>(rows);
    size.ws_col = static_cast<unsigned short>(columns);
    ioctl(fd, TIOCSWINSZ, &size);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_waitFor(JNIEnv *, jclass, jint pid) {
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return status;
}

extern "C" JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_close(JNIEnv *, jclass, jint fd) {
    close(fd);
}
