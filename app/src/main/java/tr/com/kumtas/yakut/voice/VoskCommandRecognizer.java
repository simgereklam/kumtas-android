package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ready-made offline Turkish streaming command recognizer powered by Vosk Android
 * (com.alphacephei:vosk-android + official vosk-model-small-tr-0.3 Kaldi TDNN-F model).
 *
 * Runs completely off the 10ms audio loop on a dedicated background thread:
 * - Unpacks bundled assets/vosk-model-tr/ once to app filesDir.
 * - Uses dynamic command grammar when supported by the model graph (Gr.fst), with automatic
 *   fallback to full Turkish vocabulary decoding.
 * - Detects "dur" / "sus" / "bekle" / "konuşma" in real time (~120-200ms) over WebRTC AEC3
 *   during playback, and "devam et" / "konuş" while paused — with zero internet latency,
 *   zero rate limits, and zero Whisper hallucinations.
 */
public final class VoskCommandRecognizer implements AutoCloseable {
    private static final String TAG = "YakutVoskTR";
    private static final String ASSET_MODEL_DIR = "vosk-model-tr";
    private static final int CHUNK_SAMPLES = 320; // 20ms @ 16 kHz for snappy single-syllable "dur"/"sus"

    public interface CommandCallback {
        void onCommandDetected(String command, String rawVoskText);
    }

    private static final class AudioPacket {
        final short[] pcm;
        final boolean playing;
        final boolean paused;
        final boolean resetOnly;
        final String ownSpokenText;

        AudioPacket(short[] pcm, boolean playing, boolean paused, String ownSpokenText, boolean resetOnly) {
            this.pcm = pcm;
            this.playing = playing;
            this.paused = paused;
            this.resetOnly = resetOnly;
            this.ownSpokenText = ownSpokenText == null ? "" : ownSpokenText;
        }

        static AudioPacket softResetMarker(boolean playing) {
            return new AudioPacket(null, playing, !playing, "", true);
        }
    }

    private final Context appContext;
    private final CommandCallback callback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-VoskTR"));
    private final ArrayBlockingQueue<AudioPacket> queue = new ArrayBlockingQueue<>(48);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean pendingHardReset = new AtomicBoolean(false);

    private final short[] accum = new short[CHUNK_SAMPLES];
    private int accumLen = 0;

    private volatile Model model;
    private volatile Recognizer playbackRecognizer;
    private volatile Recognizer pausedRecognizer;
    private volatile boolean ready = false;
    private volatile boolean grammarActive = false;
    private volatile String status = "yükleniyor";
    private volatile String lastHeard = "";

    public VoskCommandRecognizer(Context context, CommandCallback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        executor.execute(this::initAndRunLoop);
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public String getStatus() {
        return status;
    }

    public String getLastHeard() {
        return lastHeard;
    }

    /**
     * Hard reset on play/pause state transitions: clears queued stale audio and resets decoders.
     */
    public void requestReset() {
        accumLen = 0;
        queue.clear();
        pendingHardReset.set(true);
    }

    /**
     * In-band soft reset after a silence flush: flushes any remaining samples and queues a reset
     * marker AFTER all pending packets so trailing "dur"/"sus" packets are NEVER dropped!
     */
    public void requestSoftReset(boolean playing) {
        if (!ready || closed.get()) return;
        if (accumLen > 0) {
            short[] tail = new short[CHUNK_SAMPLES];
            System.arraycopy(accum, 0, tail, 0, accumLen);
            accumLen = 0;
            queue.offer(new AudioPacket(tail, playing, !playing, "", false));
        }
        queue.offer(AudioPacket.softResetMarker(playing));
    }

    /**
     * Non-blocking feed from the 10ms audio loop.
     *
     * @param activeSig float samples in [-1, 1] @ 16 kHz (post-AEC3 during playback, raw during pause)
     * @param len       number of samples
     * @param gain      gentle linear boost
     */
    public void feedSamples(
            float[] activeSig,
            int len,
            float gain,
            boolean playing,
            boolean paused,
            String ownSpokenText
    ) {
        if (!ready || closed.get() || activeSig == null || len <= 0) return;
        for (int i = 0; i < len; i++) {
            float v = activeSig[i] * gain;
            if (v > 1.0f) v = 1.0f;
            else if (v < -1.0f) v = -1.0f;
            accum[accumLen++] = (short) Math.round(v * 32767f);
            if (accumLen >= CHUNK_SAMPLES) {
                AudioPacket pkt = new AudioPacket(
                        Arrays.copyOf(accum, CHUNK_SAMPLES),
                        playing,
                        paused,
                        ownSpokenText,
                        false
                );
                accumLen = 0;
                if (!queue.offer(pkt)) {
                    queue.poll();
                    queue.offer(pkt);
                }
            }
        }
    }

    private static final String[] PLAYBACK_COMMAND_WORDS = {
            "dur", "durun", "durdur", "durdu", "sus", "susun", "sussun", "konuşma"
    };

    private static final String[] PAUSED_COMMAND_WORDS = {
            "konuş", "konuşun", "konuşabilirsin", "devam", "devam et", "devam edin", "anlat"
    };

    // High-frequency Turkish & Kumtaş distractor words inside the grammar so non-command speech
    // like "proje", "projelerimiz", "kurumsal", "hava durumu" maps to itself instead of "dur"!
    private static final String[] DISTRACTOR_WORDS = {
            "proje", "projeler", "projelerimiz", "kurumsal", "kumtaş", "inşaat", "kentsel", "dönüşüm",
            "hizmet", "hizmetler", "hizmetlerimiz", "bölge", "bölgeler", "malzeme", "malzemeler",
            "iletişim", "adres", "telefon", "ana", "sayfa", "sayfası", "sayfasını", "sohbet",
            "aç", "göster", "git", "kira", "yardımı", "destek", "bina", "daire", "konut",
            "süreç", "süre", "durum", "durumu", "hava", "istanbul", "bahçelievler", "yakut",
            "merhaba", "selam", "nasılsın", "teşekkür", "teşekkürler", "tamam", "peki", "evet",
            "hayır", "lütfen", "bilgi", "ver", "nedir", "nasıl", "ne", "kadar", "masal", "hikaye",
            "haber", "dolar", "euro", "altın", "bir", "bu", "şu", "için", "ve", "ama", "fakat",
            "çok", "iyi", "güzel", "var", "yok", "ben", "sen", "biz", "siz", "değil", "şey",
            "zaman", "bugün", "yarın", "şimdi", "burada", "bak", "gel"
    };

    private static final double MIN_STOP_CONF = 0.72;
    private static final double MIN_RESUME_CONF = 0.65;

    private static final java.util.Set<String> PLAYBACK_STOP_WORDS = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<>(Arrays.asList(
                    "dur", "durun", "durdur", "durdu", "dursana",
                    "sus", "susun", "sussun", "sussana",
                    "konusma"
            ))
    );

    private static final java.util.Set<String> PAUSED_RESUME_WORDS = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<>(Arrays.asList(
                    "konus", "konusun", "konussana", "konusabilirsin",
                    "devam", "devamet",
                    "anlat"
            ))
    );

    /**
     * Strictly matches ONLY the explicit stop commands ("sus", "dur", "konuşma")
     * when not part of Emel's currently spoken sentence.
     * Non-command words like "proje", "projelerimiz", "kurumsal", "durum" NEVER match.
     */
    static String matchPlaybackStopWord(String cleanedVoskText, String ownSpokenText) {
        if (cleanedVoskText == null || cleanedVoskText.trim().isEmpty()) return "";
        String norm = CommandParser.normalize(cleanedVoskText);
        if (norm.isEmpty()) return "";
        String ownNorm = CommandParser.normalize(ownSpokenText);
        java.util.Set<String> ownWords = ownNorm.isEmpty()
                ? java.util.Collections.emptySet()
                : new java.util.HashSet<>(Arrays.asList(ownNorm.split(" ")));
        String[] tokens = norm.split(" ");
        for (int i = tokens.length - 1; i >= 0; i--) {
            String tok = tokens[i];
            if (PLAYBACK_STOP_WORDS.contains(tok) && !ownWords.contains(tok)) {
                return tok;
            }
        }
        return "";
    }

    /**
     * Returns true if the entire normalized utterance is purely a stop command (safe for fast partial fire).
     */
    static boolean isPureStopCommand(String cleanedVoskText) {
        if (cleanedVoskText == null || cleanedVoskText.trim().isEmpty()) return false;
        String norm = CommandParser.normalize(cleanedVoskText);
        if (norm.isEmpty()) return false;
        String[] tokens = norm.split(" ");
        if (tokens.length == 0 || tokens.length > 2) return false;
        for (String t : tokens) {
            if (!PLAYBACK_STOP_WORDS.contains(t)) return false;
        }
        return true;
    }

    /**
     * Strictly matches ONLY the explicit paused resume/speak commands ("konuş", "devam et", "anlat").
     */
    static String matchPausedResumeWord(String cleanedVoskText) {
        if (cleanedVoskText == null || cleanedVoskText.trim().isEmpty()) return "";
        String norm = CommandParser.normalize(cleanedVoskText);
        if (norm.isEmpty()) return "";
        if (norm.equals("devam et") || norm.equals("devam edin") || norm.equals("anlat bakalim")) {
            return norm.startsWith("anlat") ? "anlat" : "devam et";
        }
        String[] tokens = norm.split(" ");
        if (tokens.length > 2) return "";
        for (int i = tokens.length - 1; i >= 0; i--) {
            String tok = tokens[i];
            if (PAUSED_RESUME_WORDS.contains(tok)) {
                return tok;
            }
        }
        return "";
    }

    /**
     * Extracts the word-level confidence score from Vosk's setWords(true) final JSON result.
     * Returns 1.0 if word scores are absent (graceful fallback), or the best matching word's conf [0..1].
     */
    static double extractWordConfidence(String finalJsonStr, String normalizedTarget) {
        if (finalJsonStr == null || finalJsonStr.isEmpty() || normalizedTarget == null || normalizedTarget.isEmpty()) {
            return 1.0;
        }
        try {
            JSONObject obj = new JSONObject(finalJsonStr);
            org.json.JSONArray arr = obj.optJSONArray("result");
            if (arr == null || arr.length() == 0) return 1.0;
            String firstTarget = normalizedTarget.split(" ")[0];
            double best = -1.0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String w = CommandParser.normalize(item.optString("word", ""));
                if (w.equals(normalizedTarget) || w.equals(firstTarget)) {
                    double c = item.optDouble("conf", 1.0);
                    if (c > best) best = c;
                }
            }
            return best >= 0.0 ? best : 1.0;
        } catch (Exception ignored) {
            return 1.0;
        }
    }

    private static java.util.Set<String> loadModelVocab(File modelDir) {
        File wordsFile = new File(modelDir, "graph/words.txt");
        if (!wordsFile.isFile()) {
            wordsFile = new File(modelDir, "words.txt");
        }
        if (!wordsFile.isFile()) return null;
        java.util.Set<String> vocab = new java.util.HashSet<>();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new java.io.FileInputStream(wordsFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int sp = line.indexOf(' ');
                String w = (sp > 0 ? line.substring(0, sp) : line).trim();
                if (!w.isEmpty()) vocab.add(w);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not inspect words.txt: " + e.getMessage());
            return null;
        }
        return vocab;
    }

    private static String buildGrammarJson(String[] commands, String[] distractors, java.util.Set<String> vocab) {
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        for (String phrase : commands) {
            if (isPhraseInVocab(phrase, vocab)) unique.add(phrase);
        }
        for (String phrase : distractors) {
            if (isPhraseInVocab(phrase, vocab)) unique.add(phrase);
        }
        StringBuilder sb = new StringBuilder("[");
        int count = 0;
        for (String phrase : unique) {
            if (count > 0) sb.append(", ");
            sb.append('"').append(phrase).append('"');
            count++;
        }
        if (count > 0) sb.append(", ");
        sb.append("\"[unk]\"]");
        return sb.toString();
    }

    private static boolean isPhraseInVocab(String phrase, java.util.Set<String> vocab) {
        if (vocab == null || vocab.isEmpty()) return true;
        for (String w : phrase.split("\\s+")) {
            if (!vocab.contains(w)) return false;
        }
        return true;
    }

    private void initAndRunLoop() {
        try {
            status = "açılıyor";
            File modelDir = unpackModelIfNeeded();
            if (closed.get()) return;

            status = "başlatılıyor";
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS);
            } catch (Throwable ignored) {}

            Model loadedModel = new Model(modelDir.getAbsolutePath());
            this.model = loadedModel;

            boolean hasDynamicGraph = new File(modelDir, "graph/Gr.fst").exists()
                    || new File(modelDir, "Gr.fst").exists();
            Recognizer pbRec;
            Recognizer paRec;
            if (hasDynamicGraph) {
                try {
                    java.util.Set<String> vocab = loadModelVocab(modelDir);
                    String[] pbCmds = PLAYBACK_COMMAND_WORDS;
                    if (vocab != null && !vocab.isEmpty() && !vocab.contains("sus") && vocab.contains("süs")) {
                        pbCmds = Arrays.copyOf(PLAYBACK_COMMAND_WORDS, PLAYBACK_COMMAND_WORDS.length + 1);
                        pbCmds[pbCmds.length - 1] = "süs";
                    }
                    String pbGrammar = buildGrammarJson(pbCmds, DISTRACTOR_WORDS, vocab);
                    String paGrammar = buildGrammarJson(PAUSED_COMMAND_WORDS, DISTRACTOR_WORDS, vocab);
                    pbRec = new Recognizer(loadedModel, 16000.0f, pbGrammar);
                    paRec = new Recognizer(loadedModel, 16000.0f, paGrammar);
                    grammarActive = true;
                } catch (Throwable t) {
                    Log.w(TAG, "Grammar recognizer unavailable, falling back to full Turkish vocab", t);
                    pbRec = new Recognizer(loadedModel, 16000.0f);
                    paRec = new Recognizer(loadedModel, 16000.0f);
                    grammarActive = false;
                }
            } else {
                pbRec = new Recognizer(loadedModel, 16000.0f);
                paRec = new Recognizer(loadedModel, 16000.0f);
                grammarActive = false;
            }
            try {
                pbRec.setWords(true);
                paRec.setWords(true);
            } catch (Throwable ignored) {}

            this.playbackRecognizer = pbRec;
            this.pausedRecognizer = paRec;
            this.ready = true;
            this.status = grammarActive ? "TR-Akıllı" : "TR-Hazır";
            Log.i(TAG, "Vosk Turkish dual recognizers ready (" + status + ") at " + modelDir.getAbsolutePath());
        } catch (Throwable t) {
            this.ready = false;
            this.status = "HATA";
            Log.e(TAG, "Vosk Turkish init failed: " + t.getMessage(), t);
            return;
        }

        int partialStopStreak = 0;
        while (!closed.get()) {
            try {
                AudioPacket pkt = queue.take();
                if (closed.get()) break;
                Recognizer pbRec = this.playbackRecognizer;
                Recognizer paRec = this.pausedRecognizer;
                if (pbRec == null || paRec == null) break;

                if (pendingHardReset.compareAndSet(true, false)) {
                    pbRec.reset();
                    paRec.reset();
                    partialStopStreak = 0;
                }

                if (pkt.resetOnly) {
                    if (pkt.playing) {
                        pbRec.reset();
                        partialStopStreak = 0;
                    } else {
                        paRec.reset();
                    }
                    continue;
                }

                Recognizer rec = pkt.playing ? pbRec : paRec;
                boolean isFinal = rec.acceptWaveForm(pkt.pcm, pkt.pcm.length);
                String jsonStr = isFinal ? rec.getResult() : rec.getPartialResult();
                String heard = extractText(jsonStr, isFinal);
                if (heard.isEmpty() || "[unk]".equals(heard)) {
                    if (isFinal) partialStopStreak = 0;
                    continue;
                }

                String cleaned = heard.replace("[unk]", " ").replaceAll("\\s+", " ").trim();
                if (cleaned.isEmpty()) {
                    if (isFinal) partialStopStreak = 0;
                    continue;
                }
                lastHeard = cleaned;

                if (pkt.playing) {
                    String matchedStop = matchPlaybackStopWord(cleaned, pkt.ownSpokenText);
                    if (!matchedStop.isEmpty()) {
                        if (isFinal) {
                            double conf = extractWordConfidence(jsonStr, matchedStop);
                            if (conf >= MIN_STOP_CONF) {
                                Log.i(TAG, "Vosk PLAYBACK STOP final [" + matchedStop + "] conf=" + conf + " raw='" + cleaned + "'");
                                partialStopStreak = 0;
                                pbRec.reset();
                                queue.clear();
                                callback.onCommandDetected("dur", cleaned);
                            } else {
                                Log.i(TAG, "Vosk rejected low-conf stop [" + matchedStop + "] conf=" + conf);
                                partialStopStreak = 0;
                            }
                        } else if (isPureStopCommand(cleaned)) {
                            partialStopStreak++;
                            if (partialStopStreak >= 2) {
                                Log.i(TAG, "Vosk PLAYBACK STOP partial [" + matchedStop + "] raw='" + cleaned + "'");
                                partialStopStreak = 0;
                                pbRec.reset();
                                queue.clear();
                                callback.onCommandDetected("dur", cleaned);
                            }
                        } else {
                            partialStopStreak = 0;
                        }
                    } else {
                        partialStopStreak = 0;
                    }
                } else if (pkt.paused) {
                    String matchedResume = matchPausedResumeWord(cleaned);
                    if (!matchedResume.isEmpty()) {
                        boolean ok = !isFinal || extractWordConfidence(jsonStr, matchedResume) >= MIN_RESUME_CONF;
                        if (ok) {
                            Log.i(TAG, "Vosk PAUSED RESUME matched [" + matchedResume + "] from '" + cleaned + "' (final=" + isFinal + ")");
                            paRec.reset();
                            queue.clear();
                            callback.onCommandDetected("devam et", cleaned);
                        }
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                Log.w(TAG, "Vosk decode loop error: " + t.getMessage());
            }
        }
    }

    private File unpackModelIfNeeded() throws IOException {
        AssetManager assets = appContext.getAssets();
        String expectedVersion = readAssetText(assets, ASSET_MODEL_DIR + "/model.version").trim();
        if (expectedVersion.isEmpty()) {
            throw new IOException("Vosk model asset manifest missing (" + ASSET_MODEL_DIR + "/model.version)");
        }
        File targetDir = new File(appContext.getFilesDir(), ASSET_MODEL_DIR);
        File versionFile = new File(targetDir, "model.version");
        if (versionFile.isFile()) {
            String installed = readFileText(versionFile).trim();
            if (expectedVersion.equals(installed)) {
                return targetDir;
            }
        }

        if (targetDir.exists()) {
            deleteRecursively(targetDir);
        }
        if (!targetDir.mkdirs() && !targetDir.isDirectory()) {
            throw new IOException("Cannot create Vosk model directory: " + targetDir);
        }

        String filesList = readAssetText(assets, ASSET_MODEL_DIR + "/files.txt");
        String[] lines = filesList.split("\\r?\\n");
        byte[] buf = new byte[16384];
        int copied = 0;
        for (String line : lines) {
            String rel = line.trim();
            if (rel.isEmpty()) continue;
            File outFile = new File(targetDir, rel);
            File parent = outFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Cannot create directory: " + parent);
            }
            try (InputStream in = assets.open(ASSET_MODEL_DIR + "/" + rel);
                 FileOutputStream out = new FileOutputStream(outFile)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            copied++;
        }
        if (copied == 0) {
            throw new IOException("No Vosk model files listed in " + ASSET_MODEL_DIR + "/files.txt");
        }
        try (FileOutputStream out = new FileOutputStream(versionFile)) {
            out.write((expectedVersion + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "Unpacked " + copied + " Vosk Turkish model files (" + expectedVersion + ")");
        return targetDir;
    }

    private static String extractText(String jsonStr, boolean isFinal) {
        if (jsonStr == null || jsonStr.isEmpty()) return "";
        try {
            JSONObject obj = new JSONObject(jsonStr);
            return obj.optString(isFinal ? "text" : "partial", "").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String readAssetText(AssetManager assets, String path) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = assets.open(path);
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static String readFileText(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        queue.clear();
        executor.shutdownNow();
        Recognizer pb = this.playbackRecognizer;
        this.playbackRecognizer = null;
        if (pb != null) {
            try { pb.close(); } catch (Throwable ignored) {}
        }
        Recognizer pa = this.pausedRecognizer;
        this.pausedRecognizer = null;
        if (pa != null) {
            try { pa.close(); } catch (Throwable ignored) {}
        }
        Model m = this.model;
        this.model = null;
        if (m != null) {
            try { m.close(); } catch (Throwable ignored) {}
        }
    }
}
