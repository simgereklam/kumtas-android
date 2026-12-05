package tr.com.kumtas.yakut.net;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * HTTP client for the Kumtaş Yakut Cloudflare Worker endpoints:
 * - /chat     : Conversational Turkish LLM (+ optional web research)
 * - /live     : Emel Turkish TTS (audio/mpeg)
 * - /stop-stt : OpenAI whisper-large-v3-turbo Turkish STT (Cloudflare AI + Groq)
 */
public final class YakutApiClient {
    public static final String SITE_ORIGIN = "https://xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String WORKER_BASE = "https://kumtas-yakut-chat.simgereklam.workers.dev";
    private static final String USER_AGENT = "KumtasYakutAndroid/2.1";

    // Worker /stop-stt enforces wav.length <= 125000 bytes (base64 <= 170000 chars).
    // Clips <= 2.0s go at full 16kHz; longer clips downsample to 8kHz for 2x faster upload.
    private static final int MAX_16K_SAMPLES = 32_000; // 2.0s at 16kHz -> ~64KB WAV
    private static final int MAX_8K_SAMPLES = 58_000;  // 7.25s at 8kHz -> ~116KB WAV

    private YakutApiClient() {}

    public static String chat(String question, String reference, boolean research, JSONArray history) throws Exception {
        JSONObject body = new JSONObject()
                .put("question", question)
                .put("reference", reference)
                .put("research", research)
                .put("history", history == null ? new JSONArray() : history);

        byte[] response = postJson(WORKER_BASE + "/chat", body.toString(), 6000, research ? 28000 : 18000);
        JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
        String answer = json.optString("answer", "").trim();
        if (answer.isEmpty()) {
            throw new IOException("Boş sohbet yanıtı");
        }
        return answer.replace("**", "").replace("*", "").trim();
    }

    public static byte[] synthesizeEmel(String text) throws Exception {
        JSONObject body = new JSONObject().put("readAloud", text);
        HttpURLConnection conn = openPost(WORKER_BASE + "/live", 6000, 22000);
        try {
            writeUtf8(conn, body.toString());
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("Emel TTS HTTP " + code);
            }
            String contentType = conn.getContentType();
            if (contentType == null || !contentType.toLowerCase().contains("audio")) {
                throw new IOException("Beklenmeyen ses biçimi: " + contentType);
            }
            return readAll(conn.getInputStream(), 2 * 1024 * 1024);
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Transcribes 16kHz mono float audio via /stop-stt (whisper-large-v3-turbo).
     * Accepts short 80ms+ commands like "sus" and downsamples >2.0s clips to 8kHz for fast upload.
     */
    public static String transcribeWhisper(float[] samples16k) throws Exception {
        if (samples16k == null || samples16k.length < 1280) return "";
        float peak = 0f;
        for (float s : samples16k) {
            float a = Math.abs(s);
            if (a > peak) peak = a;
        }
        float normGain = (peak > 0.008f && peak < 0.85f) ? Math.min(8.0f, 0.85f / peak) : 1.0f;

        final short[] pcm;
        final int sampleRate;
        if (samples16k.length <= MAX_16K_SAMPLES) {
            sampleRate = 16000;
            pcm = new short[samples16k.length];
            for (int i = 0; i < samples16k.length; i++) {
                pcm[i] = floatToPcm16(samples16k[i] * normGain);
            }
        } else {
            sampleRate = 8000;
            int outLen = Math.min(MAX_8K_SAMPLES, samples16k.length / 2);
            pcm = new short[outLen];
            for (int i = 0; i < outLen; i++) {
                float avg = 0.5f * (samples16k[i * 2] + samples16k[i * 2 + 1]);
                pcm[i] = floatToPcm16(avg * normGain);
            }
        }
        byte[] wav = encodeWavMono(pcm, sampleRate);
        String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
        JSONObject body = new JSONObject().put("audio", b64);
        byte[] response = postJson(WORKER_BASE + "/stop-stt", body.toString(), 3500, 7000);
        JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
        return json.optString("text", "").trim();
    }

    private static short floatToPcm16(float sample) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, sample));
        return (short) Math.round(clamped * 32767f);
    }

    private static byte[] postJson(String urlStr, String jsonBody, int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = openPost(urlStr, connectMs, readMs);
        try {
            writeUtf8(conn, jsonBody);
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (code >= 400 || stream == null) {
                throw new IOException("API HTTP " + code);
            }
            return readAll(stream, 1024 * 1024);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openPost(String urlStr, int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Origin", SITE_ORIGIN);
        conn.setRequestProperty("Referer", SITE_ORIGIN + "/");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        return conn;
    }

    private static void writeUtf8(HttpURLConnection conn, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream stream = in) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) {
                if (out.size() + n > maxBytes) throw new IOException("Yanıt boyutu sınırı aşıldı");
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static byte[] encodeWavMono(short[] pcm, int sampleRate) {
        int dataBytes = pcm.length * 2;
        int byteRate = sampleRate * 2;
        ByteBuffer wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(36 + dataBytes);
        wav.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(16);
        wav.putShort((short) 1);
        wav.putShort((short) 1);
        wav.putInt(sampleRate);
        wav.putInt(byteRate);
        wav.putShort((short) 2);
        wav.putShort((short) 16);
        wav.put("data".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(dataBytes);
        for (short s : pcm) {
            wav.putShort(s);
        }
        return wav.array();
    }
}
