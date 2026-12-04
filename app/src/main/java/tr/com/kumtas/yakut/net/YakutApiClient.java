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
 * - /stop-stt : Whisper Turkish speech-to-text fallback for missed utterances
 */
public final class YakutApiClient {
    public static final String SITE_ORIGIN = "https://xn--kentseldnm-lcb7ea99k.com.tr";
    private static final String WORKER_BASE = "https://kumtas-yakut-chat.simgereklam.workers.dev";
    private static final String USER_AGENT = "KumtasYakutAndroid/2.0";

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

    public static String transcribeWhisper(short[] pcm16k) throws Exception {
        if (pcm16k == null || pcm16k.length < 1600) return "";
        byte[] wav = encodeWav16kMono(pcm16k);
        String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
        JSONObject body = new JSONObject().put("audio", b64);
        byte[] response = postJson(WORKER_BASE + "/stop-stt", body.toString(), 4000, 9000);
        JSONObject json = new JSONObject(new String(response, StandardCharsets.UTF_8));
        return json.optString("text", "").trim();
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

    private static byte[] encodeWav16kMono(short[] pcm) {
        int dataBytes = pcm.length * 2;
        ByteBuffer wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(36 + dataBytes);
        wav.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        wav.putInt(16);
        wav.putShort((short) 1);
        wav.putShort((short) 1);
        wav.putInt(16000);
        wav.putInt(32000);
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
