//go:build android && arm64 && cgo

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "_cgo_export.h"

static jbyteArray byte_array(JNIEnv *env, const void *data, jsize size) {
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result != NULL && size > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, size, data);
    }
    return result;
}

// These inputs originate in NativeCore, so null is treated as an empty body.
// Copy them rather than holding Java array elements across blocking Go calls.
static int bytes(JNIEnv *env, jbyteArray array, void **out, jsize *size) {
    *out = NULL;
    *size = array == NULL ? 0 : (*env)->GetArrayLength(env, array);
    if (*size == 0) {
        return 1;
    }
    *out = malloc(*size);
    if (*out == NULL) {
        jclass cls = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
        if (cls != NULL) {
            (*env)->ThrowNew(env, cls, "Hermesh JNI input");
        }
        return 0;
    }
    (*env)->GetByteArrayRegion(env, array, 0, *size, *out);
    if ((*env)->ExceptionCheck(env)) {
        free(*out);
        *out = NULL;
        return 0;
    }
    return 1;
}

static jint throw_rpc(JNIEnv *env, const char *code, const char *message) {
    jclass cls = (*env)->FindClass(env, "ai/hermesh/android/NativeCore$RpcException");
    if (cls == NULL) {
        return JNI_ERR;
    }
    jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "([B[B)V");
    if (ctor == NULL) {
        return JNI_ERR;
    }
    jbyteArray jcode = byte_array(env, code, strlen(code));
    if (jcode == NULL) {
        return JNI_ERR;
    }
    jbyteArray jmessage = byte_array(env, message, strlen(message));
    if (jmessage == NULL) {
        return JNI_ERR;
    }
    jthrowable exc = (*env)->NewObject(env, cls, ctor, jcode, jmessage);
    return exc == NULL ? JNI_ERR : (*env)->Throw(env, exc);
}

static int handle_error(JNIEnv *env, char *code, char *message) {
    if (code == NULL) {
        return 0;
    }
    throw_rpc(env, code, message == NULL ? "" : message);
    free(code);
    free(message);
    return 1;
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_startNative(
        JNIEnv *env, jclass cls, jbyteArray directory) {
    void *dir;
    jsize size;
    if (!bytes(env, directory, &dir, &size)) {
        return;
    }
    char *code = NULL, *message = NULL;
    hermeshAndroidStart(dir, size, &code, &message);
    free(dir);
    handle_error(env, code, message);
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_resume(JNIEnv *env, jclass cls) {
    hermeshAndroidResume();
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_pause(JNIEnv *env, jclass cls) {
    hermeshAndroidPause();
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_networkChanged(JNIEnv *env, jclass cls) {
    hermeshAndroidNetworkChanged();
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_pathChanged(JNIEnv *env, jclass cls) {
    hermeshAndroidPathChanged();
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_setCellularOnly(
        JNIEnv *env, jclass cls, jboolean value) {
    hermeshAndroidSetCellularOnly(value);
}

static jbyteArray result(JNIEnv *env, void *data, jsize size, char *code, char *message) {
    jbyteArray value = handle_error(env, code, message) ? NULL : byte_array(env, data, size);
    free(data);
    return value;
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_unaryNative(
        JNIEnv *env, jclass cls, jbyteArray procedure, jbyteArray request, jint timeout) {
    void *method, *body;
    jsize method_size, body_size;
    if (!bytes(env, procedure, &method, &method_size)) {
        return NULL;
    }
    if (!bytes(env, request, &body, &body_size)) {
        free(method);
        return NULL;
    }
    void *out = NULL;
    int out_size = 0;
    char *code = NULL, *message = NULL;
    hermeshAndroidUnary(method, method_size, body, body_size, timeout, &out, &out_size, &code, &message);
    static const char web_search_key[] = "AndroidUpdateHerWebSearchKey";
    static const char model_key[] = "AndroidHerModelKeyAdd";
    static const char model_key_update[] = "AndroidHerModelKeyUpdate";
    if ((method_size == (jsize)sizeof(web_search_key) - 1 && memcmp(method, web_search_key, method_size) == 0) ||
        (method_size == (jsize)sizeof(model_key) - 1 && memcmp(method, model_key, method_size) == 0) ||
        (method_size == (jsize)sizeof(model_key_update) - 1 && memcmp(method, model_key_update, method_size) == 0)) {
        volatile unsigned char *p = body;
        for (jsize i = 0; i < body_size; i++) {
            p[i] = 0;
        }
    }
    free(method);
    free(body);
    return result(env, out, out_size, code, message);
}

JNIEXPORT jlong JNICALL Java_ai_hermesh_android_NativeCore_openStreamNative(
        JNIEnv *env, jclass cls, jbyteArray procedure, jbyteArray request) {
    void *method, *body;
    jsize method_size, body_size;
    if (!bytes(env, procedure, &method, &method_size)) {
        return 0;
    }
    if (!bytes(env, request, &body, &body_size)) {
        free(method);
        return 0;
    }
    char *code = NULL, *message = NULL;
    jlong id = hermeshAndroidOpenStream(method, method_size, body, body_size, &code, &message);
    free(method);
    free(body);
    handle_error(env, code, message);
    return id;
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_nextFrame(
        JNIEnv *env, jclass cls, jlong id) {
    void *out = NULL;
    int size = 0;
    char *code = NULL, *message = NULL;
    int status = hermeshAndroidNextFrame(id, &out, &size, &code, &message);
    if (status == 0) {
        return NULL; // clean EOF
    }
    return result(env, out, size, code, message);
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_closeStream(
        JNIEnv *env, jclass cls, jlong id) {
    hermeshAndroidCloseStream(id);
}

JNIEXPORT jlong JNICALL Java_ai_hermesh_android_NativeCore_openScreenNative(
        JNIEnv *env, jclass cls, jbyteArray owner_id, jbyteArray machine_id, jboolean interactive) {
    void *owner, *machine;
    jsize owner_size, machine_size;
    if (!bytes(env, owner_id, &owner, &owner_size)) {
        return 0;
    }
    if (!bytes(env, machine_id, &machine, &machine_size)) {
        free(owner);
        return 0;
    }
    char *code = NULL, *message = NULL;
    jlong id = hermeshAndroidOpenScreen(owner, owner_size, machine, machine_size, interactive, &code, &message);
    free(owner);
    free(machine);
    handle_error(env, code, message);
    return id;
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_nextScreenPacket(
        JNIEnv *env, jclass cls, jlong id) {
    void *out = NULL;
    int size = 0;
    char *code = NULL, *message = NULL;
    int status = hermeshAndroidNextScreenPacket(id, &out, &size, &code, &message);
    if (status == 0) {
        return NULL;
    }
    return result(env, out, size, code, message);
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_closeScreen(
        JNIEnv *env, jclass cls, jlong id) {
    hermeshAndroidCloseScreen(id);
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_requestScreenKeyframe(
        JNIEnv *env, jclass cls, jlong id) {
    hermeshAndroidRequestScreenKeyframe(id);
}

JNIEXPORT void JNICALL Java_ai_hermesh_android_NativeCore_setScreenInputActive(
        JNIEnv *env, jclass cls, jlong id, jboolean active) {
    hermeshAndroidSetScreenInputActive(id, active);
}

JNIEXPORT jboolean JNICALL Java_ai_hermesh_android_NativeCore_sendScreenInput(
        JNIEnv *env, jclass cls, jlong id, jbyteArray input) {
    // Keep the same maximum as mobile.MaxScreenInputJSON before copying JNI memory.
    if (input == NULL || (*env)->GetArrayLength(env, input) > 361024) {
        return JNI_FALSE;
    }
    void *data;
    jsize size;
    if (!bytes(env, input, &data, &size)) {
        return JNI_FALSE;
    }
    jboolean accepted = hermeshAndroidSendScreenInput(id, data, size) != 0 ? JNI_TRUE : JNI_FALSE;
    volatile unsigned char *clear = data;
    for (jsize i = 0; i < size; ++i) {
        clear[i] = 0;
    }
    free(data);
    return accepted;
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_signingBodyNative(
        JNIEnv *env, jclass cls, jbyteArray type, jbyteArray body) {
    void *name, *data;
    jsize name_size, data_size;
    if (!bytes(env, type, &name, &name_size)) {
        return NULL;
    }
    if (!bytes(env, body, &data, &data_size)) {
        free(name);
        return NULL;
    }
    void *out = NULL;
    int out_size = 0;
    char *code = NULL, *message = NULL;
    hermeshAndroidSigningBody(name, name_size, data, data_size, &out, &out_size, &code, &message);
    free(name);
    free(data);
    return result(env, out, out_size, code, message);
}

// Keep the small private key on this native stack, and wipe the copy even
// when the Go decoder rejects the payload.
static int notice_key(JNIEnv *env, jbyteArray key, jbyte secret[32]) {
    if (key == NULL || (*env)->GetArrayLength(env, key) != 32) return 0;
    (*env)->GetByteArrayRegion(env, key, 0, 32, secret);
    return !(*env)->ExceptionCheck(env);
}

static void wipe(jbyte secret[32]) {
    volatile jbyte *p = secret;
    for (int i = 0; i < 32; i++) p[i] = 0;
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_noticePublicKey(
        JNIEnv *env, jclass cls, jbyteArray key) {
    jbyte secret[32];
    if (!notice_key(env, key, secret)) {
        wipe(secret);
        return NULL;
    }
    void *out = NULL;
    int out_size = 0;
    char *code = NULL, *message = NULL;
    hermeshAndroidNoticePublicKey(secret, 32, &out, &out_size, &code, &message);
    wipe(secret);
    return result(env, out, out_size, code, message);
}

JNIEXPORT jbyteArray JNICALL Java_ai_hermesh_android_NativeCore_openNotice(
        JNIEnv *env, jclass cls, jbyteArray key, jbyteArray envelope) {
    jsize size = envelope == NULL ? 0 : (*env)->GetArrayLength(env, envelope);
    if (size <= 48 || size > 3000) return NULL;
    jbyte secret[32];
    if (!notice_key(env, key, secret)) {
        wipe(secret);
        return NULL;
    }
    void *sealed;
    if (!bytes(env, envelope, &sealed, &size)) {
        wipe(secret);
        return NULL;
    }
    void *out = NULL;
    int out_size = 0;
    char *code = NULL, *message = NULL;
    hermeshAndroidOpenNotice(secret, 32, sealed, size, &out, &out_size, &code, &message);
    wipe(secret);
    free(sealed);
    return result(env, out, out_size, code, message);
}
