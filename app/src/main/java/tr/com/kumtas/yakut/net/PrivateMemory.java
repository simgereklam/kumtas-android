package tr.com.kumtas.yakut.net;

import android.content.Context;
import org.json.JSONObject;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.*;
import java.nio.charset.StandardCharsets;

public final class PrivateMemory {
    private static final String BASE = "https://yakut-private-learning.simgereklam.workers.dev";
    private PrivateMemory() {}
    public static String token(Context c) {
        return c.getSharedPreferences("yakut_private", Context.MODE_PRIVATE).getString("token", "");
    }
    public static void setToken(Context c, String token) {
        c.getSharedPreferences("yakut_private", Context.MODE_PRIVATE).edit().putString("token", token.trim()).apply();
    }
    private static JSONObject request(Context c, String path, JSONObject body) throws Exception {
        String key = token(c);
        if (key.isEmpty()) throw new IOException("Hafıza anahtarı gerekli");
        HttpURLConnection conn = (HttpURLConnection) new URL(BASE + path).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(1800);
            conn.setReadTimeout(2500);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            if (conn.getResponseCode() != 200) throw new IOException("Hafıza HTTP " + conn.getResponseCode());
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096]; int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > 262144) throw new IOException("Yanıt çok büyük");
                    out.write(buf, 0, n);
                }
                return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally { conn.disconnect(); }
    }
    public static String lookup(Context c, String question) {
        if (token(c).isEmpty()) return "";
        try {
            JSONObject result = request(c, "/lookup", new JSONObject().put("question", question));
            JSONObject record = result.optJSONObject("record");
            return result.optBoolean("found") && record != null ? record.optString("answer", "").trim() : "";
        } catch (Exception ignored) { return ""; }
    }
    public static boolean learn(Context c, String question, String answer) throws Exception {
        return request(c, "/learn", new JSONObject().put("question", question).put("answer", answer).put("permanent", true)).optBoolean("saved");
    }
}
