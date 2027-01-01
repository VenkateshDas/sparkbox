package me.venkatesh.saveobsidian;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Decodes any Android-supported audio/video file or byte array into 16 kHz mono float PCM in [-1, 1].
 *  Handles raw WAV (audio/raw) directly without MediaCodec, adapts to dynamic OUTPUT_FORMAT_CHANGED,
 *  guards against MediaCodec stalls/NaNs, takes a zero-resample fast path for 16 kHz mono clips, and streams in bounded chunks. */
final class AudioDecoder implements Closeable {
    static final int TARGET_RATE = 16000;
    private static final long TIMEOUT_US = 10_000L;
    private static final int MAX_EMPTY_POLLS = 500; // 5 s stall guard against malformed codecs

    interface ChunkSink {
        /** Receive len samples starting at offset 0 of pcm. Return false to abort early. */
        boolean accept(float[] pcm, int len) throws IOException;
    }

    private final MediaExtractor extractor = new MediaExtractor();
    private final MediaDataSource dataSource;
    private final MediaCodec codec;
    private final boolean rawPcm;
    private int sampleRate;
    private int channels;
    private int pcmEncoding;
    private boolean inputEof, outputEof;

    // Resampler fractional phase across consecutive decoded buffers (always >= 0)
    private double srcPos;
    private float[] pendingTail;
    private int pendingTailLen;

    private AudioDecoder(File file, byte[] bytes) throws IOException {
        MediaDataSource ds = null;
        try {
            if (bytes != null) {
                ds = new ByteArrayDataSource(bytes);
                extractor.setDataSource(ds);
            } else {
                extractor.setDataSource(file.getPath());
            }
        } catch (Exception e) {
            try { extractor.release(); } catch (RuntimeException ignored) { }
            if (ds != null) try { ds.close(); } catch (IOException ignored) { }
            throw new LocalAsr.UnreadableAudio("Could not open audio stream: " + e.getMessage(), e);
        }
        this.dataSource = ds;

        int audioTrack = -1;
        MediaFormat trackFormat = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat fmt = extractor.getTrackFormat(i);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                trackFormat = fmt;
                break;
            }
        }
        if (audioTrack < 0 || trackFormat == null) {
            close();
            throw new LocalAsr.UnreadableAudio("No audio track found in file");
        }
        extractor.selectTrack(audioTrack);
        String mime = trackFormat.getString(MediaFormat.KEY_MIME);
        this.sampleRate = trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
            ? trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : TARGET_RATE;
        this.channels = trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
            ? Math.max(1, trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) : 1;
        this.pcmEncoding = trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ? trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;

        if ("audio/raw".equalsIgnoreCase(mime)) {
            this.rawPcm = true;
            this.codec = null;
        } else {
            this.rawPcm = false;
            try {
                this.codec = MediaCodec.createDecoderByType(mime);
                this.codec.configure(trackFormat, null, null, 0);
                this.codec.start();
            } catch (Exception e) {
                close();
                throw new LocalAsr.UnreadableAudio("Unsupported audio format (" + mime + "): " + e.getMessage(), e);
            }
        }
    }

    static AudioDecoder open(File file) throws IOException { return new AudioDecoder(file, null); }
    static AudioDecoder open(byte[] bytes) throws IOException { return new AudioDecoder(null, bytes); }

    /** Decode up to maxSamples 16 kHz mono float samples into out[0..maxSamples).
     *  Returns the exact number of samples written (0 means EOF). Checks Tagger.halt(). */
    int readUpTo(float[] out, int maxSamples) throws IOException {
        int written = 0;
        while (!outputEof && written < maxSamples) {
            if (Tagger.halt()) throw new Net.Deferred("Processing paused");
            float[] decoded = nextDecodedBlock();
            if (decoded == null || decoded.length == 0) continue;
            int space = maxSamples - written;
            int take = Math.min(space, decoded.length);
            System.arraycopy(decoded, 0, out, written, take);
            written += take;
            if (take < decoded.length) {
                int overflowLen = decoded.length - take;
                pendingTail = new float[overflowLen];
                System.arraycopy(decoded, take, pendingTail, 0, overflowLen);
                pendingTailLen = overflowLen;
                break;
            }
        }
        return written;
    }

    /** Stream all remaining 16 kHz mono float samples into sink in chunks. */
    void streamRemaining(ChunkSink sink) throws IOException {
        if (pendingTail != null && pendingTailLen > 0) {
            float[] tail = pendingTail;
            int len = pendingTailLen;
            pendingTail = null;
            pendingTailLen = 0;
            if (!sink.accept(tail, len)) return;
        }
        while (!outputEof) {
            if (Tagger.halt()) throw new Net.Deferred("Processing paused");
            float[] block = nextDecodedBlock();
            if (block != null && block.length > 0) {
                if (!sink.accept(block, block.length)) return;
            }
        }
    }

    private float[] nextDecodedBlock() throws IOException {
        if (rawPcm) {
            ByteBuffer buf = ByteBuffer.allocate(32768).order(ByteOrder.LITTLE_ENDIAN);
            int n = extractor.readSampleData(buf, 0);
            if (n < 0) { outputEof = true; return null; }
            extractor.advance();
            buf.limit(n);
            return convertTo16kMono(buf, n);
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int emptyPolls = 0;
        try {
            while (!outputEof) {
                if (Tagger.halt()) throw new Net.Deferred("Processing paused");
                if (!inputEof) {
                    int inIdx = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int read = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                        if (read < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEof = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, read, Math.max(0L, extractor.getSampleTime()), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat fmt = codec.getOutputFormat();
                    int newRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    if (newRate > 0 && newRate != sampleRate) { sampleRate = newRate; srcPos = 0.0; }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = Math.max(1, fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    emptyPolls = 0;
                    continue;
                }
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (++emptyPolls >= MAX_EMPTY_POLLS) {
                        outputEof = true;
                        return null;
                    }
                    continue;
                }
                if (outIdx >= 0) {
                    emptyPolls = 0;
                    float[] out = null;
                    if (info.size > 0) {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            outBuf.order(ByteOrder.LITTLE_ENDIAN);
                            out = convertTo16kMono(outBuf, info.size);
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEof = true;
                    if (out != null && out.length > 0) return out;
                }
            }
        } catch (Net.Deferred paused) {
            throw paused;
        } catch (RuntimeException codecErr) {
            throw new LocalAsr.UnreadableAudio("Audio decoding failed: " + codecErr.getMessage(), codecErr);
        }
        return null;
    }

    private float[] convertTo16kMono(ByteBuffer buf, int byteCount) {
        int bytesPerSample = bytesPerPcmSample(pcmEncoding);
        int frameBytes = bytesPerSample * channels;
        if (frameBytes <= 0 || byteCount < frameBytes) return new float[0];
        int frames = byteCount / frameBytes;
        float[] mono = new float[frames];
        for (int i = 0; i < frames; i++) {
            float sum = 0f;
            for (int ch = 0; ch < channels; ch++) sum += readSample(buf, pcmEncoding);
            mono[i] = sum / channels;
        }
        if (sampleRate == TARGET_RATE) return mono;
        return resampleTo16k(mono);
    }

    /** Lightweight anti-aliased linear resampler from sampleRate -> 16000 Hz.
     *  Applies a box-average low-pass window when downsampling >= 2x (e.g. 44.1 / 48 kHz -> 16 kHz)
     *  so high-frequency energy does not alias into Zipformer's 80-bin mel filterbank. */
    private float[] resampleTo16k(float[] in) {
        if (in.length == 0 || sampleRate <= 0) return new float[0];
        double ratio = (double) sampleRate / TARGET_RATE;
        int maxOut = (int) Math.ceil(in.length / ratio) + 2;
        float[] out = new float[maxOut];
        int count = 0;
        int avgRadius = ratio >= 2.0 ? Math.max(1, (int) Math.floor(ratio / 2.0)) : 0;
        while (srcPos < in.length) {
            int idx = (int) Math.floor(srcPos);
            float sample;
            if (avgRadius > 0) {
                int lo = Math.max(0, idx - avgRadius);
                int hi = Math.min(in.length - 1, idx + avgRadius);
                float acc = 0f;
                for (int k = lo; k <= hi; k++) acc += in[k];
                sample = acc / (hi - lo + 1);
            } else {
                float frac = (float) (srcPos - idx);
                float s0 = in[idx];
                float s1 = (idx + 1 < in.length) ? in[idx + 1] : in[in.length - 1];
                sample = s0 + (s1 - s0) * frac;
            }
            if (count < out.length) out[count++] = sample;
            srcPos += ratio;
        }
        srcPos -= in.length;
        if (srcPos < 0.0) srcPos = 0.0;
        if (count == out.length) return out;
        float[] trimmed = new float[count];
        System.arraycopy(out, 0, trimmed, 0, count);
        return trimmed;
    }

    private static int bytesPerPcmSample(int enc) {
        switch (enc) {
            case AudioFormat.ENCODING_PCM_8BIT: return 1;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED: return 3;
            case AudioFormat.ENCODING_PCM_32BIT:
            case AudioFormat.ENCODING_PCM_FLOAT: return 4;
            default: return 2; // ENCODING_PCM_16BIT
        }
    }

    private static float readSample(ByteBuffer buf, int enc) {
        switch (enc) {
            case AudioFormat.ENCODING_PCM_8BIT:
                return ((buf.get() & 0xFF) - 128) / 128f;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED: {
                int b0 = buf.get() & 0xFF;
                int b1 = buf.get() & 0xFF;
                int b2 = buf.get();
                int v = (b2 << 16) | (b1 << 8) | b0;
                return v / 8388608f;
            }
            case AudioFormat.ENCODING_PCM_32BIT:
                return buf.getInt() / 2147483648f;
            case AudioFormat.ENCODING_PCM_FLOAT: {
                float f = buf.getFloat();
                return Float.isFinite(f) ? Math.max(-1f, Math.min(1f, f)) : 0f;
            }
            default:
                return buf.getShort() / 32768f;
        }
    }

    @Override public void close() {
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            try { codec.release(); } catch (RuntimeException ignored) { }
        }
        try { extractor.release(); } catch (RuntimeException ignored) { }
        if (dataSource != null) {
            try { dataSource.close(); } catch (IOException ignored) { }
        }
    }

    private static final class ByteArrayDataSource extends MediaDataSource {
        private final byte[] data;
        ByteArrayDataSource(byte[] data) { this.data = data; }
        @Override public int readAt(long position, byte[] buffer, int offset, int size) {
            if (size == 0) return 0;
            if (position < 0 || position >= data.length) return -1;
            int count = Math.min(size, data.length - (int) position);
            System.arraycopy(data, (int) position, buffer, offset, count);
            return count;
        }
        @Override public long getSize() { return data.length; }
        @Override public void close() { }
    }
}
