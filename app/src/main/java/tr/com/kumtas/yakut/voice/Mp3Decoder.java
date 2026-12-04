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
 * Decodes in-memory MP3 bytes (from Emel TTS) into mono 16-bit PCM using Android's
 * built-in MediaExtractor + MediaCodec, then trims dead silence and normalizes loudness.
 */
public final class Mp3Decoder {
    private static final String TAG = "YakutMp3Decoder";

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
     * silence-trimmed, consistently normalized mono PCM.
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

        // Trim leading and trailing dead silence while keeping 25ms padding.
        int threshold = Math.max(120, peak / 50);
        int start = 0;
        while (start < totalFrames && Math.abs((int) mono[start]) < threshold) start++;
        int end = totalFrames - 1;
        while (end > start && Math.abs((int) mono[end]) < threshold) end--;
        if (start >= end) return new short[0];

        int pad = Math.max(1, sampleRate / 40); // 25ms
        start = Math.max(0, start - pad);
        end = Math.min(totalFrames - 1, end + pad);

        int outLen = end - start + 1;
        short[] trimmed = new short[outLen];
        float gain = peak > 0 ? Math.min(1.8f, 22500f / peak) : 1.0f;
        for (int i = 0; i < outLen; i++) {
            float v = mono[start + i] * gain;
            if (v > 32767f) v = 32767f;
            else if (v < -32768f) v = -32768f;
            trimmed[i] = (short) v;
        }
        return trimmed;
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
