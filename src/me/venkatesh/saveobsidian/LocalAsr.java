package me.venkatesh.saveobsidian;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** On-device TinyASR engine: Probe-then-Stream English & Tamil transcription with warm caching,
 *  single-model RAM cap (~125 MiB), 60 s idle auto-unload, Vault context biasing, and cancellation. */
final class LocalAsr {
    private LocalAsr() { }

    /** Models are not downloaded yet; defer cleanly without retry spam. */
    static final class ModelsMissing extends IOException {
        ModelsMissing(String message) { super(message); }
    }

    /** Permanent audio decode failure (corrupt file / unsupported codec); mark job error, keep file. */
    static final class UnreadableAudio extends IOException {
        UnreadableAudio(String message) { super(message); }
        UnreadableAudio(String message, Throwable cause) { super(message, cause); }
    }

    private static final int PROBE_SAMPLES = AudioDecoder.TARGET_RATE * 60; // 60 s (~3.84 MiB)
    private static final int PUSH_CHUNK = AudioDecoder.TARGET_RATE;         // 1 s chunks
    private static final long IDLE_UNLOAD_SECONDS = 60L;

    private static final ReentrantLock LOCK = new ReentrantLock();
    private static final ScheduledExecutorService IDLE = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sparkbox-asr-idle");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean nativeLoaded;
    private static volatile String nativeLoadError;
    private static long modelHandle;
    private static String loadedModelFile = "";
    private static long lidHandle;
    private static ScheduledFuture<?> unloadTask;

    private static native int nativeVersion();
    private static native long nativeLoadModel(String asrPath, String vadPath, String paraPath) throws IOException;
    private static native void nativeFreeModel(long handle);
    private static native long nativeLoadLid(String lidPath, String vadPath) throws IOException;
    private static native void nativeFreeLid(long handle);
    private static native String nativeDetectLang(long lidHandle, float[] pcm, int len, String candidates);
    private static native long nativeFileNew(long modelHandle, String lang, int beam, String title, String desc) throws IOException;
    private static native void nativeFilePush(long fileHandle, float[] pcm, int offset, int len);
    private static native void nativeFileFinish(long fileHandle);
    private static native byte[] nativeFileNext(long fileHandle);
    private static native void nativeFileFree(long fileHandle);

    private static void ensureNativeLoaded() throws IOException {
        if (nativeLoaded) return;
        synchronized (LocalAsr.class) {
            if (nativeLoaded) return;
            if (nativeLoadError != null) throw new IOException(nativeLoadError);
            try {
                System.loadLibrary("sparkbox_tinyasr");
                nativeLoaded = true;
            } catch (UnsatisfiedLinkError e) {
                nativeLoadError = "On-device speech engine unavailable on this CPU architecture: " + e.getMessage();
                throw new IOException(nativeLoadError, e);
            }
        }
    }

    static String languageMode(Context c) {
        return AsrFormat.normalizeMode(c.getSharedPreferences("capture", 0).getString("asrLanguage", AsrFormat.MODE_AUTO));
    }

    static void setLanguageMode(Context c, String mode) {
        c.getSharedPreferences("capture", 0).edit().putString("asrLanguage", AsrFormat.normalizeMode(mode)).apply();
    }

    /** Transcribe an audio file directly (zero full-file byte[] or Base64 allocation). */
    static String transcribeFile(Context c, File audioFile, String titleHint) throws IOException {
        if (audioFile == null || !audioFile.isFile()) throw new java.nio.file.NoSuchFileException(audioFile == null ? "" : audioFile.getPath());
        return transcribeInternal(c, audioFile, null, titleHint);
    }

    /** Transcribe an in-memory audio/video buffer (used for video audio tracks & captionless YouTube). */
    static String transcribeBytes(Context c, byte[] data, String titleHint) throws IOException {
        if (data == null || data.length == 0) return "";
        return transcribeInternal(c, null, data, titleHint);
    }

    private static String transcribeInternal(Context c, File file, byte[] bytes, String titleHint) throws IOException {
        if (!AsrModels.ready(c)) {
            throw new ModelsMissing("Download speech models in Settings to transcribe on device.");
        }
        ensureNativeLoaded();
        int libVer = nativeVersion();
        if (!AsrFormat.versionCompatible(AsrModels.savedVersion(c), libVer)) {
            throw new ModelsMissing("Speech models need an update in Settings.");
        }

        String mode = languageMode(c);
        String vaultContext = buildVaultContext(c);

        LOCK.lock();
        try {
            cancelIdleUnload();
            try (AudioDecoder decoder = bytes != null ? AudioDecoder.open(bytes) : AudioDecoder.open(file)) {
                String lang;
                float[] probe = null;
                int probeLen = 0;

                if (AsrFormat.MODE_AUTO.equals(mode)) {
                    probe = new float[PROBE_SAMPLES];
                    probeLen = decoder.readUpTo(probe, PROBE_SAMPLES);
                    if (probeLen <= 0) return "";
                    if (Tagger.halt()) throw new Net.Deferred("Processing paused");

                    ensureLidLoaded(c);
                    SharedPreferences prefs = c.getSharedPreferences("capture", 0);
                    String fallback = prefs.getString("asrLastLang", AsrFormat.MODE_EN);
                    String detectedRaw = nativeDetectLang(lidHandle, probe, probeLen, AsrFormat.CANDIDATES);
                    String[] resolved = AsrFormat.resolveDetected(detectedRaw, fallback);
                    lang = resolved[0];
                    if ("true".equals(resolved[1])) {
                        prefs.edit().putString("asrLastLang", lang).apply();
                    }
                } else {
                    lang = mode;
                }

                ensureModelLoaded(c, lang);
                long fileHandle = nativeFileNew(modelHandle, lang, 0,
                    titleHint == null || titleHint.isEmpty() ? null : titleHint,
                    vaultContext.isEmpty() ? null : vaultContext);
                StringBuilder transcript = new StringBuilder();
                try {
                    if (probe != null && probeLen > 0) {
                        for (int off = 0; off < probeLen; off += PUSH_CHUNK) {
                            if (Tagger.halt()) throw new Net.Deferred("Processing paused");
                            int chunk = Math.min(PUSH_CHUNK, probeLen - off);
                            nativeFilePush(fileHandle, probe, off, chunk);
                            drainWords(fileHandle, transcript);
                        }
                        probe = null; // release probe buffer before streaming remainder
                    }
                    final boolean[] halted = {false};
                    decoder.streamRemaining((pcm, len) -> {
                        if (Tagger.halt()) { halted[0] = true; return false; }
                        for (int off = 0; off < len; off += PUSH_CHUNK) {
                            if (Tagger.halt()) { halted[0] = true; return false; }
                            int chunk = Math.min(PUSH_CHUNK, len - off);
                            nativeFilePush(fileHandle, pcm, off, chunk);
                            drainWords(fileHandle, transcript);
                        }
                        return true;
                    });
                    if (halted[0]) throw new Net.Deferred("Processing paused");
                    nativeFileFinish(fileHandle);
                    drainWords(fileHandle, transcript);
                } finally {
                    nativeFileFree(fileHandle);
                }
                return transcript.toString().trim();
            }
        } finally {
            scheduleIdleUnload();
            LOCK.unlock();
        }
    }

    private static void drainWords(long fileHandle, StringBuilder out) {
        byte[] utf8;
        while ((utf8 = nativeFileNext(fileHandle)) != null) {
            AsrFormat.appendWords(out, new String(utf8, java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void ensureLidLoaded(Context c) throws IOException {
        if (lidHandle != 0) return;
        File lidFile = AsrModels.file(c, AsrFormat.MODEL_LID);
        File vadFile = AsrModels.file(c, AsrFormat.MODEL_VAD);
        try {
            lidHandle = nativeLoadLid(lidFile.getPath(), vadFile.getPath());
        } catch (IOException e) {
            AsrModels.invalidate(c, AsrFormat.MODEL_LID);
            throw new ModelsMissing("Speech language model was corrupted. Re-download in Settings.");
        }
    }

    private static void ensureModelLoaded(Context c, String lang) throws IOException {
        AsrFormat.ModelFile target = AsrFormat.modelForLang(lang);
        if (modelHandle != 0 && target.fileName.equals(loadedModelFile)) return;
        // Single-model RAM cap (~125 MiB): always free previous model before loading the other
        if (modelHandle != 0) {
            nativeFreeModel(modelHandle);
            modelHandle = 0;
            loadedModelFile = "";
        }
        File asrFile = AsrModels.file(c, target);
        File vadFile = AsrModels.file(c, AsrFormat.MODEL_VAD);
        File paraFile = AsrModels.file(c, AsrFormat.MODEL_PARA);
        try {
            modelHandle = nativeLoadModel(asrFile.getPath(), vadFile.getPath(), paraFile.isFile() ? paraFile.getPath() : null);
            loadedModelFile = target.fileName;
        } catch (IOException e) {
            AsrModels.invalidate(c, target);
            throw new ModelsMissing("Speech model " + target.fileName + " was corrupted. Re-download in Settings.");
        }
    }

    /** Free resident native models immediately if idle (non-blocking, safe for onTrimMemory / idle timer). */
    static void unload() {
        if (!LOCK.tryLock()) return;
        try { freeLocked(); } finally { LOCK.unlock(); }
    }

    /** Wait for any active transcription to finish, then free resident native models (used before deleting files). */
    static void unloadBlocking() {
        LOCK.lock();
        try { freeLocked(); } finally { LOCK.unlock(); }
    }

    private static void freeLocked() {
        cancelIdleUnload();
        if (modelHandle != 0) {
            nativeFreeModel(modelHandle);
            modelHandle = 0;
            loadedModelFile = "";
        }
        if (lidHandle != 0) {
            nativeFreeLid(lidHandle);
            lidHandle = 0;
        }
    }

    private static void cancelIdleUnload() {
        if (unloadTask != null) {
            unloadTask.cancel(false);
            unloadTask = null;
        }
    }

    private static void scheduleIdleUnload() {
        cancelIdleUnload();
        if (modelHandle != 0 || lidHandle != 0) {
            unloadTask = IDLE.schedule(LocalAsr::unload, IDLE_UNLOAD_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static String buildVaultContext(Context c) {
        try {
            VaultStore.Snap snap = VaultStore.cached(c);
            if (snap == null || snap.graph == null || snap.graph.notes == null) return "";
            List<String> titles = new ArrayList<>();
            for (Vault.Note note : snap.graph.notes) {
                if (note != null && note.title != null && !note.title.isEmpty()) titles.add(note.title);
                if (titles.size() >= 150) break;
            }
            return AsrFormat.contextTerms(titles, 2000);
        } catch (Exception ignored) {
            return "";
        }
    }
}
