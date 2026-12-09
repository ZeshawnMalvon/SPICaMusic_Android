#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <mutex>
#include <string>

extern "C" {
#include "quickjs.h"
}

#define TAG "JsPlugin"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

/**
 * 一次插件会话的运行时。
 *
 * JS 引擎不是线程安全的：所有 eval / call 都由 Kotlin 侧的单线程执行器发起，
 * 唯一允许跨线程的动作是 [interrupted]（用于打断死循环）。
 */
struct Session {
    JSRuntime *rt = nullptr;
    JSContext *ctx = nullptr;

    JavaVM *jvm = nullptr;
    jobject host = nullptr;              // 全局引用，指向 Kotlin 的宿主桥
    jmethodID hostCall = nullptr;        // String call(String module, String method, String argsJson)

    std::atomic<bool> interrupted{false};
};

/** 把 JNI 字符串转 std::string；失败返回空串 */
std::string toStdString(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

/** 把 std::string 转 JNI 字符串 */
jstring toJString(JNIEnv *env, const std::string &value) {
    return env->NewStringUTF(value.c_str());
}

std::string jsonEscape(const std::string &input) {
    std::string out;
    out.reserve(input.size() + 16);
    for (char c : input) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char buffer[8];
                    snprintf(buffer, sizeof(buffer), "\\u%04x", c);
                    out += buffer;
                } else {
                    out += c;
                }
        }
    }
    return out;
}

/** 成功：{"ok":true,"value":...}；失败：{"ok":false,"error":"..."} */
std::string successJson(JSContext *ctx, JSValueConst value) {
    JSValue serialized = JS_JSONStringify(ctx, value, JS_UNDEFINED, JS_UNDEFINED);
    if (JS_IsException(serialized) || JS_IsUndefined(serialized)) {
        JS_FreeValue(ctx, serialized);
        // 返回值不可序列化（函数、undefined 等）时按 null 处理
        return R"({"ok":true,"value":null})";
    }
    const char *text = JS_ToCString(ctx, serialized);
    std::string payload = (text != nullptr) ? text : "null";
    if (text != nullptr) JS_FreeCString(ctx, text);
    JS_FreeValue(ctx, serialized);
    return std::string(R"({"ok":true,"value":)") + payload + "}";
}

std::string errorJson(JSContext *ctx) {
    JSValue exception = JS_GetException(ctx);
    std::string message;
    if (JS_IsObject(exception)) {
        JSValue stack = JS_GetPropertyStr(ctx, exception, "stack");
        if (!JS_IsUndefined(stack) && !JS_IsException(stack)) {
            const char *text = JS_ToCString(ctx, stack);
            if (text != nullptr) {
                message = text;
                JS_FreeCString(ctx, text);
            }
        }
        JS_FreeValue(ctx, stack);
        if (message.empty()) {
            JSValue msg = JS_GetPropertyStr(ctx, exception, "message");
            if (!JS_IsUndefined(msg) && !JS_IsException(msg)) {
                const char *text = JS_ToCString(ctx, msg);
                if (text != nullptr) {
                    message = text;
                    JS_FreeCString(ctx, text);
                }
            }
            JS_FreeValue(ctx, msg);
        }
    }
    if (message.empty()) {
        const char *text = JS_ToCString(ctx, exception);
        if (text != nullptr) {
            message = text;
            JS_FreeCString(ctx, text);
        }
    }
    JS_FreeValue(ctx, exception);
    if (message.empty()) message = "unknown error";
    return R"({"ok":false,"error":")" + jsonEscape(message) + "\"}";
}

int interruptHandler(JSRuntime *rt, void *opaque) {
    auto *session = static_cast<Session *>(opaque);
    return (session != nullptr && session->interrupted.load()) ? 1 : 0;
}

/** 把 Kotlin 侧返回的 JSON 文本解析成 JS 值 */
JSValue parseHostResult(JSContext *ctx, const std::string &json) {
    if (json.empty()) return JS_UNDEFINED;
    JSValue parsed = JS_ParseJSON(ctx, json.c_str(), json.size(), "<host>");
    if (JS_IsException(parsed)) {
        JS_FreeValue(ctx, JS_GetException(ctx));
        return JS_UNDEFINED;
    }
    return parsed;
}

/**
 * `__host_call(module, method, argsJson)` —— 插件侧所有 Platform.* 能力的唯一出口。
 * 返回 JSON 文本，由 JS 侧自行 JSON.parse。
 */
JSValue jsHostCall(JSContext *ctx, JSValueConst, int argc, JSValueConst *argv) {
    auto *session = static_cast<Session *>(JS_GetContextOpaque(ctx));
    if (session == nullptr || session->host == nullptr) {
        return JS_ThrowInternalError(ctx, "host bridge is not attached");
    }
    if (argc < 3) {
        return JS_ThrowTypeError(ctx, "__host_call expects (module, method, argsJson)");
    }

    auto readString = [ctx](JSValueConst v) -> std::string {
        const char *text = JS_ToCString(ctx, v);
        if (text == nullptr) return {};
        std::string result(text);
        JS_FreeCString(ctx, text);
        return result;
    };

    std::string module = readString(argv[0]);
    std::string method = readString(argv[1]);
    std::string argsJson = readString(argv[2]);

    JNIEnv *env = nullptr;
    bool attached = false;
    if (session->jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (session->jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return JS_ThrowInternalError(ctx, "cannot attach JNI env");
        }
        attached = true;
    }

    jstring jModule = env->NewStringUTF(module.c_str());
    jstring jMethod = env->NewStringUTF(method.c_str());
    jstring jArgs = env->NewStringUTF(argsJson.c_str());
    auto jResult = static_cast<jstring>(
            env->CallObjectMethod(session->host, session->hostCall, jModule, jMethod, jArgs));

    // Java 侧抛异常时环境处于挂起状态，必须先清掉再做字符串转换
    const bool failed = env->ExceptionCheck();
    if (failed) env->ExceptionClear();

    std::string result = failed ? std::string() : toStdString(env, jResult);

    if (jResult != nullptr) env->DeleteLocalRef(jResult);
    env->DeleteLocalRef(jModule);
    env->DeleteLocalRef(jMethod);
    env->DeleteLocalRef(jArgs);
    if (attached) session->jvm->DetachCurrentThread();

    if (failed) {
        LOGW("host call failed: %s.%s", module.c_str(), method.c_str());
        return JS_ThrowInternalError(ctx, "host call failed: %s.%s", module.c_str(), method.c_str());
    }

    return JS_NewString(ctx, result.c_str());
}

JSValue jsHostLog(JSContext *ctx, JSValueConst, int argc, JSValueConst *argv) {
    std::string message;
    for (int i = 0; i < argc; i++) {
        const char *text = JS_ToCString(ctx, argv[i]);
        if (text == nullptr) continue;
        if (!message.empty()) message += " ";
        message += text;
        JS_FreeCString(ctx, text);
    }
    LOGI("%s", message.c_str());
    return JS_UNDEFINED;
}

void releaseSession(JNIEnv *env, Session *session) {
    if (session == nullptr) return;
    if (session->ctx != nullptr) JS_FreeContext(session->ctx);
    if (session->rt != nullptr) JS_FreeRuntime(session->rt);
    if (session->host != nullptr) env->DeleteGlobalRef(session->host);
    delete session;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeCreate(JNIEnv *env, jobject) {
    auto *session = new Session();
    session->rt = JS_NewRuntime();
    if (session->rt == nullptr) {
        delete session;
        return 0;
    }
    JS_SetInterruptHandler(session->rt, interruptHandler, session);
    // 插件里的模板字符串和大 JSON 解析都吃栈，给到 1MB
    JS_SetMaxStackSize(session->rt, 1024 * 1024);

    session->ctx = JS_NewContext(session->rt);
    if (session->ctx == nullptr) {
        JS_FreeRuntime(session->rt);
        delete session;
        return 0;
    }
    JS_SetContextOpaque(session->ctx, session);
    env->GetJavaVM(&session->jvm);

    JSValue global = JS_GetGlobalObject(session->ctx);
    JS_SetPropertyStr(session->ctx, global, "__host_call",
                      JS_NewCFunction(session->ctx, jsHostCall, "__host_call", 3));
    JS_SetPropertyStr(session->ctx, global, "__host_log",
                      JS_NewCFunction(session->ctx, jsHostLog, "__host_log", 2));
    JS_FreeValue(session->ctx, global);

    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeDestroy(JNIEnv *env, jobject, jlong handle) {
    releaseSession(env, reinterpret_cast<Session *>(handle));
}

JNIEXPORT jboolean JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeAttachHost(
        JNIEnv *env, jobject, jlong handle, jobject host) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return JNI_FALSE;
    if (session->host != nullptr) {
        env->DeleteGlobalRef(session->host);
        session->host = nullptr;
    }
    if (host == nullptr) return JNI_TRUE;

    jclass hostClass = env->GetObjectClass(host);
    jmethodID method = env->GetMethodID(hostClass, "call",
                                        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    env->DeleteLocalRef(hostClass);
    if (method == nullptr) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    session->host = env->NewGlobalRef(host);
    session->hostCall = method;
    return JNI_TRUE;
}

/** 执行脚本；返回 {"ok":true,"value":...} 或 {"ok":false,"error":"..."} */
JNIEXPORT jstring JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeEval(
        JNIEnv *env, jobject, jlong handle, jstring code, jstring filename) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return toJString(env, R"({"ok":false,"error":"runtime is null"})");

    std::string source = toStdString(env, code);
    std::string name = toStdString(env, filename);
    session->interrupted.store(false);

    JSValue result = JS_Eval(session->ctx, source.c_str(), source.size(),
                             name.empty() ? "<plugin>" : name.c_str(),
                             JS_EVAL_TYPE_GLOBAL);
    std::string payload;
    if (JS_IsException(result)) {
        payload = errorJson(session->ctx);
    } else {
        payload = successJson(session->ctx, result);
    }
    JS_FreeValue(session->ctx, result);
    return toJString(env, payload);
}

/** 调用全局函数；argsJson 是参数对象，作为单参数传入 */
JNIEXPORT jstring JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeCall(
        JNIEnv *env, jobject, jlong handle, jstring functionName, jstring argsJson) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return toJString(env, R"({"ok":false,"error":"runtime is null"})");

    std::string name = toStdString(env, functionName);
    std::string args = toStdString(env, argsJson);
    session->interrupted.store(false);

    JSValue global = JS_GetGlobalObject(session->ctx);
    JSValue function = JS_GetPropertyStr(session->ctx, global, name.c_str());
    JS_FreeValue(session->ctx, global);

    if (!JS_IsFunction(session->ctx, function)) {
        JS_FreeValue(session->ctx, function);
        return toJString(env,
                         R"({"ok":false,"error":"plugin does not export )" + jsonEscape(name) + "\"}");
    }

    JSValue argument = parseHostResult(session->ctx, args.empty() ? "{}" : args);
    JSValue result = JS_Call(session->ctx, function, JS_UNDEFINED, 1, &argument);
    JS_FreeValue(session->ctx, argument);
    JS_FreeValue(session->ctx, function);

    std::string payload;
    if (JS_IsException(result)) {
        payload = errorJson(session->ctx);
    } else {
        payload = successJson(session->ctx, result);
    }
    JS_FreeValue(session->ctx, result);
    return toJString(env, payload);
}

/** 从其他线程请求打断当前执行（死循环保护） */
JNIEXPORT void JNICALL
Java_me_spica27_spicamusic_plugin_js_QuickJsRuntime_nativeInterrupt(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session != nullptr) session->interrupted.store(true);
}

}
