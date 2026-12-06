package tr.com.kumtas.yakut.voice;

import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decodes in-memory MP3 bytes (from Emel TTS) into clean, undistorted mono 16 kHz 16-bit PCM
 * using Android's MediaExtractor + MediaCodec.
 *
 * Outputting 16 kHz wideband PCM matches WebRTC AEC3's 10ms (160-sample) single-band frame rate
 * exactly with zero aliasing when upsampled 3x to 48 kHz FastMixer AudioTrack, while keeping
 * peak levels safely below speaker-amp clipping so AEC3 stays linear (20-30 dB ERLE).
 */
public final class Mp3Decoder {
    private static final String TAG = "YakutMp3Decoder";
    public static final int TARGET_SAMPLE_RATE = 16000;

    public static final class DecodedAudio {
        public final short[] pcm;
        public final int sampleRate;

        public DecodedAudio(short[] pcm, int sampleRate) {
            this.pcm = pcm;
            this.sampleRate = sampleRate;
        }
    }

    private Mp3Decoder() {}

    public static DecodedAudio decode(byte[] mp3Bytes) {
        if (mp3Bytes == null || mp3Bytes.length < 32) return null;
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(new ByteArrayMediaDataSource(mp3Bytes));
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) return null;

            extractor.selectTrack(trackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            ByteArrayOutputStream pcmBytes = new ByteArrayOutputStream(mp3Bytes.length * 8);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean sawInputEos = false;
            boolean sawOutputEos = false;
            int idleLoops = 0;

            while (!sawOutputEos && idleLoops < 400) {
                if (!sawInputEos) {
                    int inIndex = codec.dequeueInputBuffer(10_000);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                sawInputEos = true;
                            } else {
                                long pts = extractor.getSampleTime();
                                codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outIndex >= 0) {
                    idleLoops = 0;
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    if (outBuf != null && info.size > 0) {
                        byte[] chunk = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        outBuf.get(chunk);
                        pcmBytes.write(chunk);
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    idleLoops++;
                }
            }

            byte[] raw = pcmBytes.toByteArray();
            if (raw.length < 4) return null;

            short[] mono = toMonoAndNormalize(raw, Math.max(1, channelCount), sampleRate);
            if (mono.length == 0) return null;

            if (sampleRate != TARGET_SAMPLE_RATE && sampleRate > 0) {
                mono = resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE);
                sampleRate = TARGET_SAMPLE_RATE;
            }
            applyBoundaryFades(mono, sampleRate);
            return new DecodedAudio(mono, sampleRate);
        } catch (Exception e) {
            Log.e(TAG, "MP3 decode failed", e);
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }

    /**
     * Converts raw little-endian 16-bit PCM (mono or interleaved stereo) into
     * gently silence-trimmed, consistently normalized mono PCM.
     */
    public static short[] toMonoAndNormalize(byte[] raw, int channels, int sampleRate) {
        int totalFrames = raw.length / (2 * channels);
        if (totalFrames <= 0) return new short[0];

        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        short[] mono = new short[totalFrames];
        int peak = 0;
        for (int i = 0; i < totalFrames; i++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                sum += bb.getShort();
            }
            short sample = (short) (sum / channels);
            mono[i] = sample;
            int abs = Math.abs((int) sample);
            if (abs > peak) peak = abs;
        }

        // Gently trim only dead silence while keeping 45ms padding so soft consonants are never clipped.
        int threshold = Math.max(80, peak / 80);
        int start = 0;
        while (start < totalFrames && Math.abs((int) mono[start]) < threshold) start++;
        int end = totalFrames - 1;
        while (end > start && Math.abs((int) mono[end]) < threshold) end--;
        if (start >= end) return new short[0];

        int pad = Math.max(1, (sampleRate * 45) / 1000); // 45ms
        start = Math.max(0, start - pad);
        end = Math.min(totalFrames - 1, end + pad);

        int outLen = end - start + 1;
        short[] trimmed = new short[outLen];
        double sumSq = 0;
        for (int i = 0; i < outLen; i++) {
            double s = mono[start + i];
            sumSq += s * s;
        }
        float rms = (float) Math.sqrt(sumSq / Math.max(1, outLen));
        // Loud, rich speech output on USAGE_MEDIA while staying safely below phone speaker amp
        // saturation so acoustic echo remains linear for WebRTC AEC3 (20-30 dB ERLE).
        float rmsGain = rms > 200f ? (5600f / rms) : 1.0f;
        float peakGain = peak > 0 ? (25500f / peak) : 1.0f;
        float gain = Math.min(2.2f, Math.min(rmsGain, peakGain * 1.15f));
        for (int i = 0; i < outLen; i++) {
            float v = mono[start + i] * gain;
            float abs = Math.abs(v);
            if (abs > 23500f) {
                float excess = (abs - 23500f) / 4000f;
                float limited = 23500f + (float) (3800.0 * Math.tanh(excess));
                v = v >= 0f ? limited : -limited;
            }
            if (v > 30000f) v = 30000f;
            else if (v < -30000f) v = -30000f;
            trimmed[i] = (short) v;
        }
        return trimmed;
    }

    /**
     * Linearly resamples mono PCM from {@code srcRate} to {@code dstRate} (e.g. 24 kHz -> 48 kHz).
     */
    public static short[] resampleLinear(short[] src, int srcRate, int dstRate) {
        if (src == null || src.length == 0 || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) {
            return src;
        }
        if (dstRate == srcRate * 2) {
            // Fast exact 2x upsample (24 kHz -> 48 kHz)
            int n = src.length;
            short[] dst = new short[n * 2];
            for (int i = 0; i < n - 1; i++) {
                short a = src[i];
                short b = src[i + 1];
                dst[i * 2] = a;
                dst[i * 2 + 1] = (short) ((a + b) >> 1);
            }
            dst[(n - 1) * 2] = src[n - 1];
            dst[(n - 1) * 2 + 1] = src[n - 1];
            return dst;
        }
        int outLen = (int) Math.max(1L, ((long) src.length * dstRate) / srcRate);
        short[] dst = new short[outLen];
        double ratio = (double) srcRate / (double) dstRate;
        int last = src.length - 1;
        for (int i = 0; i < outLen; i++) {
            double pos = i * ratio;
            int idx = (int) pos;
            if (idx >= last) {
                dst[i] = src[last];
            } else {
                double frac = pos - idx;
                dst[i] = (short) Math.round(src[idx] * (1.0 - frac) + src[idx + 1] * frac);
            }
        }
        return dst;
    }

    /**
     * Applies a subtle 4ms fade-in and fade-out to prevent edge clicks/pops.
     */
    private static void applyBoundaryFades(short[] pcm, int sampleRate) {
        if (pcm == null || pcm.length < 16) return;
        int fade = Math.min(pcm.length / 4, Math.max(16, (sampleRate * 4) / 1000));
        for (int i = 0; i < fade; i++) {
            float w = (float) i / (float) fade;
            pcm[i] = (short) Math.round(pcm[i] * w);
            int tailIdx = pcm.length - 1 - i;
            pcm[tailIdx] = (short) Math.round(pcm[tailIdx] * w);
        }
    }

    private static final class ByteArrayMediaDataSource extends MediaDataSource {
        private final byte[] data;

        ByteArrayMediaDataSource(byte[] data) {
            this.data = data;
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (position < 0 || position >= data.length) return -1;
            int available = (int) Math.min(size, data.length - position);
            System.arraycopy(data, (int) position, buffer, offset, available);
            return available;
        }

        @Override
        public long getSize() {
            return data.length;
        }

        @Override
        public void close() {}
    }
}
