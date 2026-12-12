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
 * Low-latency HTTP/Keep-Alive client for the Kumtaş Yakut Cloudflare Worker endpoints:
 * - /chat     : Conversational Turkish LLM + live web/weather research (research=true)
 * - /live     : Emel Turkish TTS (audio/mpeg)
 * - /stop-stt : OpenAI whisper-large-v3-turbo Turkish STT (Cloudflare AI + Groq)
 */
public final class YakutApiClient {
    public static final String SITE_ORIGIN = "https://xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String WORKER_BASE = "https://kumtas-yakut-chat.simgereklam.workers.dev";
    private static final String USER_AGENT = "KumtasYakutAndroid/6.6";

    // Worker /stop-stt enforces wav.length <= 125000 bytes (base64 <= 170000 chars).
    // Keep full crisp 16 kHz up to 3.60s (~115 KB WAV) so 99% of Turkish sentences NEVER downsample!
    private static final int MAX_16K_SAMPLES = 57_600; // 3.60s @ 16 kHz
    private static final int MAX_8K_SAMPLES = 52_000;  // 6.5s @ 8 kHz

    private YakutApiClient() {}
    private static volatile android.content.Context memoryContext;
    public static void initMemory(android.content.Context c) { memoryContext = c.getApplicationContext(); }
    private static final java.util.concurrent.ConcurrentHashMap<String,String> savedAudio = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Pre-warms DNS + TCP + TLS 1.3 connection pool to the Cloudflare Worker at app startup.
     */
    public static void warmUp() {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(WORKER_BASE + "/health").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            int code = conn.getResponseCode();
            InputStream s = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            drainQuietly(s);
        } catch (Exception ignored) {}
    }

    public static String chat(String question, String reference, boolean research, JSONArray history) throws Exception {
        return chat(question, reference, research, history, null);
    }

    public static String chat(
            String question,
            String reference,
            boolean research,
            JSONArray history,
            JSONObject weather
    ) throws Exception {
        android.content.Context c = memoryContext;
        if (!research && c != null) {
            JSONObject record = PrivateMemory.lookupRecord(c, question);
            if (record != null) {
                String answer = record.optString("answer", "").trim();
                String key = record.optString("mp3_key", "");
                if (!answer.isEmpty()) {
                    if (!key.isEmpty()) { if (savedAudio.size() > 64) savedAudio.clear(); savedAudio.put(answer, key); }
                    return answer;
                }
            }
        }
        JSONObject body = new JSONObject()
                .put("question", question)
                .put("reference", reference)
                .put("research", research)
                .put("history", history == null ? new JSONArray() : history);
        if (weather != null) {
            body.put("weather", weather);
        }

        byte[] response = postJson(WORKER_BASE + "/chat", body.toString(), 4500, research ? 22000 : 12000);
        JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
        String answer = json.optString("answer", "").trim();
        if (answer.isEmpty()) {
            throw new IOException("Boş sohbet yanıtı");
        }
        return answer.replace("**", "").replace("*", "").replaceAll("(?m)^>\\s*", "").trim();
    }

    public static byte[] synthesizeEmel(String text) throws Exception {
        String key = savedAudio.get(text);
        if (key != null && memoryContext != null) {
            try { byte[] audio = PrivateMemory.download(memoryContext, key); if (audio.length > 0) return audio; } catch (Exception ignored) {}
        }
        JSONObject body = new JSONObject().put("readAloud", text);
        HttpURLConnection conn = openPost(WORKER_BASE + "/live", 4500, 15000);
        writeUtf8(conn, body.toString());
        int code = conn.getResponseCode();
        if (code != 200) {
            drainQuietly(conn.getErrorStream());
            throw new IOException("Emel TTS HTTP " + code);
        }
        String contentType = conn.getContentType();
        if (contentType == null || !contentType.toLowerCase().contains("audio")) {
            drainQuietly(conn.getInputStream());
            throw new IOException("Beklenmeyen ses biçimi: " + contentType);
        }
        return readAll(conn.getInputStream(), 2 * 1024 * 1024);
    }

    /**
     * Gently trims only dead silence (keeping 180ms padding so initial Turkish consonants are never clipped),
     * peak-normalizes cleanly (up to 35x for soft post-AEC3 "sus"/"dur"), keeps full 16 kHz up to 3.60s,
     * and transcribes via /stop-stt.
     */
    public static String transcribeWhisper(float[] samples16k) throws Exception {
        if (samples16k == null || samples16k.length < 1280) return "";

        float peak = 0f;
        for (float s : samples16k) {
            float a = Math.abs(s);
            if (a > peak) peak = a;
        }
        if (peak < 0.004f) return "";

        // Gentle silence trim with 180ms (2880 samples) safety margin so soft Turkish consonants survive intact
        float trimThresh = Math.max(0.0020f, peak * 0.03f);
        int start = 0;
        while (start < samples16k.length && Math.abs(samples16k[start]) < trimThresh) start++;
        int end = samples16k.length - 1;
        while (end > start && Math.abs(samples16k[end]) < trimThresh) end--;
        start = Math.max(0, start - 2880);
        end = Math.min(samples16k.length - 1, end + 2880);
        int trimmedLen = end - start + 1;
        if (trimmedLen < 1280) return "";

        float normGain = (peak < 0.85f) ? Math.min(24.0f, 0.85f / peak) : 1.0f;

        final short[] pcm;
        final int sampleRate;
        if (trimmedLen <= MAX_16K_SAMPLES) {
            sampleRate = 16000;
            pcm = new short[trimmedLen];
            for (int i = 0; i < trimmedLen; i++) {
                pcm[i] = floatToPcm16(samples16k[start + i] * normGain);
            }
        } else {
            sampleRate = 8000;
            int outLen = Math.min(MAX_8K_SAMPLES, trimmedLen / 2);
            pcm = new short[outLen];
            for (int i = 0; i < outLen; i++) {
                int idx = start + i * 2;
                float avg = 0.5f * (samples16k[idx] + samples16k[idx + 1]);
                pcm[i] = floatToPcm16(avg * normGain);
            }
        }
        byte[] wav = encodeWavMono(pcm, sampleRate);
        String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
        JSONObject body = new JSONObject().put("audio", b64);
        byte[] response = postJson(WORKER_BASE + "/stop-stt", body.toString(), 3000, 6500);
        JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
        String transcript = json.optString("text", "").trim();
        String normalized = java.text.Normalizer.normalize(transcript.toLowerCase(new java.util.Locale("tr", "TR")), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replace('ı', 'i').replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
        if (normalized.matches("(?:kanalima |kanalimiza |kanala )?abone (?:olmak icin|olun|olmayi unutmayin|olmayi unutma)")) return "";
        return transcript;
    }

    private static short floatToPcm16(float sample) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, sample));
        return (short) Math.round(clamped * 32767f);
    }

    private static byte[] postJson(String urlStr, String jsonBody, int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = openPost(urlStr, connectMs, readMs);
        writeUtf8(conn, jsonBody);
        int code = conn.getResponseCode();
        InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (code >= 400 || stream == null) {
            drainQuietly(stream);
            throw new IOException("API HTTP " + code);
        }
        return readAll(stream, 1024 * 1024);
    }

    private static HttpURLConnection openPost(String urlStr, int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Origin", SITE_ORIGIN);
        conn.setRequestProperty("Referer", SITE_ORIGIN + "/");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        return conn;
    }

    private static void writeUtf8(HttpURLConnection conn, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
    }

    private static void drainQuietly(InputStream in) {
        if (in == null) return;
        try (InputStream s = in) {
            byte[] buf = new byte[512];
            while (s.read(buf) != -1) { /* drain so warm socket returns to pool */ }
        } catch (Exception ignored) {}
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
