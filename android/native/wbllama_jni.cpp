// Puente JNI mínimo para ejecutar modelos GGUF con llama.cpp desde Kotlin
// (com.webbookarchiver.core.llm.LlamaNative). Sin estado global salvo la
// inicialización de backends: cada modelo cargado es un "handle" (puntero).
#include <jni.h>
#include <atomic>
#include <clocale>
#include <cstring>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "wbllama", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "wbllama", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) do { fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#define LOGE(...) do { fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

namespace {

struct Session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_batch_ext * batch = nullptr;
    int n_ctx = 0;
};

std::atomic<bool> g_initialized{false};

std::string jstr(JNIEnv * env, jstring s) {
    if (!s) return {};
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// Texto UTF-8 real (no "modified UTF-8"): se pasa como byte[] y Kotlin lo decodifica.
std::string jbytes(JNIEnv * env, jbyteArray a) {
    if (!a) return {};
    jsize n = env->GetArrayLength(a);
    std::string out(static_cast<size_t>(n), '\0');
    env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(out.data()));
    return out;
}

jbyteArray tobytes(JNIEnv * env, const std::string & s) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(a, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return a;
}

void throw_ex(JNIEnv * env, const char * msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    env->ThrowNew(cls, msg);
}

bool tokenize(const Session * s, const std::string & text, bool add_special, std::vector<llama_token> & out) {
    int n = -llama_tokenize(s->vocab, text.c_str(), static_cast<int32_t>(text.size()), nullptr, 0, add_special, true);
    if (n < 0) n = 0;
    out.resize(static_cast<size_t>(n));
    if (n == 0) return true;
    return llama_tokenize(s->vocab, text.c_str(), static_cast<int32_t>(text.size()), out.data(), n, add_special, true) >= 0;
}

void batch_set(llama_batch_ext * batch, const llama_token * tokens, int32_t n, llama_pos pos0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n - 1, true);
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeInit(JNIEnv * env, jclass, jstring backendDir) {
    if (g_initialized.exchange(true)) return;
    std::setlocale(LC_NUMERIC, "C");
    llama_log_set([](enum ggml_log_level level, const char * text, void *) {
        if (level >= GGML_LOG_LEVEL_WARN) LOGE("%s", text);
    }, nullptr);
    std::string dir = jstr(env, backendDir);
    if (!dir.empty()) {
        ggml_backend_load_all_from_path(dir.c_str());
    } else {
        ggml_backend_load_all();
    }
    llama_backend_init();
}

JNIEXPORT jstring JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeSystemInfo(JNIEnv * env, jclass) {
    std::string info;
    for (size_t i = 0; i < ggml_backend_reg_count(); i++) {
        if (!info.empty()) info += ", ";
        info += ggml_backend_reg_name(ggml_backend_reg_get(i));
    }
    info += " | ";
    info += llama_print_system_info();
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeLoad(JNIEnv * env, jclass, jstring path, jint nCtx, jint nThreads) {
    const std::string p = jstr(env, path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // CPU: es lo único fiable en todos los móviles
    llama_model * model = llama_model_load_from_file(p.c_str(), mp);
    if (!model) {
        throw_ex(env, "no se pudo cargar el modelo (¿fichero GGUF dañado o incompatible?)");
        return 0;
    }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(nCtx);
    cp.n_batch = static_cast<uint32_t>(nCtx < 512 ? nCtx : 512);
    cp.n_ubatch = cp.n_batch;
    if (nThreads > 0) {
        cp.n_threads = nThreads;
        cp.n_threads_batch = nThreads;
    }
    llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        throw_ex(env, "no hay memoria suficiente para el contexto del modelo");
        return 0;
    }
    auto * s = new Session();
    s->model = model;
    s->ctx = ctx;
    s->vocab = llama_model_get_vocab(model);
    s->batch = llama_batch_ext_init(ctx);
    s->n_ctx = static_cast<int>(llama_n_ctx(ctx));
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeFree(JNIEnv *, jclass, jlong h) {
    auto * s = reinterpret_cast<Session *>(h);
    if (!s) return;
    if (s->batch) llama_batch_ext_free(s->batch);
    if (s->ctx) llama_free(s->ctx);
    if (s->model) llama_model_free(s->model);
    delete s;
}

JNIEXPORT jint JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeContextSize(JNIEnv *, jclass, jlong h) {
    return reinterpret_cast<Session *>(h)->n_ctx;
}

// Plantilla de chat del propio modelo aplicada a los mensajes (roles y textos UTF-8).
// Devuelve null si el modelo no trae plantilla reconocible.
JNIEXPORT jbyteArray JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeApplyTemplate(JNIEnv * env, jclass, jlong h,
        jobjectArray roles, jobjectArray contents, jboolean addAssistant) {
    auto * s = reinterpret_cast<Session *>(h);
    const char * tmpl = llama_model_chat_template(s->model, nullptr);
    if (!tmpl) return nullptr;
    const jsize n = env->GetArrayLength(roles);
    std::vector<std::string> r(n), c(n);
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; ++i) {
        r[i] = jstr(env, static_cast<jstring>(env->GetObjectArrayElement(roles, i)));
        c[i] = jbytes(env, static_cast<jbyteArray>(env->GetObjectArrayElement(contents, i)));
        msgs[i] = {r[i].c_str(), c[i].c_str()};
    }
    size_t cap = 1024;
    for (auto & x : c) cap += x.size() * 2;
    std::vector<char> buf(cap);
    int len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAssistant, buf.data(), static_cast<int32_t>(buf.size()));
    if (len > static_cast<int>(buf.size())) {
        buf.resize(static_cast<size_t>(len));
        len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), addAssistant, buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (len < 0) return nullptr;
    return tobytes(env, std::string(buf.data(), static_cast<size_t>(len)));
}

JNIEXPORT jint JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeCountTokens(JNIEnv * env, jclass, jlong h, jbyteArray text) {
    auto * s = reinterpret_cast<Session *>(h);
    std::vector<llama_token> toks;
    if (!tokenize(s, jbytes(env, text), true, toks)) return -1;
    return static_cast<jint>(toks.size());
}

// Genera texto a partir del prompt ya formateado. Llama a callback.onPiece(byte[])
// con cada trozo UTF-8 (puede cortar un carácter multibyte: Kotlin decodifica en
// streaming). Si onPiece devuelve false, se para. Devuelve el nº de tokens
// generados; si se agotó el contexto, el valor es negativo.
JNIEXPORT jint JNICALL
Java_com_webbookarchiver_core_llm_LlamaNative_nativeGenerate(JNIEnv * env, jclass, jlong h, jbyteArray prompt,
        jint maxTokens, jfloat temperature, jfloat topP, jint topK, jfloat minP, jfloat repeatPenalty,
        jint seed, jobject callback) {
    auto * s = reinterpret_cast<Session *>(h);
    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onPiece = env->GetMethodID(cbClass, "onPiece", "([B)Z");
    jmethodID onPromptTokens = env->GetMethodID(cbClass, "onPromptTokens", "(I)V");

    // Cada petición es independiente (la API manda todo el historial).
    llama_memory_clear(llama_get_memory(s->ctx), true);

    std::vector<llama_token> toks;
    if (!tokenize(s, jbytes(env, prompt), true, toks) || toks.empty()) {
        throw_ex(env, "no se pudo tokenizar el texto");
        return 0;
    }
    env->CallVoidMethod(callback, onPromptTokens, static_cast<jint>(toks.size()));
    if (static_cast<int>(toks.size()) >= s->n_ctx - 4) {
        throw_ex(env, "el texto es más largo que el contexto del modelo");
        return 0;
    }

    llama_sampler * smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    // top-k primero: la penalización por repetición es lenta sobre todo el vocabulario.
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(topK > 0 ? topK : 40));
    if (repeatPenalty > 1.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(s->vocab), 64, repeatPenalty, 0.0f, 0.0f));
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        if (topP > 0.0f && topP < 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
        if (minP > 0.0f) llama_sampler_chain_add(smpl, llama_sampler_init_min_p(minP, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed < 0 ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(seed)));
    }

    // Prompt en trozos de n_batch tokens.
    const int n_batch = static_cast<int>(llama_n_batch(s->ctx));
    llama_pos pos = 0;
    for (size_t i = 0; i < toks.size(); i += static_cast<size_t>(n_batch)) {
        const int n = static_cast<int>(std::min(toks.size() - i, static_cast<size_t>(n_batch)));
        batch_set(s->batch, toks.data() + i, n, pos);
        if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch) != 0) {
            llama_sampler_free(smpl);
            throw_ex(env, "fallo al procesar el texto de entrada");
            return 0;
        }
        pos += n;
    }

    int generated = 0;
    bool overflow = false;
    char piece[512];
    while (generated < maxTokens) {
        llama_token t = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, t)) break;
        int n = llama_token_to_piece(s->vocab, t, piece, sizeof(piece), 0, false);
        generated++;
        if (n > 0) {
            jbyteArray a = env->NewByteArray(n);
            env->SetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(piece));
            jboolean go = env->CallBooleanMethod(callback, onPiece, a);
            env->DeleteLocalRef(a);
            if (env->ExceptionCheck() || !go) break;
        }
        if (pos + 1 >= s->n_ctx) { overflow = true; break; }
        batch_set(s->batch, &t, 1, pos);
        if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch) != 0) break;
        pos += 1;
    }
    llama_sampler_free(smpl);
    return overflow ? -generated : generated;
}

}  // extern "C"
