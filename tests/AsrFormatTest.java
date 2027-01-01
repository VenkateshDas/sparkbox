import java.util.Arrays;
import java.util.Collections;
import me.venkatesh.saveobsidian.AsrFormat;

public class AsrFormatTest {
    private static int count;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("AsrFormatTest failed at check #" + (count + 1)); count++; }

    public static void run() {
        count = 0;

        // Model manifest & SHA-256 sanity
        check(AsrFormat.PACK.size() == 5);
        check(AsrFormat.totalDownloadBytes() > 70_000_000L && AsrFormat.totalDownloadBytes() < 85_000_000L);
        for (AsrFormat.ModelFile m : AsrFormat.PACK) {
            check(m.sha256Gz.length() == 64);
            check(m.url().startsWith("https://huggingface.co/TelegramMessenger/TinyASR/"));
        }
        check(AsrFormat.modelForLang("en") == AsrFormat.MODEL_EN);
        check(AsrFormat.modelForLang("ta") == AsrFormat.MODEL_TA);
        check(AsrFormat.modelForLang("TA") == AsrFormat.MODEL_TA);
        check(AsrFormat.modelForLang("other") == AsrFormat.MODEL_EN);

        // Language mode normalization & cycling
        check(AsrFormat.normalizeMode(null).equals(AsrFormat.MODE_AUTO));
        check(AsrFormat.normalizeMode("en").equals(AsrFormat.MODE_EN));
        check(AsrFormat.normalizeMode("TA").equals(AsrFormat.MODE_TA));
        check(AsrFormat.nextMode("auto").equals("en"));
        check(AsrFormat.nextMode("en").equals("ta"));
        check(AsrFormat.nextMode("ta").equals("auto"));
        check(AsrFormat.modeLabel("auto").contains("English") && AsrFormat.modeLabel("auto").contains("Tamil"));

        // LID threshold & fallback rules
        String[] r1 = AsrFormat.resolveDetected("ta:0.8721", "en");
        check("ta".equals(r1[0]) && "true".equals(r1[1]));
        String[] r2 = AsrFormat.resolveDetected("ta:0.3999", "en");
        check("en".equals(r2[0]) && "false".equals(r2[1]));
        String[] r3 = AsrFormat.resolveDetected("", "ta");
        check("ta".equals(r3[0]) && "false".equals(r3[1]));
        String[] r4 = AsrFormat.resolveDetected("fr:0.99", "en");
        check("en".equals(r4[0]) && "false".equals(r4[1]));
        String[] r5 = AsrFormat.resolveDetected("ta:NaN", "en");
        check("en".equals(r5[0]) && "false".equals(r5[1]));
        String[] r6 = AsrFormat.resolveDetected("ta:Infinity", "en");
        check("en".equals(r6[0]) && "false".equals(r6[1]));

        // Cross-chunk word joining, join=true, and tinypar paragraphs
        StringBuilder out = new StringBuilder();
        AsrFormat.appendWords(out, "[{\"text\":\"Hello,\",\"start\":0.1,\"end\":0.4},{\"text\":\"world!\",\"start\":0.5,\"end\":0.9}]");
        AsrFormat.appendWords(out, "[{\"text\":\"Next\",\"start\":1.0,\"end\":1.2},{\"text\":\"\\n\\n\",\"join\":true},{\"text\":\"New\",\"start\":2.0,\"end\":2.3},{\"text\":\"-ish\",\"join\":true}]");
        check("Hello, world! Next\n\nNew-ish".equals(out.toString()));

        // Tamil UTF-8 words + leading newline ignored cleanly
        StringBuilder ta = new StringBuilder();
        AsrFormat.appendWords(ta, "[{\"text\":\"\\n\\n\",\"join\":true},{\"text\":\"வணக்கம்\"},{\"text\":\"நண்பா\"}]");
        check("வணக்கம் நண்பா".equals(ta.toString()));

        // Vault context biasing truncation & filtering
        String ctx = AsrFormat.contextTerms(Arrays.asList("AI", "Sparkbox", "Obsidian   Vault", "TinyASR"), 25);
        check("Sparkbox, Obsidian Vault".equals(ctx));
        check(AsrFormat.contextTerms(Collections.emptyList(), 100).isEmpty());

        // Version compatibility
        check(AsrFormat.versionCompatible(10, 10));
        check(AsrFormat.versionCompatible(8, 10));
        check(!AsrFormat.versionCompatible(11, 10));
        check(!AsrFormat.versionCompatible(0, 10));

        System.out.println("AsrFormat checks passed (" + count + ").");
    }
}
