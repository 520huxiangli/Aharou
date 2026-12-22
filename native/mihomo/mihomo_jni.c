//go:build android && cgo

#include <jni.h>
#include <pthread.h>
#include <string.h>
#include "mihomo_runtime.h"
#include "_cgo_export.h"

static JavaVM *vm;
static pthread_mutex_t lifecycle = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t protector_lock = PTHREAD_MUTEX_INITIALIZER;
static jobject protector;
static jmethodID protect_method;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *java_vm, void *reserved) {
    vm = java_vm;
    return JNI_VERSION_1_6;
}

static int exception(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

static int bind_protector(JNIEnv *env, jobject service) {
    if (!service) return 0;
    jclass cls = (*env)->GetObjectClass(env, service);
    if (exception(env) || !cls) return 0;
    jmethodID method = (*env)->GetMethodID(env, cls, "protect", "(I)Z");
    (*env)->DeleteLocalRef(env, cls);
    if (exception(env) || !method) return 0;
    jobject ref = (*env)->NewGlobalRef(env, service);
    if (exception(env) || !ref) return 0;
    pthread_mutex_lock(&protector_lock);
    protector = ref;
    protect_method = method;
    pthread_mutex_unlock(&protector_lock);
    return 1;
}

static void unbind_protector(JNIEnv *env) {
    pthread_mutex_lock(&protector_lock);
    jobject ref = protector;
    protector = NULL;
    protect_method = NULL;
    pthread_mutex_unlock(&protector_lock);
    if (ref) (*env)->DeleteGlobalRef(env, ref);
}

int mihomo_protect(int fd) {
    if (!vm) return 0;
    JNIEnv *env = NULL;
    jint status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return 0;
    } else if (status != JNI_OK) {
        return 0;
    }
    pthread_mutex_lock(&protector_lock);
    jobject local = protector ? (*env)->NewLocalRef(env, protector) : NULL;
    jmethodID method = protect_method;
    pthread_mutex_unlock(&protector_lock);
    jboolean ok = JNI_FALSE;
    if (!exception(env) && local && method) {
        ok = (*env)->CallBooleanMethod(env, local, method, (jint)fd);
        if (exception(env)) ok = JNI_FALSE;
    }
    if (local) (*env)->DeleteLocalRef(env, local);
    if (status == JNI_EDETACHED) (*vm)->DetachCurrentThread(vm);
    return ok == JNI_TRUE;
}

// JNI 的 Modified UTF-8 会把非 BMP 字符拆成两个代理项，节点名改走 UTF-16。
static char *copy_text(JNIEnv *env, jstring value) {
    if (!value) return NULL;
    jsize size = (*env)->GetStringLength(env, value);
    const jchar *data = (*env)->GetStringChars(env, value, NULL);
    if (exception(env) || !data) return NULL;
    char *out = GoMihomoText((void *)data, size);
    (*env)->ReleaseStringChars(env, value, data);
    return out;
}

static jstring configure(JNIEnv *env, jstring home, jbyteArray yaml, jint fd, jobject service, int start) {
    if (!home || !yaml) return (*env)->NewStringUTF(env, "INPUT_INVALID");
    char *path = copy_text(env, home);
    if (!path) return (*env)->NewStringUTF(env, "HOME_INVALID");
    jsize size = (*env)->GetArrayLength(env, yaml);
    jbyte *data = (*env)->GetByteArrayElements(env, yaml, NULL);
    if (exception(env) || !data) {
        free(path);
        return (*env)->NewStringUTF(env, "INPUT_INVALID");
    }
    char *code = NULL;
    const char *fallback = "NATIVE_ERROR";
    if (start) {
        pthread_mutex_lock(&lifecycle);
        if (protector) {
            fallback = "ALREADY_RUNNING";
        } else if (!bind_protector(env, service)) {
            fallback = "PROTECT_FAILED";
        } else {
            code = GoMihomoStart(path, data, size, fd);
            if (!code || *code) unbind_protector(env);
        }
        pthread_mutex_unlock(&lifecycle);
    } else {
        code = GoMihomoValidate(path, data, size);
    }
    (*env)->ReleaseByteArrayElements(env, yaml, data, JNI_ABORT);
    free(path);
    jstring result = (*env)->NewStringUTF(env, code ? code : fallback);
    free(code);
    return result;
}

JNIEXPORT jstring JNICALL Java_com_aharou_feature_proxy_MihomoNative_start(
        JNIEnv *env, jobject self, jstring home, jbyteArray yaml, jint fd, jobject service) {
    return configure(env, home, yaml, fd, service, 1);
}

JNIEXPORT jstring JNICALL Java_com_aharou_feature_proxy_MihomoNative_validate(
        JNIEnv *env, jobject self, jstring home, jbyteArray yaml) {
    return configure(env, home, yaml, -1, NULL, 0);
}

JNIEXPORT void JNICALL Java_com_aharou_feature_proxy_MihomoNative_stop(JNIEnv *env, jobject self) {
    pthread_mutex_lock(&lifecycle);
    GoMihomoStop();
    unbind_protector(env);
    pthread_mutex_unlock(&lifecycle);
}

JNIEXPORT jboolean JNICALL Java_com_aharou_feature_proxy_MihomoNative_select(
        JNIEnv *env, jobject self, jstring group, jstring node) {
    char *g = copy_text(env, group);
    char *n = copy_text(env, node);
    int ok = g && n && GoMihomoSelect(g, n);
    free(g);
    free(n);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_aharou_feature_proxy_MihomoNative_delay(JNIEnv *env, jobject self, jstring node) {
    char *n = copy_text(env, node);
    int delay = n ? GoMihomoDelay(n) : -1;
    free(n);
    return delay;
}

JNIEXPORT jint JNICALL Java_com_aharou_feature_proxy_MihomoNative_speed(JNIEnv *env, jobject self, jstring node) {
    char *name = copy_text(env, node);
    int speed = name ? GoMihomoSpeed(name) : -1;
    free(name);
    return speed;
}

JNIEXPORT jstring JNICALL Java_com_aharou_feature_proxy_MihomoNative_dns(JNIEnv *env, jobject self, jboolean video) {
    char *ips = GoMihomoDns(video == JNI_TRUE);
    jstring value = (*env)->NewStringUTF(env, ips ? ips : "");
    free(ips);
    return value;
}

JNIEXPORT jstring JNICALL Java_com_aharou_feature_proxy_MihomoNative_selected(JNIEnv *env, jobject self) {
    int size = 0;
    jchar *data = GoMihomoSelected(&size);
    if (!data) return (*env)->NewStringUTF(env, "{}");
    jstring result = (*env)->NewString(env, data, size);
    free(data);
    return result;
}
