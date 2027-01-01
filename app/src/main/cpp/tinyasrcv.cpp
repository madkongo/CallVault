// JNI bridge to TinyASR (third_party/hermes-asr/vendor/tinyasr), the small on-device transcription engine.
//
// Same contract as whispercv.cpp: app process only, one thread at a time (TranscriptionEngine serialises), and the same
// abort flag and progress counter (engine_run.h).

#include <jni.h>
#include <android/log.h>
#include <zlib.h>
#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>
#include "engine_run.h"
#include "jni_utf8.h"
#include "tinyasr.h"

#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "CV:TinyAsr", __VA_ARGS__)

static constexpr int SAMPLE_RATE = 16000;
// Quiet before the first sample: the voice detector needs a moment of silence to open on a call that starts mid-word.
static constexpr int LEAD_SAMPLES = SAMPLE_RATE / 2;
// Fed a second at a time, so Stop is looked at between pieces of speech (at most 20 s of audio, decoded in well
// under a second) rather than after the whole pass.
static constexpr int BLOCK_SAMPLES = SAMPLE_RATE;
// Far above the largest published model (38 MB gzipped, under 50 MB unpacked). Stops a wrong file from filling memory.
static constexpr size_t MAX_MODEL_BYTES = 256u * 1024 * 1024;

/** The whole of [path], unpacked when it is gzipped (zlib reads a plain file as it is). Empty on any failure. */
static std::vector<uint8_t> read_file(const char *path) {
    std::vector<uint8_t> out;
    gzFile file = gzopen(path, "rb");
    if (file == nullptr) return out;
    std::vector<uint8_t> block(1 << 18);
    int n;
    while ((n = gzread(file, block.data(), static_cast<unsigned>(block.size()))) > 0) {
        if (out.size() + n > MAX_MODEL_BYTES) { n = -1; break; }
        out.insert(out.end(), block.begin(), block.begin() + n);
    }
    // A cut-off gzip file reads as a short one and is only reported on close.
    const int closed = gzclose(file);
    if (n < 0 || closed != Z_OK) out.clear();
    return out;
}

static std::string string_of(JNIEnv *env, jstring s) {
    if (s == nullptr) return "";
    const char *p = env->GetStringUTFChars(s, nullptr);
    if (p == nullptr) return "";
    std::string out = p;
    env->ReleaseStringUTFChars(s, p);
    return out;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_load(JNIEnv *env, jobject, jstring model_path, jstring vad_path,
                                                         jint threads) {
    const std::vector<uint8_t> model = read_file(string_of(env, model_path).c_str());
    const std::vector<uint8_t> vad = read_file(string_of(env, vad_path).c_str());
    if (model.empty() || vad.empty()) {
        LOGW("could not read the %s file", model.empty() ? "model" : "voice detector");
        return 0;
    }
    char err[256] = "";
    tinyasr_models *m = tinyasr_load(model.data(), model.size(), vad.data(), vad.size(), err, sizeof err);
    if (m == nullptr) {
        LOGW("could not load the model: %s", err);
        return 0;
    }
    tinyasr_set_threads(m, static_cast<uint32_t>(std::max(1, threads)));
    return reinterpret_cast<jlong>(m);
}

JNIEXPORT void JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_free(JNIEnv *, jobject, jlong ptr) {
    tinyasr_free(reinterpret_cast<tinyasr_models *>(ptr));
}

// The pass's words as JSON: an array with one array of {"text","start","end","join"?} per piece of speech, times in
// seconds from the start of the quiet lead (TinyAsrWords takes LEAD_SAMPLES off again). Null when the pass was aborted or could not be decoded; Kotlin tells the two apart
// by the abort flag, as it does for whisper.
JNIEXPORT jstring JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_transcribe(JNIEnv *env, jobject, jlong ptr, jfloatArray audio,
                                                               jstring language) {
    if (g_abort.load(std::memory_order_relaxed)) return nullptr;
    g_progress.store(0, std::memory_order_relaxed);

    char err[256] = "";
    tinyasr_file *file = tinyasr_file_new(reinterpret_cast<tinyasr_models *>(ptr), string_of(env, language).c_str(), 0,
                                          err, sizeof err);
    if (file == nullptr) {
        LOGW("could not start: %s", err);
        return nullptr;
    }
    const jsize n = env->GetArrayLength(audio);
    jfloat *samples = env->GetFloatArrayElements(audio, nullptr);
    if (samples == nullptr) {  // an OutOfMemoryError is pending
        tinyasr_file_free(file);
        return nullptr;
    }

    std::string out = "[";
    auto drain = [&]() {
        while (!g_abort.load(std::memory_order_relaxed)) {
            const char *piece = tinyasr_file_next(file);
            if (piece == nullptr) break;
            if (out.size() > 1) out += ',';
            out += piece;
        }
    };
    const std::vector<float> lead(LEAD_SAMPLES, 0.0f);
    tinyasr_file_push(file, lead.data(), lead.size());
    for (jsize at = 0; at < n && !g_abort.load(std::memory_order_relaxed); at += BLOCK_SAMPLES) {
        tinyasr_file_push(file, samples + at, std::min<jsize>(BLOCK_SAMPLES, n - at));
        drain();
        g_progress.store(static_cast<int>(static_cast<int64_t>(at) * 99 / n), std::memory_order_relaxed);
    }
    tinyasr_file_finish(file);
    drain();
    out += ']';

    env->ReleaseFloatArrayElements(audio, samples, JNI_ABORT);
    tinyasr_file_free(file);
    if (g_abort.load(std::memory_order_relaxed)) return nullptr;
    g_progress.store(100, std::memory_order_relaxed);
    // Never NewStringUTF the engine's bytes directly: see jni_utf8.h.
    return env->NewStringUTF(to_modified_utf8(out.c_str()).c_str());
}

}
