#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <stdlib.h>

// ART 会在 App 的关键线程上屏蔽 SIGPIPE。ProcessBuilder 走 fork/execve，
// 子进程会原样继承这个阻塞掩码——于是 `yes x | head -c N` 这类管道命令里，
// 写端拿到 EPIPE 也不会死，读端退出后管道仍被持有，整条命令挂到超时。
//
// 唯一可靠的解法是在 spawn 的那个线程上临时解除阻塞、start 完再恢复：
// 掩码是每线程的，改了别的线程没用；shell 层也解不掉继承下来的阻塞位。

extern "C" JNIEXPORT jlong JNICALL
Java_com_aharou_core_util_SigpipeGuard_nativeUnblock(JNIEnv*, jobject) {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGPIPE);

    auto* saved = static_cast<sigset_t*>(malloc(sizeof(sigset_t)));
    if (saved == nullptr) return 0;

    if (pthread_sigmask(SIG_UNBLOCK, &set, saved) != 0) {
        free(saved);
        return 0;
    }
    return reinterpret_cast<jlong>(saved);
}

extern "C" JNIEXPORT void JNICALL
Java_com_aharou_core_util_SigpipeGuard_nativeRestore(JNIEnv*, jobject, jlong token) {
    if (token == 0) return;
    auto* saved = reinterpret_cast<sigset_t*>(token);
    pthread_sigmask(SIG_SETMASK, saved, nullptr);
    free(saved);
}
