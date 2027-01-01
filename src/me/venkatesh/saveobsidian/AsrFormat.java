package me.venkatesh.saveobsidian;

import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pure Java helpers for on-device TinyASR: model manifest, SHA-256 verification metadata, language selection,
 *  cross-chunk transcript formatting and vault context biasing. Verified on JVM in CaptureTest. */
public final class AsrFormat {
    private AsrFormat() { }

    public static final int MODEL_VERSION = 10;
    public static final String MODE_AUTO = "auto", MODE_EN = "en", MODE_TA = "ta";
    public static final String CANDIDATES = "en,ta";
    public static final float LID_THRESHOLD = 0.40f;
    public static final String BASE_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/";

    public static final class ModelFile {
        public final String fileName, gzName, sha256Gz;
        public final long gzBytes;
        ModelFile(String fileName, String gzName, long gzBytes, String sha256Gz) {
            this.fileName = fileName;
            this.gzName = gzName;
            this.gzBytes = gzBytes;
            this.sha256Gz = sha256Gz;
        }
        public String url() { return BASE_URL + gzName; }
    }

    public static final ModelFile MODEL_EN = new ModelFile(
        "en-ru-uk.tzf", "en-ru-uk.tzf.gz", 33400935L,
        "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53");
    public static final ModelFile MODEL_TA = new ModelFile(
        "ta-te-kn-ml.tzf", "ta-te-kn-ml.tzf.gz", 38749394L,
        "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853");
    public static final ModelFile MODEL_LID = new ModelFile(
        "tinylid.bin", "tinylid.bin.gz", 3878012L,
        "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876");
    public static final ModelFile MODEL_VAD = new ModelFile(
        "silero_vad.onnx", "silero_vad.onnx.gz", 1936861L,
        "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13");
    public static final ModelFile MODEL_PARA = new ModelFile(
        "tinypar.tpar", "tinypar.tpar.gz", 714848L,
        "cc84c450dd4e4fd84932e09f1e4154cced22ce2026a2e949d26ceeca072a4d50");

    public static final List<ModelFile> PACK = Arrays.asList(MODEL_EN, MODEL_TA, MODEL_LID, MODEL_VAD, MODEL_PARA);

    public static long totalDownloadBytes() {
        long sum = 0;
        for (ModelFile f : PACK) sum += f.gzBytes;
        return sum;
    }

    /** Which .tzf file serves the requested language code ("en" or "ta"). */
    public static ModelFile modelForLang(String lang) {
        return MODE_TA.equalsIgnoreCase(lang) ? MODEL_TA : MODEL_EN;
    }

    /** Normalize stored language preference to one of auto / en / ta. */
    public static String normalizeMode(String mode) {
        if (MODE_EN.equalsIgnoreCase(mode)) return MODE_EN;
        if (MODE_TA.equalsIgnoreCase(mode)) return MODE_TA;
        return MODE_AUTO;
    }

    /** Human-readable label for the Settings row. */
    public static String modeLabel(String mode) {
        switch (normalizeMode(mode)) {
            case MODE_EN: return "English";
            case MODE_TA: return "Tamil";
            default: return "Auto (English & Tamil)";
        }
    }

    /** Cycle Auto -> English -> Tamil -> Auto. */
    public static String nextMode(String mode) {
        switch (normalizeMode(mode)) {
            case MODE_AUTO: return MODE_EN;
            case MODE_EN: return MODE_TA;
            default: return MODE_AUTO;
        }
    }

    /** Parse "lang:prob" returned by nativeDetectLang and apply the TinyASR confidence threshold (0.40).
     *  Returns {chosenLang, confident ("true"|"false")}. */
    public static String[] resolveDetected(String raw, String fallbackLang) {
        String fb = MODE_TA.equalsIgnoreCase(fallbackLang) ? MODE_TA : MODE_EN;
        if (raw == null || raw.isEmpty()) return new String[]{fb, "false"};
        int sep = raw.indexOf(':');
        if (sep <= 0 || sep >= raw.length() - 1) return new String[]{fb, "false"};
        String code = raw.substring(0, sep).trim().toLowerCase(java.util.Locale.ROOT);
        float prob;
        try { prob = Float.parseFloat(raw.substring(sep + 1).trim()); }
        catch (NumberFormatException bad) { return new String[]{fb, "false"}; }
        if (!MODE_EN.equals(code) && !MODE_TA.equals(code)) return new String[]{fb, "false"};
        if (Float.isFinite(prob) && prob >= LID_THRESHOLD && prob <= 1.0001f) return new String[]{code, "true"};
        return new String[]{fb, "false"};
    }

    /** Append a TinyASR JSON word array [{"text":"...","join":true}, ...] onto out, preserving paragraph
     *  newlines and cross-chunk spacing without leading spaces after line breaks. */
    public static void appendWords(StringBuilder out, String jsonArray) {
        if (jsonArray == null || jsonArray.isEmpty()) return;
        JSONArray words;
        try { words = new JSONArray(jsonArray); } catch (Exception bad) { return; }
        for (int i = 0; i < words.length(); i++) {
            JSONObject w = words.optJSONObject(i);
            if (w == null) continue;
            String text = w.optString("text");
            if (text.isEmpty()) continue;
            if ("\n".equals(text) || "\n\n".equals(text)) {
                if (out.length() > 0) out.append(text);
                continue;
            }
            boolean join = w.optBoolean("join", false);
            boolean atStart = out.length() == 0 || out.charAt(out.length() - 1) == '\n';
            if (!atStart && !join) out.append(' ');
            out.append(text);
        }
    }

    /** Build a bounded context-biasing string (<= maxChars) from vault topic/people/entity titles. */
    public static String contextTerms(List<String> titles, int maxChars) {
        if (titles == null || titles.isEmpty() || maxChars <= 0) return "";
        StringBuilder out = new StringBuilder();
        for (String raw : titles) {
            if (raw == null) continue;
            String clean = raw.replaceAll("\\s+", " ").trim();
            if (clean.length() < 3) continue;
            int need = (out.length() == 0 ? 0 : 2) + clean.length();
            if (out.length() + need > maxChars) break;
            if (out.length() > 0) out.append(", ");
            out.append(clean);
        }
        return out.toString();
    }

    /** True if the saved model version is compatible with the native TinyASR library version. */
    public static boolean versionCompatible(int savedVersion, int libVersion) {
        return savedVersion > 0 && savedVersion <= libVersion;
    }
}
