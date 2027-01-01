package me.venkatesh.saveobsidian;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/** Manages on-device TinyASR model files in files/tinyasr/ (isolated from CaptureService.sweep).
 *  Downloads gzipped models over HTTPS, enforces strict download & gzip-bomb size caps,
 *  verifies pinned SHA-256 checksums, supports per-file resume, and unpacks atomically. */
final class AsrModels {
    private AsrModels() { }

    interface Progress {
        void onUpdate(String status);
    }

    private static final long MAX_UNPACKED_BYTES = 128L * 1024L * 1024L; // 128 MiB zip-bomb ceiling
    private static final AtomicBoolean downloading = new AtomicBoolean(false);
    private static volatile String activeStatus = "";

    static File dir(Context c) { return new File(c.getFilesDir(), "tinyasr"); }
    static File file(Context c, AsrFormat.ModelFile m) { return new File(dir(c), m.fileName); }
    private static File markerFile(File dir, AsrFormat.ModelFile m) { return new File(dir, m.fileName + ".v" + AsrFormat.MODEL_VERSION); }
    private static File versionFile(Context c) { return new File(dir(c), "version.txt"); }

    static boolean isDownloading() { return downloading.get(); }
    static String downloadStatus() { return activeStatus; }

    /** True when all 5 required model files exist, are non-empty, and match a compatible version. */
    static boolean ready(Context c) {
        int saved = savedVersion(c);
        if (saved <= 0 || saved > AsrFormat.MODEL_VERSION) return false;
        for (AsrFormat.ModelFile m : AsrFormat.PACK) {
            File f = file(c, m);
            if (!f.isFile() || f.length() == 0) return false;
        }
        return true;
    }

    static int savedVersion(Context c) {
        File vf = versionFile(c);
        if (!vf.isFile()) return 0;
        try { return Integer.parseInt(new String(Files.readAllBytes(vf.toPath()), StandardCharsets.UTF_8).trim()); }
        catch (Exception ignored) { return 0; }
    }

    static long diskBytes(Context c) {
        long sum = 0;
        for (AsrFormat.ModelFile m : AsrFormat.PACK) {
            File f = file(c, m);
            if (f.isFile()) sum += f.length();
        }
        return sum;
    }

    static String summary(Context c) {
        if (downloading.get()) return activeStatus.isEmpty() ? "Downloading…" : activeStatus;
        if (ready(c)) {
            long mb = Math.max(1, diskBytes(c) / (1024 * 1024));
            return "Ready (English, Tamil · " + mb + " MB)";
        }
        long mb = Math.max(1, AsrFormat.totalDownloadBytes() / (1024 * 1024));
        return "Not downloaded (~" + mb + " MB)";
    }

    /** Delete a single corrupt file so Settings prompts re-download (only that file will re-download). */
    static void invalidate(Context c, AsrFormat.ModelFile m) {
        File d = dir(c);
        File f = file(c, m);
        if (f.exists()) f.delete();
        File marker = markerFile(d, m);
        if (marker.exists()) marker.delete();
        File vf = versionFile(c);
        if (vf.exists()) vf.delete();
    }

    /** Delete all downloaded TinyASR models safely (waits for active transcription to finish; no-op if downloading). */
    static boolean deleteAll(Context c) {
        if (downloading.get()) return false;
        LocalAsr.unloadBlocking();
        File d = dir(c);
        File[] list = d.listFiles();
        if (list != null) {
            for (File f : list) f.delete();
        }
        return true;
    }

    /** Download any missing model files over HTTPS, verify SHA-256, and unpack atomically. */
    static void downloadAll(Context c, Progress progress) throws IOException {
        if (!downloading.compareAndSet(false, true)) return;
        try {
            File d = dir(c);
            if (!d.exists() && !d.mkdirs()) throw new IOException("Could not create speech model directory");
            long total = AsrFormat.totalDownloadBytes();
            long doneBefore = 0;
            for (AsrFormat.ModelFile m : AsrFormat.PACK) {
                File target = file(c, m);
                File marker = markerFile(d, m);
                if (target.isFile() && target.length() > 0 && marker.isFile()) {
                    doneBefore += m.gzBytes;
                    continue;
                }
                downloadOne(d, m, doneBefore, total, progress);
                doneBefore += m.gzBytes;
            }
            File vTmp = new File(d, "version.txt.tmp");
            Files.write(vTmp.toPath(), String.valueOf(AsrFormat.MODEL_VERSION).getBytes(StandardCharsets.UTF_8));
            if (!vTmp.renameTo(versionFile(c))) {
                vTmp.delete();
                throw new IOException("Could not finalize speech model version");
            }
            activeStatus = "";
            if (progress != null) progress.onUpdate("Ready");
            BackgroundJob.schedule(c);
        } finally {
            activeStatus = "";
            downloading.set(false);
        }
    }

    private static void downloadOne(File dir, AsrFormat.ModelFile m, long doneBefore, long totalBytes, Progress progress) throws IOException {
        File gzTmp = new File(dir, m.gzName + ".tmp");
        File outTmp = new File(dir, m.fileName + ".tmp");
        File target = new File(dir, m.fileName);
        File marker = markerFile(dir, m);
        gzTmp.delete();
        outTmp.delete();
        marker.delete();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(m.url()).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("User-Agent", "Sparkbox/TinyASR");
            int code = conn.getResponseCode();
            if (!"https".equalsIgnoreCase(conn.getURL().getProtocol())) {
                throw new IOException("Refused non-HTTPS redirect for " + m.fileName);
            }
            if (code != 200) throw new IOException("Download failed for " + m.fileName + " (HTTP " + code + ")");

            long maxDownload = m.gzBytes + 1024L;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long readFile = 0, lastReport = 0;
            try (InputStream raw = new DigestInputStream(new BufferedInputStream(conn.getInputStream(), 65536), md);
                 FileOutputStream fos = new FileOutputStream(gzTmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = raw.read(buf)) != -1) {
                    readFile += n;
                    if (readFile > maxDownload) {
                        throw new IOException("Download exceeded expected size for " + m.fileName);
                    }
                    fos.write(buf, 0, n);
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 250) {
                        lastReport = now;
                        int pct = (int) Math.min(99, ((doneBefore + readFile) * 100L) / Math.max(1L, totalBytes));
                        String msg = "Downloading… " + pct + "% (" + ((doneBefore + readFile) / (1024 * 1024)) + " / " + (totalBytes / (1024 * 1024)) + " MB)";
                        activeStatus = msg;
                        if (progress != null) progress.onUpdate(msg);
                    }
                }
            }

            String gotHash = hex(md.digest());
            if (!m.sha256Gz.equalsIgnoreCase(gotHash)) {
                throw new IOException("Checksum mismatch for " + m.fileName + " (download corrupted)");
            }

            activeStatus = "Unpacking " + m.fileName + "…";
            if (progress != null) progress.onUpdate(activeStatus);
            long unpacked = 0;
            try (GZIPInputStream gis = new GZIPInputStream(new BufferedInputStream(new FileInputStream(gzTmp), 65536));
                 FileOutputStream fos = new FileOutputStream(outTmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = gis.read(buf)) != -1) {
                    unpacked += n;
                    if (unpacked > MAX_UNPACKED_BYTES) {
                        throw new IOException("Unpacked model exceeded safety limit: " + m.fileName);
                    }
                    fos.write(buf, 0, n);
                }
            }
            if (unpacked == 0) throw new IOException("Unpacked model is empty: " + m.fileName);
            if (target.exists()) target.delete();
            if (!outTmp.renameTo(target)) throw new IOException("Could not save unpacked model: " + m.fileName);
            Files.write(marker.toPath(), m.sha256Gz.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Could not download " + m.fileName + ": " + e.getMessage(), e);
        } finally {
            gzTmp.delete();
            outTmp.delete();
            if (conn != null) conn.disconnect();
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }
}
