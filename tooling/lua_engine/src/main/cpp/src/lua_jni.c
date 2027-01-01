#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdatomic.h>

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "Lua"
#endif

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

// Cached global references for JNI performance
static JavaVM *g_vm = NULL;

static jclass g_class_LuaValue = NULL;
static jclass g_class_LuaNil = NULL;
static jclass g_class_LuaBoolean = NULL;
static jclass g_class_LuaInteger = NULL;
static jclass g_class_LuaDouble = NULL;
static jclass g_class_LuaString = NULL;
static jclass g_class_LuaTable = NULL;
static jclass g_class_NativeLuaTable = NULL;
static jclass g_class_LuaFunction = NULL;
static jclass g_class_NativeLuaFunction = NULL;
static jclass g_class_LuaUserdata = NULL;
static jclass g_class_Varargs = NULL;
static jclass g_class_LuaError = NULL;
static jclass g_class_String = NULL;
static jmethodID g_mid_String_init_bytes = NULL;
static jmethodID g_mid_String_getBytes_charset = NULL;
static jmethodID g_mid_LuaError_init = NULL;
static jstring g_str_utf8 = NULL;

static jmethodID g_mid_LuaTable_keysArray = NULL;
static jmethodID g_mid_LuaTable_get = NULL;

static jmethodID g_mid_LuaUserdata_init = NULL;
static jfieldID g_fid_LuaUserdata_m_instance = NULL;

static jfieldID g_fid_NIL = NULL;
static jfieldID g_fid_TRUE = NULL;
static jfieldID g_fid_FALSE = NULL;

static jmethodID g_mid_valueOf_long = NULL;
static jmethodID g_mid_valueOf_double = NULL;
static jmethodID g_mid_valueOf_string = NULL;
static jmethodID g_mid_LuaString_fromNativeBytes = NULL;
static jmethodID g_mid_LuaString_toUtf8Bytes = NULL;

static jmethodID g_mid_LuaBoolean_booleanValue = NULL;
static jmethodID g_mid_LuaInteger_longValue = NULL;
static jmethodID g_mid_LuaDouble_doubleValue = NULL;
static jmethodID g_mid_LuaValue_tojstring = NULL;

static jmethodID g_mid_NativeLuaTable_init = NULL;
static jmethodID g_mid_NativeLuaFunction_init = NULL;

static jfieldID g_fid_NativeLuaTable_ref = NULL;
static jfieldID g_fid_NativeLuaFunction_ref = NULL;

static jmethodID g_mid_LuaFunction_invoke = NULL;
static jmethodID g_mid_Varargs_of = NULL;
static jmethodID g_mid_Varargs_toArray = NULL;
static jfieldID g_fid_Varargs_EMPTY = NULL;

#define EXTRACT_MODE_OPT_STRING 0
#define EXTRACT_MODE_STR_OR_NUM 1
#define EXTRACT_MODE_LONG_NUM   2

#define CALLBACK_SENTINEL_MT "JNICallbackSentinelMT"
#define NOVELA_RESPONSE_MT "__novela_response_mt"

typedef struct {
    jobject globalRef;
} CallbackSentinel;

#include <pthread.h>

static lua_State **g_active_states = NULL;
static size_t g_active_states_count = 0;
static size_t g_active_states_cap = 0;
static pthread_mutex_t g_states_mutex = PTHREAD_MUTEX_INITIALIZER;
static _Atomic uint64_t g_states_epoch = 1;
static __thread lua_State *s_tls_cached_state = NULL;
static __thread uint64_t s_tls_cached_epoch = 0;

static int register_active_state(lua_State *L) {
    if (L == NULL) return 0;
    pthread_mutex_lock(&g_states_mutex);
    for (size_t i = 0; i < g_active_states_count; i++) {
        if (g_active_states[i] == L) {
            pthread_mutex_unlock(&g_states_mutex);
            return 1;
        }
    }
    for (size_t i = 0; i < g_active_states_count; i++) {
        if (g_active_states[i] == NULL) {
            g_active_states[i] = L;
            atomic_fetch_add_explicit(&g_states_epoch, 1, memory_order_release);
            pthread_mutex_unlock(&g_states_mutex);
            return 1;
        }
    }
    if (g_active_states_count < g_active_states_cap) {
        g_active_states[g_active_states_count++] = L;
        atomic_fetch_add_explicit(&g_states_epoch, 1, memory_order_release);
        pthread_mutex_unlock(&g_states_mutex);
        return 1;
    }
    size_t new_cap = (g_active_states_cap == 0) ? 16 : (g_active_states_cap * 2);
    lua_State **new_arr = (lua_State **)realloc(g_active_states, new_cap * sizeof(lua_State *));
    if (new_arr == NULL) {
        pthread_mutex_unlock(&g_states_mutex);
        return 0;
    }
    for (size_t i = g_active_states_cap; i < new_cap; i++) {
        new_arr[i] = NULL;
    }
    g_active_states = new_arr;
    g_active_states_cap = new_cap;
    g_active_states[g_active_states_count++] = L;
    atomic_fetch_add_explicit(&g_states_epoch, 1, memory_order_release);
    pthread_mutex_unlock(&g_states_mutex);
    return 1;
}

static void unregister_active_state(lua_State *L) {
    if (L == NULL) return;
    pthread_mutex_lock(&g_states_mutex);
    for (size_t i = 0; i < g_active_states_count; i++) {
        if (g_active_states[i] == L) {
            g_active_states[i] = NULL;
            break;
        }
    }
    while (g_active_states_count > 0 && g_active_states[g_active_states_count - 1] == NULL) {
        g_active_states_count--;
    }
    atomic_fetch_add_explicit(&g_states_epoch, 1, memory_order_release);
    pthread_mutex_unlock(&g_states_mutex);
}

static int is_active_state(lua_State *L) {
    if (L == NULL) return 0;
    int found = 0;
    pthread_mutex_lock(&g_states_mutex);
    for (size_t i = 0; i < g_active_states_count; i++) {
        if (g_active_states[i] == L) {
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_states_mutex);
    return found;
}

static lua_State *to_lua_state(jlong ptr) {
    if (ptr == 0) return NULL;
    lua_State *L = (lua_State *)(uintptr_t)ptr;
    uint64_t current_epoch = atomic_load_explicit(&g_states_epoch, memory_order_acquire);
    if (L == s_tls_cached_state && current_epoch == s_tls_cached_epoch) {
        return L;
    }
    if (!is_active_state(L)) {
        if (L == s_tls_cached_state) {
            s_tls_cached_state = NULL;
        }
        return NULL;
    }
    s_tls_cached_state = L;
    s_tls_cached_epoch = current_epoch;
    return L;
}

static JNIEnv *get_jni_env(int *should_detach) {
    JNIEnv *env = NULL;
    *should_detach = 0;
    if (g_vm == NULL) return NULL;
    jint res = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
    if (res == JNI_OK) {
        return env;
    }
    if (res == JNI_EDETACHED) {
#ifdef __ANDROID__
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK) {
#else
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **)&env, NULL) == JNI_OK) {
#endif
            *should_detach = 1;
            return env;
        }
    }
    return NULL;
}

/* Safe UTF-8 Java String constructor: never aborts ART on 4-byte UTF-8 or raw binary bytes. */
static jstring new_jstring_from_lbytes(JNIEnv *env, const char *str, size_t len) {
    if (str == NULL) return NULL;
    if (len == 0) {
        return (*env)->NewStringUTF(env, "");
    }
    /* Fast-path for short pure-ASCII strings: valid Modified UTF-8, avoids byte[] + String(bytes, UTF-8). */
    if (len < 4096) {
        char stack_buf[4096];
        int ascii_clean = 1;
        for (size_t i = 0; i < len; i++) {
            unsigned char ch = (unsigned char)str[i];
            if (ch == 0 || ch >= 0x80) {
                ascii_clean = 0;
                break;
            }
            stack_buf[i] = (char)ch;
        }
        if (ascii_clean) {
            stack_buf[len] = '\0';
            jstring fast_js = (*env)->NewStringUTF(env, stack_buf);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            } else if (fast_js != NULL) {
                return fast_js;
            }
        }
    }
    if (g_class_String != NULL && g_mid_String_init_bytes != NULL && g_str_utf8 != NULL) {
        if (len > (size_t)INT32_MAX) len = (size_t)INT32_MAX;
        jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
        if (bytes != NULL) {
            if (len > 0) {
                (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)str);
            }
            jstring js = (jstring)(*env)->NewObject(env, g_class_String, g_mid_String_init_bytes, bytes, g_str_utf8);
            (*env)->DeleteLocalRef(env, bytes);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            } else if (js != NULL) {
                return js;
            }
        } else if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    }
    return (*env)->NewStringUTF(env, "");
}

/* Push a jbyteArray onto the Lua stack as a lossless byte string via Lua-managed buffer. */
static void push_jbytearray_lstring(JNIEnv *env, lua_State *L, jbyteArray bytes) {
    if (bytes == NULL) {
        lua_pushliteral(L, "");
        return;
    }
    jsize len = (*env)->GetArrayLength(env, bytes);
    if (len <= 0) {
        lua_pushliteral(L, "");
        return;
    }
    if (!lua_checkstack(L, 2)) {
        lua_pushliteral(L, "");
        return;
    }
    luaL_Buffer b;
    char *dst = luaL_buffinitsize(L, &b, (size_t)len);
    (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)dst);
    luaL_pushresultsize(&b, (size_t)len);
}

/* Read pure-ASCII jstring (<= max_len) into u16; returns jlen (>= 0) on success or -1 for slow UTF-8 path. */
static jsize jstring_ascii_to_u16(JNIEnv *env, jstring js, jchar *u16, jsize max_len) {
    jsize jlen = (*env)->GetStringLength(env, js);
    if (jlen <= 0) return 0;
    if (jlen > max_len) return -1;
    (*env)->GetStringRegion(env, js, 0, jlen, u16);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return -1;
    }
    for (jsize i = 0; i < jlen; i++) {
        if (u16[i] > 0x7Fu) return -1;
    }
    return jlen;
}

/* Push a Java String encoded as standard UTF-8 (preserving 4-byte emoji and embedded '\0'). */
static void push_jstring_utf8(JNIEnv *env, lua_State *L, jstring js) {
    if (js == NULL) {
        lua_pushnil(L);
        return;
    }
    jchar u16[2048];
    jsize alen = jstring_ascii_to_u16(env, js, u16, 2048);
    if (alen == 0) {
        lua_pushliteral(L, "");
        return;
    }
    if (alen > 0) {
        if (!lua_checkstack(L, 2)) {
            lua_pushliteral(L, "");
            return;
        }
        luaL_Buffer b;
        char *dst = luaL_buffinitsize(L, &b, (size_t)alen);
        for (jsize i = 0; i < alen; i++) {
            dst[i] = (char)u16[i];
        }
        luaL_pushresultsize(&b, (size_t)alen);
        return;
    }
    if (g_mid_String_getBytes_charset != NULL && g_str_utf8 != NULL) {
        jbyteArray bytes = (jbyteArray)(*env)->CallObjectMethod(env, js, g_mid_String_getBytes_charset, g_str_utf8);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        } else if (bytes != NULL) {
            push_jbytearray_lstring(env, L, bytes);
            (*env)->DeleteLocalRef(env, bytes);
            return;
        }
    }
    const char *s = (*env)->GetStringUTFChars(env, js, NULL);
    if (s != NULL) {
        lua_pushstring(L, s);
        (*env)->ReleaseStringUTFChars(env, js, s);
    } else {
        lua_pushliteral(L, "");
    }
}

/* Extract standard UTF-8 NUL-terminated copy from jstring. Caller must free(). */
static char *jstring_to_utf8_dup(JNIEnv *env, jstring js, size_t *out_len) {
    if (js == NULL) {
        if (out_len) *out_len = 0;
        return NULL;
    }
    jchar u16[2048];
    jsize alen = jstring_ascii_to_u16(env, js, u16, 2048);
    if (alen >= 0) {
        char *buf = (char *)malloc((size_t)alen + 1);
        if (buf == NULL) {
            if (out_len) *out_len = 0;
            return NULL;
        }
        for (jsize i = 0; i < alen; i++) {
            buf[i] = (char)u16[i];
        }
        buf[alen] = '\0';
        if (out_len) *out_len = (size_t)alen;
        return buf;
    }
    if (g_mid_String_getBytes_charset != NULL && g_str_utf8 != NULL) {
        jbyteArray bytes = (jbyteArray)(*env)->CallObjectMethod(env, js, g_mid_String_getBytes_charset, g_str_utf8);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        } else if (bytes != NULL) {
            jsize len = (*env)->GetArrayLength(env, bytes);
            char *buf = (char *)malloc((size_t)len + 1);
            if (buf != NULL) {
                if (len > 0) {
                    (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)buf);
                }
                buf[len] = '\0';
                if (out_len) *out_len = (size_t)len;
                (*env)->DeleteLocalRef(env, bytes);
                return buf;
            }
            (*env)->DeleteLocalRef(env, bytes);
        }
    }
    const char *s = (*env)->GetStringUTFChars(env, js, NULL);
    if (s == NULL) {
        if (out_len) *out_len = 0;
        return NULL;
    }
    size_t len = strlen(s);
    char *buf = (char *)malloc(len + 1);
    if (buf != NULL) {
        memcpy(buf, s, len + 1);
        if (out_len) *out_len = len;
    }
    (*env)->ReleaseStringUTFChars(env, js, s);
    return buf;
}

static void throw_lua_error_len(JNIEnv *env, const char *msg, size_t len) {
    if (g_class_LuaError == NULL) return;
    if (msg == NULL) {
        msg = "Lua error";
        len = 9;
    }
    if (g_mid_LuaError_init != NULL) {
        jstring jmsg = new_jstring_from_lbytes(env, msg, len);
        if (jmsg != NULL) {
            jthrowable errObj = (jthrowable)(*env)->NewObject(env, g_class_LuaError, g_mid_LuaError_init, jmsg);
            (*env)->DeleteLocalRef(env, jmsg);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            } else if (errObj != NULL) {
                (*env)->Throw(env, errObj);
                (*env)->DeleteLocalRef(env, errObj);
                return;
            }
        }
    }
    (*env)->ThrowNew(env, g_class_LuaError, "Lua error");
}

static void throw_lua_error(JNIEnv *env, const char *msg) {
    throw_lua_error_len(env, msg, msg ? strlen(msg) : 0);
}

/* Instruction budget circuit breaker for top-level protected calls (prevents infinite loops). */
#define EXEC_HOOK_QUANTUM 100000
#define EXEC_MAX_QUANTA 2000u

static void execution_guard_hook(lua_State *L, lua_Debug *ar) {
    (void)ar;
    uintptr_t *slot = (uintptr_t *)lua_getextraspace(L);
    if (*slot == 0) {
        luaL_error(L, "Lua execution instruction limit exceeded (possible infinite loop)");
        return;
    }
    (*slot)--;
}

static int guarded_lua_pcall(lua_State *L, int nargs, int nresults, int errfunc) {
    int is_top_level = (lua_gethook(L) == NULL);
    if (is_top_level) {
        uintptr_t *slot = (uintptr_t *)lua_getextraspace(L);
        *slot = (uintptr_t)EXEC_MAX_QUANTA;
        lua_sethook(L, execution_guard_hook, LUA_MASKCOUNT, EXEC_HOOK_QUANTUM);
    }
    int status = lua_pcall(L, nargs, nresults, errfunc);
    if (is_top_level) {
        lua_sethook(L, NULL, 0, 0);
        *((uintptr_t *)lua_getextraspace(L)) = 0;
    }
    return status;
}

// Redirect Lua print() output to Android Logcat
static int android_lua_print(lua_State *L) {
    int n = lua_gettop(L);
    char buf[2048];
    size_t offset = 0;
    for (int i = 1; i <= n; i++) {
        if (i > 1 && offset + 1 < sizeof(buf)) {
            buf[offset++] = '\t';
        }
        size_t len = 0;
        const char *s = luaL_tolstring(L, i, &len);
        if (s != NULL && offset + len < sizeof(buf)) {
            memcpy(buf + offset, s, len);
            offset += len;
        }
        lua_pop(L, 1);
    }
    buf[offset] = '\0';
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", buf);
#else
    printf("%s\n", buf);
    fflush(stdout);
#endif
    return 0;
}

// Garbage-collector metamethod for host function callback userdata
static int callback_sentinel_gc(lua_State *L) {
    CallbackSentinel *s = (CallbackSentinel *)luaL_checkudata(L, 1, CALLBACK_SENTINEL_MT);
    if (s != NULL && s->globalRef != NULL) {
        int should_detach = 0;
        JNIEnv *env = get_jni_env(&should_detach);
        if (env != NULL) {
            (*env)->DeleteGlobalRef(env, s->globalRef);
        }
        s->globalRef = NULL;
        if (should_detach && g_vm != NULL) {
            (*g_vm)->DetachCurrentThread(g_vm);
        }
    }
    return 0;
}

static void register_sentinel_mt(lua_State *L) {
    if (luaL_newmetatable(L, CALLBACK_SENTINEL_MT)) {
        lua_pushcfunction(L, callback_sentinel_gc);
        lua_setfield(L, -2, "__gc");
    }
    lua_pop(L, 1);
}

// Forward declarations
static jobject lua_value_from_stack(JNIEnv *env, lua_State *L, int index, jlong statePtr);
static void push_lua_value(JNIEnv *env, lua_State *L, jobject jval);

// C Dispatcher for Kotlin/Java host callbacks invoked by Lua
static int jni_callback_dispatcher(lua_State *L) {
    int should_detach = 0;
    JNIEnv *env = get_jni_env(&should_detach);
    if (env == NULL) {
        return luaL_error(L, "Failed to obtain JNIEnv for callback execution");
    }

    CallbackSentinel *s = (CallbackSentinel *)luaL_checkudata(L, lua_upvalueindex(1), CALLBACK_SENTINEL_MT);
    if (s == NULL || s->globalRef == NULL) {
        if (should_detach) (*g_vm)->DetachCurrentThread(g_vm);
        return luaL_error(L, "Callback reference has already been released");
    }
    jobject callback = s->globalRef;

    int nargs = lua_gettop(L);
    jlong statePtr = (jlong)(uintptr_t)L;
    jobject varargsIn = NULL;
    /* LuaValue extends Varargs: bypass Object[] + Varargs.of wrapping on 0-arg and 1-arg calls. */
    if (nargs == 0 && g_fid_Varargs_EMPTY != NULL) {
        varargsIn = (*env)->GetStaticObjectField(env, g_class_Varargs, g_fid_Varargs_EMPTY);
    } else if (nargs == 1) {
        varargsIn = lua_value_from_stack(env, L, 1, statePtr);
    } else {
        jobjectArray argsArray = (*env)->NewObjectArray(env, nargs, g_class_LuaValue, NULL);
        if (argsArray != NULL) {
            for (int i = 1; i <= nargs; i++) {
                jobject val = lua_value_from_stack(env, L, i, statePtr);
                if (val != NULL) {
                    (*env)->SetObjectArrayElement(env, argsArray, i - 1, val);
                    (*env)->DeleteLocalRef(env, val);
                }
            }
            if (g_mid_Varargs_of != NULL && !(*env)->ExceptionCheck(env)) {
                varargsIn = (*env)->CallStaticObjectMethod(env, g_class_Varargs, g_mid_Varargs_of, argsArray);
            }
            (*env)->DeleteLocalRef(env, argsArray);
        }
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (varargsIn) {
            (*env)->DeleteLocalRef(env, varargsIn);
            varargsIn = NULL;
        }
    }
    if (varargsIn == NULL || g_mid_LuaFunction_invoke == NULL) {
        if (varargsIn) (*env)->DeleteLocalRef(env, varargsIn);
        if (should_detach) (*g_vm)->DetachCurrentThread(g_vm);
        return luaL_error(L, "JNI callback invocation unavailable");
    }

    jobject varargsOut = (*env)->CallObjectMethod(env, callback, g_mid_LuaFunction_invoke, varargsIn);
    (*env)->DeleteLocalRef(env, varargsIn);

    jthrowable exc = (*env)->ExceptionOccurred(env);
    if (exc != NULL) {
        (*env)->ExceptionClear(env);
        jclass excClass = (*env)->GetObjectClass(env, exc);
        jmethodID midGetMessage = (*env)->GetMethodID(env, excClass, "getMessage", "()Ljava/lang/String;");
        jstring jmsg = midGetMessage ? (jstring)(*env)->CallObjectMethod(env, exc, midGetMessage) : NULL;
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            jmsg = NULL;
        }
        size_t msgLen = 0;
        char *utf8Msg = jmsg ? jstring_to_utf8_dup(env, jmsg, &msgLen) : NULL;
        char errBuf[512];
        if (utf8Msg != NULL && msgLen > 0) {
            size_t copyLen = msgLen < sizeof(errBuf) - 1 ? msgLen : sizeof(errBuf) - 1;
            memcpy(errBuf, utf8Msg, copyLen);
            errBuf[copyLen] = '\0';
        } else {
            snprintf(errBuf, sizeof(errBuf), "Kotlin callback exception");
        }
        if (utf8Msg) free(utf8Msg);
        if (jmsg) (*env)->DeleteLocalRef(env, jmsg);
        (*env)->DeleteLocalRef(env, excClass);
        (*env)->DeleteLocalRef(env, exc);
        if (should_detach) (*g_vm)->DetachCurrentThread(g_vm);
        return luaL_error(L, "%s", errBuf);
    }

    int resultCount = 0;
    if (varargsOut != NULL) {
        if ((*env)->IsInstanceOf(env, varargsOut, g_class_LuaValue)) {
            push_lua_value(env, L, varargsOut);
            resultCount = 1;
        } else {
            jobjectArray resArray = (g_mid_Varargs_toArray != NULL)
                ? (jobjectArray)(*env)->CallObjectMethod(env, varargsOut, g_mid_Varargs_toArray)
                : NULL;
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                resArray = NULL;
            }
            if (resArray != NULL) {
                jsize len = (*env)->GetArrayLength(env, resArray);
                for (jsize i = 0; i < len; i++) {
                    jobject v = (*env)->GetObjectArrayElement(env, resArray, i);
                    push_lua_value(env, L, v);
                    (*env)->DeleteLocalRef(env, v);
                }
                resultCount = (int)len;
                (*env)->DeleteLocalRef(env, resArray);
            }
        }
        (*env)->DeleteLocalRef(env, varargsOut);
    }

    if (should_detach) (*g_vm)->DetachCurrentThread(g_vm);
    return resultCount;
}

static void log_jni(const char *msg) {
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "NOVELA_LUA_JNI", "%s", msg);
#ifndef NDEBUG
    FILE *f = fopen("/sdcard/Download/novela_startup_log.txt", "a");
    if (f) {
        fprintf(f, "JNI: %s\n", msg);
        fclose(f);
    }
#endif
#else
    (void)msg;
#endif
}

#ifndef NDEBUG
static const int s_crash_signals[] = { SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL };
static struct sigaction s_old_sigactions[sizeof(s_crash_signals) / sizeof(s_crash_signals[0])];

static void native_crash_handler(int sig, siginfo_t *info, void *ucontext) {
    int idx = -1;
    size_t count = sizeof(s_crash_signals) / sizeof(s_crash_signals[0]);
    for (size_t i = 0; i < count; i++) {
        if (s_crash_signals[i] == sig) {
            idx = (int)i;
            break;
        }
    }

    /* Chain to pre-existing handler (e.g., ART FaultManager for implicit null checks) first.
     * If ART handles the signal and returns, it was not a fatal native crash. */
    if (idx >= 0) {
        struct sigaction *old = &s_old_sigactions[idx];
        if ((old->sa_flags & SA_SIGINFO) && old->sa_sigaction != NULL &&
            old->sa_sigaction != native_crash_handler) {
            old->sa_sigaction(sig, info, ucontext);
            return;
        }
        if (!(old->sa_flags & SA_SIGINFO) &&
            old->sa_handler != SIG_DFL && old->sa_handler != SIG_IGN && old->sa_handler != NULL) {
            old->sa_handler(sig);
            return;
        }
    }

    int fd = open("/sdcard/Download/novela_crash.txt", O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd >= 0) {
        char msg[256];
        int n = snprintf(msg, sizeof(msg),
            "=== NATIVE SIGNAL CRASH ===\nSignal: %d (%s), Code: %d, Fault Address: %p\n",
            sig,
            sig == SIGSEGV ? "SIGSEGV" :
            sig == SIGABRT ? "SIGABRT" :
            sig == SIGBUS  ? "SIGBUS"  :
            sig == SIGFPE  ? "SIGFPE"  :
            sig == SIGILL  ? "SIGILL"  : "UNKNOWN",
            info ? info->si_code : -1,
            info ? info->si_addr : NULL);
        if (n > 0) write(fd, msg, (size_t)n);
        close(fd);
    }
    int fd2 = open("/sdcard/Download/novela_startup_log.txt", O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd2 >= 0) {
        char msg2[256];
        int n2 = snprintf(msg2, sizeof(msg2),
            "JNI CRASH: Signal %d received at %p\n", sig, info ? info->si_addr : NULL);
        if (n2 > 0) write(fd2, msg2, (size_t)n2);
        close(fd2);
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

static void install_crash_handlers(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_flags = SA_SIGINFO;
    sa.sa_sigaction = native_crash_handler;
    sigemptyset(&sa.sa_mask);
    size_t count = sizeof(s_crash_signals) / sizeof(s_crash_signals[0]);
    for (size_t i = 0; i < count; i++) {
        sigaction(s_crash_signals[i], &sa, &s_old_sigactions[i]);
    }
}
#endif

static int jni_lookup_failed(JNIEnv *env, const void *ptr, const char *kind, const char *name, const char *sig) {
    if ((*env)->ExceptionCheck(env) || ptr == NULL) {
        (*env)->ExceptionClear(env);
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_ERROR, "NOVELA_LUA_JNI", "%s failed: %s %s", kind, name, sig);
#else
        (void)kind; (void)name; (void)sig;
#endif
        return 1;
    }
    return 0;
}

static jclass safe_find_global_class(JNIEnv *env, const char *name) {
    jclass localCls = (*env)->FindClass(env, name);
    if (jni_lookup_failed(env, localCls, "FindClass", name, "")) {
        log_jni("JNI_OnLoad: FindClass failed");
        if (localCls) (*env)->DeleteLocalRef(env, localCls);
        return NULL;
    }
    jclass globalCls = (jclass)(*env)->NewGlobalRef(env, localCls);
    (*env)->DeleteLocalRef(env, localCls);
    return globalCls;
}

static jmethodID safe_get_method_id(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    if (cls == NULL) return NULL;
    jmethodID mid = (*env)->GetMethodID(env, cls, name, sig);
    return jni_lookup_failed(env, mid, "GetMethodID", name, sig) ? NULL : mid;
}

static jmethodID safe_get_static_method_id(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    if (cls == NULL) return NULL;
    jmethodID mid = (*env)->GetStaticMethodID(env, cls, name, sig);
    return jni_lookup_failed(env, mid, "GetStaticMethodID", name, sig) ? NULL : mid;
}

static jfieldID safe_get_field_id(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    if (cls == NULL) return NULL;
    jfieldID fid = (*env)->GetFieldID(env, cls, name, sig);
    return jni_lookup_failed(env, fid, "GetFieldID", name, sig) ? NULL : fid;
}

static jfieldID safe_get_static_field_id(JNIEnv *env, jclass cls, const char *name, const char *sig) {
    if (cls == NULL) return NULL;
    jfieldID fid = (*env)->GetStaticFieldID(env, cls, name, sig);
    return jni_lookup_failed(env, fid, "GetStaticFieldID", name, sig) ? NULL : fid;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
#ifndef NDEBUG
    install_crash_handlers();
#endif
    log_jni("JNI_OnLoad started");
    g_vm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        log_jni("JNI_OnLoad: GetEnv failed");
        return JNI_ERR;
    }

    g_class_LuaValue = safe_find_global_class(env, "com/github/anaruto/lua/LuaValue");
    g_class_LuaNil = safe_find_global_class(env, "com/github/anaruto/lua/LuaNil");
    g_class_LuaBoolean = safe_find_global_class(env, "com/github/anaruto/lua/LuaBoolean");
    g_class_LuaInteger = safe_find_global_class(env, "com/github/anaruto/lua/LuaInteger");
    g_class_LuaDouble = safe_find_global_class(env, "com/github/anaruto/lua/LuaDouble");
    g_class_LuaString = safe_find_global_class(env, "com/github/anaruto/lua/LuaString");
    g_class_LuaTable = safe_find_global_class(env, "com/github/anaruto/lua/LuaTable");
    g_class_NativeLuaTable = safe_find_global_class(env, "com/github/anaruto/lua/NativeLuaTable");
    g_class_LuaFunction = safe_find_global_class(env, "com/github/anaruto/lua/LuaFunction");
    g_class_LuaUserdata = safe_find_global_class(env, "com/github/anaruto/lua/LuaUserdata");
    g_class_NativeLuaFunction = safe_find_global_class(env, "com/github/anaruto/lua/NativeLuaFunction");
    g_class_Varargs = safe_find_global_class(env, "com/github/anaruto/lua/Varargs");
    g_class_LuaError = safe_find_global_class(env, "com/github/anaruto/lua/LuaError");
    g_class_String = safe_find_global_class(env, "java/lang/String");

    g_mid_LuaError_init = safe_get_method_id(env, g_class_LuaError, "<init>", "(Ljava/lang/String;)V");
    g_mid_String_init_bytes = safe_get_method_id(env, g_class_String, "<init>", "([BLjava/lang/String;)V");
    g_mid_String_getBytes_charset = safe_get_method_id(env, g_class_String, "getBytes", "(Ljava/lang/String;)[B");

    jstring local_utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (local_utf8 != NULL) {
        g_str_utf8 = (jstring)(*env)->NewGlobalRef(env, local_utf8);
        (*env)->DeleteLocalRef(env, local_utf8);
    }

    g_fid_NIL = safe_get_static_field_id(env, g_class_LuaValue, "NIL", "Lcom/github/anaruto/lua/LuaNil;");
    g_fid_TRUE = safe_get_static_field_id(env, g_class_LuaValue, "TRUE", "Lcom/github/anaruto/lua/LuaBoolean;");
    g_fid_FALSE = safe_get_static_field_id(env, g_class_LuaValue, "FALSE", "Lcom/github/anaruto/lua/LuaBoolean;");

    g_mid_valueOf_long = safe_get_static_method_id(env, g_class_LuaInteger, "valueOf", "(J)Lcom/github/anaruto/lua/LuaInteger;");
    g_mid_LuaInteger_longValue = safe_get_method_id(env, g_class_LuaInteger, "longValue", "()J");
    g_mid_valueOf_double = safe_get_static_method_id(env, g_class_LuaDouble, "valueOf", "(D)Lcom/github/anaruto/lua/LuaDouble;");
    g_mid_LuaDouble_doubleValue = safe_get_method_id(env, g_class_LuaDouble, "doubleValue", "()D");
    g_mid_valueOf_string = safe_get_static_method_id(env, g_class_LuaString, "valueOf", "(Ljava/lang/String;)Lcom/github/anaruto/lua/LuaString;");
    g_mid_LuaString_fromNativeBytes = safe_get_static_method_id(env, g_class_LuaString, "fromNativeBytes", "([B)Lcom/github/anaruto/lua/LuaString;");
    g_mid_LuaString_toUtf8Bytes = safe_get_method_id(env, g_class_LuaString, "toUtf8Bytes", "()[B");
    g_mid_LuaBoolean_booleanValue = safe_get_method_id(env, g_class_LuaBoolean, "booleanValue", "()Z");
    g_mid_LuaValue_tojstring = safe_get_method_id(env, g_class_LuaValue, "tojstring", "()Ljava/lang/String;");
    g_mid_LuaTable_keysArray = safe_get_method_id(env, g_class_LuaTable, "keysArray", "()[Lcom/github/anaruto/lua/LuaValue;");
    g_mid_LuaTable_get = safe_get_method_id(env, g_class_LuaTable, "get", "(Lcom/github/anaruto/lua/LuaValue;)Lcom/github/anaruto/lua/LuaValue;");
    g_mid_NativeLuaTable_init = safe_get_method_id(env, g_class_NativeLuaTable, "<init>", "(JI)V");
    g_fid_NativeLuaTable_ref = safe_get_field_id(env, g_class_NativeLuaTable, "ref", "I");
    g_mid_LuaUserdata_init = safe_get_method_id(env, g_class_LuaUserdata, "<init>", "(Ljava/lang/Object;)V");
    g_fid_LuaUserdata_m_instance = safe_get_field_id(env, g_class_LuaUserdata, "m_instance", "Ljava/lang/Object;");
    g_mid_NativeLuaFunction_init = safe_get_method_id(env, g_class_NativeLuaFunction, "<init>", "(JI)V");
    g_fid_NativeLuaFunction_ref = safe_get_field_id(env, g_class_NativeLuaFunction, "ref", "I");
    g_mid_LuaFunction_invoke = safe_get_method_id(env, g_class_LuaFunction, "invoke", "(Lcom/github/anaruto/lua/Varargs;)Lcom/github/anaruto/lua/Varargs;");
    g_mid_Varargs_of = safe_get_static_method_id(env, g_class_Varargs, "of", "([Lcom/github/anaruto/lua/LuaValue;)Lcom/github/anaruto/lua/Varargs;");
    g_mid_Varargs_toArray = safe_get_method_id(env, g_class_Varargs, "toArray", "()[Lcom/github/anaruto/lua/LuaValue;");
    g_fid_Varargs_EMPTY = safe_get_static_field_id(env, g_class_Varargs, "EMPTY", "Lcom/github/anaruto/lua/Varargs;");

    if (g_class_LuaValue == NULL || g_fid_NIL == NULL || g_fid_TRUE == NULL || g_fid_FALSE == NULL ||
        g_mid_LuaValue_tojstring == NULL || g_mid_valueOf_long == NULL || g_mid_LuaInteger_longValue == NULL ||
        g_mid_valueOf_double == NULL || g_mid_LuaDouble_doubleValue == NULL ||
        g_mid_valueOf_string == NULL || g_mid_LuaString_fromNativeBytes == NULL || g_mid_LuaString_toUtf8Bytes == NULL ||
        g_mid_LuaBoolean_booleanValue == NULL || g_mid_LuaTable_keysArray == NULL || g_mid_LuaTable_get == NULL ||
        g_mid_NativeLuaTable_init == NULL || g_fid_NativeLuaTable_ref == NULL ||
        g_mid_NativeLuaFunction_init == NULL || g_fid_NativeLuaFunction_ref == NULL ||
        g_mid_LuaFunction_invoke == NULL || g_mid_Varargs_of == NULL || g_mid_Varargs_toArray == NULL ||
        g_class_LuaError == NULL || g_mid_LuaError_init == NULL || g_str_utf8 == NULL) {
        log_jni("JNI_OnLoad: required JNI class/method/field lookup failed");
        return JNI_ERR;
    }

    log_jni("JNI_OnLoad completed successfully");
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return;
    }

    if (g_class_LuaValue) (*env)->DeleteGlobalRef(env, g_class_LuaValue);
    if (g_class_LuaNil) (*env)->DeleteGlobalRef(env, g_class_LuaNil);
    if (g_class_LuaBoolean) (*env)->DeleteGlobalRef(env, g_class_LuaBoolean);
    if (g_class_LuaInteger) (*env)->DeleteGlobalRef(env, g_class_LuaInteger);
    if (g_class_LuaDouble) (*env)->DeleteGlobalRef(env, g_class_LuaDouble);
    if (g_class_LuaString) (*env)->DeleteGlobalRef(env, g_class_LuaString);
    if (g_class_LuaTable) (*env)->DeleteGlobalRef(env, g_class_LuaTable);
    if (g_class_NativeLuaTable) (*env)->DeleteGlobalRef(env, g_class_NativeLuaTable);
    if (g_class_LuaFunction) (*env)->DeleteGlobalRef(env, g_class_LuaFunction);
    if (g_class_NativeLuaFunction) (*env)->DeleteGlobalRef(env, g_class_NativeLuaFunction);
    if (g_class_LuaUserdata) (*env)->DeleteGlobalRef(env, g_class_LuaUserdata);
    if (g_class_Varargs) (*env)->DeleteGlobalRef(env, g_class_Varargs);
    if (g_class_LuaError) (*env)->DeleteGlobalRef(env, g_class_LuaError);
    if (g_class_String) (*env)->DeleteGlobalRef(env, g_class_String);
    if (g_str_utf8) (*env)->DeleteGlobalRef(env, g_str_utf8);
}

// Convert a Lua stack value to a polymorphic jobject (LuaValue)
static jobject lua_value_from_stack(JNIEnv *env, lua_State *L, int index, jlong statePtr) {
    int type = lua_type(L, index);
    switch (type) {
        case LUA_TNIL:
        case LUA_TNONE:
            return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);

        case LUA_TBOOLEAN:
            return lua_toboolean(L, index)
                ? (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_TRUE)
                : (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_FALSE);

        case LUA_TNUMBER:
            if (lua_isinteger(L, index)) {
                jlong val = (jlong)lua_tointeger(L, index);
                return (*env)->CallStaticObjectMethod(env, g_class_LuaInteger, g_mid_valueOf_long, val);
            } else {
                jdouble val = (jdouble)lua_tonumber(L, index);
                return (*env)->CallStaticObjectMethod(env, g_class_LuaDouble, g_mid_valueOf_double, val);
            }

        case LUA_TSTRING: {
            size_t len = 0;
            const char *str = lua_tolstring(L, index, &len);
            if (len > (size_t)INT32_MAX) len = (size_t)INT32_MAX;
            if (g_mid_LuaString_fromNativeBytes != NULL) {
                jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
                if (bytes != NULL) {
                    if (len > 0 && str != NULL) {
                        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)str);
                    }
                    jobject obj = (*env)->CallStaticObjectMethod(env, g_class_LuaString, g_mid_LuaString_fromNativeBytes, bytes);
                    (*env)->DeleteLocalRef(env, bytes);
                    if ((*env)->ExceptionCheck(env)) {
                        (*env)->ExceptionClear(env);
                    } else if (obj != NULL) {
                        return obj;
                    }
                } else if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                }
            }
            jstring js = new_jstring_from_lbytes(env, str ? str : "", str ? len : 0);
            jobject obj = (*env)->CallStaticObjectMethod(env, g_class_LuaString, g_mid_valueOf_string, js);
            (*env)->DeleteLocalRef(env, js);
            return obj;
        }

        case LUA_TTABLE: {
            lua_pushvalue(L, index);
            int ref = luaL_ref(L, LUA_REGISTRYINDEX);
            if (g_class_NativeLuaTable != NULL && g_mid_NativeLuaTable_init != NULL) {
                jobject obj = (*env)->NewObject(env, g_class_NativeLuaTable, g_mid_NativeLuaTable_init, statePtr, (jint)ref);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                    return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
                }
                return obj;
            }
            return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
        }

        case LUA_TFUNCTION: {
            lua_pushvalue(L, index);
            int ref = luaL_ref(L, LUA_REGISTRYINDEX);
            if (g_class_NativeLuaFunction != NULL && g_mid_NativeLuaFunction_init != NULL) {
                jobject obj = (*env)->NewObject(env, g_class_NativeLuaFunction, g_mid_NativeLuaFunction_init, statePtr, (jint)ref);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                    return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
                }
                return obj;
            }
            return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
        }

        case LUA_TUSERDATA: {
            CallbackSentinel *s = (CallbackSentinel *)luaL_testudata(L, index, CALLBACK_SENTINEL_MT);
            if (s != NULL && s->globalRef != NULL && g_class_LuaUserdata != NULL) {
                return (*env)->NewObject(env, g_class_LuaUserdata, g_mid_LuaUserdata_init, s->globalRef);
            }
            // Fall through to default
            size_t s_len = 0;
            const char *s_str = luaL_tolstring(L, index, &s_len);
            jstring js = new_jstring_from_lbytes(env, s_str ? s_str : "", s_str ? s_len : 0);
            lua_pop(L, 1);
            jobject obj = (*env)->CallStaticObjectMethod(env, g_class_LuaString, g_mid_valueOf_string, js);
            (*env)->DeleteLocalRef(env, js);
            return obj;
        }

        default: {
            // Userdata, Thread, etc. - fall back to string representation
            size_t s_len = 0;
            const char *s = luaL_tolstring(L, index, &s_len);
            jstring js = new_jstring_from_lbytes(env, s ? s : "", s ? s_len : 0);
            lua_pop(L, 1);
            jobject obj = (*env)->CallStaticObjectMethod(env, g_class_LuaString, g_mid_valueOf_string, js);
            (*env)->DeleteLocalRef(env, js);
            return obj;
        }
    }
}

// Push a polymorphic Kotlin LuaValue onto the Lua stack
static void push_lua_value(JNIEnv *env, lua_State *L, jobject jval) {
    if (jval == NULL) {
        lua_pushnil(L);
        return;
    }

    if ((*env)->IsInstanceOf(env, jval, g_class_LuaNil)) {
        lua_pushnil(L);
    } else if ((*env)->IsInstanceOf(env, jval, g_class_LuaBoolean)) {
        jboolean b = (*env)->CallBooleanMethod(env, jval, g_mid_LuaBoolean_booleanValue);
        lua_pushboolean(L, b ? 1 : 0);
    } else if ((*env)->IsInstanceOf(env, jval, g_class_LuaInteger)) {
        jlong l = (*env)->CallLongMethod(env, jval, g_mid_LuaInteger_longValue);
        lua_pushinteger(L, (lua_Integer)l);
    } else if ((*env)->IsInstanceOf(env, jval, g_class_LuaDouble)) {
        jdouble d = (*env)->CallDoubleMethod(env, jval, g_mid_LuaDouble_doubleValue);
        lua_pushnumber(L, (lua_Number)d);
    } else if ((*env)->IsInstanceOf(env, jval, g_class_LuaString)) {
        if (g_mid_LuaString_toUtf8Bytes != NULL) {
            jbyteArray bytes = (jbyteArray)(*env)->CallObjectMethod(env, jval, g_mid_LuaString_toUtf8Bytes);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            } else if (bytes != NULL) {
                push_jbytearray_lstring(env, L, bytes);
                (*env)->DeleteLocalRef(env, bytes);
                return;
            }
        }
        jstring js = (jstring)(*env)->CallObjectMethod(env, jval, g_mid_LuaValue_tojstring);
        if (js != NULL) {
            push_jstring_utf8(env, L, js);
            (*env)->DeleteLocalRef(env, js);
        } else {
            lua_pushliteral(L, "");
        }
    } else if (g_class_NativeLuaTable != NULL && (*env)->IsInstanceOf(env, jval, g_class_NativeLuaTable)) {
        jint ref = (g_fid_NativeLuaTable_ref != NULL) ? (*env)->GetIntField(env, jval, g_fid_NativeLuaTable_ref) : -1;
        if (ref != -1) {
            lua_rawgeti(L, LUA_REGISTRYINDEX, ref);
        } else {
            lua_pushnil(L);
        }
    } else if (g_class_LuaTable != NULL && (*env)->IsInstanceOf(env, jval, g_class_LuaTable)) {
        // Kotlin in-memory LuaTable: create new table in Lua and copy entries
        lua_newtable(L);
        if (g_mid_LuaTable_keysArray != NULL && g_mid_LuaTable_get != NULL) {
            jobjectArray keys = (jobjectArray)(*env)->CallObjectMethod(env, jval, g_mid_LuaTable_keysArray);
            if (keys != NULL) {
                jsize len = (*env)->GetArrayLength(env, keys);
                for (jsize i = 0; i < len; i++) {
                    jobject k = (*env)->GetObjectArrayElement(env, keys, i);
                    jobject v = (*env)->CallObjectMethod(env, jval, g_mid_LuaTable_get, k);
                    push_lua_value(env, L, k);
                    push_lua_value(env, L, v);
                    lua_settable(L, -3);
                    if (k) (*env)->DeleteLocalRef(env, k);
                    if (v) (*env)->DeleteLocalRef(env, v);
                }
                (*env)->DeleteLocalRef(env, keys);
            }
        }
    } else if (g_class_NativeLuaFunction != NULL && (*env)->IsInstanceOf(env, jval, g_class_NativeLuaFunction)) {
        jint ref = (g_fid_NativeLuaFunction_ref != NULL) ? (*env)->GetIntField(env, jval, g_fid_NativeLuaFunction_ref) : -1;
        if (ref != -1) {
            lua_rawgeti(L, LUA_REGISTRYINDEX, ref);
        } else {
            lua_pushnil(L);
        }
    } else if ((*env)->IsInstanceOf(env, jval, g_class_LuaFunction)) {
        // Kotlin/Java host function callback registered into Lua
        register_sentinel_mt(L);
        CallbackSentinel *s = (CallbackSentinel *)lua_newuserdata(L, sizeof(CallbackSentinel));
        s->globalRef = (*env)->NewGlobalRef(env, jval);
        luaL_setmetatable(L, CALLBACK_SENTINEL_MT);
        lua_pushcclosure(L, jni_callback_dispatcher, 1);
    } else if (g_class_LuaUserdata != NULL && (*env)->IsInstanceOf(env, jval, g_class_LuaUserdata)) {
        // Kotlin/Java host userdata
        register_sentinel_mt(L);
        CallbackSentinel *s = (CallbackSentinel *)lua_newuserdata(L, sizeof(CallbackSentinel));
        jobject inst = (*env)->GetObjectField(env, jval, g_fid_LuaUserdata_m_instance);
        s->globalRef = inst ? (*env)->NewGlobalRef(env, inst) : NULL;
        luaL_setmetatable(L, CALLBACK_SENTINEL_MT);
    } else {
        // Fallback: convert to string via tojstring()
        jstring js = (jstring)(*env)->CallObjectMethod(env, jval, g_mid_LuaValue_tojstring);
        if (js != NULL) {
            push_jstring_utf8(env, L, js);
            (*env)->DeleteLocalRef(env, js);
        } else {
            lua_pushnil(L);
        }
    }
}

// =========================================================================
// Globals native bindings (LuaJ architecture)
// =========================================================================

static int string_call_self(lua_State *L) {
    lua_pushvalue(L, 1);
    return 1;
}

/*
 * res:toHtml([baseUrl]) / res:to_html([baseUrl])
 * Parses response.body directly via C html_parse(body[, baseUrl]) so the
 * returned LuaHtmlDocument userdata stays a native userdata on the Lua stack.
 */
static int response_to_html(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);

    int has_base_uri = 0;
    if (lua_gettop(L) >= 2 && lua_type(L, 2) == LUA_TSTRING) {
        size_t arg_len = 0;
        lua_tolstring(L, 2, &arg_len);
        if (arg_len > 0) {
            has_base_uri = 1;
        }
    }

    lua_getfield(L, 1, "body");
    if (lua_type(L, -1) != LUA_TSTRING) {
        lua_pop(L, 1);
        lua_pushnil(L);
        return 1;
    }

    lua_getglobal(L, "html_parse");
    if (!lua_isfunction(L, -1)) {
        lua_pop(L, 2); // pop html_parse, body
        return luaL_error(L, "html_parse function not available");
    }

    lua_pushvalue(L, -2); // push body string
    int nargs = 1;
    if (has_base_uri) {
        lua_pushvalue(L, 2);
        nargs = 2;
    } else {
        lua_getfield(L, 1, "_request_url");
        if (lua_type(L, -1) == LUA_TSTRING) {
            size_t req_len = 0;
            lua_tolstring(L, -1, &req_len);
            if (req_len > 0) {
                nargs = 2;
            } else {
                lua_pop(L, 1);
            }
        } else {
            lua_pop(L, 1);
        }
    }

    lua_call(L, nargs, 1);
    lua_remove(L, -2); // remove fetched body below parsed doc
    return 1;
}

static void ensure_novela_response_mt(lua_State *L) {
    if (luaL_newmetatable(L, NOVELA_RESPONSE_MT)) {
        lua_newtable(L); // __index table
        lua_pushcfunction(L, response_to_html);
        lua_setfield(L, -2, "toHtml");
        lua_pushcfunction(L, response_to_html);
        lua_setfield(L, -2, "to_html");
        lua_setfield(L, -2, "__index");
    }
}

JNIEXPORT jlong JNICALL
Java_com_github_anaruto_lua_Globals_nativeNewState(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    lua_State *L = luaL_newstate();
    if (L != NULL) {
        register_active_state(L);
        luaL_openlibs(L);
        // Generational GC is significantly faster for short-lived DOM/Regex/JSON scraper objects
        lua_gc(L, LUA_GCGEN);
        // Hook print to Android Logcat
        lua_register(L, "print", android_lua_print);

        // Pre-create shared metatable for HTTP response tables (:toHtml / :to_html)
        ensure_novela_response_mt(L);
        lua_pop(L, 1);

        // Support Shosetsu/NoveLA OOP string getter idiom: ("text"):text() or el:text()
        lua_pushliteral(L, "");
        if (lua_getmetatable(L, -1)) {
            lua_pushcfunction(L, string_call_self);
            lua_setfield(L, -2, "__call");
            lua_pop(L, 1);
        }
        lua_pop(L, 1);
    }
    return (jlong)(uintptr_t)L;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeClose(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env;
    (void)clazz;
    if (ptr == 0) return;
    lua_State *L = (lua_State *)(uintptr_t)ptr;
    if (is_active_state(L)) {
        unregister_active_state(L);
        lua_close(L);
    }
}

static int compile_jstring_chunk(JNIEnv *env, lua_State *L, jstring jscript, jstring jname) {
    size_t scriptLen = 0;
    char *script = jstring_to_utf8_dup(env, jscript, &scriptLen);
    if (script == NULL) {
        throw_lua_error(env, "Out of memory decoding Lua script");
        return 0;
    }
    char *name = jname ? jstring_to_utf8_dup(env, jname, NULL) : NULL;
    // Reject raw binary bytecode in text chunk loaders; bytecode cache uses nativeLoadBytes.
    int status = luaL_loadbufferx(L, script, scriptLen, name ? name : "chunk", "t");
    free(script);
    if (name) free(name);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Compilation error", err ? errLen : 17);
        lua_pop(L, 1);
        return 0;
    }
    return 1;
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeLoad(JNIEnv *env, jclass clazz, jlong ptr, jstring jscript, jstring jname) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jscript == NULL) {
        throw_lua_error(env, "Invalid Lua state or null script");
        return -1;
    }
    if (!compile_jstring_chunk(env, L, jscript, jname)) {
        return -1;
    }

    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeLoadIsolated(JNIEnv *env, jclass clazz, jlong ptr, jstring jscript, jstring jname) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jscript == NULL) {
        throw_lua_error(env, "Invalid Lua state or null script");
        return -1;
    }

    size_t scriptLen = 0;
    char *script = jstring_to_utf8_dup(env, jscript, &scriptLen);
    if (script == NULL) {
        throw_lua_error(env, "Out of memory decoding Lua script");
        return -1;
    }
    char *name = jname ? jstring_to_utf8_dup(env, jname, NULL) : NULL;
    int status = luaL_loadbufferx(L, script, scriptLen, name ? name : "chunk", "t");
    free(script);
    if (name) free(name);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Compilation error", err ? errLen : 17);
        lua_pop(L, 1);
        return -1;
    }

    // Bind fresh isolated _ENV table inheriting _G for safe module execution
    lua_newtable(L);
    lua_newtable(L);
    lua_pushglobaltable(L);
    lua_setfield(L, -2, "__index");
    lua_setmetatable(L, -2);
    if (lua_setupvalue(L, -2, 1) == NULL) {
        lua_pop(L, 1);
    }

    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeLoadBytes(JNIEnv *env, jclass clazz, jlong ptr, jbyteArray jbytes, jstring jname) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jbytes == NULL) {
        throw_lua_error(env, "Invalid Lua state or null byte array");
        return -1;
    }

    jsize len = (*env)->GetArrayLength(env, jbytes);
    jbyte *bytes = (*env)->GetByteArrayElements(env, jbytes, NULL);
    char *name = jname ? jstring_to_utf8_dup(env, jname, NULL) : NULL;

    int status = luaL_loadbuffer(L, (const char *)bytes, (size_t)len, name ? name : "chunk");

    (*env)->ReleaseByteArrayElements(env, jbytes, bytes, JNI_ABORT);
    if (name) free(name);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Compilation error", err ? errLen : 17);
        lua_pop(L, 1);
        return -1;
    }

    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

typedef struct {
    char *buf;
    size_t size;
    size_t cap;
} DumpBuffer;

static int dump_buffer_writer(lua_State *L, const void *p, size_t sz, void *ud) {
    (void)L;
    DumpBuffer *db = (DumpBuffer *)ud;
    if (db->size + sz > db->cap) {
        size_t new_cap = (db->cap == 0) ? 4096 : (db->cap * 2);
        while (new_cap < db->size + sz) new_cap *= 2;
        char *new_buf = (char *)realloc(db->buf, new_cap);
        if (!new_buf) return 1;
        db->buf = new_buf;
        db->cap = new_cap;
    }
    memcpy(db->buf + db->size, p, sz);
    db->size += sz;
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeDump(JNIEnv *env, jclass clazz, jlong ptr, jint funcRef) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || funcRef == -1) return NULL;

    lua_rawgeti(L, LUA_REGISTRYINDEX, funcRef);
    if (!lua_isfunction(L, -1)) {
        lua_pop(L, 1);
        return NULL;
    }

    DumpBuffer db = {0};
    int status = lua_dump(L, dump_buffer_writer, &db, 0);
    lua_pop(L, 1); // pop function

    if (status != 0 || db.buf == NULL) {
        if (db.buf) free(db.buf);
        return NULL;
    }

    jbyteArray res = (*env)->NewByteArray(env, (jsize)db.size);
    if (res != NULL) {
        (*env)->SetByteArrayRegion(env, res, 0, (jsize)db.size, (const jbyte *)db.buf);
    }
    free(db.buf);
    return res;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeSanitizeSandbox(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL) return;

    lua_pushnil(L); lua_setglobal(L, "luajava");
    lua_pushnil(L); lua_setglobal(L, "io");
    lua_pushnil(L); lua_setglobal(L, "load");
    lua_pushnil(L); lua_setglobal(L, "loadfile");
    lua_pushnil(L); lua_setglobal(L, "loadstring");
    lua_pushnil(L); lua_setglobal(L, "dofile");
    lua_pushnil(L); lua_setglobal(L, "require");
    lua_pushnil(L); lua_setglobal(L, "package");
    lua_pushnil(L); lua_setglobal(L, "debug");

    lua_getglobal(L, "os");
    if (lua_istable(L, -1)) {
        lua_pushnil(L); lua_setfield(L, -2, "execute");
        lua_pushnil(L); lua_setfield(L, -2, "exit");
        lua_pushnil(L); lua_setfield(L, -2, "getenv");
        lua_pushnil(L); lua_setfield(L, -2, "rename");
        lua_pushnil(L); lua_setfield(L, -2, "remove");
        lua_pushnil(L); lua_setfield(L, -2, "tmpname");
        lua_pushnil(L); lua_setfield(L, -2, "setlocale");
    }
    lua_pop(L, 1);

    lua_getglobal(L, "string");
    if (lua_istable(L, -1)) {
        lua_pushnil(L); lua_setfield(L, -2, "dump");
    }
    lua_pop(L, 1);
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeLoadFile(JNIEnv *env, jclass clazz, jlong ptr, jstring jpath) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jpath == NULL) {
        throw_lua_error(env, "Invalid Lua state or null file path");
        return -1;
    }

    char *path = jstring_to_utf8_dup(env, jpath, NULL);
    if (path == NULL) {
        throw_lua_error(env, "Invalid file path");
        return -1;
    }
    int status = luaL_loadfile(L, path);
    free(path);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Failed to load script file", err ? errLen : 24);
        lua_pop(L, 1);
        return -1;
    }

    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

static int lua_error_traceback_handler(lua_State *L) {
    const char *msg = lua_tostring(L, 1);
    if (msg != NULL) {
        luaL_traceback(L, L, msg, 1);
    } else {
        luaL_traceback(L, L, "(unknown error)", 1);
    }
    return 1;
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeInvoke(JNIEnv *env, jclass clazz, jlong ptr, jint funcRef, jobjectArray jargs) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || funcRef == -1) {
        throw_lua_error(env, "Invalid Lua state or invalid function reference");
        return NULL;
    }

    int base = lua_gettop(L);
    lua_pushcfunction(L, lua_error_traceback_handler);
    int err_handler = base + 1;

    lua_rawgeti(L, LUA_REGISTRYINDEX, funcRef);
    if (!lua_isfunction(L, -1)) {
        lua_pop(L, 2);
        throw_lua_error(env, "Referenced object is not a function");
        return NULL;
    }

    jsize nargs = jargs ? (*env)->GetArrayLength(env, jargs) : 0;
    for (jsize i = 0; i < nargs; i++) {
        jobject arg = (*env)->GetObjectArrayElement(env, jargs, i);
        push_lua_value(env, L, arg);
        (*env)->DeleteLocalRef(env, arg);
    }

    int status = guarded_lua_pcall(L, (int)nargs, LUA_MULTRET, err_handler);
    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Lua runtime execution error", err ? errLen : 27);
        lua_pop(L, 2);
        return NULL;
    }

    int nresults = lua_gettop(L) - err_handler;
    jobjectArray resArray = (*env)->NewObjectArray(env, nresults, g_class_LuaValue, NULL);
    for (int i = 0; i < nresults; i++) {
        jobject val = lua_value_from_stack(env, L, err_handler + 1 + i, ptr);
        (*env)->SetObjectArrayElement(env, resArray, i, val);
        (*env)->DeleteLocalRef(env, val);
    }
    lua_pop(L, nresults + 1);
    return resArray;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeUnref(JNIEnv *env, jclass clazz, jlong ptr, jint ref) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L != NULL && ref != -1) {
        luaL_unref(L, LUA_REGISTRYINDEX, ref);
    }
}

JNIEXPORT jobject JNICALL
Java_com_github_anaruto_lua_Globals_nativeGetGlobal(JNIEnv *env, jclass clazz, jlong ptr, jstring jname) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jname == NULL) {
        return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    }

    char *name = jstring_to_utf8_dup(env, jname, NULL);
    if (name == NULL) {
        return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    }
    lua_getglobal(L, name);
    free(name);

    jobject val = lua_value_from_stack(env, L, -1, ptr);
    lua_pop(L, 1);
    return val;
}

JNIEXPORT jboolean JNICALL
Java_com_github_anaruto_lua_Globals_nativeHasGlobal(JNIEnv *env, jclass clazz, jlong ptr, jstring jname) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jname == NULL) return JNI_FALSE;

    char *name = jstring_to_utf8_dup(env, jname, NULL);
    if (!name) return JNI_FALSE;
    int type = lua_getglobal(L, name);
    lua_pop(L, 1);
    free(name);
    return (type != LUA_TNIL && type != LUA_TNONE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeSetGlobal(JNIEnv *env, jclass clazz, jlong ptr, jstring jname, jobject jval) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jname == NULL) return;

    char *name = jstring_to_utf8_dup(env, jname, NULL);
    if (name == NULL) return;
    push_lua_value(env, L, jval);
    lua_setglobal(L, name);
    free(name);
}

static lua_State *push_checked_registry_table(jlong ptr, jint tableRef) {
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return NULL;
    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return NULL;
    }
    return L;
}

static jobject finish_table_get(JNIEnv *env, lua_State *L, jlong ptr) {
    jobject val = lua_value_from_stack(env, L, -1, ptr);
    lua_pop(L, 2); // pop result and table
    return val;
}

JNIEXPORT jobject JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableGet(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef, jobject jkey) {
    (void)clazz;
    lua_State *L = push_checked_registry_table(ptr, tableRef);
    if (L == NULL) return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    push_lua_value(env, L, jkey);
    lua_gettable(L, -2);
    return finish_table_get(env, L, ptr);
}

JNIEXPORT jobject JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableGetString(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef, jstring jkey) {
    (void)clazz;
    if (jkey == NULL) return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    lua_State *L = push_checked_registry_table(ptr, tableRef);
    if (L == NULL) return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    push_jstring_utf8(env, L, jkey);
    lua_gettable(L, -2);
    return finish_table_get(env, L, ptr);
}

JNIEXPORT jobject JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableGetInt(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef, jint key) {
    (void)clazz;
    lua_State *L = push_checked_registry_table(ptr, tableRef);
    if (L == NULL) return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    lua_geti(L, -1, (lua_Integer)key);
    return finish_table_get(env, L, ptr);
}

static const char *lua_number_to_ascii_buf(lua_State *L, int idx, char *buf, size_t buf_sz, int integer_only) {
    if (lua_isinteger(L, idx)) {
        snprintf(buf, buf_sz, "%lld", (long long)lua_tointeger(L, idx));
        return buf;
    }
    lua_Number d = lua_tonumber(L, idx);
    if (integer_only) {
        long long lv;
        if (d != d) {
            lv = 0LL;
        } else if (d >= 9223372036854775808.0) {
            lv = INT64_MAX;
        } else if (d <= -9223372036854775808.0) {
            lv = INT64_MIN;
        } else {
            lv = (long long)d;
        }
        snprintf(buf, buf_sz, "%lld", lv);
        return buf;
    }
    if (d != d) return "NaN";
    if (d > 0.0 && d * 0.5 == d) return "Infinity";
    if (d < 0.0 && d * 0.5 == d) return "-Infinity";
    if (d >= -9223372036854775808.0 && d < 9223372036854775808.0) {
        int64_t lv = (int64_t)d;
        if ((double)lv == d) {
            snprintf(buf, buf_sz, "%lld", (long long)lv);
            return buf;
        }
    }
    snprintf(buf, buf_sz, "%.15g", (double)d);
    return buf;
}

static jstring extract_stack_field_to_jstring(
    JNIEnv *env,
    lua_State *L,
    int val_idx,
    jint mode,
    int *needs_fallback
) {
    int t = lua_type(L, val_idx);
    if (t == LUA_TNIL || t == LUA_TNONE) {
        return NULL;
    }
    if (t == LUA_TSTRING) {
        if (mode == EXTRACT_MODE_LONG_NUM) return NULL;
        size_t slen = 0;
        const char *s = lua_tolstring(L, val_idx, &slen);
        return new_jstring_from_lbytes(env, s ? s : "", s ? slen : 0);
    }
    if (t == LUA_TNUMBER) {
        char nbuf[64];
        const char *ns = lua_number_to_ascii_buf(L, val_idx, nbuf, sizeof(nbuf), mode == EXTRACT_MODE_LONG_NUM);
        return (*env)->NewStringUTF(env, ns);
    }
    if (mode == EXTRACT_MODE_OPT_STRING) {
        if (t == LUA_TBOOLEAN) {
            return (*env)->NewStringUTF(env, lua_toboolean(L, val_idx) ? "true" : "false");
        }
        *needs_fallback = 1;
    }
    return NULL;
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeExtractTableRows(
    JNIEnv *env,
    jclass clazz,
    jlong ptr,
    jint tableRef,
    jobjectArray keys,
    jintArray modes
) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1 || keys == NULL || modes == NULL) {
        return NULL;
    }
    jsize nkeys = (*env)->GetArrayLength(env, keys);
    jsize nmodes = (*env)->GetArrayLength(env, modes);
    if (nkeys <= 0 || nkeys > 16 || nmodes != nkeys) {
        return NULL;
    }
    jint c_modes[16];
    (*env)->GetIntArrayRegion(env, modes, 0, nkeys, c_modes);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }

    int saved_top = lua_gettop(L);
    if (!lua_checkstack(L, (int)nkeys + 8)) {
        return NULL;
    }

    lua_rawgeti(L, LUA_REGISTRYINDEX, (lua_Integer)tableRef);
    int list_idx = lua_gettop(L);
    if (!lua_istable(L, list_idx)) {
        lua_settop(L, saved_top);
        return NULL;
    }
    /* Custom __len/__index metamethods delegate to polymorphic Kotlin loop cleanly. */
    if (lua_getmetatable(L, list_idx) != 0) {
        lua_settop(L, saved_top);
        return NULL;
    }

    lua_Unsigned len = lua_rawlen(L, list_idx);
    jsize table_rows = 0;
    for (lua_Unsigned i = 1; i <= len; i++) {
        if (lua_rawgeti(L, list_idx, (lua_Integer)i) == LUA_TTABLE) {
            if (lua_getmetatable(L, -1) != 0) {
                lua_settop(L, saved_top);
                return NULL;
            }
            if ((lua_Unsigned)table_rows >= (lua_Unsigned)(INT32_MAX / nkeys)) {
                lua_settop(L, saved_top);
                return NULL;
            }
            table_rows++;
        }
        lua_pop(L, 1);
    }

    if (table_rows == 0) {
        lua_settop(L, saved_top);
        return (*env)->NewObjectArray(env, 0, g_class_String, NULL);
    }

    /* Intern field keys once in Lua stack slots key_base..key_base+nkeys-1. */
    int key_base = lua_gettop(L) + 1;
    for (jsize k = 0; k < nkeys; k++) {
        jstring jk = (jstring)(*env)->GetObjectArrayElement(env, keys, k);
        if (jk == NULL || (*env)->ExceptionCheck(env)) {
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            lua_settop(L, saved_top);
            return NULL;
        }
        push_jstring_utf8(env, L, jk);
        (*env)->DeleteLocalRef(env, jk);
    }

    jobjectArray result = (*env)->NewObjectArray(env, table_rows * nkeys, g_class_String, NULL);
    if (result == NULL || (*env)->ExceptionCheck(env)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        lua_settop(L, saved_top);
        return NULL;
    }

    jsize out_idx = 0;
    for (lua_Unsigned i = 1; i <= len; i++) {
        if (lua_rawgeti(L, list_idx, (lua_Integer)i) != LUA_TTABLE) {
            lua_pop(L, 1);
            continue;
        }
        int row_idx = lua_gettop(L);
        for (jsize k = 0; k < nkeys; k++) {
            lua_pushvalue(L, key_base + k);
            lua_rawget(L, row_idx);
            int needs_fallback = 0;
            jstring jval = extract_stack_field_to_jstring(env, L, -1, c_modes[k], &needs_fallback);
            lua_pop(L, 1);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
                needs_fallback = 1;
            }
            if (needs_fallback) {
                if (jval != NULL) (*env)->DeleteLocalRef(env, jval);
                (*env)->DeleteLocalRef(env, result);
                lua_settop(L, saved_top);
                return NULL;
            }
            if (jval != NULL) {
                (*env)->SetObjectArrayElement(env, result, out_idx, jval);
                (*env)->DeleteLocalRef(env, jval);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                    (*env)->DeleteLocalRef(env, result);
                    lua_settop(L, saved_top);
                    return NULL;
                }
            }
            out_idx++;
        }
        lua_pop(L, 1);
    }

    lua_settop(L, saved_top);
    return result;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableSet(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef, jobject jkey, jobject jval) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return;

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return;
    }

    push_lua_value(env, L, jkey);
    push_lua_value(env, L, jval);
    lua_settable(L, -3);
    lua_pop(L, 1); // pop table
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableLength(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return 0;

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return 0;
    }

    lua_len(L, -1);
    lua_Integer len = lua_tointeger(L, -1);
    lua_pop(L, 2);
    return (jint)len;
}

/* Collect all keys from the table at `tableIndex` into a Java LuaValue[] array. */
static jobjectArray table_keys_to_array(JNIEnv *env, lua_State *L, int tableIndex, jlong ptr) {
    int absIdx = lua_absindex(L, tableIndex);
    int count = 0;
    lua_pushnil(L);
    while (lua_next(L, absIdx) != 0) {
        count++;
        lua_pop(L, 1); // pop value, keep key
    }

    jobjectArray keys = (*env)->NewObjectArray(env, count, g_class_LuaValue, NULL);
    if (keys == NULL) {
        return (*env)->NewObjectArray(env, 0, g_class_LuaValue, NULL);
    }
    int idx = 0;
    lua_pushnil(L);
    while (lua_next(L, absIdx) != 0) {
        if (idx < count) {
            jobject k = lua_value_from_stack(env, L, -2, ptr);
            (*env)->SetObjectArrayElement(env, keys, idx++, k);
            (*env)->DeleteLocalRef(env, k);
        }
        lua_pop(L, 1); // pop value, keep key
    }
    return keys;
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableKeys(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) {
        return (*env)->NewObjectArray(env, 0, g_class_LuaValue, NULL);
    }

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return (*env)->NewObjectArray(env, 0, g_class_LuaValue, NULL);
    }

    jobjectArray keys = table_keys_to_array(env, L, -1, ptr);
    lua_pop(L, 1); // pop table
    return keys;
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeGlobalKeys(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL) {
        return (*env)->NewObjectArray(env, 0, g_class_LuaValue, NULL);
    }

    lua_pushglobaltable(L);
    jobjectArray keys = table_keys_to_array(env, L, -1, ptr);
    lua_pop(L, 1); // pop _G
    return keys;
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeNewTable(JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL) return -1;
    lua_newtable(L);
    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

JNIEXPORT jobject JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableGetMetatable(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) {
        return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    }

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1) || !lua_getmetatable(L, -1)) {
        lua_pop(L, 1);
        return (*env)->GetStaticObjectField(env, g_class_LuaValue, g_fid_NIL);
    }

    jobject mt = lua_value_from_stack(env, L, -1, ptr);
    lua_pop(L, 2); // pop metatable and table
    return mt;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeTableSetMetatable(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef, jobject jmt) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return;

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return;
    }

    if (jmt == NULL || (*env)->IsInstanceOf(env, jmt, g_class_LuaNil)) {
        lua_pushnil(L);
        lua_setmetatable(L, -2);
    } else {
        push_lua_value(env, L, jmt);
        if (lua_istable(L, -1)) {
            lua_setmetatable(L, -2);
        } else {
            lua_pop(L, 1);
        }
    }
    lua_pop(L, 1); // pop table
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeAttachResponseMetatable(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return;

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return;
    }

    ensure_novela_response_mt(L);
    lua_setmetatable(L, -2);
    lua_pop(L, 1); // pop table
}

JNIEXPORT jint JNICALL
Java_com_github_anaruto_lua_Globals_nativeBuildResponseTable(
    JNIEnv *env,
    jclass clazz,
    jlong ptr,
    jboolean success,
    jint code,
    jstring bodyText,
    jbyteArray bodyBytes,
    jstring requestUrl,
    jobjectArray headerKeys,
    jobjectArray headerValues
) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL) {
        return -1;
    }

    lua_createtable(L, 0, 5); // [resp]
    lua_pushboolean(L, success ? 1 : 0);
    lua_setfield(L, -2, "success");
    lua_pushinteger(L, (lua_Integer)code);
    lua_setfield(L, -2, "code");

    if (bodyBytes != NULL) {
        jsize len = (*env)->GetArrayLength(env, bodyBytes);
        lua_createtable(L, (int)len, 0); // [resp, byteTable]
        jbyte chunk[4096];
        jsize offset = 0;
        lua_Integer lua_idx = 1;
        while (offset < len) {
            jsize n = len - offset;
            if (n > (jsize)sizeof(chunk)) n = (jsize)sizeof(chunk);
            (*env)->GetByteArrayRegion(env, bodyBytes, offset, n, chunk);
            for (jsize i = 0; i < n; i++) {
                lua_pushinteger(L, (lua_Integer)((unsigned char)chunk[i]));
                lua_rawseti(L, -2, lua_idx++);
            }
            offset += n;
        }
        lua_setfield(L, -2, "body");
    } else if (bodyText != NULL) {
        push_jstring_utf8(env, L, bodyText);
        lua_setfield(L, -2, "body");
    } else {
        lua_pushliteral(L, "");
        lua_setfield(L, -2, "body");
    }

    if (requestUrl != NULL) {
        push_jstring_utf8(env, L, requestUrl);
        lua_setfield(L, -2, "_request_url");
    }

    jsize kcount = (headerKeys != NULL && headerValues != NULL) ? (*env)->GetArrayLength(env, headerKeys) : 0;
    jsize vcount = (headerKeys != NULL && headerValues != NULL) ? (*env)->GetArrayLength(env, headerValues) : 0;
    jsize nheaders = kcount < vcount ? kcount : vcount;
    lua_createtable(L, 0, (int)nheaders); // [resp, headers]
    for (jsize i = 0; i < nheaders; i++) {
        jstring jk = (jstring)(*env)->GetObjectArrayElement(env, headerKeys, i);
        jstring jv = (jstring)(*env)->GetObjectArrayElement(env, headerValues, i);
        if (jk != NULL && jv != NULL) {
            push_jstring_utf8(env, L, jk); // [resp, headers, k]
            lua_pushvalue(L, -1);          // [resp, headers, k, k]
            lua_rawget(L, -3);             // [resp, headers, k, listOrNil]
            if (lua_isnil(L, -1)) {
                lua_pop(L, 1);             // [resp, headers, k]
                lua_createtable(L, 1, 0);  // [resp, headers, k, newList]
                lua_pushvalue(L, -2);      // [resp, headers, k, newList, k]
                lua_pushvalue(L, -2);      // [resp, headers, k, newList, k, newList]
                lua_rawset(L, -5);         // headers[k] = newList; [resp, headers, k, newList]
            }
            lua_Integer nextIdx = (lua_Integer)luaL_len(L, -1) + 1;
            push_jstring_utf8(env, L, jv); // [resp, headers, k, list, v]
            lua_rawseti(L, -2, nextIdx);   // list[nextIdx] = v; [resp, headers, k, list]
            lua_pop(L, 2);                 // [resp, headers]
        }
        if (jk != NULL) (*env)->DeleteLocalRef(env, jk);
        if (jv != NULL) (*env)->DeleteLocalRef(env, jv);
    }
    lua_setfield(L, -2, "headers"); // [resp]

    ensure_novela_response_mt(L); // [resp, mt]
    lua_setmetatable(L, -2);      // [resp]

    int ref = luaL_ref(L, LUA_REGISTRYINDEX);
    return (jint)ref;
}

JNIEXPORT void JNICALL
Java_com_github_anaruto_lua_Globals_nativeAttachGlobalIndexMetatable(JNIEnv *env, jclass clazz, jlong ptr, jint tableRef) {
    (void)env;
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || tableRef == -1) return;

    lua_rawgeti(L, LUA_REGISTRYINDEX, tableRef);
    if (!lua_istable(L, -1)) {
        lua_pop(L, 1);
        return;
    }

    if (!lua_getmetatable(L, -1)) {
        lua_newtable(L);
    }
    lua_getfield(L, -1, "__index");
    int has_index = !lua_isnil(L, -1);
    lua_pop(L, 1);
    if (!has_index) {
        lua_pushglobaltable(L);
        lua_setfield(L, -2, "__index");
    }
    lua_setmetatable(L, -2);
    lua_pop(L, 1); // pop table
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeDoString(JNIEnv *env, jclass clazz, jlong ptr, jstring jscript) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jscript == NULL) {
        throw_lua_error(env, "Invalid Lua state or null script");
        return NULL;
    }

    size_t scriptLen = 0;
    char *script = jstring_to_utf8_dup(env, jscript, &scriptLen);
    if (script == NULL) {
        throw_lua_error(env, "Out of memory decoding Lua script");
        return NULL;
    }
    int base = lua_gettop(L);
    lua_pushcfunction(L, lua_error_traceback_handler);
    int err_handler = base + 1;

    int status = luaL_loadbufferx(L, script, scriptLen, "script", "t");
    free(script);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Compilation error", err ? errLen : 17);
        lua_pop(L, 2);
        return NULL;
    }

    status = guarded_lua_pcall(L, 0, LUA_MULTRET, err_handler);
    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Execution error", err ? errLen : 15);
        lua_pop(L, 2);
        return NULL;
    }

    int nresults = lua_gettop(L) - err_handler;
    jobjectArray res = (*env)->NewObjectArray(env, nresults, g_class_LuaValue, NULL);
    for (int i = 0; i < nresults; i++) {
        jobject v = lua_value_from_stack(env, L, err_handler + 1 + i, ptr);
        (*env)->SetObjectArrayElement(env, res, i, v);
        (*env)->DeleteLocalRef(env, v);
    }
    lua_pop(L, nresults + 1);
    return res;
}

JNIEXPORT jobjectArray JNICALL
Java_com_github_anaruto_lua_Globals_nativeDoFile(JNIEnv *env, jclass clazz, jlong ptr, jstring jpath) {
    (void)clazz;
    lua_State *L = to_lua_state(ptr);
    if (L == NULL || jpath == NULL) {
        throw_lua_error(env, "Invalid Lua state or null file path");
        return NULL;
    }

    char *path = jstring_to_utf8_dup(env, jpath, NULL);
    if (path == NULL) {
        throw_lua_error(env, "Invalid file path");
        return NULL;
    }
    int base = lua_gettop(L);
    lua_pushcfunction(L, lua_error_traceback_handler);
    int err_handler = base + 1;

    int status = luaL_loadfile(L, path);
    free(path);

    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Failed to load script file", err ? errLen : 24);
        lua_pop(L, 2);
        return NULL;
    }

    status = guarded_lua_pcall(L, 0, LUA_MULTRET, err_handler);
    if (status != LUA_OK) {
        size_t errLen = 0;
        const char *err = lua_tolstring(L, -1, &errLen);
        throw_lua_error_len(env, err ? err : "Execution error", err ? errLen : 15);
        lua_pop(L, 2);
        return NULL;
    }

    int nresults = lua_gettop(L) - err_handler;
    jobjectArray res = (*env)->NewObjectArray(env, nresults, g_class_LuaValue, NULL);
    for (int i = 0; i < nresults; i++) {
        jobject v = lua_value_from_stack(env, L, err_handler + 1 + i, ptr);
        (*env)->SetObjectArrayElement(env, res, i, v);
        (*env)->DeleteLocalRef(env, v);
    }
    lua_pop(L, nresults + 1);
    return res;
}
