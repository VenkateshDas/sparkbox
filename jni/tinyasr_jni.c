#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinyasr.h"
#include "tinylid.h"

/* Maximum size for tinylid.bin / silero_vad.onnx loaded into RAM (32 MiB safety cap). */
#define MAX_HELPER_FILE_BYTES (32u * 1024u * 1024u)

/* Pin calling thread to the highest-capacity CPU cluster (big cores) on Android/Linux.
 * Returns the number of big cores (0 if unavailable). */
static int pin_to_big_cores(void) {
#if defined(__linux__)
    int cap[CPU_SETSIZE];
    int n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) sched_setaffinity(0, sizeof(set), &set);
    return big;
#else
    return 0;
#endif
}

static uint8_t *read_entire_file(const char *path, size_t *out_len) {
    if (path == NULL || out_len == NULL) return NULL;
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long sz = ftell(f);
    if (sz <= 0 || (uint64_t)sz > MAX_HELPER_FILE_BYTES) { fclose(f); return NULL; }
    if (fseek(f, 0, SEEK_SET) != 0) { fclose(f); return NULL; }
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    if (buf == NULL) { fclose(f); return NULL; }
    size_t got = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    if (got != (size_t)sz) { free(buf); return NULL; }
    *out_len = (size_t)sz;
    return buf;
}

static void throw_io(JNIEnv *env, const char *msg) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg != NULL && msg[0] != '\0' ? msg : "TinyASR native error");
    }
}

JNIEXPORT jint JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeVersion(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeLoadModel(
    JNIEnv *env, jclass cls, jstring jAsrPath, jstring jVadPath, jstring jParaPath) {
    (void)cls;
    if (jAsrPath == NULL || jVadPath == NULL) {
        throw_io(env, "Model path is null");
        return 0;
    }
    const char *asr_path = (*env)->GetStringUTFChars(env, jAsrPath, NULL);
    const char *vad_path = (*env)->GetStringUTFChars(env, jVadPath, NULL);
    const char *para_path = jParaPath != NULL ? (*env)->GetStringUTFChars(env, jParaPath, NULL) : NULL;
    if (asr_path == NULL || vad_path == NULL) {
        if (asr_path != NULL) (*env)->ReleaseStringUTFChars(env, jAsrPath, asr_path);
        if (vad_path != NULL) (*env)->ReleaseStringUTFChars(env, jVadPath, vad_path);
        if (para_path != NULL) (*env)->ReleaseStringUTFChars(env, jParaPath, para_path);
        throw_io(env, "Out of memory reading model paths");
        return 0;
    }

    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asr_path, vad_path, err, sizeof(err));
    if (m != NULL) {
        if (para_path != NULL && para_path[0] != '\0') {
            char perr[256] = {0};
            /* Paragraphing is optional; ignore failure gracefully */
            (void)tinyasr_set_para_file(m, para_path, perr, sizeof(perr));
        }
        int big = pin_to_big_cores();
        tinyasr_set_threads(m, big > 0 ? (uint32_t)big : 2);
    }

    (*env)->ReleaseStringUTFChars(env, jAsrPath, asr_path);
    (*env)->ReleaseStringUTFChars(env, jVadPath, vad_path);
    if (para_path != NULL) (*env)->ReleaseStringUTFChars(env, jParaPath, para_path);

    if (m == NULL) {
        throw_io(env, err[0] ? err : "Failed to load TinyASR model");
        return 0;
    }
    return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFreeModel(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle != 0) tinyasr_free((tinyasr_models *)(intptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeLoadLid(
    JNIEnv *env, jclass cls, jstring jLidPath, jstring jVadPath) {
    (void)cls;
    if (jLidPath == NULL) {
        throw_io(env, "TinyLID path is null");
        return 0;
    }
    const char *lid_path = (*env)->GetStringUTFChars(env, jLidPath, NULL);
    const char *vad_path = jVadPath != NULL ? (*env)->GetStringUTFChars(env, jVadPath, NULL) : NULL;
    if (lid_path == NULL) {
        if (vad_path != NULL) (*env)->ReleaseStringUTFChars(env, jVadPath, vad_path);
        throw_io(env, "Out of memory reading TinyLID path");
        return 0;
    }

    size_t lid_len = 0;
    uint8_t *lid_buf = read_entire_file(lid_path, &lid_len);
    TinylidModel *lid = NULL;
    if (lid_buf != NULL) {
        lid = tinylid_load(lid_buf, lid_len);
        free(lid_buf);
    }
    if (lid != NULL) {
        if (vad_path != NULL && vad_path[0] != '\0') {
            size_t vad_len = 0;
            uint8_t *vad_buf = read_entire_file(vad_path, &vad_len);
            if (vad_buf != NULL) {
                (void)tinylid_set_vad(lid, vad_buf, vad_len);
                free(vad_buf);
            }
        }
        int big = pin_to_big_cores();
        tinylid_set_threads(lid, big > 0 ? (uint32_t)big : 2);
    }

    (*env)->ReleaseStringUTFChars(env, jLidPath, lid_path);
    if (vad_path != NULL) (*env)->ReleaseStringUTFChars(env, jVadPath, vad_path);

    if (lid == NULL) {
        throw_io(env, "Failed to load TinyLID model");
        return 0;
    }
    return (jlong)(intptr_t)lid;
}

JNIEXPORT void JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFreeLid(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    if (handle != 0) tinylid_free((TinylidModel *)(intptr_t)handle);
}

/* Returns ASCII "lang:prob" (e.g. "en:0.9421") or "" if no speech detected. */
JNIEXPORT jstring JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeDetectLang(
    JNIEnv *env, jclass cls, jlong lidHandle, jfloatArray jPcm, jint len, jstring jCandidates) {
    (void)cls;
    if (lidHandle == 0 || jPcm == NULL || len <= 0) return (*env)->NewStringUTF(env, "");
    jsize arr_len = (*env)->GetArrayLength(env, jPcm);
    if (len > arr_len) len = arr_len;
    if (len <= 0) return (*env)->NewStringUTF(env, "");

    TinylidModel *lid = (TinylidModel *)(intptr_t)lidHandle;
    const char *candidates = jCandidates != NULL ? (*env)->GetStringUTFChars(env, jCandidates, NULL) : "";
    if (candidates == NULL) return (*env)->NewStringUTF(env, "");

    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (pcm == NULL) {
        if (jCandidates != NULL) (*env)->ReleaseStringUTFChars(env, jCandidates, candidates);
        return (*env)->NewStringUTF(env, "");
    }

    char lang[32] = {0};
    float prob = 0.0f;
    int32_t rc = tinylid_detect(lid, pcm, (size_t)len, candidates, lang, sizeof(lang), &prob);

    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
    if (jCandidates != NULL) (*env)->ReleaseStringUTFChars(env, jCandidates, candidates);

    if (rc != 1 || lang[0] == '\0') return (*env)->NewStringUTF(env, "");
    char out[64];
    snprintf(out, sizeof(out), "%s:%.4f", lang, prob);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jlong JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFileNew(
    JNIEnv *env, jclass cls, jlong modelHandle, jstring jLang, jint beam, jstring jTitle, jstring jDesc) {
    (void)cls;
    if (modelHandle == 0 || jLang == NULL) {
        throw_io(env, "Model handle or language is null");
        return 0;
    }
    const tinyasr_models *m = (const tinyasr_models *)(intptr_t)modelHandle;
    const char *lang = (*env)->GetStringUTFChars(env, jLang, NULL);
    if (lang == NULL) {
        throw_io(env, "Out of memory reading language code");
        return 0;
    }
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(m, lang, beam > 0 ? (uint32_t)beam : 0, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, jLang, lang);
    if (f == NULL) {
        throw_io(env, err[0] ? err : "Failed to start TinyASR file transcription");
        return 0;
    }
    if ((jTitle != NULL) || (jDesc != NULL)) {
        const char *title = jTitle != NULL ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
        const char *desc = jDesc != NULL ? (*env)->GetStringUTFChars(env, jDesc, NULL) : NULL;
        tinyasr_file_set_context(f, title, desc, NULL, 0.0f);
        if (title != NULL) (*env)->ReleaseStringUTFChars(env, jTitle, title);
        if (desc != NULL) (*env)->ReleaseStringUTFChars(env, jDesc, desc);
    }
    return (jlong)(intptr_t)f;
}

JNIEXPORT void JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFilePush(
    JNIEnv *env, jclass cls, jlong fileHandle, jfloatArray jPcm, jint offset, jint len) {
    (void)cls;
    if (fileHandle == 0 || jPcm == NULL || offset < 0 || len <= 0) return;
    jsize arr_len = (*env)->GetArrayLength(env, jPcm);
    if ((int64_t)offset + (int64_t)len > (int64_t)arr_len) return;

    tinyasr_file *f = (tinyasr_file *)(intptr_t)fileHandle;
    jfloat *pcm = (*env)->GetFloatArrayElements(env, jPcm, NULL);
    if (pcm == NULL) return;
    tinyasr_file_push(f, pcm + offset, (size_t)len);
    (*env)->ReleaseFloatArrayElements(env, jPcm, pcm, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFileFinish(JNIEnv *env, jclass cls, jlong fileHandle) {
    (void)env; (void)cls;
    if (fileHandle != 0) tinyasr_file_finish((tinyasr_file *)(intptr_t)fileHandle);
}

/* Returns raw UTF-8 bytes instead of NewStringUTF (Modified UTF-8) so 4-byte Unicode never aborts ART CheckJNI. */
JNIEXPORT jbyteArray JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFileNext(JNIEnv *env, jclass cls, jlong fileHandle) {
    (void)cls;
    if (fileHandle == 0) return NULL;
    const char *json = tinyasr_file_next((tinyasr_file *)(intptr_t)fileHandle);
    if (json == NULL) return NULL;
    size_t n = strlen(json);
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)n);
    if (arr == NULL) return NULL;
    if (n > 0) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)n, (const jbyte *)json);
    return arr;
}

JNIEXPORT void JNICALL
Java_me_venkatesh_saveobsidian_LocalAsr_nativeFileFree(JNIEnv *env, jclass cls, jlong fileHandle) {
    (void)env; (void)cls;
    if (fileHandle != 0) tinyasr_file_free((tinyasr_file *)(intptr_t)fileHandle);
}
